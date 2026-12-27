package com.moviesmod

import android.util.Log
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.NiceResponse
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Interceptor
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class MoviesMod : MainAPI() {
    // moviesmod.cfd is the mirror that answers plain HTTP requests (no Cloudflare challenge),
    // so it is the primary source; moviesmod.ceo stays supported as a secondary source.
    override var mainUrl = LEGACY_URL
    override var name = "MoviesMod"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override val hasDownloadSupport = true

    override val mainPage = mainPageOf(
        "" to "الرئيسية",
        "category.php?s=bollywood-movies" to "بوليوود",
        "category.php?s=hollywood-movies" to "هوليوود",
        "category.php?s=south-dubbed-movies" to "أفلام جنوبية مدبلجة",
        "category.php?s=web-series" to "مسلسلات ويب",
        "browse.php?type=year&v=2026" to "أفلام 2026",
        "browse.php?type=year&v=2025" to "أفلام 2025",
        "category.php?s=punjabi-movies" to "أفلام بنجابية"
    )

    private val cloudflareKiller by lazy { CloudflareKiller() }
    private val cfInterceptor: Interceptor get() = cloudflareKiller

    @Volatile
    private var ceoRetryAfter = 0L

    data class LinkSource(
        val url: String = "",
        val label: String = "",
        val button: String = "",
        val flow: String = ""
    )

    data class LoadData(
        val pageUrl: String = "",
        val title: String = "",
        val sources: List<LinkSource> = emptyList()
    )

    private data class RawSearchItem(
        val response: SearchResponse,
        val rawTitle: String
    )

    private data class MainPageResult(
        val items: List<SearchResponse>,
        val hasNext: Boolean
    )

    private data class GoFileItem(
        val link: String,
        val name: String,
        val size: Long
    )

    private data class DownloadRef(
        val url: String,
        val label: String
    )

    private data class DriveFileInfo(
        val name: String = "",
        val size: String = ""
    )

    companion object {
        private const val TAG = "MoviesMod"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val LEGACY_URL = "https://moviesmod.cfd"
        private const val CEO_URL = "https://moviesmod.ceo"
        private const val CEO_RETRY_COOLDOWN_MS = 10 * 60 * 1000L
        private const val THENAUKRI_URL = "https://en.thenaukriadda.in"
        private const val DRIVESEED_URL = "https://driveseed.org"
        private const val JINA_URL = "https://r.jina.ai/"
        private const val FILESDL_REFERER = "https://new1.filesdl.one/"
        private const val PIXELDRAIN_REFERER = "https://pixeldrain.com/"
        private const val GOFILE_WT_SECRET = "12af056dacea0b"
        private const val GOFILE_LANG = "en-US"
        private const val GOFILE_BUCKET_MS = 14_400_000L
        private const val CHAIN_CONCURRENCY = 8
        private const val MAX_CHAIN_STEPS = 10
        private val CLEAN_SERVER_REGEX = Regex("""[^\p{L}\p{N}()\[\].:+_\-&/\s]""")
        private val JS_REPLACE_REGEX = Regex("""location\.replace\(\s*["']([^"']+)["']\s*\)""")
        private val JS_HREF_REGEX = Regex("""location\.href\s*=\s*["']([^"']+)["']""")
        private val META_REFRESH_REGEX =
            Regex("""<meta[^>]+http-equiv=["']?refresh["']?[^>]+content=["'][^"']*url=([^"'>\s]+)""", RegexOption.IGNORE_CASE)
        private val LP_COOKIE_REGEX =
            Regex("""sc\(\s*["']([^"']+)["']\s*,\s*encodeURIComponent\(\s*["']((?:[^"'\\]|\\.)*)["']\s*\)""")
        private val LP_GO_ATTR_REGEX =
            Regex("""bg\.setAttribute\(\s*["']href["']\s*,\s*["']((?:[^"'\\]|\\.)*)["']\s*\)""")
        private val LP_GO_URL_REGEX = Regex("""https?:(?:\\?/){2}[^"'\s<>]+?\?[^"'\s<>]*lp_go=[^"'\s<>]+""")
        private val MARKDOWN_LINK_REGEX = Regex("""\[([^\]]+)\]\((https?://[^)\s]+)\)""")
        private val WORKERS_URL_REGEX =
            Regex("""https?://[a-zA-Z0-9.-]+\.workers\.dev/[^\s"'<>\\]+""", RegexOption.IGNORE_CASE)
        private val SIZE_COLON_REGEX =
            Regex("""(?i)Size\s*:\s*((?:\d+(?:\.\d+)?)\s*(?:TB|GB|MB|KB|B))\b""")
        private val SIZE_BRACKET_REGEX =
            Regex("""\[\s*((?:\d+(?:\.\d+)?)\s*(?:TB|GB|MB|KB|B))\s*]""", RegexOption.IGNORE_CASE)
        private val TITLE_PREFIX_REGEX =
            Regex("""^(?:(?:4K|2K|UHD|FHD|HD|HQ|CAM|HDCAM|HDTC|HDTS|PRE-?DVD)\s+)*Download\s+""", RegexOption.IGNORE_CASE)
        private val TITLE_STOP_REGEX = Regex(
            """(?i)\s*(?:[\(\[]\s*)?\b(?:hindi|tamil|telugu|malayalam|kannada|english|urdu|punjabi|bollywood|hollywood|south|dual\s*audio|multi\s*audio|hqcam|hdcam|hdts|hdtc|hdtv|web-?dl|webrip|bluray|brrip|dvdrip|predvd|pre-?dvd|camrip|cam|x264|x265|hevc|esub|esubs|subbed|dubbed|480p|540p|720p|1080p|2160p|4k|2k|uhd|fhd|web\s*series|complete)\b"""
        )
        private val QUALITY_REGEX = Regex("""(?<!\d)(2160|1440|1080|720|480|360|240)p""", RegexOption.IGNORE_CASE)
        private val SPACES_REGEX = Regex("""\s+""")
        private val SIZE_REGEX = Regex("""(?i)(\d+(?:\.\d+)?)\s*(TB|GB|MB|KB|B)\b""")
        private val ARCHIVE_REGEX = Regex("""\.(?:zip|rar|7z)(?:\?|$)""", RegexOption.IGNORE_CASE)
        private val SEARCH_TOKEN_REGEX = Regex("""[\p{L}\p{N}]+""")
        private val YEAR_WORD_REGEX = Regex("""^(?:19|20)\d{2}$""")
        private val SEARCH_STOP_WORDS = setOf(
            "the", "a", "an", "of", "and", "or", "in", "on", "to", "for", "with", "full",
            "movie", "movies", "film", "films", "download", "watch", "online", "hd",
            "hindi", "tamil", "telugu", "malayalam", "kannada", "english", "urdu", "punjabi",
            "dubbed", "dual", "audio", "web", "series", "season", "episode", "episodes",
            "في", "من", "على", "الى", "إلى", "عن", "مع", "او", "أو", "و", "مسلسل", "فيلم",
            "حلقة", "الحلقة", "مترجم", "مدبلج", "كامل", "كاملة"
        )
        private val MEDIA_URL_REGEX = Regex(
            """https?://[^"'\s<>\\]+?\.(?:m3u8|mp4|mkv|webm|mov|avi|zip|rar|7z)(?:\?[^"'\s<>\\]*)?""",
            RegexOption.IGNORE_CASE
        )
    }

    private fun baseHeaders(): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept-Language" to "en-US,en;q=0.9"
    )

    private fun isCeoHost(url: String): Boolean = hostOf(url).contains("moviesmod.ceo")

    private suspend fun fetchResponse(
        url: String,
        referer: String? = null,
        headers: Map<String, String> = emptyMap(),
        timeout: Long = 40,
        allowRedirects: Boolean = true
    ): NiceResponse? {
        return runCatching {
            app.get(
                url = url,
                headers = baseHeaders() + headers,
                referer = referer,
                timeout = timeout,
                allowRedirects = allowRedirects,
                interceptor = if (isCeoHost(url)) cfInterceptor else null
            )
        }.onFailure { Log.e(TAG, "GET failed: $url (${it.message})") }.getOrNull()
    }

    private fun isCloudflareChallenge(document: Document): Boolean {
        val title = document.title().lowercase()
        return title.contains("just a moment") ||
            title.contains("attention required") ||
            title.contains("checking your browser") ||
            title.contains("لحظة")
    }

    private suspend fun fetchCeoDocument(url: String, referer: String? = "$CEO_URL/"): Document? {
        val res = fetchResponse(url, referer = referer) ?: return null
        if (res.code !in 200..299) return null
        val document = res.document
        if (isCloudflareChallenge(document)) return null
        return document
    }

    // Avoids stalling every request on the Cloudflare WebView when the .ceo site is unreachable.
    private suspend fun fetchCeoDocumentSafe(url: String, referer: String? = "$CEO_URL/"): Document? {
        if (System.currentTimeMillis() < ceoRetryAfter) return null
        val document = fetchCeoDocument(url, referer)
        if (document == null) {
            ceoRetryAfter = System.currentTimeMillis() + CEO_RETRY_COOLDOWN_MS
        }
        return document
    }

    private fun isVideoDownloaderLink(vararg texts: String): Boolean {
        return texts.any { text ->
            val normalized = text.lowercase().filter { it.isLetterOrDigit() }
            normalized.contains("videodownload") || normalized.contains("videodownloeder")
        }
    }

    private fun cleanServerText(raw: String): String {
        return CLEAN_SERVER_REGEX.replace(raw, " ")
            .let { SPACES_REGEX.replace(it, " ") }
            .trim()
    }

    private fun cleanHeadingLabel(raw: String): String {
        return SPACES_REGEX.replace(raw.trim(), " ")
            .replace(Regex("""^Download\s+""", RegexOption.IGNORE_CASE), "")
            .replace("{", "")
            .replace("}", "")
            .substringBefore(" -MoviesMod")
            .substringBefore(" ~ MoviesMod")
            .trim()
    }

    private fun composeServerTag(vararg parts: String): String {
        val result = mutableListOf<String>()
        for (part in parts) {
            val clean = cleanServerText(part)
            if (clean.isBlank()) continue
            if (result.none { it.equals(clean, ignoreCase = true) }) result.add(clean)
        }
        return result.joinToString(" · ").ifBlank { "Server" }
    }

    private fun unescapeJsString(value: String): String {
        val htmlDecoded = Parser.unescapeEntities(value, false)
        if (!htmlDecoded.contains('\\')) return htmlDecoded
        val sb = StringBuilder(htmlDecoded.length)
        var i = 0
        while (i < htmlDecoded.length) {
            val c = htmlDecoded[i]
            if (c == '\\' && i + 1 < htmlDecoded.length) {
                when (val n = htmlDecoded[i + 1]) {
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'u' -> {
                        val hex = htmlDecoded.substring(i + 2, minOf(i + 6, htmlDecoded.length))
                        val code = if (hex.length == 4) hex.toIntOrNull(16) else null
                        if (code != null) { sb.append(code.toChar()); i += 6 } else { sb.append(n); i += 2 }
                    }
                    else -> { sb.append(n); i += 2 }
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    private fun cleanDisplayTitle(raw: String): String {
        val normalized = SPACES_REGEX.replace(raw.trim(), " ")
        if (normalized.isBlank()) return ""
        var title = TITLE_PREFIX_REGEX.replace(normalized, "").trim()
        TITLE_STOP_REGEX.find(title, 1)?.let { match ->
            title = title.substring(0, match.range.first)
        }
        title = title.trim().trimEnd('-', ':', '|', '/', ',', '(', '[').trim()
        return title.ifBlank { normalized }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val rawHref = attr("href").trim().takeIf { it.isNotBlank() } ?: return null
        val href = absoluteUrl("$LEGACY_URL/", rawHref)
        val rawTitle = selectFirst(".mt")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: selectFirst("img[alt]")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
            ?: return null
        val title = cleanDisplayTitle(rawTitle)
        val poster = selectFirst("img")?.let { img ->
            img.attr("data-src").ifBlank { img.attr("src") }.trim()
        }?.takeIf { it.isNotBlank() }?.let { absoluteUrl("$LEGACY_URL/", it) }

        return newMovieSearchResponse(title, href, TvType.Movie) {
            this.posterUrl = poster
        }
    }

    private fun Element.toCeoSearchResponse(): SearchResponse? {
        val link = selectFirst("h2.title a[href], h2 a[href], a.post-image[href], a[href]") ?: return null
        val rawHref = link.attr("href").trim().takeIf { it.isNotBlank() } ?: return null
        val rawTitle = link.attr("title").trim().ifBlank { link.text().trim() }
            .ifBlank { selectFirst("h2.title, h2")?.text()?.trim().orEmpty() }
            .ifBlank { selectFirst("img[alt]")?.attr("alt")?.trim().orEmpty() }
            .ifBlank { return null }
        val title = cleanDisplayTitle(rawTitle)
        val poster = selectFirst("img")?.let { img ->
            img.attr("data-src").ifBlank { img.attr("src") }.trim()
        }?.takeIf { it.isNotBlank() }?.let { absoluteUrl("$CEO_URL/", it) }

        return newMovieSearchResponse(title, absoluteUrl("$CEO_URL/", rawHref), TvType.Movie) {
            this.posterUrl = poster
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val legacy = fetchLegacyMainPage(page, request.data)
        if (legacy != null) {
            return newHomePageResponse(request.name, legacy.items, legacy.hasNext)
        }

        // .ceo fallback: Cloudflare-protected, only attempted when the mirror gives nothing.
        val ceoUrl = if (page <= 1) "$CEO_URL/" else "$CEO_URL/page/$page/"
        val document = fetchCeoDocumentSafe(ceoUrl, "$CEO_URL/")
        if (document != null) {
            val items = document.select("article.latestPost").mapNotNull { it.toCeoSearchResponse() }.distinctBy { it.url }
            if (items.isNotEmpty()) {
                val nextMarker = "/page/${page + 1}/"
                val hasNext = document.select("a.next.page-numbers, a.nextpostslink, nav.pagination a, .pagination a").any { a ->
                    val href = a.attr("href")
                    val text = a.text().trim().lowercase()
                    href.contains(nextMarker) || text == "next" || text == "›" || text == "»" || text == "التالي"
                }
                return newHomePageResponse(request.name, items, hasNext)
            }
        }
        return newHomePageResponse(request.name, emptyList(), false)
    }

    private suspend fun fetchLegacyMainPage(page: Int, tab: String): MainPageResult? {
        val path = tab.trim().trimStart('/')
        val url = when {
            path.isBlank() -> if (page <= 1) "$LEGACY_URL/" else "$LEGACY_URL/?page=$page"
            path.contains("?") -> "$LEGACY_URL/$path" + if (page <= 1) "" else "&page=$page"
            else -> "$LEGACY_URL/$path" + if (page <= 1) "" else "?page=$page"
        }
        val document = runCatching {
            app.get(url, headers = baseHeaders(), referer = "$LEGACY_URL/", timeout = 35).document
        }.onFailure { Log.e(TAG, "legacy main page failed $url (${it.message})") }.getOrNull() ?: return null
        if (isCloudflareChallenge(document)) return null
        val items = document.select("a.mc").mapNotNull { it.toSearchResponse() }.distinctBy { it.url }
        if (items.isEmpty()) return null
        val nextMarker = Regex("""[?&]page=${page + 1}(?:&|$)""")
        val hasNext = document.select("nav.pager a, .pager a, .pagination a").any { a ->
            val text = a.text().trim().lowercase()
            nextMarker.containsMatchIn(a.attr("href")) || text == "›" || text == "»" || text == "next" || text == "التالي"
        }
        return MainPageResult(items, hasNext)
    }

    private suspend fun fetchSearch(query: String): List<RawSearchItem> {
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val document = runCatching {
            app.get(
                "$LEGACY_URL/search.php?q=$encoded",
                headers = baseHeaders(),
                referer = "$LEGACY_URL/",
                timeout = 35
            ).document
        }.getOrNull() ?: return emptyList()
        if (isCloudflareChallenge(document)) return emptyList()
        return document.select("a.mc").mapNotNull { el ->
            val rawHref = el.attr("href").trim().takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val rawTitle = el.selectFirst(".mt")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: el.selectFirst("img[alt]")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val title = cleanDisplayTitle(rawTitle)
            val poster = el.selectFirst("img")?.let { img ->
                img.attr("data-src").ifBlank { img.attr("src") }.trim()
            }?.takeIf { it.isNotBlank() }?.let { absoluteUrl("$LEGACY_URL/", it) }
            val response = newMovieSearchResponse(title, absoluteUrl("$LEGACY_URL/", rawHref), TvType.Movie) {
                this.posterUrl = poster
            }
            RawSearchItem(response, rawTitle.lowercase())
        }.distinctBy { it.response.url }
    }

    private suspend fun fetchCeoSearch(query: String): List<RawSearchItem> {
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val document = fetchCeoDocumentSafe("$CEO_URL/?s=$encoded") ?: return emptyList()
        return document.select("article.latestPost").mapNotNull { el ->
            val link = el.selectFirst("h2.title a[href], h2 a[href], a.post-image[href], a[href]") ?: return@mapNotNull null
            val rawTitle = link.attr("title").trim()
                .ifBlank { el.selectFirst("h2.title, h2")?.text()?.trim().orEmpty() }
                .ifBlank { link.text().trim() }
            if (rawTitle.isBlank()) return@mapNotNull null
            val response = el.toCeoSearchResponse() ?: return@mapNotNull null
            RawSearchItem(response, rawTitle.lowercase())
        }.distinctBy { it.response.url }
    }

    private suspend fun tokenSearch(
        query: String,
        fetcher: suspend (String) -> List<RawSearchItem>
    ): List<SearchResponse> {
        val allTokens = SEARCH_TOKEN_REGEX.findAll(query.lowercase())
            .map { it.value }
            .filter { it.length >= 2 }
            .distinct()
            .toList()
        val searchTokens = allTokens
            .filter { it !in SEARCH_STOP_WORDS && !YEAR_WORD_REGEX.matches(it) && it.length >= 3 }
            .sortedByDescending { it.length }
            .take(4)
        if (searchTokens.isEmpty()) return emptyList()
        val merged = linkedMapOf<String, Pair<SearchResponse, Int>>()
        for (token in searchTokens) {
            val found = fetcher(token)
            for (item in found) {
                val score = allTokens.count { item.rawTitle.contains(it) } * 10
                val existing = merged[item.response.url]
                if (existing == null || score > existing.second) {
                    merged[item.response.url] = item.response to score
                }
            }
        }
        return merged.values.sortedByDescending { it.second }.map { it.first }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val legacyDirect = fetchSearch(q)
        if (legacyDirect.isNotEmpty()) return legacyDirect.map { it.response }.distinctBy { it.url }
        val ceoDirect = fetchCeoSearch(q)
        if (ceoDirect.isNotEmpty()) return ceoDirect.map { it.response }.distinctBy { it.url }
        val legacyTokens = tokenSearch(q) { fetchSearch(it) }
        if (legacyTokens.isNotEmpty()) return legacyTokens.distinctBy { it.url }
        return tokenSearch(q) { fetchCeoSearch(it) }.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val ceoHost = isCeoHost(url)
        val document = if (ceoHost) {
            fetchCeoDocumentSafe(url, "$CEO_URL/")
        } else {
            runCatching {
                app.get(url, headers = baseHeaders(), referer = "$LEGACY_URL/", timeout = 40).document
            }.getOrNull()
        } ?: throw Exception("تعذر تحميل الصفحة: $url")

        val looksLikeCeo = ceoHost || document.selectFirst(
            ".entry-content a.maxbutton[href], .entry-content a[href*='modpro.blog'], .entry-content a[href*='modrefer.in']"
        ) != null
        return if (looksLikeCeo) loadCeo(url, document) else loadLegacy(url, document)
    }

    private suspend fun loadCeo(url: String, document: Document): LoadResponse {
        val ogTitle = document.selectFirst("meta[property=og:title]")?.attr("content").orEmpty().trim()
        val rawTitle = document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst(".entry-content h3")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: ogTitle.substringBefore(" - MoviesMod").substringBefore(" | MoviesMod").trim()
        val title = cleanDisplayTitle(rawTitle).ifBlank { "Unknown" }
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() }
        val plot = document.selectFirst(".imdbwp__teaser")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[name=description]")?.attr("content")?.trim()

        val metaText = document.selectFirst(".imdbwp__meta")?.text()?.trim().orEmpty()
        val metaParts = metaText.split("|")
        val genres = metaParts.getOrNull(1)?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() && !it.equals("N/A", ignoreCase = true) }
            ?: emptyList()
        val yearRegex = Regex("""\b(19|20)\d{2}\b""")
        val year = yearRegex.find(metaText)?.value?.toIntOrNull()
            ?: yearRegex.find(title)?.value?.toIntOrNull()

        val sources = extractCeoSources(document, url)
        val hasEpisodeButtons = document.selectFirst(
            ".entry-content a.maxbutton-episode-links, .entry-content a.maxbutton-batch-zip"
        ) != null
        if (hasEpisodeButtons && sources.isNotEmpty()) {
            val episodes = mutableListOf<Episode>()
            val seasonCounters = mutableMapOf<Int, Int>()
            val noSeasonCounter = intArrayOf(0)
            sources.forEach { source ->
                val epName = listOf(source.label, source.button)
                    .map { SPACES_REGEX.replace(it.trim(), " ") }
                    .filter { it.isNotBlank() }
                    .distinctBy { it.lowercase() }
                    .joinToString(" · ")
                    .ifBlank { "Server" }
                val seasonNum = Regex("""(?i)\bseason\s*(\d+)""").find(source.label)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull()
                val episodeNum = if (seasonNum != null) {
                    val next = (seasonCounters[seasonNum] ?: 0) + 1
                    seasonCounters[seasonNum] = next
                    next
                } else {
                    noSeasonCounter[0] += 1
                    noSeasonCounter[0]
                }
                val epData = LoadData(url, epName, listOf(source)).toJson()
                episodes.add(newEpisode(epData) {
                    this.name = epName
                    this.season = seasonNum
                    this.episode = episodeNum
                    this.posterUrl = poster
                })
            }
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.tags = genres
                this.year = year
            }
        }
        val data = LoadData(url, title, sources).toJson()
        return newMovieLoadResponse(title, url, TvType.Movie, data) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = genres
            this.year = year
        }
    }

    private suspend fun loadLegacy(url: String, document: Document): LoadResponse {
        val rawTitle = document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("h3.hlg")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: ""
        val title = cleanDisplayTitle(rawTitle).ifBlank { "Unknown" }
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
        val plot = document.selectFirst("p.story, .story")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[name=description]")?.attr("content")?.trim()

        val info = mutableMapOf<String, String>()
        document.select("ul.mi li").forEach { li ->
            val txt = li.text().trim()
            val key = txt.substringBefore(":", "").trim().lowercase()
            val value = txt.substringAfter(":", "").trim()
            if (key.isNotBlank() && value.isNotBlank()) info[key] = value
        }
        val genres = info["genre"]?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() } ?: emptyList()
        val yearRegex = Regex("""\b(19|20)\d{2}\b""")
        val year = yearRegex.find(info["released"].orEmpty())?.value?.toIntOrNull()
            ?: yearRegex.find(title)?.value?.toIntOrNull()

        val sources = mutableListOf<LinkSource>()
        document.select("div.dlrow").forEach { row ->
            val label = cleanRowLabel(row.selectFirst("p.dlt, .dlt")?.text()?.trim().orEmpty())
            row.select("a[href]").forEach { a ->
                val href = a.attr("href").trim()
                if (href.contains("filesdl", true) && href.contains("/cloud/", true)) {
                    sources.add(LinkSource(absoluteUrl(url, href), label, flow = "legacy"))
                }
            }
        }
        val uniqueSources = sources.distinctBy { it.url }
        val data = LoadData(url, title, uniqueSources).toJson()

        return newMovieLoadResponse(title, url, TvType.Movie, data) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = genres
            this.year = year
        }
    }

    private fun extractCeoSources(document: Document, pageUrl: String): List<LinkSource> {
        val content = document.selectFirst(".entry-content") ?: return emptyList()
        val result = linkedMapOf<String, LinkSource>()
        var heading = ""
        for (el in content.select("h1, h2, h3, h4, h5, a[href]")) {
            when (el.tagName().lowercase()) {
                "h1", "h2", "h3", "h4", "h5" -> {
                    val cleanHeading = cleanHeadingLabel(el.text())
                    if (cleanHeading.isNotBlank()) heading = cleanHeading
                    continue
                }
            }
            val href = el.attr("href").trim()
            if (href.isBlank() || href.startsWith("#")) continue
            if (el.parents().any { it.hasClass("alert-danger") }) continue
            val abs = absoluteUrl(pageUrl, href)
            if (!abs.startsWith("http")) continue
            val host = hostOf(abs)
            if (host.contains("t.me") || host.contains("telegram") || host.contains("seedtg") ||
                host.contains("play.google") || host.contains("win-rar")
            ) continue
            val isMaxButton = el.className().lowercase().contains("maxbutton")
            val isKnownFlow = host.contains("modpro.blog") || host.contains("modrefer.in") ||
                host.contains("thenaukriadda.in") || host.contains("driveseed.org")
            if (!isMaxButton && !isKnownFlow) continue
            val button = cleanServerText(el.text())
            if (button.contains("comment", true) || button.contains("login", true)) continue
            val label = heading.ifBlank { button }
            val key = "$abs|$label"
            if (result.containsKey(key)) continue
            result[key] = LinkSource(url = abs, label = label, button = button, flow = "ceo")
        }
        return result.values.toList()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val loadData = runCatching { parseJson<LoadData>(data) }.getOrNull() ?: return false
        val sources = loadData.sources.distinctBy { it.url }
        if (sources.isEmpty()) return false
        val emitted = ConcurrentHashMap.newKeySet<String>()
        val semaphore = Semaphore(CHAIN_CONCURRENCY)
        val results = coroutineScope {
            sources.map { source ->
                async {
                    runCatching {
                        if (isLegacyFlowSource(source)) {
                            processSource(source, callback)
                        } else {
                            processCeoSource(source, loadData.title, callback, semaphore, emitted)
                        }
                    }.onFailure {
                        Log.e(TAG, "source failed ${source.url.take(100)}: ${it.message}")
                    }.getOrDefault(false)
                }
            }.awaitAll()
        }
        return results.any { it }
    }

    private fun isLegacyFlowSource(source: LinkSource): Boolean {
        if (source.flow == "legacy") return true
        if (source.flow == "ceo") return false
        val host = hostOf(source.url)
        return !(host.contains("modpro.blog") || host.contains("thenaukriadda") ||
            host.contains("driveseed") || host.contains("modrefer"))
    }

    private fun mergeCookies(jar: MutableMap<String, String>, res: NiceResponse) {
        runCatching {
            res.cookies.forEach { (rawName, rawValue) ->
                val name = rawName.trim()
                if (name.isEmpty()) return@forEach
                val value = rawValue.trim()
                if (value.isEmpty() || value.equals("deleted", ignoreCase = true)) {
                    jar.remove(name)
                } else {
                    jar[name] = value
                }
            }
        }
    }

    private fun encodeUriComponent(value: String): String {
        return URLEncoder.encode(value, "UTF-8")
            .replace("+", "%20")
            .replace("*", "%2A")
            .replace("%7E", "~")
            .replace("%21", "!")
            .replace("%27", "'")
            .replace("%28", "(")
            .replace("%29", ")")
    }

    private fun originOf(url: String): String {
        return runCatching {
            val uri = URI(url)
            "${uri.scheme}://${uri.authority}"
        }.getOrDefault(THENAUKRI_URL)
    }

    private fun formFields(form: Element): Map<String, String> {
        val data = linkedMapOf<String, String>()
        form.select("input[name]").forEach { input ->
            val name = input.attr("name").trim()
            if (name.isEmpty()) return@forEach
            val type = input.attr("type").trim().lowercase()
            if (type == "submit" || type == "button" || type == "image" || type == "reset" || type == "file") return@forEach
            if ((type == "checkbox" || type == "radio") && !input.hasAttr("checked")) return@forEach
            data[name] = input.attr("value")
        }
        form.select("textarea[name]").forEach { el ->
            val name = el.attr("name").trim()
            if (name.isNotEmpty() && !data.containsKey(name)) data[name] = el.text()
        }
        form.select("select[name]").forEach { el ->
            val name = el.attr("name").trim()
            if (name.isEmpty() || data.containsKey(name)) return@forEach
            val opt = el.selectFirst("option[selected]") ?: el.selectFirst("option")
            data[name] = opt?.attr("value") ?: opt?.text().orEmpty()
        }
        return data
    }

    private fun extractJsRedirect(html: String): String? {
        val normalized = html.replace("\\/", "/")
        val raw = JS_REPLACE_REGEX.find(normalized)?.groupValues?.getOrNull(1)
            ?: JS_HREF_REGEX.find(normalized)?.groupValues?.getOrNull(1)
            ?: META_REFRESH_REGEX.find(normalized)?.groupValues?.getOrNull(1)
            ?: return null
        return unescapeJsString(raw).trim().takeIf { it.isNotBlank() }
    }

    private suspend fun fetchModproPage(url: String): NiceResponse? {
        val direct = runCatching {
            app.get(url, headers = baseHeaders(), referer = "$CEO_URL/", timeout = 35)
        }.getOrNull()
        if (direct != null && direct.code in 200..299) {
            val doc = runCatching { direct.document }.getOrNull()
            if (doc != null && !isCloudflareChallenge(doc)) return direct
        }
        // Some modpro mirrors are blocked on certain networks; r.jina.ai returns the same HTML server-side.
        return runCatching {
            app.get(
                JINA_URL + url,
                headers = baseHeaders() + mapOf(
                    "X-Return-Format" to "html",
                    "Accept" to "text/html"
                ),
                timeout = 50
            )
        }.getOrNull()?.takeIf { it.code in 200..299 && it.text.isNotBlank() }
    }

    // NiceHttp's FormBody uses addEncoded(), so values must be form-urlencoded before being passed,
    // otherwise base64 tokens containing '+' / '/' / '=' arrive corrupted on the server.
    private fun encodeFormData(data: Map<String, String>): Map<String, String> {
        return data.mapValues { (_, value) -> URLEncoder.encode(value, "UTF-8") }
    }

    private suspend fun thenPost(
        url: String,
        data: Map<String, String>,
        jar: Map<String, String>,
        referer: String?,
        origin: String?
    ): NiceResponse? {
        val headers = baseHeaders() + mapOf(
            "Origin" to (origin ?: THENAUKRI_URL),
            "Referer" to (referer ?: "$THENAUKRI_URL/"),
            "Content-Type" to "application/x-www-form-urlencoded",
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        )
        val res = runCatching {
            app.post(
                url = url,
                data = encodeFormData(data),
                headers = headers,
                cookies = jar,
                timeout = 35
            )
        }.onFailure { Log.e(TAG, "thenaukriadda POST failed $url: ${it.message}") }.getOrNull() ?: return null
        if (res.code !in 200..299) {
            Log.e(TAG, "thenaukriadda POST code=${res.code} $url")
            return null
        }
        return res
    }

    private suspend fun resolveSidChain(sidUrl: String): Pair<String, NiceResponse>? {
        val jar = mutableMapOf<String, String>()
        val seen = mutableSetOf<String>()

        var currentRes = runCatching {
            app.get(sidUrl, headers = baseHeaders(), timeout = 35)
        }.getOrNull() ?: return null
        if (currentRes.code !in 200..299) return null
        mergeCookies(jar, currentRes)
        var currentUrl = currentRes.url.ifBlank { sidUrl }

        var steps = 0
        while (steps++ < MAX_CHAIN_STEPS) {
            val pageUrl = currentRes.url.ifBlank { currentUrl }
            val host = hostOf(pageUrl)
            val path = runCatching { URI(pageUrl).path.orEmpty() }.getOrDefault("")
            if (host.contains("driveseed.org") && (path.startsWith("/file/") || path.startsWith("/list/"))) {
                return pageUrl to currentRes
            }
            val html = currentRes.text
            val doc = currentRes.document

            // 1) Landing form (lp-land / _lp_http)
            val landForm = doc.selectFirst("form#lp-land")
                ?: doc.select("form").firstOrNull { it.selectFirst("input[name=_lp_http]") != null }
            if (landForm != null) {
                val action = absoluteUrl(pageUrl, landForm.attr("action").ifBlank { "$THENAUKRI_URL/" })
                val fields = formFields(landForm)
                if (!seen.add("land:$action")) return null
                val next = thenPost(action, fields, jar.toMap(), pageUrl, originOf(action)) ?: return null
                mergeCookies(jar, next)
                currentUrl = action
                currentRes = next
                continue
            }

            // 2) Hop form (lp-s1-form / _lp_http2 / _lp_token)
            val hopForm = doc.selectFirst("form#lp-s1-form")
                ?: doc.select("form").firstOrNull {
                    it.selectFirst("input[name=_lp_http2]") != null || it.selectFirst("input[name=_lp_token]") != null
                }
            if (hopForm != null) {
                val action = absoluteUrl(pageUrl, hopForm.attr("action"))
                val fields = formFields(hopForm)
                if (!seen.add("hop:$action:${fields["_lp_hop_index"].orEmpty()}")) return null
                val next = thenPost(action, fields, jar.toMap(), pageUrl, originOf(action)) ?: return null
                mergeCookies(jar, next)
                currentUrl = action
                currentRes = next
                continue
            }

            // 3) lp_go button + sc("lp-...", encodeURIComponent("..."), 60) cookie
            val cookieMatch = LP_COOKIE_REGEX.find(html)
            val normalizedHtml = html.replace("\\/", "/")
            val goRaw = LP_GO_ATTR_REGEX.find(html)?.groupValues?.getOrNull(1)
                ?: LP_GO_URL_REGEX.find(normalizedHtml)?.value
            if (cookieMatch != null || goRaw != null) {
                val goUrl = when {
                    goRaw != null -> absoluteUrl(pageUrl, unescapeJsString(goRaw))
                    else -> LP_GO_URL_REGEX.find(normalizedHtml)?.value?.let { absoluteUrl(pageUrl, it) }.orEmpty()
                }
                if (!goUrl.startsWith("http") || !seen.add("go:$goUrl")) return null
                val goCookies = jar.toMutableMap()
                if (cookieMatch != null) {
                    val name = cookieMatch.groupValues[1].trim()
                    val rawValue = unescapeJsString(cookieMatch.groupValues[2])
                    if (name.isNotEmpty()) goCookies[name] = encodeUriComponent(rawValue)
                }
                val next = runCatching {
                    app.get(
                        goUrl,
                        headers = baseHeaders(),
                        referer = "$THENAUKRI_URL/",
                        cookies = goCookies.toMap(),
                        timeout = 35
                    )
                }.getOrNull() ?: return null
                if (next.code !in 200..399) return null
                jar.clear()
                jar.putAll(goCookies)
                mergeCookies(jar, next)
                currentUrl = goUrl
                currentRes = next
                continue
            }

            // 4) JS / meta redirect (thenaukriadda lp_go -> driveseed /r -> driveseed /file)
            val redirect = extractJsRedirect(html)
            if (redirect != null) {
                val nextUrl = absoluteUrl(pageUrl, redirect)
                if (!nextUrl.startsWith("http") || !seen.add("get:$nextUrl")) return null
                val next = runCatching {
                    app.get(
                        nextUrl,
                        headers = baseHeaders(),
                        referer = pageUrl,
                        cookies = jar.toMap(),
                        timeout = 35
                    )
                }.getOrNull() ?: return null
                if (next.code !in 200..399) return null
                mergeCookies(jar, next)
                currentUrl = nextUrl
                currentRes = next
                continue
            }

            Log.e(TAG, "sid chain stuck at $pageUrl (len=${html.length})")
            return null
        }
        return null
    }

    private fun collectSidLinks(res: NiceResponse, out: MutableSet<String>) {
        val base = res.url.ifBlank { "$THENAUKRI_URL/" }
        res.document.select("a[href]").forEach { a ->
            val href = a.attr("href").trim()
            if (href.isBlank() || href.startsWith("#")) return@forEach
            val abs = absoluteUrl(base, href)
            if (!abs.startsWith("http")) return@forEach
            if (!hostOf(abs).contains("thenaukriadda")) return@forEach
            if (a.text().contains("comment", true)) return@forEach
            if (a.parents().any { it.hasClass("alert-danger") }) return@forEach
            out.add(abs)
        }
    }

    private fun parseDriveFileInfo(doc: Document): DriveFileInfo {
        var name = ""
        var size = ""
        doc.select("li.list-group-item").forEach { li ->
            val txt = li.text().trim()
            val key = txt.substringBefore(":", "").trim().lowercase()
            val value = txt.substringAfter(":", "").trim()
            if (key == "name" && value.isNotBlank()) name = value
            if (key == "size" && value.isNotBlank()) size = value
        }
        if (name.isBlank()) name = doc.title().trim()
        if (size.isBlank()) {
            val header = doc.selectFirst("h5")?.text().orEmpty()
            size = extractSizeLabel(header)
                ?: SIZE_BRACKET_REGEX.find(header)?.groupValues?.getOrNull(1).orEmpty()
        }
        return DriveFileInfo(name, size)
    }

    private suspend fun collectDriveLinks(
        fileUrl: String,
        fileRes: NiceResponse,
        source: LinkSource,
        pageTitle: String,
        callback: (ExtractorLink) -> Unit,
        emitted: MutableSet<String>
    ): Boolean {
        val fileDoc = fileRes.document
        val filePath = runCatching { URI(fileUrl).path.orEmpty() }.getOrDefault("")
        if (filePath.startsWith("/list/")) {
            // Batch page: a list of /file/<id> entries (e.g. all episodes of a season or zip mirrors)
            val listFiles = fileDoc.select("a[href]").mapNotNull { a ->
                val abs = absoluteUrl(fileUrl, a.attr("href").trim())
                if (!abs.startsWith("http") || !hostOf(abs).contains("driveseed.org")) return@mapNotNull null
                val p = runCatching { URI(abs).path.orEmpty() }.getOrDefault("")
                if (p.startsWith("/file/") && p.length > "/file/".length) abs else null
            }.distinctBy { urlKey(it) }
            if (listFiles.isEmpty()) return false
            val listTitle = fileDoc.selectFirst("h3, h1, h2")?.text()?.trim().orEmpty()
                .ifBlank { pageTitle }.ifBlank { source.label }
            val listSemaphore = Semaphore(4)
            val results = coroutineScope {
                listFiles.map { listFileUrl ->
                    async {
                        listSemaphore.withPermit {
                            val res = runCatching {
                                app.get(listFileUrl, headers = baseHeaders(), referer = fileUrl, timeout = 35)
                            }.getOrNull()
                            if (res == null || res.code !in 200..299) return@withPermit false
                            runCatching {
                                collectDriveLinks(listFileUrl, res, source, listTitle, callback, emitted)
                            }.onFailure { Log.e(TAG, "list file failed $listFileUrl: ${it.message}") }.getOrDefault(false)
                        }
                    }
                }.awaitAll()
            }
            return results.any { it }
        }

        val info = parseDriveFileInfo(fileDoc)
        val fileName = info.name.ifBlank { pageTitle }.ifBlank { source.label }.ifBlank { "Video" }
        val sizeText = extractSizeLabel(info.size) ?: info.size
        val quality = qualityFromText(source.label, fileName, fileDoc.title())
        var found = false

        suspend fun emitWorkersOne(href: String, referer: String, serverLabel: String, badgeOverride: String? = null) {
            val badge = badgeOverride ?: linkBadge(href, fileName)
            val mode = "Download"
            if (!emitted.add(href)) return
            callback(newExtractorLink(
                source = "MoviesMod · $serverLabel [$mode] [$badge]",
                name = buildLinkName(fileName, serverLabel, sizeText, mode, badge),
                url = href,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = referer
                this.quality = quality
                this.headers = mapOf("User-Agent" to UA, "Referer" to referer)
            })
            found = true
        }

        suspend fun emitWorkersFrom(doc: Document, referer: String, serverLabel: String) {
            doc.select("a[href]").forEach { a ->
                val href = absoluteUrl(referer, a.attr("href").trim())
                if (!href.startsWith("http")) return@forEach
                if (!hostOf(href).contains("workers.dev")) return@forEach
                emitWorkersOne(href, referer, serverLabel, null)
            }
            // Some pages expose the direct URL only in data-url attributes.
            doc.select("[data-url]").forEach { el ->
                val href = absoluteUrl(referer, el.attr("data-url").trim())
                if (!href.startsWith("http")) return@forEach
                if (!hostOf(href).contains("workers.dev")) return@forEach
                emitWorkersOne(href, referer, serverLabel, null)
            }
        }

        // Worker links exposed directly on the /file/ page (if any)
        emitWorkersFrom(fileDoc, fileUrl, "DriveSeed Worker")

        val wfileEntries = linkedMapOf<String, String>()
        val zfileUrls = linkedSetOf<String>()
        fileDoc.select("a[href]").forEach { a ->
            val rawHref = a.attr("href").trim()
            if (rawHref.isBlank() || rawHref.startsWith("#")) return@forEach
            val abs = absoluteUrl(fileUrl, rawHref)
            if (!abs.startsWith("http")) return@forEach
            if (!hostOf(abs).contains("driveseed.org")) return@forEach
            val uri = runCatching { URI(abs) }.getOrNull() ?: return@forEach
            val path = uri.path.orEmpty()
            if (path.contains("/wfile/")) {
                val typeVal = Regex("""(?:^|&)type=([^&]+)""").find(uri.query.orEmpty())?.groupValues?.getOrNull(1)
                val label = if (typeVal.isNullOrBlank()) "Worker Mirror" else {
                    val n = typeVal.toIntOrNull()
                    if (n != null) "Worker Server $n" else "Worker Server"
                }
                wfileEntries.putIfAbsent(abs, label)
            } else if (path.contains("/zfile/")) {
                zfileUrls.add(abs)
            }
        }

        for ((wUrl, label) in wfileEntries) {
            val subRes = runCatching {
                app.get(wUrl, headers = baseHeaders(), referer = fileUrl, timeout = 35)
            }.getOrNull() ?: continue
            if (subRes.code !in 200..299) continue
            var subDoc = subRes.document
            var subFinalUrl = subRes.url.ifBlank { wUrl }
            var hasWorkers = subDoc.select("a[href*='workers.dev'], [data-url*='workers.dev']").isNotEmpty()
            if (!hasWorkers) {
                val refreshForm = subDoc.selectFirst("form#refreshfile, form[action*='/refresh/']")
                if (refreshForm != null) {
                    val action = absoluteUrl(subFinalUrl, refreshForm.attr("action"))
                    val refreshed = runCatching {
                        app.post(
                            action,
                            data = encodeFormData(formFields(refreshForm)),
                            headers = baseHeaders(),
                            referer = subFinalUrl,
                            cookies = subRes.cookies,
                            timeout = 35
                        )
                    }.getOrNull()
                    if (refreshed != null && refreshed.code in 200..299) {
                        val candidate = refreshed.document
                        if (candidate.select("a[href*='workers.dev'], [data-url*='workers.dev']").isNotEmpty()) {
                            subDoc = candidate
                            subFinalUrl = refreshed.url.ifBlank { action }
                            hasWorkers = true
                        } else {
                            extractJsRedirect(refreshed.text)?.let { redir ->
                                val nextUrl = absoluteUrl(refreshed.url.ifBlank { action }, redir)
                                val next = runCatching {
                                    app.get(
                                        nextUrl,
                                        headers = baseHeaders(),
                                        referer = refreshed.url.ifBlank { action },
                                        cookies = refreshed.cookies,
                                        timeout = 35
                                    )
                                }.getOrNull()
                                if (next != null && next.code in 200..299) {
                                    subDoc = next.document
                                    subFinalUrl = next.url.ifBlank { nextUrl }
                                    hasWorkers = subDoc.select("a[href*='workers.dev'], [data-url*='workers.dev']").isNotEmpty()
                                }
                            }
                        }
                    }
                }
            }
            if (hasWorkers) emitWorkersFrom(subDoc, subFinalUrl, label)
        }

        for (zUrl in zfileUrls) {
            val subRes = runCatching {
                app.get(zUrl, headers = baseHeaders(), referer = fileUrl, timeout = 35)
            }.getOrNull() ?: continue
            if (subRes.code !in 200..299) continue
            val subDoc = subRes.document
            val finalZUrl = subRes.url.ifBlank { zUrl }
            subDoc.select("a[href]").forEach { a ->
                val href = absoluteUrl(finalZUrl, a.attr("href").trim())
                if (!href.startsWith("http")) return@forEach
                if (!hostOf(href).contains("workers.dev")) return@forEach
                val text = cleanServerText(a.text())
                val isZip = text.contains("zip", true) || linkBadge(href, fileName) == "ZIP"
                val serverLabel = if (isZip) "DriveSeed Zip" else "DriveSeed Original"
                val badge = if (isZip) "ZIP" else linkBadge(href, fileName)
                emitWorkersOne(href, finalZUrl, serverLabel, badge)
            }
        }
        return found
    }

    private fun isDriveTargetUrl(url: String): Boolean {
        if (!url.startsWith("http") || !hostOf(url).contains("driveseed.org")) return false
        val path = runCatching { URI(url).path.orEmpty() }.getOrDefault("")
        return path.startsWith("/file/") || path.startsWith("/list/")
    }

    private suspend fun processCeoSource(
        source: LinkSource,
        pageTitle: String,
        callback: (ExtractorLink) -> Unit,
        semaphore: Semaphore,
        emitted: MutableSet<String>
    ): Boolean {
        val startUrl = source.url.trim()
        if (startUrl.isBlank()) return false
        val startHost = hostOf(startUrl)
        val isKnownCeoHost = startHost.contains("modpro.blog") || startHost.contains("modrefer.in") ||
            startHost.contains("thenaukriadda") || startHost.contains("driveseed")
        if (!isKnownCeoHost) return processSource(source, callback)

        val sidLinks = linkedSetOf<String>()
        val directFiles = linkedSetOf<String>()
        if (startHost.contains("thenaukriadda")) {
            sidLinks.add(startUrl)
        } else if (isDriveTargetUrl(startUrl)) {
            directFiles.add(startUrl)
        } else {
            val startRes = semaphore.withPermit { fetchModproPage(startUrl) } ?: return false
            val finalUrl = startRes.url.ifBlank { startUrl }
            val finalHost = hostOf(finalUrl)
            if (finalHost.contains("thenaukriadda")) {
                sidLinks.add(finalUrl)
            } else if (isDriveTargetUrl(finalUrl)) {
                directFiles.add(finalUrl)
            }
            collectSidLinks(startRes, sidLinks)
            if (sidLinks.isEmpty() && directFiles.isEmpty()) {
                val raw = startRes.text.replace("\\/", "/")
                Regex("""https?://[^"'\s<>]+thenaukriadda[^"'\s<>]*\?sid=[^"'\s<>&]+""")
                    .findAll(raw)
                    .forEach { m ->
                        val cleaned = unescapeJsString(m.value).trim()
                        if (cleaned.startsWith("http")) sidLinks.add(cleaned)
                    }
            }
        }
        if (sidLinks.isEmpty() && directFiles.isEmpty()) return false

        val resolved = coroutineScope {
            sidLinks.map { sid ->
                async {
                    semaphore.withPermit {
                        runCatching { resolveSidChain(sid) }
                            .onFailure { Log.e(TAG, "sid chain failed $sid: ${it.message}") }
                            .getOrNull()
                    }
                }
            }.awaitAll().filterNotNull()
        }

        // A /list/ batch page already contains every /file/<id> it covers; skip those singles to avoid duplicates.
        val listFileKeys = mutableSetOf<String>()
        resolved.forEach { (url, res) ->
            val p = runCatching { URI(url).path.orEmpty() }.getOrDefault("")
            if (p.startsWith("/list/")) {
                res.document.select("a[href]").forEach { a ->
                    val abs = absoluteUrl(url, a.attr("href").trim())
                    if (!isDriveTargetUrl(abs)) return@forEach
                    val ap = runCatching { URI(abs).path.orEmpty() }.getOrDefault("")
                    if (ap.startsWith("/file/")) listFileKeys.add(urlKey(abs))
                }
            }
        }
        val targets = resolved.filterNot { (url, _) -> urlKey(url) in listFileKeys }
        val directTargets = directFiles.filterNot { urlKey(it) in listFileKeys }

        val collectResults = coroutineScope {
            val fromResolved = targets.map { (fileUrl, fileRes) ->
                async {
                    semaphore.withPermit {
                        runCatching {
                            collectDriveLinks(fileUrl, fileRes, source, pageTitle, callback, emitted)
                        }.onFailure { Log.e(TAG, "driveseed collect failed $fileUrl: ${it.message}") }.getOrDefault(false)
                    }
                }
            }
            val fromDirect = directTargets.map { fileUrl ->
                async {
                    semaphore.withPermit {
                        val res = runCatching {
                            app.get(fileUrl, headers = baseHeaders(), referer = "$DRIVESEED_URL/", timeout = 35)
                        }.getOrNull()
                        if (res == null || res.code !in 200..299) return@withPermit false
                        runCatching {
                            collectDriveLinks(fileUrl, res, source, pageTitle, callback, emitted)
                        }.onFailure { Log.e(TAG, "driveseed collect failed $fileUrl: ${it.message}") }.getOrDefault(false)
                    }
                }
            }
            (fromResolved + fromDirect).awaitAll()
        }
        return collectResults.any { it }
    }

    private suspend fun processSource(source: LinkSource, callback: (ExtractorLink) -> Unit): Boolean {
        val cloudUrl = source.url
        val doc = runCatching {
            app.get(cloudUrl, headers = baseHeaders(), referer = "$LEGACY_URL/", timeout = 40).document
        }.getOrNull() ?: return false
        val fileName = doc.selectFirst("h1.file-title")?.text()?.trim().orEmpty()
        val baseQuality = qualityFromText(source.label, fileName)
        val rowLabel = source.label.ifBlank { fileName }
        val fallbackSize = extractSizeLabel(rowLabel)
        var found = false

        for (btn in doc.select("a.dl-button[href]")) {
            val rawLabel = SPACES_REGEX.replace(btn.text().trim(), " ")
            val serverLabel = serverName(rawLabel)
            if (serverLabel == "Telegram") continue
            val buttonSize = extractSizeLabel(rawLabel)
            val sizeText = buttonSize ?: fallbackSize.orEmpty()
            val href = absoluteUrl(cloudUrl, btn.attr("href"))
            if (!href.startsWith("http")) continue
            val emitted = runCatching {
                resolveButton(cloudUrl, href, serverLabel, rowLabel, fileName, baseQuality, sizeText, callback)
            }.getOrElse { false }
            if (emitted) found = true
        }
        return found
    }

    private fun serverName(label: String): String {
        val lower = label.lowercase()
        return when {
            lower.contains("cloud direct") -> "Cloud Direct"
            lower.contains("direct download") -> "Direct Download"
            lower.contains("pixeldrain") -> "Pixeldrain"
            lower.contains("hubcloud") -> "HubCloud"
            lower.contains("gdflix") -> "GDFLIX"
            lower.contains("gofile") -> "GoFile"
            lower.contains("buzz") -> "Buzz"
            lower.contains("telegram") -> "Telegram"
            else -> label.substringBefore(" - (").trim().ifBlank { "Server" }
        }
    }

    private suspend fun resolveButton(
        cloudUrl: String,
        href: String,
        serverLabel: String,
        rowLabel: String,
        fileName: String,
        quality: Int,
        sizeLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (serverLabel == "GoFile") {
            val goFileUrl = runCatching {
                app.get(href, headers = baseHeaders(), referer = cloudUrl, timeout = 35).url
            }.getOrNull()
            if (goFileUrl.isNullOrBlank()) return false
            return extractGoFile(goFileUrl, serverLabel, fileName, quality, sizeLabel, callback)
        }

        val res = runCatching {
            app.get(href, headers = baseHeaders(), referer = cloudUrl, allowRedirects = false, timeout = 30)
        }.getOrNull() ?: return false
        val linkLabel = displayLabel(rowLabel, fileName)
        if (res.code !in 300..399) {
            return if (res.code in 200..299) {
                resolveGenericPage(href, cloudUrl, serverLabel, linkLabel, quality, callback, 0, fileName, sizeLabel)
            } else false
        }
        val loc = res.headers["location"]?.trim()?.takeIf { it.isNotBlank() } ?: return false
        val target = absoluteUrl(href, loc)
        val host = hostOf(target)

        return when {
            host.contains("pixeldrain") -> {
                val id = target.substringBefore("?").trimEnd('/').substringAfterLast('/')
                if (id.isBlank()) return false
                val link = "https://pixeldrain.com/api/file/$id?download"
                val info = fetchPixeldrainInfo(id)
                val finalName = fileName.ifBlank { info?.first.orEmpty() }
                val finalSize = info?.second?.takeIf { it.isNotBlank() } ?: sizeLabel
                emitLink(callback, serverLabel, linkLabel, link, quality, PIXELDRAIN_REFERER, finalName, finalSize)
                true
            }

            host.contains("gofile") -> extractGoFile(target, serverLabel, fileName, quality, sizeLabel, callback)
            host.contains("t.me") || host.contains("telegram") -> false
            isDirectMedia(target, host) -> {
                val finalName = fileName.ifBlank { linkLabel }
                val finalSize = sizeLabel.ifBlank { probeSize(target, FILESDL_REFERER) }
                emitLink(callback, serverLabel, linkLabel, target, quality, FILESDL_REFERER, finalName, finalSize)
                true
            }

            else -> resolveGenericPage(target, cloudUrl, serverLabel, linkLabel, quality, callback, 0, fileName, sizeLabel)
        }
    }

    private suspend fun fetchPixeldrainInfo(id: String): Pair<String, String>? {
        return runCatching {
            val body = app.get(
                "https://pixeldrain.com/api/file/$id/info",
                headers = baseHeaders(),
                timeout = 20
            ).text
            val json = JSONObject(body)
            val name = json.optString("name")
            val size = json.optLong("size", 0L)
            val sizeText = if (size > 0) formatBytes(size) else ""
            if (name.isBlank() && sizeText.isBlank()) null else name to sizeText
        }.getOrNull()
    }

    private suspend fun probeSize(url: String, referer: String): String {
        return runCatching {
            val res = app.get(
                url,
                headers = baseHeaders() + mapOf("Range" to "bytes=0-0"),
                referer = referer,
                timeout = 15
            )
            val total = res.headers["content-range"]?.substringAfterLast("/")?.trim()?.toLongOrNull()
            if (total != null && total > 0) {
                formatBytes(total)
            } else {
                val length = res.headers["content-length"]?.trim()?.toLongOrNull()
                if (length != null && length > 1) formatBytes(length) else ""
            }
        }.getOrDefault("")
    }

    private suspend fun extractGoFile(
        goFileUrl: String,
        serverLabel: String,
        fileName: String,
        quality: Int,
        sizeLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val contentId = goFileUrl.substringBefore("?").trimEnd('/').substringAfterLast('/')
        if (contentId.isBlank()) return false
        val token = runCatching {
            val res = app.post(
                "https://api.gofile.io/accounts",
                headers = mapOf("User-Agent" to UA)
            ).text
            JSONObject(res).optJSONObject("data")?.optString("token").orEmpty()
        }.getOrNull().orEmpty()
        if (token.isBlank()) return false
        val wt = runCatching { gofileWebsiteToken(token) }.getOrNull().orEmpty()
        if (wt.isBlank()) return false
        val body = runCatching {
            app.get(
                "https://api.gofile.io/contents/$contentId?page=1&pageSize=100&sortField=name&sortDirection=1",
                headers = mapOf(
                    "Authorization" to "Bearer $token",
                    "X-Website-Token" to wt,
                    "X-BL" to GOFILE_LANG,
                    "Accept" to "application/json",
                    "Accept-Language" to "en-US,en;q=0.9",
                    "User-Agent" to UA
                ),
                timeout = 30
            ).text
        }.getOrNull() ?: return false
        val dataObj = runCatching { JSONObject(body).optJSONObject("data") }.getOrNull() ?: return false
        val children = dataObj.optJSONObject("children") ?: return false
        val items = mutableListOf<GoFileItem>()
        val keys = children.keys()
        while (keys.hasNext()) {
            val item = children.optJSONObject(keys.next()) ?: continue
            val type = item.optString("type")
            if (type.isNotBlank() && type != "file") continue
            val link = item.optString("link")
            if (!link.startsWith("http")) continue
            val name = item.optString("name")
            val size = item.optLong("size", 0L)
            items.add(GoFileItem(link, name, size))
        }
        if (items.isEmpty()) return false
        val single = items.size == 1
        var found = false
        for (item in items) {
            val lower = item.name.lowercase()
            val isArchive = ARCHIVE_REGEX.containsMatchIn(lower)
            val childName = cleanGoFileName(item.name)
            val primary = when {
                isArchive -> childName.ifBlank { fileName }
                single && fileName.isNotBlank() -> fileName
                else -> childName.ifBlank { fileName }
            }
            val badge = linkBadge(item.link, primary)
            val mode = if (badge == "M3U8 / HLS") "Watch" else "Download"
            val sizeText = if (item.size > 0) formatBytes(item.size) else sizeLabel.ifBlank { extractSizeLabel(item.name).orEmpty() }
            val fileQuality = if (isArchive) quality else qualityFromText(primary, item.name, fileName).let {
                if (it != Qualities.Unknown.value) it else quality
            }
            callback(newExtractorLink(
                source = "MoviesMod · $serverLabel [$mode] [$badge]",
                name = buildLinkName(primary, serverLabel, sizeText, mode, badge),
                url = item.link,
                type = if (badge == "M3U8 / HLS") ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = "https://gofile.io/"
                this.quality = fileQuality
                this.headers = mapOf(
                    "Cookie" to "accountToken=$token",
                    "User-Agent" to UA,
                    "Referer" to "https://gofile.io/"
                )
            })
            found = true
        }
        return found
    }

    private fun gofileWebsiteToken(accountToken: String): String {
        val bucket = System.currentTimeMillis() / GOFILE_BUCKET_MS
        val input = "$UA::$GOFILE_LANG::$accountToken::$bucket::$GOFILE_WT_SECRET"
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun cleanGoFileName(name: String): String {
        var clean = SPACES_REGEX.replace(name.trim(), " ")
        clean = clean.replace(Regex("""^\d{1,8}[_-]\s*"""), "").trim()
        return clean
    }

    private suspend fun resolveGenericPage(
        url: String,
        referer: String,
        serverLabel: String,
        label: String,
        quality: Int,
        callback: (ExtractorLink) -> Unit,
        depth: Int = 0,
        fileName: String = "",
        sizeLabel: String = ""
    ): Boolean {
        if (depth > 2) return false
        val res = runCatching {
            app.get(url, headers = baseHeaders(), referer = referer, timeout = 35)
        }.getOrNull() ?: return false
        val finalUrl = res.url
        val host = hostOf(finalUrl)
        if (isDirectMedia(finalUrl, host)) {
            val finalSize = sizeLabel.ifBlank {
                if (ARCHIVE_REGEX.containsMatchIn(finalUrl) || ARCHIVE_REGEX.containsMatchIn(label)) {
                    probeSize(finalUrl, referer)
                } else ""
            }
            emitLink(callback, serverLabel, label, finalUrl, quality, referer, fileName, finalSize)
            return true
        }
        val html = res.text
        val plain = html.replace("\\/", "/")
        val links = MEDIA_URL_REGEX.findAll(plain).map { it.value }.distinct().toList()
        if (links.isNotEmpty()) {
            links.take(8).forEach { link ->
                emitLink(callback, serverLabel, label, link, quality, finalUrl, fileName, sizeLabel)
            }
            return true
        }
        val doc = res.document
        val next = linkedSetOf<String>()
        doc.select("iframe[src], frame[src]").forEach { el ->
            val src = absoluteUrl(finalUrl, el.attr("src"))
            if (src.startsWith("http")) next.add(src)
        }
        doc.select("a[href]").forEach { a ->
            val h = absoluteUrl(finalUrl, a.attr("href"))
            val lower = h.lowercase()
            if (h.startsWith("http") && (
                    lower.contains("hubcloud") || lower.contains("gdflix") || lower.contains("gofile") ||
                        lower.contains("pixeldrain") || lower.contains("buzzheavier") || lower.contains("gamerxy") ||
                        lower.contains("hubcdn") || lower.contains(".mkv") || lower.contains(".mp4") ||
                        lower.contains(".zip") || lower.contains(".rar") || lower.contains(".7z")
                    )
            ) {
                next.add(h)
            }
        }
        if (next.isEmpty()) return false
        var any = false
        next.take(4).forEach { nextUrl ->
            if (nextUrl != finalUrl && resolveGenericPage(
                    nextUrl, finalUrl, serverLabel, label, quality, callback, depth + 1, fileName, sizeLabel
                )
            ) {
                any = true
            }
        }
        return any
    }

    private suspend fun emitLink(
        callback: (ExtractorLink) -> Unit,
        serverLabel: String,
        label: String,
        url: String,
        quality: Int,
        referer: String?,
        fileName: String = "",
        sizeLabel: String = ""
    ) {
        val isDownloader = isVideoDownloaderLink(url, referer.orEmpty(), fileName, label)
        val rawBadge = linkBadge(url, fileName)
        val badge = if (isDownloader && rawBadge == "M3U8 / HLS") "VIDEO" else rawBadge
        val isM3u8 = badge == "M3U8 / HLS" && !isDownloader
        val mode = if (isM3u8) "Watch" else "Download"
        val primary = fileName.ifBlank { label }.ifBlank { "Video" }
        val headers = mutableMapOf("User-Agent" to UA)
        if (!referer.isNullOrBlank()) headers["Referer"] = referer
        callback(newExtractorLink(
            source = "MoviesMod · $serverLabel [$mode] [$badge]",
            name = buildLinkName(primary, serverLabel, sizeLabel, mode, badge),
            url = url,
            type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        ) {
            this.referer = referer ?: ""
            this.quality = quality
            this.headers = headers
        })
    }

    private fun buildLinkName(
        fileLabel: String,
        serverLabel: String,
        sizeText: String,
        mode: String,
        badge: String
    ): String {
        val parts = mutableListOf<String>()
        val cleanFile = SPACES_REGEX.replace(fileLabel.trim(), " ").ifBlank { "Video" }
        parts.add(cleanFile)
        if (serverLabel.isNotBlank() && !cleanFile.contains(serverLabel, ignoreCase = true)) {
            parts.add(serverLabel)
        }
        if (sizeText.isNotBlank()) parts.add(sizeText)
        parts.add("[$mode]")
        parts.add("[$badge]")
        return parts.joinToString(" · ")
    }

    private fun linkBadge(url: String, fileName: String = ""): String {
        val cleanUrl = url.substringBefore("?").lowercase()
        val cleanName = fileName.substringBefore("?").lowercase()
        return when {
            cleanUrl.contains(".m3u8") || cleanName.endsWith(".m3u8") || cleanName.contains("hls") -> "M3U8 / HLS"
            cleanUrl.endsWith(".mp4") || cleanName.endsWith(".mp4") -> "MP4"
            cleanUrl.endsWith(".mkv") || cleanName.endsWith(".mkv") -> "MKV"
            cleanUrl.endsWith(".webm") || cleanName.endsWith(".webm") -> "WEBM"
            cleanUrl.endsWith(".mov") || cleanName.endsWith(".mov") -> "MOV"
            cleanUrl.endsWith(".avi") || cleanName.endsWith(".avi") -> "AVI"
            cleanUrl.endsWith(".zip") || cleanName.endsWith(".zip") -> "ZIP"
            cleanUrl.endsWith(".rar") || cleanName.endsWith(".rar") -> "RAR"
            cleanUrl.endsWith(".7z") || cleanName.endsWith(".7z") -> "7Z"
            else -> "VIDEO"
        }
    }

    private fun isDirectMedia(url: String, host: String): Boolean {
        val path = runCatching { URI(url).path?.lowercase().orEmpty() }.getOrDefault("")
        val lowerHost = host.lowercase()
        if (lowerHost.endsWith(".r2.dev") || lowerHost.contains("r2.cloudflarestorage.com") ||
            lowerHost.contains("pixeldrain") || lowerHost.endsWith(".pixeldrain.dev") ||
            lowerHost.contains("video-gen.xyz")
        ) return true
        return path.endsWith(".mkv") || path.endsWith(".mp4") || path.endsWith(".m3u8") ||
            path.endsWith(".webm") || path.endsWith(".mov") || path.endsWith(".avi") ||
            path.endsWith(".zip") || path.endsWith(".rar") || path.endsWith(".7z")
    }

    private fun hostOf(url: String): String {
        return runCatching { URI(url).host?.lowercase().orEmpty() }.getOrDefault("")
    }

    private fun urlKey(url: String): String {
        return runCatching {
            val uri = URI(url)
            val path = uri.path.orEmpty().trimEnd('/')
            "${uri.scheme?.lowercase().orEmpty()}://${uri.host?.lowercase().orEmpty()}$path"
        }.getOrDefault(url.trim().trimEnd('/'))
    }

    private fun absoluteUrl(base: String, url: String): String {
        val clean = url.trim()
        if (clean.startsWith("http://") || clean.startsWith("https://")) return clean
        if (clean.isBlank()) return clean
        return runCatching { URI(base).resolve(clean).toString() }.getOrDefault(clean)
    }

    private fun displayLabel(rowLabel: String, fileName: String): String {
        val base = rowLabel.ifBlank { fileName }
        return base.ifBlank { "Video" }
    }

    private fun cleanRowLabel(raw: String): String {
        return raw.replace(Regex("""^Download\s+""", RegexOption.IGNORE_CASE), "")
            .replace("{", "")
            .replace("}", "")
            .let { SPACES_REGEX.replace(it, " ") }
            .trim()
    }

    private fun extractSizeLabel(text: String): String? {
        val match = SIZE_REGEX.find(text) ?: return null
        val number = match.groupValues[1]
        val unit = match.groupValues[2].uppercase(Locale.US)
        return "$number $unit"
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return ""
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var index = 0
        while (value >= 1024.0 && index < units.lastIndex) {
            value /= 1024.0
            index++
        }
        return if (index == 0) "$bytes ${units[index]}" else String.format(Locale.US, "%.2f %s", value, units[index])
    }

    private fun qualityFromText(vararg texts: String): Int {
        val combined = texts.joinToString(" ").lowercase()
        if (combined.contains("2160") || combined.contains("4k") || combined.contains("uhd")) return Qualities.P2160.value
        if (combined.contains("1440") || combined.contains("2k")) return Qualities.P1440.value
        val height = QUALITY_REGEX.find(combined)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return when (height) {
            2160 -> Qualities.P2160.value
            1440 -> Qualities.P1440.value
            1080 -> Qualities.P1080.value
            720 -> Qualities.P720.value
            480 -> Qualities.P480.value
            360 -> Qualities.P360.value
            240 -> Qualities.P240.value
            else -> when {
                combined.contains("1080") -> Qualities.P1080.value
                combined.contains("720") -> Qualities.P720.value
                combined.contains("480") -> Qualities.P480.value
                else -> Qualities.Unknown.value
            }
        }
    }
}
