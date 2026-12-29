package com.ashiq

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
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.delay
import okhttp3.Call
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class Ashiq : MainAPI() {
    override var mainUrl = "https://3isko.com"
    override var name = "3ashiq | قصة عشق"
    override val hasMainPage = true
    override var lang = "ar"
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)
    override val hasDownloadSupport = true

    override val mainPage = mainPageOf(
        "$mainUrl/w-hlqat/" to "أحدث الحلقات",
        "$mainUrl/w-srs/" to "مسلسلات تركية",
        "$mainUrl/genre/series-mudablij-121/" to "مسلسلات مدبلجة",
        "$mainUrl/w-mvs/" to "أفلام تركية"
    )

    private data class ServerTarget(
        val label: String,
        val embedUrl: String
    )

    companion object {
        private const val TAG = "3Ashiq"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val M3U8_REGEX = Regex("""https?://[^"'\s<>\\]+\.m3u8[^"'\s<>\\]*""", RegexOption.IGNORE_CASE)
        private val MP4_REGEX = Regex("""https?://[^"'\s<>\\]+\.mp4[^"'\s<>\\]*""", RegexOption.IGNORE_CASE)
        private val FILE_REGEX = Regex("""file\s*:\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val EMBED_LINK_REGEX = Regex("""https?://(?:3ashiq|3isko)\.com/embed/[^"'\s<>\\]+""")
        private val DM_REGEX = Regex("""(?:dailymotion\.com/(?:embed/)?video/|dai\.ly/)([A-Za-z0-9]+)""")
        private val RESOLUTION_REGEX = Regex("""RESOLUTION=(\d+)x(\d+)""")
        private val NAME_REGEX = Regex("""NAME="([^"]+)"""")
        private val SEE_PASS_REGEX = Regex("""see_pass=([^;,\s]+)""")
        private val EPISODE_SERIES_REGEX = Regex("""-(?:season|sezon|seaason)-\d+-episode-.*$""", RegexOption.IGNORE_CASE)
        private val EPISODE_MARK_REGEX = Regex("""-episode-.*$""", RegexOption.IGNORE_CASE)
        private val EPISODE_TITLE_CLEAN_REGEX = Regex("""\s*(?:الحلقة|حلقة)\s*\d+.*$""")
        private val SEARCH_SPLIT_REGEX = Regex("""[^\p{L}\p{N}]+""")
        private val SEARCH_STOP_WORDS = setOf(
            "في", "من", "على", "الى", "إلى", "عن", "مع", "او", "أو", "مسلسل", "فيلم",
            "حلقة", "الحلقة", "مترجم", "مدبلج", "كامل", "the", "and", "for", "with"
        )
        private val UKRCDN_FALLBACK_HOSTS = listOf(
            "s2.ukrcdn.xyz",
            "s3.ukrcdn.xyz",
            "s5.ukrcdn.xyz",
            "s6.ukrcdn.xyz",
            "s7.ukrcdn.xyz"
        )
        private val VIDEO_ID_REGEX = Regex("""VIDEO_ID\s*=\s*["']([^"']+)["']""")
        private val PLAYBACK_G_REGEX = Regex("""playback\?g=([^"'\s]+)""")
        private val HERO_POSTER_REGEX = Regex("""--hero-poster\s*:\s*url\('([^']+)'\)""")
        private val YEAR_REGEX = Regex("""\b(19|20)\d{2}\b""")
        private val EP_NUM_REGEX = Regex("""(?i)(?:episode|episode-|ep-)(\d+)""")
        private val TOKEN_REGEX = Regex("""\b[0-9A-Za-z]+\b""")
        private val IPV4_REGEX = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")

        private const val DOH_CACHE_MS = 10 * 60 * 1000L
        private const val DOH_FAIL_CACHE_MS = 30 * 1000L
        private const val DOH_RACE_TIMEOUT_MS = 4500L
        private const val MEDIA_CONNECT_TIMEOUT_MS = 15_000
        private const val MEDIA_READ_TIMEOUT_MS = 45_000

        // The streams (grzcdn.com, mwdy.club, dailymotion CDNs, ukrcdn) are resolved through
        // Cloudflare DoH first, then the system resolver. On some networks these CDN hosts fail to
        // resolve while the site itself (Cloudflare) works, which shows up in the player as
        // "error 2001" (network connection failed).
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
                        name = "3ashiq-doh"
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
                    Log.i(TAG, "Installed DoH DNS + media timeouts on app.baseClient")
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
        extraHeaders: Map<String, String> = emptyMap(),
        allowRedirects: Boolean = true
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
                    allowRedirects = allowRedirects,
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

    private suspend fun fetchWatchPage(watchUrl: String): Pair<String, String?>? {
        installDohDns()
        var lastError: Exception? = null
        var lastCode = 0
        for (attempt in 0 until 3) {
            try {
                val res = app.get(
                    url = watchUrl,
                    headers = baseHeaders(),
                    referer = "$mainUrl/",
                    timeout = 45
                )
                if (res.code in 200..299) {
                    val cookie = res.cookies["see_pass"]?.takeIf { it.isNotBlank() }
                        ?: SEE_PASS_REGEX.find(res.headers["set-cookie"].orEmpty())?.groupValues?.getOrNull(1)
                    return res.text to cookie
                }
                lastCode = res.code
                if (res.code == 404 || res.code == 410) return null
            } catch (e: Exception) {
                lastError = e
            }
            if (attempt < 2) delay(700L * (attempt + 1))
        }
        Log.e(TAG, "fetchWatchPage failed: $watchUrl code=$lastCode err=${lastError?.message}")
        return null
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val link = selectFirst("a[href]") ?: return null
        val rawHref = link.attr("href").trim().takeIf { it.isNotBlank() } ?: return null
        val href = fixUrl(rawHref)
        val title = link.attr("title").trim().ifBlank {
            selectFirst(".ep-info, .ep-title, h3")?.text()?.trim().orEmpty()
        }.ifBlank {
            selectFirst("img[alt]")?.attr("alt")?.trim().orEmpty()
        }.ifBlank { return null }
        val poster = selectFirst("img")?.let { bestImageSource(it) }?.let { fixUrl(it) }

        return if (href.contains("/watch/tvshows/")) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
            }
        }
    }

    private suspend fun cardsToSearchResponses(cards: List<Element>): List<SearchResponse> {
        val episodeEntries = linkedMapOf<String, Pair<Element, String>>()
        for (card in cards) {
            val link = card.selectFirst("a[href]") ?: continue
            val rawHref = link.attr("href").trim()
            if (rawHref.isBlank()) continue
            val href = fixUrl(rawHref)
            if (!href.contains("/watch/episodes/")) continue
            val key = episodeSeriesPrefix(href) ?: href
            episodeEntries.putIfAbsent(key, card to href)
        }
        val resolvedEntries = episodeEntries.entries.toList().amap { entry ->
            val key = entry.key
            val (card, href) = entry.value
            val prefix = if (key == href) null else key
            key to resolveSeriesFromEpisode(prefix, card, href)
        }.toMap()
        val result = mutableListOf<SearchResponse>()
        val seen = linkedSetOf<String>()
        for (card in cards) {
            val link = card.selectFirst("a[href]") ?: continue
            val rawHref = link.attr("href").trim()
            if (rawHref.isBlank()) continue
            val href = fixUrl(rawHref)
            val item = if (href.contains("/watch/episodes/")) {
                val key = episodeSeriesPrefix(href) ?: href
                resolvedEntries[key]
            } else {
                card.toSearchResponse()
            } ?: continue
            if (seen.add(item.url)) result.add(item)
        }
        return result
    }

    private fun episodeSeriesPrefix(href: String): String? {
        val slug = href.substringAfter("/watch/episodes/", "")
            .substringBefore("/")
            .substringBefore("?")
            .trim()
            .trim('/')
        if (slug.isBlank()) return null
        EPISODE_SERIES_REGEX.find(slug)?.let { match ->
            val prefix = slug.substring(0, match.range.first).trim('-')
            if (prefix.isNotBlank()) return prefix
        }
        EPISODE_MARK_REGEX.find(slug)?.let { match ->
            val prefix = slug.substring(0, match.range.first).trim('-')
            if (prefix.isNotBlank()) return prefix
        }
        return null
    }

    private fun cleanSeriesFallbackTitle(raw: String): String {
        val stripped = EPISODE_TITLE_CLEAN_REGEX.replace(raw.trim(), "")
            .trim()
            .trimEnd('-', '–', '|', ' ')
            .trim()
        return stripped.ifBlank { raw.trim() }
    }

    private suspend fun resolveSeriesFromEpisode(prefix: String?, card: Element, episodeHref: String): SearchResponse? {
        val link = card.selectFirst("a[href]")
        val rawTitle = link?.attr("title")?.trim().orEmpty().ifBlank {
            card.selectFirst(".ep-title, h2, h3")?.text()?.trim().orEmpty()
        }
        var fallbackTitle = cleanSeriesFallbackTitle(rawTitle).ifBlank { "مسلسل" }
        var fallbackPoster = card.selectFirst("img")?.let { bestImageSource(it) }?.let { fixUrl(it) }
        var seriesUrl = if (!prefix.isNullOrBlank()) "$mainUrl/watch/tvshows/$prefix/" else ""
        var html = if (seriesUrl.isNotBlank()) fetchHtml(seriesUrl) else null

        if (html == null && episodeHref.isNotBlank()) {
            val episodeUrl = fixUrl(episodeHref)
            val episodeHtml = fetchHtml(episodeUrl)
            if (episodeHtml != null) {
                val episodeDoc = Jsoup.parse(episodeHtml, episodeUrl)
                val seriesLink = episodeDoc.selectFirst("div.hero-info a[href*=\"/watch/tvshows/\"]")
                    ?: episodeDoc.selectFirst("a[href*=\"/watch/tvshows/\"]:not(.btn-secondary)")
                val seriesHref = seriesLink?.attr("href")?.trim()?.takeIf { it.isNotBlank() }
                if (seriesHref != null) {
                    seriesUrl = fixUrl(seriesHref.substringBefore("#"))
                    fallbackTitle = seriesLink.text().trim().ifBlank { fallbackTitle }
                    episodeDoc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
                        ?.takeIf { it.isNotBlank() }?.let { fallbackPoster = fixUrl(it) }
                    html = fetchHtml(seriesUrl)
                }
            }
        }

        if (html == null) {
            if (seriesUrl.isBlank()) seriesUrl = fixUrl(episodeHref)
            return newTvSeriesSearchResponse(fallbackTitle, seriesUrl, TvType.TvSeries) {
                this.posterUrl = fallbackPoster
            }
        }
        val doc = Jsoup.parse(html, seriesUrl)
        val canonical = doc.selectFirst("link[rel=canonical]")?.attr("href")?.trim()
            ?.takeIf { it.startsWith("http") && it.contains("/watch/tvshows/") }
            ?: doc.selectFirst("meta[property=og:url]")?.attr("content")?.trim()
                ?.takeIf { it.startsWith("http") && it.contains("/watch/tvshows/") }
            ?: seriesUrl
        val finalUrl = fixUrl(canonical)
        val ogTitle = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?.substringBefore(" - قصة عشق")?.trim()?.takeIf { it.isNotBlank() }
        val pageTitle = doc.selectFirst("h1.hero-title")?.text()?.trim()?.takeIf { it.isNotBlank() } ?: ogTitle
        val title = pageTitle?.takeIf { it.isNotBlank() } ?: fallbackTitle
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() }?.let { fixUrl(it) } ?: fallbackPoster
        return newTvSeriesSearchResponse(title, finalUrl, TvType.TvSeries) {
            this.posterUrl = poster
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data else "${request.data}page/$page/"
        val html = fetchHtml(url)
        if (html == null) return newHomePageResponse(request.name, emptyList(), false)
        val doc = Jsoup.parse(html, mainUrl)
        val cards = doc.select("article.ep-card")
        // Group episode cards by series title locally (one card per series, in the order the
        // series first appears) instead of fetching every series page: "أحدث الحلقات" pages
        // contain 28 episodes of a few series, and resolving each one over the network made the
        // home screen take 10-25 seconds. Each grouped card keeps the first (newest) episode URL;
        // load() resolves the canonical series page when the card is opened.
        val episodeGroups = linkedMapOf<String, SearchResponse>()
        val otherCards = mutableListOf<SearchResponse>()
        for (card in cards) {
            val link = card.selectFirst("a[href]") ?: continue
            val rawHref = link.attr("href").trim()
            if (rawHref.isBlank()) continue
            val href = fixUrl(rawHref)
            if (!href.contains("/watch/episodes/")) {
                card.toSearchResponse()?.let { otherCards.add(it) }
                continue
            }
            val rawTitle = link.attr("title").trim().ifBlank {
                card.selectFirst(".ep-info, .ep-title, h2, h3")?.text()?.trim().orEmpty()
            }.ifBlank {
                card.selectFirst("img[alt]")?.attr("alt")?.trim().orEmpty()
            }
            if (rawTitle.isBlank()) continue
            val seriesTitle = cleanSeriesFallbackTitle(rawTitle)
            val key = seriesTitle.lowercase(Locale.US)
            if (episodeGroups.containsKey(key)) continue
            val poster = card.selectFirst("img")?.let { bestImageSource(it) }?.let { fixUrl(it) }
            episodeGroups[key] = newTvSeriesSearchResponse(seriesTitle, href, TvType.TvSeries) {
                this.posterUrl = poster
            }
        }
        val items = ArrayList<SearchResponse>(episodeGroups.size + otherCards.size)
        items.addAll(episodeGroups.values)
        items.addAll(otherCards)
        return newHomePageResponse(request.name, items, items.isNotEmpty())
    }

    private suspend fun fetchSearchCards(query: String): List<Element> {
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val html = fetchHtml("$mainUrl/search/$encoded/") ?: return emptyList()
        return Jsoup.parse(html, mainUrl).select("article.ep-card")
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val direct = fetchSearchCards(q)
        if (direct.isNotEmpty()) return cardsToSearchResponses(direct)
        val tokens = q.lowercase().split(SEARCH_SPLIT_REGEX)
            .filter { it.length >= 3 && it !in SEARCH_STOP_WORDS }
            .distinct()
            .take(3)
        if (tokens.isEmpty()) return emptyList()
        val merged = linkedMapOf<String, Element>()
        for (token in tokens) {
            fetchSearchCards(token).forEach { card ->
                val href = card.selectFirst("a[href]")?.attr("href")?.trim().orEmpty()
                if (href.isNotBlank()) merged.putIfAbsent(fixUrl(href), card)
            }
        }
        return cardsToSearchResponses(merged.values.toList())
    }

    override suspend fun load(url: String): LoadResponse {
        // Home rail cards are grouped by series title and carry their newest episode URL;
        // resolve the canonical series page from that episode when the card is opened.
        var targetUrl = url
        if (url.contains("/watch/episodes/")) {
            val episodeHtml = fetchHtml(url) ?: throw Exception("تعذر تحميل الصفحة: $url")
            val episodeDoc = Jsoup.parse(episodeHtml, url)
            val seriesLink = episodeDoc.selectFirst("div.hero-info a[href*=\"/watch/tvshows/\"]")
                ?: episodeDoc.selectFirst("a[href*=\"/watch/tvshows/\"]:not(.btn-secondary)")
            val seriesHref = seriesLink?.attr("href")?.trim()?.takeIf { it.isNotBlank() }
            if (seriesHref != null) targetUrl = fixUrl(seriesHref.substringBefore("#"))
        }
        val html = fetchHtml(targetUrl) ?: throw Exception("تعذر تحميل الصفحة: $targetUrl")
        val doc = Jsoup.parse(html, mainUrl)
        val ogTitle = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?.substringBefore(" - قصة عشق")?.trim()?.takeIf { it.isNotBlank() }
        val title = doc.selectFirst("h1.hero-title")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: ogTitle
            ?: "بدون عنوان"
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
            ?: HERO_POSTER_REGEX.find(html)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { fixUrl(it) }
            ?: doc.selectFirst(".poster-card img, article img")?.let { bestImageSource(it) }?.let { fixUrl(it) }
        val plot = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
        val genres = doc.select(".categories a").map { it.text().trim() }
            .filter { it.isNotBlank() && !it.contains("جميع") }
        val year = YEAR_REGEX.find(title)?.value?.toIntOrNull()

        if (targetUrl.contains("/watch/tvshows/")) {
            val episodes = doc.select("a.ep-tile[href]")
                .mapNotNull { tile ->
                    val href = fixUrl(tile.attr("href").trim())
                    if (href.isBlank()) return@mapNotNull null
                    val season = tile.attr("data-season").toIntOrNull()
                    val epNum = tile.attr("data-ep-num").toIntOrNull()
                        ?: EP_NUM_REGEX.find(href)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    val epTitle = tile.attr("title").trim().ifBlank { tile.text().trim() }
                    Pair(href, Triple(season, epNum, epTitle))
                }
                .distinctBy { it.first }
                .sortedWith(
                    compareBy<Pair<String, Triple<Int?, Int?, String>>> { it.second.first ?: 1 }
                        .thenBy { it.second.second ?: Int.MAX_VALUE }
                        .thenBy { it.first }
                )
                .map { (href, meta) ->
                    val (season, epNum, epTitle) = meta
                    newEpisode(href) {
                        this.name = epTitle.ifBlank {
                            listOfNotNull(
                                season?.let { "الموسم $it" },
                                epNum?.let { "الحلقة $it" }
                            ).joinToString(" ").ifBlank { "حلقة" }
                        }
                        this.season = season
                        this.episode = epNum
                        this.posterUrl = poster
                    }
                }
            return newTvSeriesLoadResponse(title, targetUrl, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.tags = genres
                this.year = year
            }
        }

        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = genres
            this.year = year
        }
    }

    private fun parseServerTargets(seeHtml: String?): List<ServerTarget> {
        if (seeHtml.isNullOrBlank()) return emptyList()
        val doc = Jsoup.parse(seeHtml, mainUrl)
        val targets = mutableListOf<ServerTarget>()
        val seen = linkedSetOf<String>()
        doc.select("#player_servers .server_nth").forEachIndexed { index, btn ->
            val nume = btn.attr("data-nume").trim()
            val post = btn.attr("data-post").trim()
            val type = btn.attr("data-type").trim().lowercase()
            val label = btn.selectFirst(".server_nth__name")?.text()?.trim()
                ?.takeIf { it.isNotBlank() } ?: "سيرفر ${index + 1}"
            if (nume.isBlank() || post.isBlank()) return@forEachIndexed
            val kind = if (type == "tv" || type == "2") "2" else "1"
            val embedUrl = "$mainUrl/embed/$nume/$post/$kind/"
            if (seen.add(embedUrl)) targets.add(ServerTarget(label, embedUrl))
        }
        val defaultSrc = doc.selectFirst("#iframe_player[data-src]")?.attr("data-src")?.trim().orEmpty()
        if (defaultSrc.startsWith("http") && seen.add(defaultSrc)) {
            targets.add(ServerTarget(targets.firstOrNull()?.label ?: "السيرفر الرئيسي", defaultSrc))
        }
        return targets
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val watchUrl = data.trim()
        if (watchUrl.isBlank()) return false
        installDohDns()
        val watch = fetchWatchPage(watchUrl) ?: return false
        val watchHtml = watch.first
        val seePass = watch.second
        val seeUrl = watchUrl.trimEnd('/') + "/see/"
        val seeHeaders = if (!seePass.isNullOrBlank()) mapOf("Cookie" to "see_pass=$seePass") else emptyMap()
        val seeHtml = fetchHtml(seeUrl, referer = watchUrl, extraHeaders = seeHeaders)

        val targets = linkedMapOf<String, ServerTarget>()
        parseServerTargets(seeHtml).forEach { target -> targets.putIfAbsent(target.embedUrl, target) }

        val fallbackEmbeds = linkedSetOf<String>()
        EMBED_LINK_REGEX.findAll(watchHtml.replace("\\/", "/")).forEach { fallbackEmbeds.add(it.value) }
        if (!seeHtml.isNullOrBlank()) {
            EMBED_LINK_REGEX.findAll(seeHtml.replace("\\/", "/")).forEach { fallbackEmbeds.add(it.value) }
        }
        fallbackEmbeds.forEachIndexed { index, embedUrl ->
            if (!targets.containsKey(embedUrl)) {
                val label = if (targets.isEmpty()) {
                    if (index == 0) "السيرفر الرئيسي" else "سيرفر ${index + 1}"
                } else {
                    "سيرفر إضافي ${index + 1}"
                }
                targets[embedUrl] = ServerTarget(label, embedUrl)
            }
        }
        if (targets.isEmpty()) {
            Log.e(TAG, "No embed urls for $watchUrl")
            return false
        }
        var found = false
        for (target in targets.values) {
            val ok = runCatching {
                processEmbed(target.embedUrl, watchUrl, target.label, callback)
            }.getOrElse { e ->
                Log.e(TAG, "embed error ${target.embedUrl}: ${e.message}")
                false
            }
            if (ok) found = true
        }
        return found
    }

    private suspend fun processEmbed(
        embedUrl: String,
        watchUrl: String,
        serverLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val embedHtml = fetchHtml(embedUrl, referer = watchUrl) ?: return false
        val doc = Jsoup.parse(embedHtml, embedUrl)
        var any = false

        val seenIframes = linkedSetOf<String>()
        doc.select("iframe[src]").forEach { frame ->
            val src = absoluteUrl(embedUrl, frame.attr("src"))
            if (src.startsWith("http") && seenIframes.add(src)) {
                val ok = runCatching { processIframe(src, embedUrl, serverLabel, callback) }.getOrElse { e ->
                    Log.e(TAG, "iframe error $src: ${e.message}")
                    false
                }
                if (ok) any = true
            }
        }

        val dmIds = linkedSetOf<String>()
        doc.select("a.dm-open[href], a[href*=dailymotion]").forEach { a ->
            val href = a.attr("href").trim()
            DM_REGEX.find(href)?.groupValues?.getOrNull(1)?.let { dmIds.add(it) }
        }
        if (dmIds.isEmpty() && seenIframes.isEmpty()) {
            DM_REGEX.findAll(embedHtml.replace("\\/", "/")).forEach { dmIds.add(it.groupValues[1]) }
        }
        for (id in dmIds) {
            val ok = runCatching { extractDailymotion(id, serverLabel, callback) }.getOrElse { e ->
                Log.e(TAG, "dailymotion error $id: ${e.message}")
                false
            }
            if (ok) any = true
        }

        doc.select("video[src], video source[src]").forEach { el ->
            val src = absoluteUrl(embedUrl, el.attr("src"))
            if (src.startsWith("http")) {
                emit(callback, serverLabel, src, referer = embedUrl)
                any = true
            }
        }

        return any
    }

    private suspend fun processIframe(
        src: String,
        embedUrl: String,
        serverLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val host = hostOf(src)
        return when {
            host.contains("ukrcdn") -> extractUkrcdn(src, embedUrl, serverLabel, callback)
            host.contains("miravd") || host.contains("mwdy") || host.contains("grzcdn") ->
                extractMiravd(src, embedUrl, serverLabel, callback)
            host.contains("dailymotion") -> {
                val id = DM_REGEX.find(src)?.groupValues?.getOrNull(1)
                if (id.isNullOrBlank()) false else extractDailymotion(id, serverLabel, callback)
            }
            else -> extractGeneric(src, embedUrl, serverLabel, callback)
        }
    }

    private suspend fun extractUkrcdn(
        iframeUrl: String,
        embedUrl: String,
        serverLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val links = linkedSetOf<String>()
        for (attempt in 0 until 3) {
            val html = fetchHtml(iframeUrl, referer = embedUrl) ?: continue
            val videoId = VIDEO_ID_REGEX.find(html)?.groupValues?.getOrNull(1)
                ?: iframeUrl.substringBefore("?").trimEnd('/').substringAfterLast('/')
            val g = PLAYBACK_G_REGEX.find(html)?.groupValues?.getOrNull(1)
            val apiUrl = "https://ukrcdn.club/api/videos/$videoId/playback" + if (g != null) "?g=$g" else ""
            val body = runCatching {
                app.get(
                    apiUrl,
                    headers = baseHeaders() + mapOf("Accept" to "application/json"),
                    referer = iframeUrl,
                    timeout = 30
                ).text
            }.getOrNull()
            val json = body?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (json != null) {
                json.optString("url").takeIf { it.startsWith("http") }?.let { links.add(it) }
                json.optString("file").takeIf { it.startsWith("http") }?.let { links.add(it) }
                val sources = json.optJSONArray("sources")
                if (sources != null) {
                    for (i in 0 until sources.length()) {
                        val source = sources.optJSONObject(i) ?: continue
                        val url = source.optString("url").ifBlank { source.optString("file") }
                        if (url.startsWith("http")) links.add(url)
                    }
                }
            }
            if (links.isNotEmpty()) break
            if (attempt < 2) delay(500L * (attempt + 1))
        }
        if (links.isEmpty()) return false
        val label = composeServer(serverLabel, "ukrcdn")
        links.forEach { link ->
            val working = resolveUkrcdnLink(link)
            emit(callback, label, working, referer = "https://ukrcdn.club/")
        }
        return true
    }

    private suspend fun resolveUkrcdnLink(url: String): String {
        if (probeUrl(url)) return url
        val host = hostOf(url)
        if (!host.endsWith("ukrcdn.xyz")) return url
        val path = url.substringAfter("://").let { rest ->
            if (rest.contains("/")) "/" + rest.substringAfter("/") else "/"
        }
        for (alt in UKRCDN_FALLBACK_HOSTS) {
            if (alt == host) continue
            val candidate = "https://$alt$path"
            if (probeUrl(candidate)) return candidate
        }
        return url
    }

    private suspend fun probeUrl(url: String): Boolean {
        return runCatching {
            val res = app.get(
                url,
                headers = baseHeaders() + mapOf(
                    "Accept" to "*/*",
                    "Range" to "bytes=0-"
                ),
                referer = "https://ukrcdn.club/",
                allowRedirects = false,
                timeout = 8
            )
            res.code in 200..299
        }.getOrDefault(false)
    }

    private suspend fun extractMiravd(
        iframeUrl: String,
        embedUrl: String,
        serverLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = fetchHtml(iframeUrl, referer = embedUrl) ?: return false
        val links = linkedSetOf<String>()
        val unpacked = unpackDeanEdwards(html)
        if (unpacked != null) {
            FILE_REGEX.findAll(unpacked).forEach { m ->
                val url = unescapeJs(m.groupValues[1]).trim()
                if (url.startsWith("http")) links.add(url)
            }
            M3U8_REGEX.findAll(unpacked).forEach { links.add(it.value) }
            MP4_REGEX.findAll(unpacked).forEach { links.add(it.value) }
        }
        if (links.isEmpty()) {
            val plain = html.replace("\\/", "/")
            M3U8_REGEX.findAll(plain).forEach { links.add(it.value) }
            FILE_REGEX.findAll(plain).forEach { m ->
                val url = unescapeJs(m.groupValues[1]).trim()
                if (url.startsWith("http")) links.add(url)
            }
        }
        if (links.isEmpty()) return false
        val iframeHost = hostOf(iframeUrl).ifBlank { "miravd.com" }
        links.forEach { link ->
            val linkHost = hostOf(link)
            val hostTag = if (iframeHost.contains("mwdy") || linkHost.contains("mwdy")) "mwdy" else "grzcdn"
            emit(callback, composeServer(serverLabel, hostTag), link, referer = "https://$iframeHost/")
        }
        return true
    }

    private suspend fun extractDailymotion(
        videoId: String,
        serverLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val siteEncoded = URLEncoder.encode(mainUrl, "UTF-8")
        val metaUrl = "https://www.dailymotion.com/player/metadata/video/$videoId" +
            "?embedder=$siteEncoded&referrer=$siteEncoded%2F"
        val body = runCatching {
            app.get(
                metaUrl,
                headers = baseHeaders() + mapOf(
                    "Accept" to "application/json",
                    "Referer" to "$mainUrl/"
                ),
                referer = "$mainUrl/",
                timeout = 30
            ).text
        }.getOrNull() ?: return false
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return false
        val qualities = json.optJSONObject("qualities") ?: return false
        val seen = linkedSetOf<String>()
        var found = false
        val dmManifestHeaders = mapOf(
            "Origin" to "https://www.dailymotion.com",
            "Referer" to "https://www.dailymotion.com/",
            "Range" to "bytes=0-"
        )
        val dmPlayHeaders = mapOf(
            "Origin" to "https://www.dailymotion.com",
            "Referer" to "https://www.dailymotion.com/"
        )
        val baseLabel = composeServer(serverLabel, "dailymotion")
        val keys = qualities.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val arr = qualities.optJSONArray(key) ?: continue
            val url = (0 until arr.length())
                .mapNotNull { i -> arr.optJSONObject(i)?.optString("url")?.takeIf { it.startsWith("http") } }
                .firstOrNull() ?: continue
            if (!seen.add(url)) continue
            val keyQuality = if (key.equals("auto", true)) Qualities.Unknown.value else key.toIntOrNull() ?: Qualities.Unknown.value
            val master = runCatching {
                app.get(
                    url,
                    headers = baseHeaders() + dmManifestHeaders,
                    referer = "https://www.dailymotion.com/",
                    timeout = 30
                )
            }.getOrNull()
            val variants = if (master != null && master.code in 200..299) {
                parseHlsVariants(master.text, master.url)
            } else {
                emptyList()
            }
            if (variants.isNotEmpty()) {
                variants.forEach { (variantUrl, height) ->
                    val label = if (height > 0) "$baseLabel · ${height}p" else baseLabel
                    emit(
                        callback,
                        label,
                        variantUrl,
                        referer = "https://www.dailymotion.com/",
                        quality = if (height > 0) height else keyQuality,
                        headers = dmPlayHeaders
                    )
                    found = true
                }
            } else {
                emit(
                    callback,
                    baseLabel,
                    url,
                    referer = "https://www.dailymotion.com/",
                    quality = keyQuality,
                    headers = dmManifestHeaders
                )
                found = true
            }
        }
        return found
    }

    private fun parseHlsVariants(manifest: String, baseUrl: String): List<Pair<String, Int>> {
        val lines = manifest.lines()
        val variants = mutableListOf<Pair<String, Int>>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                var j = i + 1
                while (j < lines.size && (lines[j].isBlank() || lines[j].trim().startsWith("#"))) j++
                if (j < lines.size) {
                    val variantUrl = absoluteUrl(baseUrl, lines[j].trim())
                    val height = RESOLUTION_REGEX.find(line)?.groupValues?.getOrNull(2)?.toIntOrNull()
                        ?: NAME_REGEX.find(line)?.groupValues?.getOrNull(1)?.filter { it.isDigit() }?.toIntOrNull()
                        ?: 0
                    if (variantUrl.startsWith("http")) variants.add(variantUrl to height)
                    i = j
                }
            }
            i++
        }
        return variants
    }

    private suspend fun extractGeneric(
        iframeUrl: String,
        embedUrl: String,
        serverLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = fetchHtml(iframeUrl, referer = embedUrl) ?: return false
        val plain = html.replace("\\/", "/")
        val unpacked = unpackDeanEdwards(html)
        val links = linkedSetOf<String>()
        for (src in listOfNotNull(plain, unpacked)) {
            FILE_REGEX.findAll(src).forEach { m ->
                val url = unescapeJs(m.groupValues[1]).trim()
                if (url.startsWith("http") && (url.contains(".m3u8", true) || url.contains(".mp4", true))) {
                    links.add(url)
                }
            }
            M3U8_REGEX.findAll(src).forEach { links.add(it.value) }
            if (links.isEmpty()) MP4_REGEX.findAll(src).forEach { links.add(it.value) }
        }
        if (links.isEmpty()) return false
        val host = hostOf(iframeUrl).ifBlank { "external" }
        val label = composeServer(serverLabel, host)
        links.take(6).forEach { link ->
            emit(callback, label, link, referer = "https://$host/")
        }
        return true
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

    private fun composeServer(serverLabel: String, hostLabel: String): String {
        val server = serverLabel.trim()
        val host = hostLabel.trim()
        if (server.isBlank()) return host
        if (host.isBlank() || server.contains(host, ignoreCase = true)) return server
        return "$server · $host"
    }

    private suspend fun emit(
        callback: (ExtractorLink) -> Unit,
        server: String,
        url: String,
        referer: String? = null,
        quality: Int = Qualities.Unknown.value,
        headers: Map<String, String> = emptyMap()
    ) {
        val cleanUrl = url.trim()
        if (cleanUrl.isBlank()) return
        val badge = linkBadge(cleanUrl)
        val isDownloadLink = listOfNotNull(cleanUrl, referer).any { value ->
            value.lowercase().filter { it.isLetterOrDigit() }.contains("videodownload")
        }
        val mode = if (isDownloadLink) "Download" else "Watch"
        val isM3u8 = badge == "M3U8 / HLS" && !isDownloadLink
        val finalHeaders = mutableMapOf("User-Agent" to UA)
        if (!referer.isNullOrBlank()) finalHeaders["Referer"] = referer
        finalHeaders.putAll(headers)
        // link.source must equal this provider's name so CS3IPlayer's getApiFromNameNull(link.source)
        // finds us and calls getVideoInterceptor() (DoH DNS + OkHttpDataSource with longer timeouts).
        // The visible server label stays in link.name.
        val providerName = name
        callback(newExtractorLink(
            source = providerName,
            name = "$server · [$mode] [$badge]",
            url = cleanUrl,
            type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        ) {
            this.referer = referer ?: ""
            this.quality = quality
            this.headers = finalHeaders
        })
    }

    private fun linkBadge(url: String): String {
        val clean = url.substringBefore("?").lowercase()
        return when {
            clean.contains(".m3u8") -> "M3U8 / HLS"
            clean.endsWith(".mp4") -> "MP4"
            clean.endsWith(".mkv") -> "MKV"
            clean.endsWith(".webm") -> "WEBM"
            clean.endsWith(".mov") -> "MOV"
            else -> if (url.contains("m3u8", true)) "M3U8 / HLS" else "VIDEO"
        }
    }

    private fun hostOf(url: String): String {
        return runCatching { URI(url).host?.lowercase().orEmpty() }.getOrDefault("")
    }

    private fun absoluteUrl(base: String, url: String): String {
        val clean = url.trim()
        if (clean.startsWith("http://") || clean.startsWith("https://")) return clean
        if (clean.isBlank()) return clean
        return runCatching { URI(base).resolve(clean).toString() }.getOrDefault(clean)
    }

    private fun bestImageSource(img: Element): String? {
        val srcset = img.attr("srcset").trim()
        if (srcset.isNotBlank()) {
            val best = srcset.split(",").mapNotNull { part ->
                val bits = part.trim().split(Regex("""\s+"""))
                val url = bits.getOrNull(0)?.trim().orEmpty()
                if (url.isBlank()) return@mapNotNull null
                val descriptor = bits.getOrNull(1)?.trim()?.lowercase().orEmpty()
                val weight = when {
                    descriptor.endsWith("w") -> descriptor.dropLast(1).toIntOrNull() ?: 0
                    descriptor.endsWith("x") -> ((descriptor.dropLast(1).toDoubleOrNull() ?: 0.0) * 1000).toInt()
                    else -> 0
                }
                url to weight
            }.maxByOrNull { it.second }?.first
            if (!best.isNullOrBlank()) return best
        }
        return img.attr("data-src").ifBlank { img.attr("data-lazy-src") }.ifBlank { img.attr("src") }
            .trim().takeIf { it.isNotBlank() }
    }
}
