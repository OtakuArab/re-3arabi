package com.krmze

import android.util.Base64
import android.util.Log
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
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class Krmze : MainAPI() {
    override var mainUrl = "https://krmze.org"
    override var name = "قرمزي | Krmze"
    override val hasMainPage = true
    override var lang = "ar"
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)
    override val hasDownloadSupport = false

    override val mainPage = mainPageOf(
        "$mainUrl/episodes.php" to "أحدث الحلقات",
        "$mainUrl/series.php" to "المسلسلات",
        "$mainUrl/series.php?s=romance" to "رومانسي",
        "$mainUrl/series.php?s=action-adventure" to "أكشن ومغامرة",
        "$mainUrl/series.php?s=comedy" to "كوميدي",
        "$mainUrl/series.php?s=family" to "عائلي",
        "$mainUrl/series.php?s=crime" to "جريمة",
        "$mainUrl/series.php?s=history" to "تاريخي",
        "$mainUrl/series.php?s=war" to "حرب"
    )

    private data class ServerTarget(
        val label: String,
        val embedUrl: String,
        // Non-null when embedUrl is already a playable playlist endpoint (vidtube self-hosted HLS).
        val directType: ExtractorLinkType? = null,
        val referer: String? = null,
        // Set for external watch links (e.g. vidtube "Express" -> cloud.mail.ru); only the built-in
        // extractors are tried, we never fetch those pages ourselves.
        val builtinOnly: Boolean = false
    )

    private data class StreamResult(
        val label: String,
        val url: String,
        val referer: String,
        val quality: Int = Qualities.Unknown.value,
        val headers: Map<String, String> = emptyMap(),
        val type: ExtractorLinkType? = null
    )

    private data class EpisodeEntry(
        val href: String,
        val season: Int,
        val episode: Int?,
        val rawTitle: String,
        val poster: String?
    )

    companion object {
        private const val TAG = "Krmze"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val IFRAME_SRC_REGEX = Regex("""<iframe[^>]+src\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val FILE_LABEL_REGEX = Regex(
            """file\s*:\s*["']([^"']+)["'](?:\s*,\s*label\s*:\s*["']([^"']*)["'])?""",
            RegexOption.IGNORE_CASE
        )
        private val DIRECT_MEDIA_REGEX = Regex(
            """https?://[^\s"'<>\\]+?\.(?:m3u8|mp4|mkv|webm|mov)(?:\?[^\s"'<>\\]*)?""",
            RegexOption.IGNORE_CASE
        )
        private val OBFUSCATED_B64_REGEX = Regex(
            """(?:AlbaPlayerControl|atob)\(\s*["']([A-Za-z0-9+/=_-]{16,})["']""",
            RegexOption.IGNORE_CASE
        )
        private val EP_NUM_REGEX = Regex("""(?:الحلقة|حلقة)\s*(\d+)""")
        private val YEAR_REGEX = Regex("""\b(19|20)\d{2}\b""")
        private val QUALITY_REGEX = Regex("""(\d{3,4})""")
        private val TOKEN_REGEX = Regex("""\b[0-9A-Za-z]+\b""")
        private val IPV4_REGEX = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")
        private val PLAYER_SRC_REGEX = Regex(
            "\"src\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"type\"\\s*:\\s*\"([^\"]+)\"",
            RegexOption.IGNORE_CASE
        )
        private const val EXTRACT_TARGET_TIMEOUT_MS = 25_000L
        // Appended to episode URLs used as grouped series cards in "أحدث الحلقات"; load() strips
        // it and resolves the canonical series page from the episode page.
        private const val SERIES_CARD_FLAG = "&kzSeries=1"
        private val EPISODE_SUFFIX_REGEX = Regex("""\s*(?:ال)?حلقة\s*\d+.*$""")
        private val GENRE_SLUGS = setOf(
            "romance", "action-adventure", "comedy", "family", "crime", "history", "war"
        )

        private const val DOH_CACHE_MS = 10 * 60 * 1000L
        private const val DOH_FAIL_CACHE_MS = 30 * 1000L
        private const val DOH_RACE_TIMEOUT_MS = 4500L
        private const val MEDIA_CONNECT_TIMEOUT_MS = 15_000
        private const val MEDIA_READ_TIMEOUT_MS = 45_000
        private const val BUILTIN_EXTRACTOR_TIMEOUT_MS = 15_000L

        // krmze.org and most of its stream hosts answer Cloudflare DoH while some hosts
        // (w.anaplayer.online, cdnplus.buzz) fail system DNS on many ISPs; resolve DoH-first
        // and fall back to the system resolver.
        private val dohBootstrapIps = listOf(
            "104.18.54.45", "104.18.50.34", "104.16.0.1", "104.21.0.1",
            "1.1.1.1", "1.0.0.1", "104.16.248.249", "104.16.249.249"
        )
        private val googleDohIps = listOf("8.8.8.8", "8.8.4.4")
        private val dohIpClients = ConcurrentHashMap<String, OkHttpClient>()
        private val dohCache = ConcurrentHashMap<String, Pair<List<InetAddress>, Long>>()
        private val dohFailCache = ConcurrentHashMap<String, Long>()

        private fun dohClientFor(ip: String): OkHttpClient = dohIpClients.getOrPut(ip) {
            val pinnedDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByName(ip))
            }
            OkHttpClient.Builder()
                .dns(pinnedDns)
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .callTimeout(4, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .build()
        }

        private fun parseDohIps(text: String): List<InetAddress> {
            val json = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
            val answers = json.optJSONArray("Answer") ?: return emptyList()
            val out = LinkedHashSet<String>()
            for (i in 0 until answers.length()) {
                val item = answers.optJSONObject(i) ?: continue
                if (item.optInt("type", 0) != 1) continue
                val data = item.optString("data").trim()
                if (IPV4_REGEX.matches(data)) out.add(data)
            }
            return out.mapNotNull { ip -> runCatching { InetAddress.getByName(ip) }.getOrNull() }
        }

        private fun raceDoh(urls: List<String>, ips: List<String>): List<InetAddress> {
            val requests = urls.map { url ->
                Request.Builder()
                    .url(url)
                    .header("Accept", "application/dns-json")
                    .header("User-Agent", UA)
                    .build()
            }
            val winner = AtomicReference<List<InetAddress>?>(null)
            val done = CountDownLatch(1)
            val calls = java.util.Collections.synchronizedList(ArrayList<Call>())
            for (request in requests) {
                for (ip in ips) {
                    Thread {
                        val call = dohClientFor(ip).newCall(request)
                        calls.add(call)
                        try {
                            val parsed = call.execute().use { response ->
                                if (!response.isSuccessful) emptyList()
                                else parseDohIps(response.body.string())
                            }
                            if (parsed.isNotEmpty() && winner.compareAndSet(null, parsed)) done.countDown()
                        } catch (_: Throwable) {
                        }
                    }.apply {
                        isDaemon = true
                        name = "krmze-doh"
                        start()
                    }
                }
            }
            runCatching { done.await(DOH_RACE_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
            val result = winner.get().orEmpty()
            synchronized(calls) { calls.forEach { runCatching { it.cancel() } } }
            return result
        }

        private fun dohLookup(hostname: String): List<InetAddress> {
            val lower = hostname.trim().lowercase(Locale.US).trimEnd('.')
            if (lower.isBlank()) return emptyList()
            val now = System.currentTimeMillis()
            dohCache[lower]?.let { (ips, savedAt) ->
                if (now - savedAt < DOH_CACHE_MS) return ips
            }
            dohFailCache[lower]?.let { savedAt ->
                if (now - savedAt < DOH_FAIL_CACHE_MS) return emptyList()
            }
            val query = runCatching { URLEncoder.encode(lower, "UTF-8") }.getOrDefault(lower)
            val cfUrls = listOf("https://cloudflare-dns.com/dns-query?name=$query&type=A")
            val googleUrls = listOf("https://dns.google/resolve?name=$query&type=A")
            var resolved: List<InetAddress> = emptyList()
            try {
                resolved = raceDoh(cfUrls, dohBootstrapIps)
                if (resolved.isEmpty()) {
                    Log.d(TAG, "DoH race had no Cloudflare answer for $lower, trying Google DoH")
                    resolved = raceDoh(googleUrls, googleDohIps)
                }
            } catch (e: Exception) {
                Log.d(TAG, "DoH failed for $lower: ${e.message}")
            }
            if (dohCache.size > 600) dohCache.clear()
            if (dohFailCache.size > 600) dohFailCache.clear()
            if (resolved.isNotEmpty()) {
                dohCache[lower] = resolved to now
                Log.d(TAG, "DoH $lower -> ${resolved.joinToString(",") { it.hostAddress.orEmpty() }}")
            } else {
                dohFailCache[lower] = now
            }
            return resolved
        }

        private val dohDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val resolved = dohLookup(hostname)
                if (resolved.isNotEmpty()) return resolved
                return Dns.SYSTEM.lookup(hostname)
            }
        }
    }

    private fun baseHeaders(): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept-Language" to "ar,en;q=0.9"
    )

    // Idempotent: CS3IPlayer builds its player client from app.baseClient right after calling
    // getVideoInterceptor(), so installing the DoH resolver and media timeouts here makes the
    // player use DoH + OkHttpDataSource instead of Cronet's system resolver.
    private fun installDohDns() {
        synchronized(this) {
            runCatching {
                val current = app.baseClient
                val needsDns = current.dns !== dohDns
                val needsConnect = current.connectTimeoutMillis < MEDIA_CONNECT_TIMEOUT_MS
                val needsRead = current.readTimeoutMillis < MEDIA_READ_TIMEOUT_MS
                if (needsDns || needsConnect || needsRead) {
                    app.baseClient = current.newBuilder()
                        .dns(dohDns)
                        .connectTimeout(
                            maxOf(current.connectTimeoutMillis, MEDIA_CONNECT_TIMEOUT_MS).toLong(),
                            TimeUnit.MILLISECONDS
                        )
                        .readTimeout(
                            maxOf(current.readTimeoutMillis, MEDIA_READ_TIMEOUT_MS).toLong(),
                            TimeUnit.MILLISECONDS
                        )
                        .build()
                    Log.i(TAG, "Installed DoH-first DNS + media timeouts on app.baseClient")
                }
            }.onFailure { Log.e(TAG, "Failed to install DoH DNS: ${it.message}") }
        }
    }

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor {
        installDohDns()
        return Interceptor { chain -> chain.proceed(chain.request()) }
    }

    private suspend fun fetchHtml(
        url: String,
        referer: String? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ): String? {
        installDohDns()
        var lastError: Exception? = null
        var lastCode = 0
        for (attempt in 0 until 3) {
            try {
                val res = app.get(
                    url = url,
                    headers = baseHeaders() + extraHeaders,
                    referer = referer ?: "$mainUrl/",
                    timeout = 45
                )
                if (res.code in 200..299) return res.text
                lastCode = res.code
                if (res.code == 404 || res.code == 410) return null
            } catch (e: Exception) {
                lastError = e
            }
            if (attempt < 2) delay(700L * (attempt + 1))
        }
        Log.e(TAG, "fetchHtml failed: $url code=$lastCode err=${lastError?.message}")
        return null
    }

    // ---------------------------------------------------------------------
    // Main page / search / load
    // ---------------------------------------------------------------------

    private fun imageSrc(img: Element): String? {
        val src = img.attr("src").trim()
        val candidate = if (src.isNotBlank() && !src.startsWith("data:")) src else {
            img.attr("data-src").trim().ifBlank { img.attr("data-lazy-src").trim() }
        }
        return candidate.takeIf { it.isNotBlank() }
    }

    private fun cardToSearch(card: Element): SearchResponse? {
        val rawHref = card.attr("href").trim()
        if (rawHref.isBlank()) return null
        val href = fixUrl(rawHref)
        val title = card.attr("title").trim().ifBlank {
            card.selectFirst(".kz-t1")?.text()?.trim().orEmpty()
        }.ifBlank {
            card.selectFirst("img[alt]")?.attr("alt")?.trim().orEmpty()
        }.ifBlank { return null }
        val poster = card.selectFirst("img")?.let { imageSrc(it) }?.let { fixUrl(it) }
        return when {
            href.contains("video.php") -> newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
            }
            href.contains("series.php") && href.contains("?s=") ->
                newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                    this.posterUrl = poster
                }
            else -> null
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = request.data
        val paginated = data.contains("episodes.php")
        if (page > 1 && !paginated) {
            return newHomePageResponse(request.name, emptyList(), false)
        }
        val url = when {
            page <= 1 -> data
            data.contains("?") -> "$data&page=$page"
            else -> "$data?page=$page"
        }
        val html = fetchHtml(url)
        if (html == null) return newHomePageResponse(request.name, emptyList(), false)
        val doc = Jsoup.parse(html, mainUrl)
        val items = mutableListOf<SearchResponse>()
        if (paginated) {
            // "أحدث الحلقات" cards are single episodes; group them locally by series (one card
            // per series, in the order the series first appears) instead of showing every
            // episode as its own card. The grouped card keeps the newest episode URL tagged
            // with SERIES_CARD_FLAG, and load() resolves the canonical series page lazily.
            val groups = linkedMapOf<String, SearchResponse>()
            doc.select("a.kz-card[href]").forEach { card ->
                val base = cardToSearch(card) ?: return@forEach
                val seriesTitle = seriesTitleFromCard(card)
                val key = seriesTitle.lowercase(Locale.US)
                if (key.isBlank() || groups.containsKey(key)) return@forEach
                groups[key] = newTvSeriesSearchResponse(
                    seriesTitle,
                    base.url + SERIES_CARD_FLAG,
                    TvType.TvSeries
                ) {
                    this.posterUrl = base.posterUrl
                }
            }
            items.addAll(groups.values)
            return newHomePageResponse(request.name, items, items.isNotEmpty())
        }
        val seen = linkedSetOf<String>()
        doc.select("a.kz-card[href]").forEach { card ->
            val item = cardToSearch(card) ?: return@forEach
            if (seen.add(item.url)) items.add(item)
        }
        return newHomePageResponse(request.name, items, paginated && items.isNotEmpty())
    }

    private fun seriesTitleFromCard(card: Element): String {
        // <span class="kz-t1">مسلسل حبك نار <q>الحلقة 17 مترجمة</q></span> -> "حبك نار"
        val t1 = card.selectFirst(".kz-t1")
        val fromT1 = if (t1 != null) {
            val clone = t1.clone()
            clone.select("q").remove()
            clone.text().trim()
        } else ""
        val raw = fromT1.ifBlank {
            card.attr("title").trim().ifBlank {
                card.selectFirst("img[alt]")?.attr("alt")?.trim().orEmpty()
            }
        }
        var title = EPISODE_SUFFIX_REGEX.replace(raw.trim(), "").trim()
        if (title.startsWith("مسلسل ")) title = title.removePrefix("مسلسل ").trim()
        return title.trim(' ', '-', '–', '|', ':').ifBlank { raw.trim() }
    }

    private fun searchCards(html: String, baseUrl: String): List<SearchResponse> {
        val doc = Jsoup.parse(html, baseUrl)
        val items = mutableListOf<SearchResponse>()
        doc.select("a.kz-card[href]").forEach { card ->
            val item = cardToSearch(card) ?: return@forEach
            items.add(item)
        }
        return items
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8").replace("+", "%20")
        val firstUrl = "$mainUrl/search.php?keywords=$encoded"
        val firstHtml = fetchHtml(firstUrl) ?: return emptyList()
        val items = searchCards(firstHtml, firstUrl).toMutableList()
        // Fetch a couple more result pages when the search has pagination.
        val hasNext = Jsoup.parse(firstHtml, firstUrl)
            .select("a[href*='page=2']").isNotEmpty()
        if (hasNext) {
            val more = listOf(2, 3).amap { p ->
                val pageUrl = "$mainUrl/search.php?keywords=$encoded&page=$p"
                val pageHtml = fetchHtml(pageUrl) ?: return@amap emptyList<SearchResponse>()
                searchCards(pageHtml, pageUrl)
            }
            more.flatten().forEach { items.add(it) }
        }
        return items.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val rawUrl = fixUrl(url.trim())
        val isSeriesCard = rawUrl.contains(SERIES_CARD_FLAG)
        val targetUrl = rawUrl.replace(SERIES_CARD_FLAG, "")
        val html = fetchHtml(targetUrl) ?: throw Exception("تعذر تحميل الصفحة: $targetUrl")
        val doc = Jsoup.parse(html, targetUrl)
        if (isSeriesCard) {
            // Grouped home-rail card: resolve the canonical series page from the episode page.
            val seriesUrl = seriesLinkFromEpisodeDoc(doc, targetUrl)
            if (seriesUrl != null) {
                val seriesHtml = fetchHtml(seriesUrl) ?: throw Exception("تعذر تحميل الصفحة: $seriesUrl")
                return loadSeries(seriesUrl, Jsoup.parse(seriesHtml, seriesUrl))
            }
        }
        return if (targetUrl.contains("series.php")) {
            loadSeries(targetUrl, doc)
        } else {
            loadVideo(targetUrl, doc)
        }
    }

    private fun seriesLinkFromEpisodeDoc(doc: Document, baseUrl: String): String? {
        // Episode pages link to their series from the hero and the "صفحة المسلسل" button.
        doc.selectFirst("a[title='صفحة المسلسل'][href*='series.php?s=']")?.let { a ->
            val href = absoluteUrl(baseUrl, a.attr("href").trim())
            if (href.startsWith("http")) return href
        }
        for (a in doc.select("a[href*='series.php?s=']")) {
            val href = absoluteUrl(baseUrl, a.attr("href").trim())
            val slug = href.substringAfter("s=", "").substringBefore("&").lowercase(Locale.US)
            if (slug.isNotBlank() && slug !in GENRE_SLUGS) return href
        }
        return null
    }

    private fun cleanEpisodeName(rawTitle: String, seriesTitle: String): String {
        var value = rawTitle.trim()
        if (value.startsWith("مسلسل ")) value = value.removePrefix("مسلسل ").trim()
        val st = seriesTitle.trim()
        if (st.isNotBlank()) {
            value = when {
                value.startsWith("مسلسل $st") -> value.removePrefix("مسلسل $st").trim()
                value.startsWith(st) -> value.removePrefix(st).trim()
                else -> value
            }
        }
        return value.trim(' ', '-', '–', '|', ':')
    }

    private suspend fun loadSeries(url: String, doc: Document): LoadResponse {
        val hero = doc.selectFirst("section.kz-hero")
        val title = hero?.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
                ?.substringBefore(" - ")?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore(" - ").removePrefix("مسلسل ").removeSuffix(" مترجم").trim()
        val finalTitle = title.ifBlank { "بدون عنوان" }
        val poster = hero?.selectFirst("img.kz-on")?.let { imageSrc(it) }?.let { fixUrl(it) }
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
                ?.takeIf { it.isNotBlank() }?.let { fixUrl(it) }
        val plot = doc.selectFirst("#kz-story")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
                ?.takeIf { it.isNotBlank() }

        var year: Int? = null
        doc.select("dl > div").forEach { row ->
            val key = row.selectFirst("dt")?.text()?.trim().orEmpty()
            val value = row.selectFirst("dd")?.text()?.trim().orEmpty()
            if (year == null && (key.contains("سنة") || key.contains("الإصدار"))) {
                year = YEAR_REGEX.find(value)?.value?.toIntOrNull()
            }
        }

        val tags = mutableListOf<String>()
        hero?.select(".kz-info a[href]")?.forEach { a ->
            if (a.attr("href").contains("series.php?s=")) {
                val label = a.attr("title").trim().ifBlank { a.text().trim() }
                if (label.isNotBlank() && !tags.contains(label)) tags.add(label)
            }
        }

        val episodeEntries = doc.select("#episodes a.kz-card[href*='video.php']")
            .mapNotNull { card ->
                val href = fixUrl(card.attr("href").trim())
                if (href.isBlank()) return@mapNotNull null
                val rawTitle = card.attr("title").trim().ifBlank {
                    card.selectFirst(".kz-t1")?.text()?.trim().orEmpty()
                }
                val epNum = card.attr("data-ep").trim().toIntOrNull()
                    ?: EP_NUM_REGEX.find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
                val season = card.parent()?.attr("data-pane")?.trim()?.toIntOrNull() ?: 1
                val epPoster = card.selectFirst("img")?.let { imageSrc(it) }?.let { fixUrl(it) }
                EpisodeEntry(href, season, epNum, rawTitle, epPoster)
            }
            .distinctBy { it.href }
            .sortedWith(
                compareBy<EpisodeEntry> { it.season }
                    .thenBy { it.episode ?: Int.MAX_VALUE }
                    .thenBy { it.href }
            )

        val episodes = episodeEntries.map { ep ->
            val name = cleanEpisodeName(ep.rawTitle, finalTitle).ifBlank {
                ep.episode?.let { "الحلقة $it" } ?: "حلقة"
            }
            newEpisode(ep.href) {
                this.name = name
                this.season = ep.season
                this.episode = ep.episode
                this.posterUrl = ep.poster ?: poster
            }
        }

        return newTvSeriesLoadResponse(finalTitle, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags
            this.year = year
        }
    }

    private suspend fun loadVideo(url: String, doc: Document): LoadResponse {
        val title = doc.selectFirst(".kz-wh h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
                ?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore(" - ").trim().ifBlank { "بدون عنوان" }
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() }?.let { fixUrl(it) }
        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
                ?.takeIf { it.isNotBlank() }
        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = poster
            this.plot = plot
        }
    }

    // ---------------------------------------------------------------------
    // Playback servers
    // ---------------------------------------------------------------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val watchUrl = data.trim()
        if (watchUrl.isBlank()) return false
        installDohDns()
        val html = fetchHtml(watchUrl, referer = "$mainUrl/") ?: return false
        val doc = Jsoup.parse(html, watchUrl)
        val rawEmbeds = parseEpisodeEmbeds(html, doc)
        if (rawEmbeds.isEmpty()) {
            Log.e(TAG, "No embeds found for $watchUrl")
            return false
        }

        val expanded = mutableListOf<ServerTarget>()
        val seenTargets = linkedSetOf<String>()
        for (embed in rawEmbeds) {
            val targets = runCatching { expandTargets(embed, watchUrl) }.getOrElse { e ->
                Log.e(TAG, "expand failed for $embed: ${e.message}")
                emptyList()
            }
            for (target in targets) {
                val key = target.label.lowercase(Locale.US) + "|" + target.embedUrl
                if (seenTargets.add(key)) expanded.add(target)
            }
        }
        if (expanded.isEmpty()) {
            Log.e(TAG, "No server targets for $watchUrl")
            return false
        }
        Log.d(TAG, "Targets for $watchUrl: ${expanded.joinToString(", ") { "${it.label}=${it.embedUrl}" }}")

        // Emit each server's links as soon as that server is resolved instead of waiting for the
        // slowest (sometimes dead) host, and cap each target's extraction time so one unreachable
        // host (e.g. ok.ru on some networks) cannot hold the whole episode hostage.
        val emittedUrls = java.util.Collections.synchronizedSet(linkedSetOf<String>())
        val emittedCount = java.util.concurrent.atomic.AtomicInteger(0)
        expanded.amap { target ->
            val extracted = try {
                withTimeoutOrNull(EXTRACT_TARGET_TIMEOUT_MS) {
                    extractTarget(target, watchUrl, subtitleCallback)
                }
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                Log.d(TAG, "extract cancelled for ${target.embedUrl}: ${e.message}")
                null
            } catch (e: Throwable) {
                Log.e(TAG, "extract failed for ${target.embedUrl}: ${e.message}")
                null
            }
            if (extracted == null) {
                Log.d(TAG, "no result for ${target.embedUrl}")
                return@amap
            }
            for (result in extracted) {
                if (result.url.isBlank()) continue
                val fresh = synchronized(emittedUrls) { emittedUrls.add(result.url) }
                if (!fresh) continue
                emit(callback, result.label, result.url, result.referer, result.quality, result.headers, result.type)
                emittedCount.incrementAndGet()
            }
        }
        val found = emittedCount.get() > 0
        if (!found) Log.e(TAG, "No playable streams for $watchUrl")
        return found
    }

    private fun parseEpisodeEmbeds(html: String, doc: Document): List<String> {
        val embeds = linkedSetOf<String>()
        val idx = html.indexOf("pmEpisodeSources")
        if (idx >= 0) {
            val arrStart = html.indexOf('[', idx)
            if (arrStart >= 0) {
                val arrEnd = findJsonArrayEnd(html, arrStart)
                if (arrEnd > arrStart) {
                    val parsed = runCatching { JSONArray(html.substring(arrStart, arrEnd + 1)) }.getOrNull()
                    if (parsed != null) {
                        for (i in 0 until parsed.length()) {
                            val item = parsed.optString(i)
                            if (item.isBlank()) continue
                            Jsoup.parse(item).select("iframe[src]").forEach { frame ->
                                val src = frame.attr("src").trim()
                                if (src.startsWith("http")) embeds.add(src)
                            }
                        }
                    }
                }
            }
            if (embeds.isEmpty()) {
                val snippet = html.substring(idx, minOf(html.length, idx + 5000))
                    .replace("\\u0022", "\"")
                    .replace("\\u003C", "<")
                    .replace("\\u003E", ">")
                    .replace("\\/", "/")
                IFRAME_SRC_REGEX.findAll(snippet).forEach { m ->
                    val src = m.groupValues[1].trim().replace("&amp;", "&")
                    if (src.startsWith("http")) embeds.add(src)
                }
            }
        }
        doc.select("#episode-player-container iframe[src], .kz-fr iframe[src]").forEach { frame ->
            val src = absoluteUrl("$mainUrl/", frame.attr("src").trim()).replace("&amp;", "&")
            if (src.startsWith("http")) embeds.add(src)
        }
        return embeds.toList()
    }

    private fun findJsonArrayEnd(text: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        var i = start
        while (i < text.length) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) return i
                    }
                }
            }
            i++
        }
        return -1
    }

    private fun allIframeSrcs(doc: Document, html: String, baseUrl: String): List<String> {
        val out = linkedSetOf<String>()
        doc.select("iframe").forEach { frame ->
            val raw = frame.attr("data-src").trim()
                .ifBlank { frame.attr("data-litespeed-src").trim() }
                .ifBlank { frame.attr("src").trim() }
            val src = absoluteUrl(baseUrl, raw).replace("&amp;", "&")
            if (src.startsWith("http")) out.add(src)
        }
        IFRAME_SRC_REGEX.findAll(html.replace("\\/", "/")).forEach { m ->
            val src = absoluteUrl(baseUrl, m.groupValues[1].trim().replace("&amp;", "&"))
            if (src.startsWith("http")) out.add(src)
        }
        return out.toList()
    }

    private fun serverLabelForHost(host: String): String {
        val h = host.lowercase(Locale.US)
        return when {
            h.contains("cdnplus") -> "CDNPlus"
            h.contains("anafast") -> "AnaFast"
            h.contains("mp4plus") -> "MP4Plus"
            h.contains("vidspeed") -> "VidSpeed"
            h.contains("voe.sx") || h.contains("brittanytotalunder") -> "Voe"
            h.contains("vk.com") || h.contains("vkvideo") -> "VK"
            h.contains("ok.ru") || h.contains("odnoklassniki") -> "OK.ru"
            h.contains("mail.ru") -> "Mail.ru"
            h.isBlank() -> "سيرفر"
            else -> host.removePrefix("www.")
        }
    }

    private fun normalizeServerLabel(raw: String, fallbackHost: String): String {
        val key = raw.trim().lowercase(Locale.US).replace(" ", "")
        return when (key) {
            "" -> serverLabelForHost(fallbackHost)
            "cdnplus", "cdnplus.sbs", "cdnplus.org", "cdnplus.buzz" -> "CDNPlus"
            "anafast" -> "AnaFast"
            "mp4plus" -> "MP4Plus"
            "vidspeed", "vidspeeds" -> "VidSpeed"
            "voe" -> "Voe"
            "vk", "vkid" -> "VK"
            "ok", "okru", "ok.ru", "ok_ru" -> "OK.ru"
            "mail", "mailru", "mail.ru", "cloud.mail.ru", "express" -> "Mail.ru"
            else -> raw.trim()
        }
    }

    private suspend fun expandTargets(embedUrl: String, watchUrl: String): List<ServerTarget> {
        val host = hostOf(embedUrl)
        val isDirectHost = listOf(
            "cdnplus", "anafast", "mp4plus", "vidspeed", "voe.sx",
            "brittanytotalunder", "vk.com", "vk.ru", "vkvideo", "ok.ru", "odnoklassniki",
            "cloud.mail.ru", "my.mail.ru"
        ).any { host.contains(it) }
        if (isDirectHost) {
            return listOf(ServerTarget(serverLabelForHost(host), embedUrl))
        }

        val html = fetchHtml(embedUrl, referer = watchUrl) ?: return emptyList()
        val doc = Jsoup.parse(html, embedUrl)
        val decodedHtml = decodeObfuscatedBlocks(html)
        val combinedHtml = if (decodedHtml.isNotBlank()) "$html\n$decodedHtml" else html

        // AlbaPlayer-style pages (anaplayer/shooof/...) embed the full server list as JSON.
        val spData = doc.selectFirst("script#sp-data")?.data()?.trim()
        if (!spData.isNullOrBlank()) {
            val parsed = parseJsonValueLoose(spData)
            val out = mutableListOf<ServerTarget>()
            collectServerTargets(parsed, embedUrl, out)
            if (out.isNotEmpty()) return out
        }

        // vidtube.buzz: one page with ?serv=N tabs. A tab is either a stream-host iframe
        // (CDNPlus/Voe/AnaFast/MP4Plus/VidSpeed/OkRu), a self-hosted HLS player
        // (new VidTubePlayer(..., {"src": "...admin-ajax.php?action=vidtube_hls...", "type": "hls"}))
        // or an external watch link (a.vtube-ext -> cloud.mail.ru).
        if (html.contains("vtube-link") || host.contains("vidtube")) {
            val tabs = doc.select("a.vtube-link[href]")
            val out = mutableListOf<ServerTarget>()
            val seen = linkedSetOf<String>()
            if (tabs.isNotEmpty()) {
                data class Tab(val href: String, val label: String, val isActive: Boolean)
                val tabList = mutableListOf<Tab>()
                tabs.forEachIndexed { index, a ->
                    val href = absoluteUrl(embedUrl, a.attr("href").trim())
                    if (href.isBlank() || !seen.add(href)) return@forEachIndexed
                    val label = normalizeServerLabel(
                        a.selectFirst("span")?.text()?.trim().orEmpty().ifBlank { a.text().trim() },
                        ""
                    ).ifBlank { "سيرفر ${index + 1}" }
                    val isActive = a.hasClass("active") ||
                        href.trimEnd('/') == embedUrl.trimEnd('/')
                    tabList.add(Tab(href, label, isActive))
                }
                // Fetch the non-active ?serv=N tabs concurrently so the wrapper resolves fast.
                val resolved = tabList.amap { tab ->
                    if (tab.isActive) {
                        resolveVidTubeTab(html, embedUrl, tab.label)
                    } else {
                        val tabHtml = fetchHtml(tab.href, referer = embedUrl)
                        if (tabHtml == null) null else resolveVidTubeTab(tabHtml, tab.href, tab.label)
                    }
                }
                out.addAll(resolved.filterNotNull())
                if (out.isNotEmpty()) return out
            }
        }

        // anaplayer.online / shooof.online (and any other AlbaPlayer wrapper): the real stream
        // host iframe is different from the wrapper host; skip self/albaplayer iframes.
        val inner = allIframeSrcs(doc, combinedHtml, embedUrl).filter { src ->
            val h = hostOf(src)
            h.isNotBlank() && h != host && !src.contains("albaplayer", true)
        }
        val alba = host.contains("anaplayer") || host.contains("shooof") ||
            html.contains("albaplayer", true) || html.contains("aplr-player")
        if (alba || inner.isNotEmpty()) {
            if (inner.isNotEmpty()) {
                val seen = linkedSetOf<String>()
                return inner.filter { seen.add(it) }.map { src ->
                    ServerTarget(serverLabelForHost(hostOf(src)), src)
                }
            }
            if (alba) return emptyList()
        }

        return listOf(ServerTarget(serverLabelForHost(host), embedUrl))
    }

    private fun firstEmbedIframe(doc: Document, html: String, baseUrl: String): String? {
        val host = hostOf(baseUrl)
        val srcs = allIframeSrcs(doc, html, baseUrl)
        return srcs.firstOrNull { src ->
            val h = hostOf(src)
            h.isNotBlank() && h != host && !src.contains("albaplayer", true)
        } ?: srcs.firstOrNull { src ->
            val h = hostOf(src)
            h.isNotBlank() && h != host
        }
    }

    private fun resolveVidTubeTab(pageHtml: String, pageUrl: String, label: String): ServerTarget? {
        val pageDoc = Jsoup.parse(pageHtml, pageUrl)
        val iframe = firstEmbedIframe(pageDoc, pageHtml, pageUrl)
        if (!iframe.isNullOrBlank()) return ServerTarget(label, iframe)

        // Self-hosted player: new VidTubePlayer(el, {"src":"https://vidtube.buzz/wp-admin/admin-ajax.php?action=vidtube_hls&...&sig=...","type":"hls",...})
        // The signed admin-ajax endpoint returns the HLS master playlist itself (content-type
        // application/vnd.apple.mpegurl), so it can be handed to the player directly as M3U8.
        val playerIdx = pageHtml.indexOf("new VidTubePlayer(")
        if (playerIdx >= 0) {
            val snippet = pageHtml.substring(playerIdx, minOf(pageHtml.length, playerIdx + 4000))
            val m = PLAYER_SRC_REGEX.find(snippet)
            if (m != null) {
                val rawSrc = m.groupValues[1].replace("\\/", "/").replace("&amp;", "&").trim()
                val type = m.groupValues[2].trim().lowercase(Locale.US)
                val src = absoluteUrl(pageUrl, rawSrc)
                if (src.startsWith("http") && type == "hls") {
                    return ServerTarget(
                        label = label,
                        embedUrl = src,
                        directType = ExtractorLinkType.M3U8,
                        referer = pageUrl
                    )
                }
            }
        }

        // External "watch on X" tab (a.vtube-ext), e.g. Express -> cloud.mail.ru public link.
        val extHref = pageDoc.selectFirst("a.vtube-ext[href]")?.attr("href")?.trim().orEmpty()
        if (extHref.startsWith("http://") || extHref.startsWith("https://")) {
            val extHost = hostOf(extHref)
            val known = listOf("mail.ru", "ok.ru", "vk.com", "vkvideo.ru")
                .any { extHost == it || extHost.endsWith(".$it") }
            if (known) return ServerTarget(label, extHref, builtinOnly = true)
        }
        return null
    }

    private suspend fun extractTarget(
        target: ServerTarget,
        watchUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit
    ): List<StreamResult> {
        val embedUrl = target.embedUrl
        val host = hostOf(embedUrl).lowercase(Locale.US)
        val results = mutableListOf<StreamResult>()

        if (target.directType != null) {
            return listOf(
                StreamResult(
                    label = target.label,
                    url = embedUrl,
                    referer = target.referer ?: "https://$host/",
                    quality = Qualities.Unknown.value,
                    headers = mapOf("Accept-Language" to "ar,en;q=0.9"),
                    type = target.directType
                )
            )
        }

        val hasNativeExtractor = isNativeExtractorHost(host)
        if (hasNativeExtractor) {
            extractNatively(embedUrl, target.label, results)
        }

        if (target.builtinOnly) {
            if (results.isEmpty()) {
                extractWithBuiltin(target.label, embedUrl, watchUrl, subtitleCallback, results)
            }
            return results
        }

        val builtinFirst = host.contains("voe.sx") || host.contains("brittanytotalunder") ||
            host.contains("vk.com") || host.contains("vk.ru") || host.contains("vkvideo") ||
            host.contains("ok.ru") || host.contains("odnoklassniki")
        if (results.isEmpty() && builtinFirst) {
            extractWithBuiltin(target.label, embedUrl, watchUrl, subtitleCallback, results)
        }

        if (results.isEmpty()) {
            val html = fetchHtml(embedUrl, referer = watchUrl)
            if (html != null) {
                val decoded = decodeObfuscatedBlocks(html)
                val unpacked = unpackDeanEdwards(html)
                val content = ((unpacked ?: html) + "\n" + decoded)
                    .replace("\\/", "/")
                    .replace("\\u0026", "&")
                    .replace("\\u003d", "=")
                    .replace("&amp;", "&")
                results.addAll(extractStreams(content, target.label, embedUrl, host))
            }
        }

        if (results.isEmpty() && !builtinFirst && !hasNativeExtractor) {
            extractWithBuiltin(target.label, embedUrl, watchUrl, subtitleCallback, results)
        }
        return results
    }

    private fun isNativeExtractorHost(host: String): Boolean {
        val h = host.lowercase(Locale.US)
        return h.contains("ok.ru") || h.contains("odnoklassniki") ||
            h.contains("vk.com") || h.contains("vk.ru") || h.contains("vkvideo") ||
            h.contains("voe.") || h.contains("brittanytotalunder") ||
            h.contains("cloud.mail.ru") || h.contains("my.mail.ru")
    }

    private suspend fun extractNatively(
        embedUrl: String,
        label: String,
        out: MutableList<StreamResult>
    ) {
        val host = hostOf(embedUrl).lowercase(Locale.US)
        runCatching {
            when {
                host.contains("ok.ru") || host.contains("odnoklassniki") ->
                    extractOkRu(embedUrl, label, out)
                host.contains("vk.com") || host.contains("vk.ru") || host.contains("vkvideo") ->
                    extractVk(embedUrl, label, out)
                host.contains("voe.") || host.contains("brittanytotalunder") ->
                    extractVoe(embedUrl, label, out)
                host.contains("cloud.mail.ru") ->
                    extractCloudMailRu(embedUrl, label, out)
                host.contains("my.mail.ru") ->
                    extractMyMailRu(embedUrl, label, out)
            }
        }.onFailure { Log.d(TAG, "native extractor failed ($embedUrl): ${it.message}") }
    }

    private suspend fun extractOkRu(url: String, label: String, out: MutableList<StreamResult>) {
        val embedUrl = normalizeOkRuUrl(url)
        val html = fetchHtml(embedUrl, referer = "https://ok.ru/") ?: return
        val doc = Jsoup.parse(html, embedUrl)
        var optionsRaw = doc.selectFirst("[data-options]")?.attr("data-options").orEmpty()
        if (optionsRaw.isBlank()) {
            val m = Regex("""data-options\s*=\s*"([^"]+)"|data-options\s*=\s*'([^']+)'""").find(html)
            optionsRaw = (m?.groupValues?.getOrNull(1) ?: m?.groupValues?.getOrNull(2)).orEmpty()
        }
        val opts = parseJsonObjectLoose(optionsRaw)
        val flashvars = opts?.optJSONObject("flashvars")
            ?: parseJsonObjectLoose(opts?.optString("flashvars").orEmpty())
        val meta = flashvars?.optJSONObject("metadata")
            ?: parseJsonObjectLoose(flashvars?.optString("metadata").orEmpty())
            ?: opts?.optJSONObject("metadata")
            ?: parseJsonObjectLoose(findJsonObjectField(html, "metadata").orEmpty())

        val hls = meta?.optString("hlsManifestUrl").orEmpty()
            .ifBlank { meta?.optString("hlsMasterPlaylistUrl").orEmpty() }
            .ifBlank { findJsonString(html, "hlsManifestUrl") }
            .ifBlank { findJsonString(html, "hlsMasterPlaylistUrl") }
        val cleanHls = normalizeHttpUrl(hls)
        if (cleanHls.startsWith("http")) {
            out.add(
                StreamResult(
                    label = label,
                    url = cleanHls,
                    referer = "https://ok.ru/",
                    quality = Qualities.Unknown.value,
                    headers = emptyMap(),
                    type = ExtractorLinkType.M3U8
                )
            )
        }

        val videos = meta?.optJSONArray("videos") ?: findJsonArrayField(html, "videos")
        if (videos != null) {
            for (i in 0 until videos.length()) {
                val v = videos.optJSONObject(i) ?: continue
                val videoUrl = normalizeHttpUrl(v.optString("url"))
                if (!videoUrl.startsWith("http")) continue
                val name = v.optString("name").trim()
                out.add(
                    StreamResult(
                        label = label,
                        url = videoUrl,
                        referer = "https://ok.ru/",
                        quality = qualityFromName(name),
                        headers = emptyMap(),
                        type = if (isM3u8Url(videoUrl)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    )
                )
            }
        }
        if (out.isEmpty()) {
            val direct = findJsonString(html, "hlsManifestUrl").ifBlank {
                findJsonString(html, "hlsMasterPlaylistUrl")
            }
            val cleanDirect = normalizeHttpUrl(direct)
            if (cleanDirect.startsWith("http")) {
                out.add(
                    StreamResult(
                        label = label,
                        url = cleanDirect,
                        referer = "https://ok.ru/",
                        quality = Qualities.Unknown.value,
                        headers = emptyMap(),
                        type = ExtractorLinkType.M3U8
                    )
                )
            }
        }
    }

    private suspend fun extractVk(url: String, label: String, out: MutableList<StreamResult>) {
        val html = fetchHtml(url, referer = "https://vk.com/") ?: return
        val fields = listOf(
            "url2160" to Qualities.P2160.value,
            "url1440" to Qualities.P1440.value,
            "url1080" to Qualities.P1080.value,
            "url720" to Qualities.P720.value,
            "url480" to Qualities.P480.value,
            "url360" to Qualities.P360.value,
            "url240" to Qualities.P240.value
        )
        for ((field, quality) in fields) {
            val videoUrl = normalizeHttpUrl(findJsonString(html, field))
            if (!videoUrl.startsWith("http")) continue
            out.add(
                StreamResult(
                    label = label,
                    url = videoUrl,
                    referer = "https://vk.com/",
                    quality = quality,
                    headers = emptyMap(),
                    type = if (isM3u8Url(videoUrl)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                )
            )
        }
        if (out.isEmpty()) {
            val hls = findJsonString(html, "hls").ifBlank { findJsonString(html, "hls_ondemand") }
            val cleanHls = normalizeHttpUrl(hls)
            if (cleanHls.startsWith("http")) {
                out.add(
                    StreamResult(
                        label = label,
                        url = cleanHls,
                        referer = "https://vk.com/",
                        quality = Qualities.Unknown.value,
                        headers = emptyMap(),
                        type = ExtractorLinkType.M3U8
                    )
                )
            }
        }
    }

    private suspend fun extractVoe(url: String, label: String, out: MutableList<StreamResult>) {
        val initialOrigin = originOf(url) ?: "https://voe.sx"
        var currentUrl = normalizeVoeUrl(url, initialOrigin)
        var html = ""
        for (attempt in 0 until 3) {
            val res = runCatching {
                app.get(
                    url = currentUrl,
                    referer = "$initialOrigin/",
                    headers = baseHeaders(),
                    timeout = 30
                )
            }.getOrNull() ?: break
            currentUrl = res.url
            html = res.text
            val redirect = Regex("""window\.location(?:\.href)?\s*=\s*['"](https?://[^'"]+)['"]""")
                .find(html)?.groupValues?.get(1)
            if (redirect != null && redirect != currentUrl) currentUrl = redirect else break
        }
        if (html.isBlank()) return
        val origin = originOf(currentUrl) ?: initialOrigin
        val ref = "$origin/"
        val payload = Regex(
            """<script[^>]*type=["']application/json["'][^>]*>\s*\[\s*"([^"]+)"\s*\]\s*</script>""",
            RegexOption.IGNORE_CASE
        ).find(html)?.groupValues?.get(1)
        if (!payload.isNullOrBlank()) {
            val decoded = decodeVoe(payload)
            if (decoded != null) {
                val hls = normalizeHttpUrl(decoded.optString("source"))
                val mp4 = normalizeHttpUrl(decoded.optString("direct_access_url"))
                if (hls.startsWith("http")) {
                    out.add(
                        StreamResult(
                            label = label,
                            url = hls,
                            referer = ref,
                            quality = Qualities.Unknown.value,
                            headers = emptyMap(),
                            type = ExtractorLinkType.M3U8
                        )
                    )
                    return
                }
                if (mp4.startsWith("http")) {
                    out.add(
                        StreamResult(
                            label = label,
                            url = mp4,
                            referer = ref,
                            quality = Qualities.P720.value,
                            headers = emptyMap(),
                            type = ExtractorLinkType.VIDEO
                        )
                    )
                    return
                }
            }
        }
        val rawHls = Regex("""['"]hls['"]\s*:\s*['"]([^'"]+)['"]""").find(html)?.groupValues?.get(1)
        if (!rawHls.isNullOrBlank()) {
            val hls = if (rawHls.startsWith("http")) rawHls else runCatching {
                String(Base64.decode(rawHls, Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull().orEmpty()
            val clean = normalizeHttpUrl(hls)
            if (clean.startsWith("http")) {
                out.add(
                    StreamResult(
                        label = label,
                        url = clean,
                        referer = ref,
                        quality = Qualities.Unknown.value,
                        headers = emptyMap(),
                        type = ExtractorLinkType.M3U8
                    )
                )
            }
        }
    }

    private fun decodeVoe(input: String): JSONObject? = runCatching {
        val rot = buildString(input.length) {
            for (c in input) {
                when (c) {
                    in 'a'..'z' -> append('a' + (c - 'a' + 13) % 26)
                    in 'A'..'Z' -> append('A' + (c - 'A' + 13) % 26)
                    else -> append(c)
                }
            }
        }
        var cleaned = rot
        for (m in listOf("@$", "^^", "~@", "%?", "*~", "!!", "#&")) {
            cleaned = cleaned.replace(m, "")
        }
        val step1 = String(Base64.decode(cleaned, Base64.DEFAULT), Charsets.ISO_8859_1)
        val shifted = CharArray(step1.length) { i -> (step1[i].code - 3).toChar() }
        val reversed = String(shifted).reversed()
        val jsonStr = String(Base64.decode(reversed, Base64.DEFAULT), Charsets.UTF_8)
        JSONObject(jsonStr)
    }.getOrNull()

    private suspend fun extractCloudMailRu(url: String, label: String, out: MutableList<StreamResult>) {
        val weblink = Regex("""cloud\.mail\.ru/public/([^?#]+)""").find(url)
            ?.groupValues?.get(1)?.trim('/') ?: return
        val dispatcherText = fetchHtml(
            "https://cloud.mail.ru/api/v2/dispatcher",
            referer = "https://cloud.mail.ru/",
            extraHeaders = mapOf("Accept" to "application/json")
        ) ?: return
        val root = parseJsonObjectLoose(dispatcherText) ?: return
        val body = root.optJSONObject("body") ?: root
        val getArr = body.optJSONArray("weblink_get") ?: root.optJSONArray("weblink_get")
        var base = getArr?.optJSONObject(0)?.optString("url").orEmpty()
        if (base.isBlank()) {
            val m = Regex(""""weblink_get"\s*:\s*\[\s*\{[^}]*?"url"\s*:\s*"((?:[^"\\]|\\.)*)"""" )
                .find(dispatcherText)
            base = m?.let { unescapeJs(it.groupValues[1]) }.orEmpty()
        }
        base = normalizeHttpUrl(base).trimEnd('/')
        if (base.isBlank()) return
        val direct = "$base/$weblink"
        val display = label.ifBlank { "Mail.ru" }
        out.add(
            StreamResult(
                label = display,
                url = direct,
                referer = "https://cloud.mail.ru/public/$weblink",
                quality = Qualities.Unknown.value,
                headers = emptyMap(),
                type = ExtractorLinkType.VIDEO
            )
        )
    }

    private suspend fun extractMyMailRu(url: String, label: String, out: MutableList<StreamResult>) {
        val vidId = Regex("""/video/(?:embed/)?([^/?#]+)""").find(url)?.groupValues?.get(1) ?: return
        val res = runCatching {
            app.get(
                url = "https://my.mail.ru/+/video/meta/$vidId",
                referer = url,
                headers = baseHeaders(),
                timeout = 30
            )
        }.getOrNull() ?: return
        val videoKey = runCatching { res.cookies["video_key"]?.toString().orEmpty() }.getOrDefault("")
        val json = parseJsonObjectLoose(res.text) ?: return
        val videos = json.optJSONArray("videos") ?: return
        for (i in 0 until videos.length()) {
            val v = videos.optJSONObject(i) ?: continue
            var videoUrl = normalizeHttpUrl(v.optString("url"))
            if (videoUrl.isBlank()) continue
            if (videoKey.isNotBlank()) {
                videoUrl += (if (videoUrl.contains("?")) "&" else "?") + "video_key=$videoKey"
            }
            val name = v.optString("key").trim()
            out.add(
                StreamResult(
                    label = label,
                    url = videoUrl,
                    referer = url,
                    quality = qualityFromName(name),
                    headers = emptyMap(),
                    type = if (isM3u8Url(videoUrl)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                )
            )
        }
    }

    private fun decodeObfuscatedBlocks(html: String): String {
        if (!html.contains("AlbaPlayerControl", true) && !html.contains("atob(", true)) return ""
        val sb = StringBuilder()
        OBFUSCATED_B64_REGEX.findAll(html).forEach { m ->
            val decoded = runCatching {
                String(Base64.decode(m.groupValues[1], Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull()
            if (!decoded.isNullOrBlank()) sb.append('\n').append(decoded)
        }
        return sb.toString()
    }

    private fun collectServerTargets(root: Any?, baseUrl: String, out: MutableList<ServerTarget>) {
        val seen = out.map { it.embedUrl }.toMutableSet()
        fun visit(node: Any?) {
            when (node) {
                is JSONObject -> {
                    var rawUrl = ""
                    for (key in listOf("src", "url", "file", "link", "source", "embed", "iframe")) {
                        val value = node.optString(key).trim()
                        if (value.startsWith("http")) {
                            rawUrl = value
                            break
                        }
                    }
                    if (rawUrl.isNotBlank()) {
                        val abs = absoluteUrl(baseUrl, rawUrl).replace("&amp;", "&")
                        val lower = abs.lowercase(Locale.US)
                        val junk = abs == baseUrl ||
                            lower.contains("google") || lower.contains("doubleclick") ||
                            Regex("""\.(?:jpe?g|png|webp|gif|svg|css|js)(?:\?|$)""").containsMatchIn(lower)
                        if (abs.startsWith("http") && !junk && seen.add(abs)) {
                            val srcHost = hostOf(abs)
                            val name = listOf("name", "label", "title", "server", "quality")
                                .map { node.optString(it).trim() }
                                .firstOrNull { it.isNotBlank() }
                                .orEmpty()
                            val serverLabel = normalizeServerLabel(name, srcHost)
                                .ifBlank { serverLabelForHost(srcHost) }
                            if (isMediaUrl(abs)) {
                                out.add(
                                    ServerTarget(
                                        label = serverLabel,
                                        embedUrl = abs,
                                        directType = if (isM3u8Url(abs)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
                                        referer = baseUrl
                                    )
                                )
                            } else {
                                out.add(ServerTarget(serverLabel, abs))
                            }
                        }
                    }
                    val keys = node.keys()
                    while (keys.hasNext()) visit(node.opt(keys.next()))
                }
                is JSONArray -> {
                    for (i in 0 until node.length()) visit(node.opt(i))
                }
            }
        }
        visit(root)
    }

    private fun parseJsonValueLoose(raw: String): Any? {
        val text = raw.trim()
        if (text.isBlank()) return null
        val starts = listOf(text.indexOf('{'), text.indexOf('[')).filter { it >= 0 }
        val start = starts.minOrNull() ?: return null
        val end = findJsonEnd(text, start)
        if (end <= start) return null
        val body = text.substring(start, end + 1)
        return if (text[start] == '{') {
            runCatching { JSONObject(body) }.getOrNull()
        } else {
            runCatching { JSONArray(body) }.getOrNull()
        }
    }

    private fun parseJsonObjectLoose(raw: String): JSONObject? {
        if (raw.isBlank()) return null
        val text = raw.trim()
            .replace("&quot;", "\"")
            .replace("&#34;", "\"")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
        val start = text.indexOf('{')
        if (start < 0) return null
        val end = findJsonEnd(text, start)
        if (end <= start) return null
        return runCatching { JSONObject(text.substring(start, end + 1)) }.getOrNull()
    }

    private fun parseJsonArrayLoose(raw: String): JSONArray? {
        if (raw.isBlank()) return null
        val text = raw.trim()
        val start = text.indexOf('[')
        if (start < 0) return null
        val end = findJsonEnd(text, start)
        if (end <= start) return null
        return runCatching { JSONArray(text.substring(start, end + 1)) }.getOrNull()
    }

    private fun findJsonEnd(text: String, start: Int): Int {
        if (start !in text.indices) return -1
        val open = text[start]
        val close = when (open) {
            '{' -> '}'
            '[' -> ']'
            else -> return -1
        }
        var depth = 0
        var inString = false
        var escaped = false
        var i = start
        while (i < text.length) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    open -> depth++
                    close -> {
                        depth--
                        if (depth == 0) return i
                    }
                }
            }
            i++
        }
        return -1
    }

    private fun findJsonObjectField(html: String, key: String): String? {
        val marker = "\"$key\""
        var from = 0
        while (true) {
            val idx = html.indexOf(marker, from)
            if (idx < 0) return null
            val colon = html.indexOf(':', idx + marker.length)
            if (colon < 0) return null
            val start = html.indexOf('{', colon + 1)
            if (start >= 0) {
                val end = findJsonEnd(html, start)
                if (end > start) return html.substring(start, end + 1)
            }
            from = idx + marker.length
        }
    }

    private fun findJsonArrayField(html: String, key: String): JSONArray? {
        val marker = "\"$key\""
        var from = 0
        while (true) {
            val idx = html.indexOf(marker, from)
            if (idx < 0) return null
            val colon = html.indexOf(':', idx + marker.length)
            if (colon < 0) return null
            var start = colon + 1
            while (start < html.length && html[start].isWhitespace()) start++
            if (start < html.length && html[start] == '[') {
                val end = findJsonEnd(html, start)
                if (end > start) {
                    return runCatching { JSONArray(html.substring(start, end + 1)) }.getOrNull()
                }
            }
            from = idx + marker.length
        }
    }

    private fun findJsonString(html: String, key: String): String {
        val marker = "\"$key\""
        var from = 0
        while (true) {
            val idx = html.indexOf(marker, from)
            if (idx < 0) return ""
            val colon = html.indexOf(':', idx + marker.length)
            if (colon < 0) return ""
            var i = colon + 1
            while (i < html.length && html[i].isWhitespace()) i++
            if (i < html.length && html[i] == '"') {
                val raw = readJsString(html, i)?.first.orEmpty()
                if (raw.isNotBlank()) return unescapeJs(raw)
            }
            from = idx + marker.length
        }
    }

    private fun normalizeOkRuUrl(url: String): String {
        val clean = url.trim()
        if (clean.contains("/videoembed/")) return clean
        if (clean.contains("/video/")) return clean.replace("/video/", "/videoembed/")
        val m = Regex("""(?:ok\.ru|odnoklassniki\.ru)/(?:video/)?(\d+)""", RegexOption.IGNORE_CASE).find(clean)
        if (m != null) return "https://ok.ru/videoembed/${m.groupValues[1]}"
        return clean
    }

    private fun normalizeVoeUrl(url: String, origin: String): String {
        val clean = url.trim()
        if (clean.contains("/e/")) return clean
        val id = Regex("""voe\.[a-z0-9.-]+/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
            .find(clean)?.groupValues?.get(1)
        return if (!id.isNullOrBlank()) "$origin/e/$id" else clean
    }

    private fun normalizeHttpUrl(raw: String): String {
        val clean = unescapeJs(raw).trim()
        return if (clean.startsWith("//")) "https:$clean" else clean
    }

    private fun originOf(url: String): String? = runCatching {
        val uri = URI(url)
        val scheme = uri.scheme ?: "https"
        val host = uri.host ?: return null
        val port = if (uri.port > 0) ":${uri.port}" else ""
        "$scheme://$host$port"
    }.getOrNull()

    private fun qualityFromName(name: String?): Int {
        val n = name?.trim()?.lowercase(Locale.US).orEmpty()
        return when (n) {
            "mobile" -> Qualities.P144.value
            "lowest" -> Qualities.P240.value
            "low" -> Qualities.P360.value
            "sd" -> Qualities.P480.value
            "hd" -> Qualities.P720.value
            "full" -> Qualities.P1080.value
            "quad" -> Qualities.P1440.value
            "ultra" -> Qualities.P2160.value
            else -> qualityFromLabel(n)
        }
    }

    private suspend fun extractWithBuiltin(
        label: String,
        embedUrl: String,
        watchUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        out: MutableList<StreamResult>
    ) {
        val extracted = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
        try {
            withTimeoutOrNull(BUILTIN_EXTRACTOR_TIMEOUT_MS) {
                loadExtractor(embedUrl, watchUrl, { sub -> subtitleCallback(sub) }, { link ->
                    extracted.add(link)
                })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.d(TAG, "builtin extractor failed ($embedUrl): ${e.javaClass.simpleName}: ${e.message}")
        }
        if (extracted.isEmpty()) {
            Log.d(TAG, "builtin extractor returned no links for $embedUrl")
            return
        }
        val embedHost = hostOf(embedUrl)
        val referer = "https://$embedHost/"
        synchronized(extracted) {
            for (link in extracted) {
                val url = link.url.trim()
                if (url.isBlank() || url == embedUrl) continue
                val linkHost = hostOf(url)
                if (linkHost == embedHost && !isMediaUrl(url)) continue
                if (!isPlayableCandidate(url)) continue
                out.add(
                    StreamResult(
                        label = label,
                        url = url,
                        referer = link.referer.ifBlank { referer },
                        quality = link.quality,
                        headers = link.headers,
                        type = link.type
                    )
                )
            }
        }
    }

    private fun extractStreams(
        content: String,
        label: String,
        embedUrl: String,
        embedHost: String
    ): List<StreamResult> {
        val out = mutableListOf<StreamResult>()
        val seen = linkedSetOf<String>()
        val referer = "https://$embedHost/"
        // The embed page is fetched with fetchHtml() which sends this exact Accept-Language.
        // AnaFast (afast-*.cdnz.quest) binds the stream token to it and returns 403 nginx
        // unless the player sends the same header, so pass it along with the link headers.
        val headers = mapOf("Accept-Language" to "ar,en;q=0.9")
        FILE_LABEL_REGEX.findAll(content).forEach { m ->
            val rawUrl = m.groupValues[1].trim().replace("&amp;", "&")
            if (!isMediaUrl(rawUrl) || !seen.add(rawUrl)) return@forEach
            val quality = qualityFromLabel(m.groupValues.getOrNull(2))
            val type = if (isM3u8Url(rawUrl)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            out.add(StreamResult(label, rawUrl, referer, quality, headers, type))
        }
        if (out.isEmpty()) {
            DIRECT_MEDIA_REGEX.findAll(content).forEach { m ->
                val rawUrl = m.value.trim().trimEnd('"', '\'', ',', ';', ')', ']')
                if (!isMediaUrl(rawUrl) || !seen.add(rawUrl)) return@forEach
                val type = if (isM3u8Url(rawUrl)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                out.add(StreamResult(label, rawUrl, referer, Qualities.Unknown.value, headers, type))
            }
        }
        if (out.isEmpty()) {
            Log.d(TAG, "no streams extracted from $embedUrl")
        }
        return out
    }

    private fun isM3u8Url(url: String): Boolean {
        val clean = url.substringBefore("?").substringBefore("#").lowercase(Locale.US)
        return clean.endsWith(".m3u8")
    }

    private fun isMediaUrl(url: String): Boolean {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        val clean = url.substringBefore("?").substringBefore("#").lowercase(Locale.US)
        return clean.endsWith(".m3u8") || clean.endsWith(".mp4") || clean.endsWith(".mkv") ||
            clean.endsWith(".webm") || clean.endsWith(".mov")
    }

    private fun isPlayableCandidate(url: String): Boolean {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        if (isMediaUrl(url)) return true
        val lower = url.lowercase(Locale.US)
        if (lower.contains(".srt") || lower.contains(".vtt") || lower.contains(".jpg") ||
            lower.contains(".png") || lower.contains(".webp")
        ) return false
        val path = runCatching { URI(url).path.orEmpty().lowercase(Locale.US) }.getOrDefault("")
        if (path.endsWith(".html") || path.endsWith(".php") || path.endsWith(".js") || path.endsWith(".css")) {
            return false
        }
        return !lower.contains("/embed-")
    }

    private fun qualityFromLabel(label: String?): Int {
        if (label.isNullOrBlank()) return Qualities.Unknown.value
        val digits = QUALITY_REGEX.find(label)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: return Qualities.Unknown.value
        return when (digits) {
            2160 -> Qualities.P2160.value
            1440 -> Qualities.P1440.value
            1080 -> Qualities.P1080.value
            720 -> Qualities.P720.value
            480 -> Qualities.P480.value
            360 -> Qualities.P360.value
            240 -> Qualities.P240.value
            144 -> Qualities.P144.value
            else -> Qualities.Unknown.value
        }
    }

    private fun readJsString(s: String, quoteIndex: Int): Pair<String, Int>? {
        if (quoteIndex >= s.length) return null
        val quote = s[quoteIndex]
        if (quote != '\'' && quote != '"') return null
        val sb = StringBuilder()
        var i = quoteIndex + 1
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                sb.append(c).append(s[i + 1])
                i += 2
                continue
            }
            if (c == quote) return sb.toString() to (i + 1)
            sb.append(c)
            i++
        }
        return null
    }

    private fun unpackDeanEdwards(html: String): String? {
        val marker = "eval(function(p,a,c,k,e,d)"
        val start = html.indexOf(marker)
        if (start < 0) return null
        val call = html.indexOf("}('", start)
        if (call < 0) return null
        val (rawPacked, afterPacked) = readJsString(html, call + 2) ?: return null
        var i = afterPacked
        while (i < html.length && html[i].isWhitespace()) i++
        if (i >= html.length || html[i] != ',') return null
        i++
        while (i < html.length && html[i].isWhitespace()) i++
        val baseStart = i
        while (i < html.length && html[i].isDigit()) i++
        val base = html.substring(baseStart, i).toIntOrNull() ?: return null
        while (i < html.length && html[i].isWhitespace()) i++
        if (i >= html.length || html[i] != ',') return null
        i++
        while (i < html.length && html[i].isWhitespace()) i++
        val countStart = i
        while (i < html.length && html[i].isDigit()) i++
        if (i == countStart) return null
        while (i < html.length && html[i].isWhitespace()) i++
        if (i >= html.length || html[i] != ',') return null
        i++
        while (i < html.length && html[i].isWhitespace()) i++
        val (rawWords, _) = readJsString(html, i) ?: return null
        val packed = unescapeJs(rawPacked)
        val words = unescapeJs(rawWords).split("|")
        return TOKEN_REGEX.replace(packed) { m ->
            val token = m.value
            val index = if (base in 2..36) token.toIntOrNull(base) else null
            if (index != null && index in words.indices && words[index].isNotEmpty()) words[index] else token
        }
    }

    private fun unescapeJs(s: String): String {
        if (!s.contains('\\')) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) {
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'b' -> { sb.append('\b'); i += 2 }
                    'f' -> { sb.append('\u000C'); i += 2 }
                    'v' -> { sb.append('\u000B'); i += 2 }
                    'x' -> {
                        val hex = s.substring(i + 2, minOf(i + 4, s.length))
                        val code = if (hex.length == 2) hex.toIntOrNull(16) else null
                        if (code != null) { sb.append(code.toChar()); i += 4 } else { sb.append(n); i += 2 }
                    }
                    'u' -> {
                        val hex = s.substring(i + 2, minOf(i + 6, s.length))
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

    private suspend fun emit(
        callback: (ExtractorLink) -> Unit,
        server: String,
        url: String,
        referer: String? = null,
        quality: Int = Qualities.Unknown.value,
        headers: Map<String, String> = emptyMap(),
        forcedType: ExtractorLinkType? = null
    ) {
        val cleanUrl = url.trim()
        if (cleanUrl.isBlank()) return
        val type = forcedType ?: if (isM3u8Url(cleanUrl)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        val badge = if (type == ExtractorLinkType.M3U8) "M3U8 / HLS" else linkBadge(cleanUrl)
        val finalHeaders = LinkedHashMap<String, String>()
        headers.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank()) finalHeaders[k] = v
        }
        if (finalHeaders.keys.none { it.equals("User-Agent", true) }) finalHeaders["User-Agent"] = UA
        if (finalHeaders.keys.none { it.equals("Accept-Language", true) }) {
            finalHeaders["Accept-Language"] = "ar,en;q=0.9"
        }
        if (!referer.isNullOrBlank() && finalHeaders.keys.none { it.equals("Referer", true) }) {
            finalHeaders["Referer"] = referer
        }
        // link.source must equal this provider's name so CS3IPlayer's getApiFromNameNull(link.source)
        // finds us and calls getVideoInterceptor() (DoH DNS + OkHttpDataSource with longer timeouts).
        val providerName = name
        callback(newExtractorLink(
            source = providerName,
            name = "$server · [Watch] [$badge]",
            url = cleanUrl,
            type = type
        ) {
            this.referer = referer ?: ""
            this.quality = quality
            this.headers = finalHeaders
        })
    }

    private fun linkBadge(url: String): String {
        val clean = url.substringBefore("?").substringBefore("#").lowercase(Locale.US)
        return when {
            clean.endsWith(".m3u8") -> "M3U8 / HLS"
            clean.endsWith(".mp4") -> "MP4"
            clean.endsWith(".mkv") -> "MKV"
            clean.endsWith(".webm") -> "WEBM"
            clean.endsWith(".mov") -> "MOV"
            else -> if (url.contains("m3u8", true)) "M3U8 / HLS" else "VIDEO"
        }
    }

    private fun hostOf(url: String): String {
        return runCatching { URI(url).host?.lowercase(Locale.US).orEmpty() }.getOrDefault("")
    }

    private fun absoluteUrl(base: String, url: String): String {
        val clean = url.trim()
        if (clean.startsWith("http://") || clean.startsWith("https://")) return clean
        if (clean.isBlank()) return clean
        return runCatching { URI(base).resolve(clean).toString() }.getOrDefault(clean)
    }
}
