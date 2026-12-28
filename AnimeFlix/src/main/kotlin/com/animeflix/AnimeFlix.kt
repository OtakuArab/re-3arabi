package com.animeflix

import android.util.Log
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.NiceResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class AnimeFlix : MainAPI() {
    override var mainUrl = BASE_URL
    override var name = "AnimeFlix | أنمي فليكس"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.Movie, TvType.TvSeries)
    override val hasDownloadSupport = true

    override val mainPage = mainPageOf(
        "" to "الرئيسية",
        "category/latest-release/" to "أحدث الإصدارات",
        "category/ongoing/" to "قيد العرض",
        "category/movies/" to "أفلام الأنمي",
        "category/genre/action/" to "أكشن",
        "category/genre/adventure/" to "مغامرة",
        "category/genre/comedy/" to "كوميديا",
        "category/genre/drama/" to "دراما",
        "category/genre/fantasy/" to "فانتازيا",
        "category/genre/romance/" to "رومانسي",
        "category/genre/sci-fi/" to "خيال علمي",
        "category/genre/slice-of-life/" to "شريحة من الحياة",
        "category/genre/supernatural/" to "خارق للطبيعة",
        "category/genre/mystery/" to "غموض",
        "category/genre/horror/" to "رعب",
        "category/genre/sports/" to "رياضة",
        "category/genre/isekai/" to "إيسيكاي",
        "category/genre/school/" to "مدرسي"
    )

    private data class LinkSource(
        val url: String = "",
        val label: String = "",
        val button: String = "",
        val flow: String = "animeflix"
    )

    private data class LoadData(
        val pageUrl: String = "",
        val title: String = "",
        val sources: List<LinkSource> = emptyList()
    )

    private data class DlCard(
        val url: String,
        val label: String,
        val season: Int?
    )

    private data class ArchiveLink(
        val url: String,
        val label: String,
        val episode: Int?
    )

    private data class FetchedDocument(
        val url: String,
        val text: String,
        val document: Document
    )

    // archive url -> (save time, parsed getlink links)
    private val archiveCache = ConcurrentHashMap<String, Pair<Long, List<ArchiveLink>>>()

    // CloudStream's player (CS3IPlayer) resolves video URLs through app.baseClient. Some ISPs
    // blackhole the workers.dev zone (and public DoH hostnames) in DNS while Cloudflare's shared
    // edge IPs stay reachable, so install a DoH fallback Dns (bootstrap via those edge IPs) on
    // app.baseClient; otherwise the Download mirrors on workers.dev fail with UnknownHostException.
    private val dohBootstrapIps = listOf("104.18.54.45", "104.18.50.34", "104.16.0.1", "104.21.0.1")
    private val dohBootstrapDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            if (hostname.equals("cloudflare-dns.com", ignoreCase = true)) {
                return dohBootstrapIps.mapNotNull { ip -> runCatching { InetAddress.getByName(ip) }.getOrNull() }
            }
            return Dns.SYSTEM.lookup(hostname)
        }
    }
    private val dohClient by lazy {
        OkHttpClient.Builder()
            .dns(dohBootstrapDns)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
    private val dohCache = ConcurrentHashMap<String, Pair<List<InetAddress>, Long>>()
    private val dohFailCache = ConcurrentHashMap<String, Long>()

    @Volatile
    private var dohDnsInstalled = false

    private fun dohLookup(hostname: String): List<InetAddress> {
        val lower = hostname.trim().lowercase().trimEnd('.')
        if (lower.isBlank()) return emptyList()
        val now = System.currentTimeMillis()
        dohCache[lower]?.let { (ips, savedAt) ->
            if (now - savedAt < DOH_CACHE_MS) return ips
        }
        dohFailCache[lower]?.let { savedAt ->
            if (now - savedAt < DOH_FAIL_CACHE_MS) return emptyList()
        }
        val ips = runCatching {
            val query = URLEncoder.encode(lower, "UTF-8")
            val request = Request.Builder()
                .url("https://cloudflare-dns.com/dns-query?name=$query&type=A")
                .header("Accept", "application/dns-json")
                .header("User-Agent", UA)
                .build()
            dohClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use emptyList<InetAddress>()
                val json = JSONObject(response.body?.string().orEmpty())
                val answers = json.optJSONArray("Answer") ?: return@use emptyList<InetAddress>()
                val out = LinkedHashSet<String>()
                for (i in 0 until answers.length()) {
                    val item = answers.optJSONObject(i) ?: continue
                    if (item.optInt("type", 0) != 1) continue
                    val data = item.optString("data").trim()
                    if (IPV4_REGEX.matches(data)) out.add(data)
                }
                out.mapNotNull { ip -> runCatching { InetAddress.getByName(ip) }.getOrNull() }
            }
        }.onFailure { Log.d(TAG, "DoH lookup failed for $lower: ${it.message}") }.getOrDefault(emptyList())
        if (ips.isNotEmpty()) dohCache[lower] = ips to now else dohFailCache[lower] = now
        return ips
    }

    private val dohDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val lower = hostname.lowercase()
            // workers.dev is known to be dropped by the ISP's resolver, so skip the slow failure.
            val useSystem = !(lower == "workers.dev" || lower.endsWith(".workers.dev"))
            if (useSystem) {
                val system = runCatching { Dns.SYSTEM.lookup(hostname) }.getOrNull()
                if (!system.isNullOrEmpty()) return system
            }
            val resolved = dohLookup(lower)
            if (resolved.isNotEmpty()) return resolved
            throw UnknownHostException("Unable to resolve $hostname")
        }
    }

    private fun installDohDns() {
        if (dohDnsInstalled) return
        synchronized(this) {
            if (dohDnsInstalled) return
            runCatching {
                val current = app.baseClient
                if (current.dns !== dohDns) {
                    app.baseClient = current.newBuilder().dns(dohDns).build()
                    Log.i(TAG, "Installed DoH fallback DNS on app.baseClient")
                }
                dohDnsInstalled = true
            }.onFailure { Log.e(TAG, "Failed to install DoH DNS: ${it.message}") }
        }
    }

    // CloudStream 4.9.1 defaults video playback to CronetDataSource (system resolver only).
    // Returning a pass-through interceptor makes CS3IPlayer use OkHttpDataSource backed by
    // app.baseClient + our DoH Dns instead. Link source must equal this provider's name for
    // CS3IPlayer's getApiFromNameNull(link.source) lookup to find us.
    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor {
        return Interceptor { chain -> chain.proceed(chain.request()) }
    }

    companion object {
        private const val TAG = "AnimeFlix"
        private const val BASE_URL = "https://animeflix.my"
        private const val DRIVESEED_URL = "https://driveseed.org"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val CACHE_MS = 10 * 60 * 1000L
        private const val DOH_CACHE_MS = 5 * 60 * 1000L
        private const val DOH_FAIL_CACHE_MS = 15 * 1000L
        private const val CHAIN_CONCURRENCY = 8
        private val IPV4_REGEX = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")

        private val SPACES_REGEX = Regex("""\s+""")
        private val EPISODE_NUM_REGEX = Regex("""(?i)\b(?:episode|ep\.?|e)\s*0*(\d{1,4})\b""")
        private val SEASON_NUM_REGEX = Regex("""(?i)\bseason\s*0*(\d{1,2})\b""")
        private val QUALITY_TAG_REGEX = Regex("""(?i)(?<![\d.])(\d{3,4})p\b""")
        private val YEAR_REGEX = Regex("""\b(19|20)\d{2}\b""")
        private val SIZE_REGEX = Regex("""(?i)(\d+(?:\.\d+)?)\s*(GB|MB|KB)\b""")
        private val MOVIE_META_REGEX = Regex("""(?i)\b(?:movie|film)\b""")
        private val JS_REPLACE_REGEX =
            Regex("""(?i)(?:window\.|document\.|top\.)?location\.(?:replace|assign)\s*\(\s*["']([^"']+)["']""")
        private val JS_HREF_REGEX =
            Regex("""(?i)(?:window\.|document\.|top\.)?location(?:\.href)?\s*=\s*["']([^"']+)["']""")
        private val META_REFRESH_REGEX =
            Regex("""(?i)<meta[^>]+http-equiv=["']?refresh["']?[^>]+content=["'][^"']*url=([^"'>\s]+)""")
    }

    private fun baseHeaders(): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9"
    )

    private fun cleanText(raw: String): String = SPACES_REGEX.replace(raw.trim(), " ")

    private fun hostOf(url: String): String =
        runCatching { URI(url).host?.lowercase().orEmpty() }.getOrDefault("")

    private fun absoluteUrl(base: String, url: String): String {
        val clean = url.trim()
        if (clean.startsWith("http://") || clean.startsWith("https://")) return clean
        if (clean.isBlank()) return clean
        return runCatching { URI(base).resolve(clean).toString() }.getOrDefault(clean)
    }

    private fun urlKey(url: String): String {
        val clean = url.trim().substringBefore("#")
        return runCatching {
            val uri = URI(clean)
            val path = uri.path.orEmpty().trimEnd('/')
            "${uri.host?.lowercase().orEmpty()}$path${uri.query?.let { "?$it" }.orEmpty()}"
        }.getOrDefault(clean)
    }

    private fun pathOf(url: String): String =
        runCatching { URI(url).path.orEmpty() }.getOrDefault("")

    private fun headerValue(res: NiceResponse, name: String): String? =
        res.headers[name]?.trim()

    // ---------------------------------------------------------------------
    // Home / Search
    // ---------------------------------------------------------------------

    private suspend fun fetchPage(
        url: String,
        referer: String = "$mainUrl/",
        semaphore: Semaphore? = null,
        timeout: Long = 15
    ): FetchedDocument? {
        var lastError: Exception? = null
        for (attempt in 0 until 2) {
            try {
                val call = suspend {
                    app.get(url, headers = baseHeaders(), referer = referer, timeout = timeout)
                }
                val res = if (semaphore != null) semaphore.withPermit { call() } else call()
                if (res.code in 200..299) {
                    val finalUrl = res.url.ifBlank { url }
                    return FetchedDocument(finalUrl, res.text, res.document)
                }
                if (res.code == 404 || res.code == 410) return null
            } catch (e: Exception) {
                lastError = e
            }
            if (attempt < 1) delay(400L)
        }
        Log.e(TAG, "fetch failed $url: ${lastError?.message}")
        return null
    }

    private suspend fun requestWithRetry(
        url: String,
        referer: String,
        semaphore: Semaphore,
        allowRedirects: Boolean = true,
        timeout: Long = 15,
        attempts: Int = 2
    ): NiceResponse? {
        for (attempt in 0 until attempts) {
            val res = runCatching {
                semaphore.withPermit {
                    app.get(
                        url,
                        headers = baseHeaders(),
                        referer = referer,
                        allowRedirects = allowRedirects,
                        timeout = timeout
                    )
                }
            }.onFailure {
                Log.e(TAG, "request failed ($attempt) $url: ${it.message}")
            }.getOrNull()
            if (res != null) {
                if (res.code in 200..399) return res
                if (res.code == 404 || res.code == 410) return null
            }
            if (attempt < attempts - 1) delay(300L)
        }
        return null
    }

    private fun hasNextPage(document: Document, currentPage: Int): Boolean {
        if (document.selectFirst("link[rel=next][href]") != null) return true
        val nextMarker = "/page/${currentPage + 1}"
        return document.select("a[href]").any { a ->
            val href = a.attr("href")
            val rel = a.attr("rel").lowercase()
            href.contains(nextMarker) || rel == "next" || a.hasClass("next")
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val base = if (request.data.isBlank()) "$mainUrl/" else "$mainUrl/${request.data.trim('/')}/"
        val url = if (page <= 1) base else "${base}page/$page/"
        val pageDoc = fetchPage(url, referer = "$mainUrl/") ?: return null
        val items = pageDoc.document.select("a.card")
            .mapNotNull { it.toSearchResponse() }
            .distinctBy { urlKey(it.url) }
        if (items.isEmpty()) return null
        return newHomePageResponse(request.name, items, hasNextPage(pageDoc.document, page))
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8").replace("+", "%20")
        val pageDoc = fetchPage("$mainUrl/?s=$encoded", referer = "$mainUrl/") ?: return emptyList()
        return pageDoc.document.select("a.card")
            .mapNotNull { it.toSearchResponse() }
            .distinctBy { urlKey(it.url) }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val href = absoluteUrl("$mainUrl/", attr("href").trim())
        if (!href.startsWith("http")) return null
        val meta = cleanText(selectFirst(".card-m")?.text().orEmpty())
        val rawTitle = cleanText(selectFirst(".card-t")?.text().orEmpty())
        val title = rawTitle.ifBlank {
            cleanText(attr("title").substringBefore("Download ").substringBefore(" (19").substringBefore(" (20"))
        }
        if (title.isBlank()) return null
        val img = selectFirst("img")
        val poster = img?.let {
            it.attr("src").ifBlank { it.attr("data-src") }.ifBlank { it.attr("data-lazy-src") }
        }?.trim()?.takeIf { it.isNotBlank() }?.let { absoluteUrl("$mainUrl/", it) }
        val isMovie = MOVIE_META_REGEX.containsMatchIn(meta)
        val type = if (isMovie) TvType.AnimeMovie else TvType.Anime
        val year = YEAR_REGEX.find(meta)?.value?.toIntOrNull()
        return newAnimeSearchResponse(title, href, type) {
            this.posterUrl = poster
            if (year != null) this.year = year
        }
    }

    // ---------------------------------------------------------------------
    // Load
    // ---------------------------------------------------------------------

    private fun parseInfo(document: Document): Map<String, String> {
        val info = linkedMapOf<String, String>()
        val dl = document.selectFirst("dl.info") ?: return info
        var key: String? = null
        for (el in dl.select("dt, dd")) {
            when (el.tagName().lowercase()) {
                "dt" -> key = cleanText(el.text())
                "dd" -> {
                    val k = key
                    key = null
                    if (!k.isNullOrBlank()) info[k] = cleanText(el.text())
                }
            }
        }
        return info
    }

    private fun extractDlCards(document: Document, pageUrl: String, infoSeason: Int?): List<DlCard> {
        val cards = mutableListOf<DlCard>()
        val seen = mutableSetOf<String>()
        for (card in document.select(".dl-card")) {
            val quality = cleanText(card.selectFirst(".q")?.text().orEmpty())
            val detail = cleanText(card.selectFirst(".dl-sub")?.text().orEmpty())
            val pill = cleanText(card.selectFirst(".pill")?.text().orEmpty())
            val seasonBox = card.parents().firstOrNull { it.hasClass("dl-season") }
            val season = seasonBox?.selectFirst("summary")?.text()?.let {
                SEASON_NUM_REGEX.find(it)?.groupValues?.getOrNull(1)?.toIntOrNull()
            } ?: infoSeason
            val label = listOf(quality, detail)
                .filter { it.isNotBlank() }
                .distinctBy { it.lowercase() }
                .joinToString(" · ")
                .ifBlank { pill.ifBlank { "Download" } }
            for (a in card.select("a[href]")) {
                val href = absoluteUrl(pageUrl, a.attr("href").trim())
                if (!href.startsWith("http")) continue
                if (!hostOf(href).contains("animeflix")) continue
                if (!seen.add(urlKey(href))) continue
                cards.add(DlCard(url = href, label = label, season = season))
            }
        }
        return cards
    }

    private fun parseArchiveLinks(page: FetchedDocument): List<ArchiveLink> {
        val out = mutableListOf<ArchiveLink>()
        val seen = mutableSetOf<String>()
        for (a in page.document.select("a[href]")) {
            val href = a.attr("href").trim()
            if (href.isBlank() || href.startsWith("#") || href.startsWith("javascript", true)) continue
            val abs = absoluteUrl(page.url, href)
            if (!abs.startsWith("http")) continue
            val host = hostOf(abs)
            if (!host.contains("animeflix") || !abs.contains("/getlink", true)) continue
            if (!seen.add(urlKey(abs))) continue
            val ownText = cleanText(a.text())
            val headingText = a.parents()
                .firstOrNull { it.tagName().lowercase() in listOf("h1", "h2", "h3", "h4", "h5") }
                ?.let { cleanText(it.text()) }
                .orEmpty()
            val rawLabel = ownText.ifBlank { headingText }
            val label = rawLabel.trim { c ->
                c.isWhitespace() || c in charArrayOf('⌈', '⌋', '⌊', '⌉', '-', '–', '—', '|', '·', ':', '>', '»')
            }
            val epNum = EPISODE_NUM_REGEX.find(label)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: EPISODE_NUM_REGEX.find(headingText)?.groupValues?.getOrNull(1)?.toIntOrNull()
            out.add(ArchiveLink(url = abs, label = label.ifBlank { rawLabel }, episode = epNum))
        }
        return out
    }

    private fun nextArchivePageUrl(document: Document, currentUrl: String): String? {
        val candidates = mutableListOf<String>()
        document.selectFirst("link[rel=next][href]")?.attr("href")?.let { candidates.add(it) }
        document.select("a[rel=next][href], a.next[href]").forEach { candidates.add(it.attr("href")) }
        return candidates.firstNotNullOfOrNull { raw ->
            val abs = absoluteUrl(currentUrl, raw.trim())
            if (!abs.startsWith("http")) return@firstNotNullOfOrNull null
            if (urlKey(abs) == urlKey(currentUrl)) return@firstNotNullOfOrNull null
            val currentNo = Regex("""/page/(\d+)/?$""").find(currentUrl)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val nextNo = Regex("""/page/(\d+)/?$""").find(abs)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (currentNo != null && nextNo != null && nextNo <= currentNo) null else abs
        }
    }

    private suspend fun fetchArchive(archiveUrl: String, semaphore: Semaphore): List<ArchiveLink>? {
        val now = System.currentTimeMillis()
        archiveCache[archiveUrl]?.let { (savedAt, links) ->
            if (now - savedAt < CACHE_MS) return links
        }
        val links = mutableListOf<ArchiveLink>()
        val visited = mutableSetOf<String>()
        var nextUrl: String? = archiveUrl
        var pages = 0
        while (!nextUrl.isNullOrBlank() && pages < 8 && visited.add(urlKey(nextUrl))) {
            pages++
            val page = fetchPage(nextUrl, referer = archiveUrl, semaphore = semaphore) ?: break
            links.addAll(parseArchiveLinks(page))
            nextUrl = nextArchivePageUrl(page.document, page.url)
        }
        val result = links.distinctBy { urlKey(it.url) }
        if (result.isEmpty()) return null
        if (archiveCache.size > 120) archiveCache.clear()
        archiveCache[archiveUrl] = now to result
        return result
    }

    private fun mergeQualityLabel(cardLabel: String, linkLabel: String): String {
        val cleanCard = cleanText(cardLabel)
        val linkQuality = QUALITY_TAG_REGEX.find(linkLabel)?.value?.lowercase().orEmpty()
        if (linkQuality.isBlank()) return cleanCard.ifBlank { cleanText(linkLabel) }
        val cardQuality = QUALITY_TAG_REGEX.find(cleanCard)?.value?.lowercase().orEmpty()
        return when {
            cardQuality == linkQuality -> cleanCard
            cardQuality.isBlank() -> listOf(linkQuality, cleanCard).filter { it.isNotBlank() }.joinToString(" · ")
            // The archive page lists multiple qualities of the same card: keep the link quality only.
            else -> linkQuality
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val page = fetchPage(url) ?: throw Exception("تعذر تحميل الصفحة: $url")
        val document = page.document
        val info = parseInfo(document)
        val rawTitle = cleanText(
            document.selectFirst(".t-info h1")?.text().orEmpty().ifBlank {
                document.selectFirst("h1")?.text().orEmpty()
            }
        ).ifBlank { cleanText(document.title().substringBefore(" - AnimeFlix")) }
        val title = rawTitle.ifBlank { "Unknown" }
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: document.selectFirst(".t-poster img, .poster img")?.let {
                it.attr("src").ifBlank { it.attr("data-src") }
            }?.trim()?.takeIf { it.isNotBlank() }?.let { absoluteUrl(url, it) }
        val plot = document.selectFirst("#af-summary")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst(".prose")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[name=description]")?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
        val tags = document.select(".t-info a.chip[href]")
            .filter { it.attr("href").contains("/category/") }
            .map { cleanText(it.text()) }
            .filter { it.isNotBlank() }
            .distinct()
        val metaLine = document.selectFirst(".meta-line")?.text().orEmpty()
        val year = YEAR_REGEX.find(info["Released"].orEmpty())?.value?.toIntOrNull()
            ?: YEAR_REGEX.find(metaLine)?.value?.toIntOrNull()
        val infoSeason = info["Season"]?.let { Regex("""\d+""").find(it)?.value?.toIntOrNull() }
        val cards = extractDlCards(document, url, infoSeason)

        // Fetch the episodes archive for every quality card in parallel (cached for 10 minutes).
        val semaphore = Semaphore(CHAIN_CONCURRENCY)
        val fetched: List<Pair<DlCard, List<ArchiveLink>?>> = if (cards.isEmpty()) {
            emptyList()
        } else {
            coroutineScope {
                cards.map { card ->
                    async {
                        card to withTimeoutOrNull(20_000) {
                            runCatching { fetchArchive(card.url, semaphore) }.getOrNull()
                        }
                    }
                }.awaitAll()
            }
        }

        val detectedEpisodes = fetched.sumOf { (_, links) -> links?.count { it.episode != null } ?: 0 }
        if (detectedEpisodes > 0) {
            val bySeason = TreeMap<Int, TreeMap<Int, MutableList<LinkSource>>>()
            for ((card, links) in fetched) {
                if (links == null) continue
                val season = card.season ?: 1
                for (link in links) {
                    val epNum = link.episode ?: continue
                    if (epNum <= 0) continue
                    val label = mergeQualityLabel(card.label, link.label)
                    val source = LinkSource(
                        url = link.url,
                        label = label,
                        button = "Episode $epNum",
                        flow = "animeflix"
                    )
                    val list = bySeason.getOrPut(season) { TreeMap() }
                        .getOrPut(epNum) { mutableListOf() }
                    if (list.none { urlKey(it.url) == urlKey(link.url) }) list.add(source)
                }
            }
            val episodes = mutableListOf<Episode>()
            for (seasonEntry in bySeason.entries) {
                for (epEntry in seasonEntry.value.entries) {
                    val unique = epEntry.value.distinctBy { urlKey(it.url) }
                    if (unique.isEmpty()) continue
                    val epName = "Episode ${epEntry.key}"
                    val data = LoadData(pageUrl = url, title = title, sources = unique).toJson()
                    episodes.add(newEpisode(data) {
                        this.name = epName
                        this.season = seasonEntry.key
                        this.episode = epEntry.key
                        this.posterUrl = poster
                    })
                }
            }
            if (episodes.isNotEmpty()) {
                return newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
                    this.posterUrl = poster
                    this.plot = plot
                    this.tags = tags
                    this.year = year
                }
            }
        }

        // Movie post (archive pages hold the per-quality getlink links) or the fallback when an
        // archive could not be fetched right now: loadLinks resolves the archive page later.
        val sources = mutableListOf<LinkSource>()
        for ((card, links) in fetched) {
            if (links.isNullOrEmpty()) {
                if (sources.none { urlKey(it.url) == urlKey(card.url) }) {
                    sources.add(LinkSource(url = card.url, label = card.label, button = "Download", flow = "animeflix-archive"))
                }
                continue
            }
            for (link in links) {
                if (link.episode != null) continue
                val label = mergeQualityLabel(card.label, link.label)
                if (sources.none { urlKey(it.url) == urlKey(link.url) }) {
                    sources.add(LinkSource(url = link.url, label = label, button = "Download", flow = "animeflix"))
                }
            }
        }
        if (sources.isEmpty()) {
            cards.forEach { card ->
                if (sources.none { urlKey(it.url) == urlKey(card.url) }) {
                    sources.add(LinkSource(url = card.url, label = card.label, button = "Download", flow = "animeflix-archive"))
                }
            }
        }
        val data = LoadData(pageUrl = url, title = title, sources = sources).toJson()
        return newMovieLoadResponse(title, url, TvType.AnimeMovie, data) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags
            this.year = year
        }
    }

    // ---------------------------------------------------------------------
    // Load links: getlink -> driveseed /r -> /file (r2.dev Watch) -> /zfile (workers.dev Download)
    // ---------------------------------------------------------------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val loadData = runCatching { parseJson<LoadData>(data) }.getOrNull() ?: return false
        val sources = loadData.sources.distinctBy { urlKey(it.url) }
        if (sources.isEmpty()) return false
        installDohDns()
        val emitted = ConcurrentHashMap.newKeySet<String>()
        val semaphore = Semaphore(CHAIN_CONCURRENCY)
        val results = coroutineScope {
            sources.map { source ->
                async {
                    runCatching {
                        processSource(source, loadData.title, callback, semaphore, emitted)
                    }.onFailure {
                        Log.e(TAG, "source failed ${source.url.take(90)}: ${it.message}")
                    }.getOrDefault(false)
                }
            }.awaitAll()
        }
        return results.any { it }
    }

    private suspend fun processSource(
        source: LinkSource,
        title: String,
        callback: (ExtractorLink) -> Unit,
        semaphore: Semaphore,
        emitted: MutableSet<String>
    ): Boolean {
        val url = source.url.trim()
        if (url.isBlank()) return false
        if (isEpisodeArchive(url)) {
            return processArchiveSource(url, source.label, title, callback, semaphore, emitted)
        }
        return processGetlink(url, "$mainUrl/", source.label, title, callback, semaphore, emitted)
    }

    private fun isEpisodeArchive(url: String): Boolean {
        val host = hostOf(url)
        val path = pathOf(url)
        return host.contains("animeflix") && path.startsWith("/archives/")
    }

    // Fallback path: a .dl-card archive page that could not be read during load().
    private suspend fun processArchiveSource(
        archiveUrl: String,
        baseLabel: String,
        title: String,
        callback: (ExtractorLink) -> Unit,
        semaphore: Semaphore,
        emitted: MutableSet<String>
    ): Boolean {
        val links = fetchArchive(archiveUrl, semaphore) ?: return false
        val results = coroutineScope {
            links.take(60).map { link ->
                async {
                    runCatching {
                        val label = mergeQualityLabel(baseLabel, link.label)
                        processGetlink(link.url, archiveUrl, label, title, callback, semaphore, emitted)
                    }.onFailure {
                        Log.e(TAG, "archive link failed ${link.url.take(70)}: ${it.message}")
                    }.getOrDefault(false)
                }
            }.awaitAll()
        }
        return results.any { it }
    }

    private suspend fun processGetlink(
        getlinkUrl: String,
        refererPage: String,
        label: String,
        title: String,
        callback: (ExtractorLink) -> Unit,
        semaphore: Semaphore,
        emitted: MutableSet<String>
    ): Boolean {
        val target = resolveDriveTarget(getlinkUrl, refererPage, semaphore) ?: return false
        return processDriveTarget(target, getlinkUrl, label, title, callback, semaphore, emitted)
    }

    private fun extractJsRedirect(html: String): String? {
        val normalized = html.replace("\\/", "/")
        return JS_REPLACE_REGEX.find(normalized)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
            ?: JS_HREF_REGEX.find(normalized)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
            ?: META_REFRESH_REGEX.find(normalized)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
    }

    private suspend fun resolveDriveTarget(
        getlinkUrl: String,
        refererPage: String,
        semaphore: Semaphore
    ): String? {
        val inputHost = hostOf(getlinkUrl)
        val inputPath = pathOf(getlinkUrl)
        if (inputHost.contains("driveseed.org")) {
            if (inputPath.startsWith("/r")) return followDriveR(getlinkUrl, refererPage, semaphore)
            if (inputPath.startsWith("/file/") || inputPath.startsWith("/list/")) return getlinkUrl
        }

        // The episodes.animeflix.my/getlink/... link answers with a 302 to driveseed.org/r?...
        val res = requestWithRetry(
            url = getlinkUrl,
            referer = refererPage,
            semaphore = semaphore,
            allowRedirects = false
        ) ?: return null
        val location = headerValue(res, "location").orEmpty()
        if (res.code in 300..399 && location.isNotBlank()) {
            val next = absoluteUrl(getlinkUrl, location)
            if (!next.startsWith("http")) return null
            if (hostOf(next).contains("driveseed.org")) {
                return if (pathOf(next).startsWith("/r")) {
                    followDriveR(next, getlinkUrl, semaphore)
                } else {
                    next
                }
            }
            return resolveDriveTarget(next, getlinkUrl, semaphore)
        }

        // In case redirects were already followed (or the target was returned directly).
        val finalUrl = res.url.ifBlank { getlinkUrl }
        if (hostOf(finalUrl).contains("driveseed.org")) {
            val finalPath = pathOf(finalUrl)
            if (finalPath.startsWith("/r")) return followDriveR(finalUrl, getlinkUrl, semaphore)
            if (finalPath.startsWith("/file/") || finalPath.startsWith("/list/")) return finalUrl
        }
        val jsTarget = extractJsRedirect(res.text) ?: return null
        val target = absoluteUrl(finalUrl, jsTarget)
        return target.takeIf { it.startsWith("http") }
    }

    // driveseed.org/r?... returns a tiny page with window.location.replace("/file/<id>").
    private suspend fun followDriveR(driveRUrl: String, referer: String, semaphore: Semaphore): String? {
        val res = requestWithRetry(
            url = driveRUrl,
            referer = referer,
            semaphore = semaphore,
            allowRedirects = true
        ) ?: return null
        val finalUrl = res.url.ifBlank { driveRUrl }
        if (hostOf(finalUrl).contains("driveseed.org")) {
            val finalPath = pathOf(finalUrl)
            if (finalPath.startsWith("/file/") || finalPath.startsWith("/list/")) return finalUrl
        }
        val jsTarget = extractJsRedirect(res.text) ?: return null
        val target = absoluteUrl(finalUrl, jsTarget)
        return target.takeIf { it.startsWith("http") }
    }

    private suspend fun processDriveTarget(
        target: String,
        referer: String,
        label: String,
        title: String,
        callback: (ExtractorLink) -> Unit,
        semaphore: Semaphore,
        emitted: MutableSet<String>
    ): Boolean {
        if (!hostOf(target).contains("driveseed.org")) return false
        if (pathOf(target).startsWith("/list/")) {
            val res = requestWithRetry(target, referer, semaphore) ?: return false
            val files = res.document.select("a[href]").mapNotNull { a ->
                val abs = absoluteUrl(target, a.attr("href").trim())
                val p = pathOf(abs)
                if (hostOf(abs).contains("driveseed.org") && p.startsWith("/file/") && p.length > "/file/".length) abs else null
            }.distinctBy { urlKey(it) }
            if (files.isEmpty()) return false
            var found = false
            for (fileUrl in files.take(40)) {
                if (processDriveFile(fileUrl, target, label, title, callback, semaphore, emitted)) found = true
            }
            return found
        }
        return processDriveFile(target, referer, label, title, callback, semaphore, emitted)
    }

    private fun extractSizeLabel(text: String): String? {
        val match = SIZE_REGEX.find(text) ?: return null
        return "${match.groupValues[1]} ${match.groupValues[2].uppercase()}"
    }

    private fun linkBadge(url: String, fileName: String = ""): String {
        val cleanUrl = url.substringBefore("?").lowercase()
        val cleanName = fileName.substringBefore("?").lowercase()
        return when {
            cleanUrl.contains(".m3u8") || cleanName.endsWith(".m3u8") -> "M3U8 / HLS"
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

    private fun qualityFromText(vararg texts: String): Int {
        val combined = texts.joinToString(" ").lowercase()
        if (combined.contains("2160") || combined.contains("4k") || combined.contains("uhd")) {
            return Qualities.P2160.value
        }
        if (combined.contains("1440") || combined.contains("2k")) return Qualities.P1440.value
        val height = Regex("""(?<![\d.])(\d{3,4})p\b""").find(combined)
            ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
        return when {
            height >= 2160 -> Qualities.P2160.value
            height >= 1440 -> Qualities.P1440.value
            height >= 1000 -> Qualities.P1080.value
            height >= 720 -> Qualities.P720.value
            height >= 480 -> Qualities.P480.value
            height >= 360 -> Qualities.P360.value
            height >= 240 -> Qualities.P240.value
            combined.contains("1080") -> Qualities.P1080.value
            combined.contains("720") -> Qualities.P720.value
            combined.contains("480") -> Qualities.P480.value
            else -> Qualities.Unknown.value
        }
    }

    private fun displayFileName(fileName: String, badge: String): String {
        val clean = cleanText(fileName)
        if (clean.isBlank()) return clean
        val ext = clean.substringAfterLast('.', "").uppercase()
        return if (ext.isNotEmpty() && ext == badge) clean.substringBeforeLast('.').trim() else clean
    }

    private fun buildLinkName(fileName: String, size: String, mode: String, badge: String): String {
        val parts = mutableListOf<String>()
        val shown = displayFileName(fileName, badge)
        if (shown.isNotBlank()) parts.add(shown)
        if (size.isNotBlank()) parts.add(size)
        parts.add("[$mode]")
        parts.add("[$badge]")
        return parts.joinToString(" · ")
    }

    private fun cleanFileName(raw: String): String {
        var s = raw.trim()
        if (s.endsWith(" - DriveSeed", true)) s = s.substringBeforeLast(" - DriveSeed")
        return cleanText(s)
    }

    private suspend fun processDriveFile(
        fileUrl: String,
        referer: String,
        label: String,
        title: String,
        callback: (ExtractorLink) -> Unit,
        semaphore: Semaphore,
        emitted: MutableSet<String>
    ): Boolean {
        // /file/<id> (Cloud Watch link) and /zfile/<id> (worker mirrors) are independent pages,
        // so request them at the same time and shave the zfile round-trip off the response time.
        val driveId = pathOf(fileUrl).takeIf { it.startsWith("/file/") }
            ?.substringAfter("/file/")?.substringBefore("/")?.takeIf { it.isNotBlank() }
        val guessedZfileUrl = driveId?.let { "$DRIVESEED_URL/zfile/$it" }
        val (res, prefetchedZ) = coroutineScope {
            val fileDeferred = async { requestWithRetry(fileUrl, referer, semaphore) }
            val zDeferred = guessedZfileUrl?.let { zu ->
                async { requestWithRetry(zu, fileUrl, semaphore) }
            }
            fileDeferred.await() to zDeferred?.await()
        }
        if (res == null) return false
        val doc = res.document
        val finalUrl = res.url.ifBlank { fileUrl }
        val fileName = cleanFileName(doc.title())
            .ifBlank { cleanText(runCatching { URI(finalUrl).path.substringAfterLast('/') }.getOrDefault("")) }
        val size = extractSizeLabel(doc.text()).orEmpty()
        val quality = qualityFromText(label, fileName)
        var found = false

        // "Cloud Download": direct r2.dev link, playable in the player => [Watch].
        for (a in doc.select("a[href]")) {
            val href = absoluteUrl(finalUrl, a.attr("href").trim())
            if (!href.startsWith("http")) continue
            val host = hostOf(href)
            if (!(host.endsWith(".r2.dev") || host.contains("r2.cloudflarestorage.com"))) continue
            if (!emitted.add(href)) continue
            val badge = linkBadge(href, fileName)
            callback(newExtractorLink(
                source = name,
                name = buildLinkName(fileName.ifBlank { title }, size, "Watch", badge),
                url = href,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = finalUrl
                this.quality = quality
                this.headers = mapOf("User-Agent" to UA, "Referer" to finalUrl)
            })
            found = true
        }

        // "Resume Cloud": /zfile/<id> lists the worker mirrors (workers.dev) => [Download].
        // Some files hide those mirrors behind a Cloudflare Turnstile "Generate Cloud Link" button;
        // the token cannot be produced without solving the captcha, so only direct mirrors are used
        // (the file's "Cloud Download" r2.dev link above stays available as [Watch]).
        val zRes = prefetchedZ ?: run {
            // Fallback for an unexpected /file/<id> URL: use a zfile link listed on the page.
            val listedZfile = doc.select("a[href*='/zfile/']")
                .map { absoluteUrl(finalUrl, it.attr("href").trim()) }
                .firstOrNull { it.startsWith("http") && it != guessedZfileUrl }
            if (listedZfile != null) requestWithRetry(listedZfile, finalUrl, semaphore) else null
        }
        if (zRes != null) {
            val zDoc = zRes.document
            val zBase = zRes.url.ifBlank { guessedZfileUrl ?: finalUrl }
            val seenWorkers = mutableSetOf<String>()
            for (el in zDoc.select("a[href], [data-url]")) {
                val raw = if (el.hasAttr("href")) el.attr("href") else el.attr("data-url")
                val href = absoluteUrl(zBase, raw.trim())
                if (!href.startsWith("http")) continue
                if (!hostOf(href).contains("workers.dev")) continue
                if (!seenWorkers.add(urlKey(href))) continue
                if (!emitted.add(href)) continue
                val text = cleanText(el.text())
                val isZip = text.contains("zip", true) || text.contains("rar", true) ||
                    href.substringBefore("?").lowercase().contains(".zip")
                val badge = if (isZip) "ZIP" else linkBadge(href, fileName)
                val server = if (isZip) "DriveSeed Zip" else "DriveSeed File"
                val nameFile = when {
                    fileName.isBlank() -> title
                    isZip -> "$fileName.zip"
                    else -> fileName
                }
                callback(newExtractorLink(
                    source = name,
                    name = buildLinkName(nameFile, size, "Download", badge),
                    url = href,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = zBase
                    this.quality = quality
                    this.headers = mapOf("User-Agent" to UA, "Referer" to zBase)
                })
                found = true
            }
        }
        return found
    }
}
