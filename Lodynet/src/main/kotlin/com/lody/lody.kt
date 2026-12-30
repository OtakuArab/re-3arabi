package com.lagradost.cloudstream3.plugins

import android.util.Base64
import android.util.Log
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lody.LodyExtractors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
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

class LodyNet : MainAPI() {
    override var mainUrl = "https://lodynet.top"
    override var name = "LodyNet"
    override val hasMainPage = true
    override var lang = "ar"
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.AsianDrama
    )

    private val searchApi = "$mainUrl/wp-content/themes/Lodynet2020/Api/RequestSearch.php"
    private val themeBase = "$mainUrl/wp-content/themes/Lodynet2020"

    companion object {
        private const val TAG = "LodyNet"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private const val DOH_CACHE_MS = 6 * 60 * 60 * 1000L
        private const val DOH_FAIL_CACHE_MS = 30_000L
        private const val DOH_RACE_TIMEOUT_MS = 4500L
        private const val MEDIA_CONNECT_TIMEOUT_MS = 15_000
        private const val MEDIA_READ_TIMEOUT_MS = 45_000

        private val IPV4_REGEX = Regex("""^(\d{1,3}\.){3}\d{1,3}$""")

        // Cloudflare DoH bootstrap IPs (cloudflare-dns.com) followed by Google DoH.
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
                                else parseDohIps(response.body?.string().orEmpty())
                            }
                            if (parsed.isNotEmpty() && winner.compareAndSet(null, parsed)) done.countDown()
                        } catch (_: Throwable) {
                        }
                    }.apply {
                        isDaemon = true
                        name = "lody-doh"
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
                    resolved = raceDoh(googleUrls, googleDohIps)
                }
            } catch (e: Exception) {
                Log.d(TAG, "DoH failed for $lower: ${e.message}")
            }
            if (dohCache.size > 800) dohCache.clear()
            if (dohFailCache.size > 800) dohFailCache.clear()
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

    // Idempotent: installs DoH-first DNS + generous media timeouts on app.baseClient.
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

    private fun normalizeUrl(raw: String?, base: String = mainUrl): String {
        if (raw.isNullOrBlank()) return ""
        var s = raw.trim()
            .replace("\\/", "/")
            .replace("&amp;", "&")
            .replace("https://lodynet.watch", "https://lodynet.top")
            .replace("http://lodynet.watch", "https://lodynet.top")
            .replace("//lodynet.watch", "//lodynet.top")
        if (s.startsWith("//")) s = "https:$s"
        return fixUrl(s)
    }

    private suspend fun fetchText(
        url: String,
        referer: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        timeout: Long = 35
    ): String? {
        installDohDns()
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = UA
        headers["Accept-Language"] = "ar,en;q=0.9"
        headers["Accept"] = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        headers.putAll(extraHeaders)
        var lastError: Exception? = null
        for (attempt in 0 until 2) {
            try {
                val res = app.get(url = url, headers = headers, referer = referer, timeout = timeout)
                if (res.code in 200..299) return res.text
                if (res.code == 404 || res.code == 410) return null
                lastError = Exception("HTTP ${res.code}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
            if (attempt == 0) delay(500)
        }
        Log.d(TAG, "fetchText failed: $url (${lastError?.message})")
        return null
    }

    private fun decodeBase64(input: String): String {
        if (input.isBlank()) return ""
        return try {
            val decodedBytes = Base64.decode(input.trim(), Base64.DEFAULT)
            String(decodedBytes, Charsets.UTF_8)
        } catch (e: Exception) {
            ""
        }
    }

    private fun Element.getPosterUrl(): String? {
        val dataSrc = this.attr("data-src").trim()
        if (dataSrc.isNotBlank()) return dataSrc
        val src = this.attr("src").trim()
        if (src.isNotBlank() && !src.startsWith("data:")) return src
        val style = this.attr("style") ?: ""
        return Regex("""url\s*\(\s*['"]?([^'")]*)['"]?\s*\)""").find(style)?.groupValues?.get(1)
    }

    private fun Element?.posterOrNull(): String? = this?.getPosterUrl()?.let { normalizeUrl(it) }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList())
        installDohDns()
        val html = fetchText(mainUrl, referer = "$mainUrl/") ?: return newHomePageResponse(emptyList())
        val doc = Jsoup.parse(html, mainUrl)
        val homePageList = ArrayList<HomePageList>()

        doc.select(".IndexNewlyField").forEach { container ->
            val title = container.select(".IndexFieldTitle a").text().trim().ifBlank { "أحدث الإضافات" }
            val movies = container.select(".ItemNewlyField, .ItemNewly").mapNotNull { item ->
                val aTag = item.selectFirst("a[href]") ?: return@mapNotNull null
                val name = item.select(".NewlyTitle").text().trim().ifBlank { aTag.attr("title").trim() }
                if (name.isBlank()) return@mapNotNull null
                val link = normalizeUrl(aTag.attr("href"))
                val poster = item.selectFirst(".NewlyCover")?.posterOrNull()
                    ?: item.selectFirst("img")?.let { img ->
                        normalizeUrl(img.attr("data-src").ifBlank { img.attr("src") })
                    }
                newMovieSearchResponse(name, link, TvType.Movie) {
                    this.posterUrl = poster
                }
            }
            if (movies.isNotEmpty()) {
                homePageList.add(HomePageList(title, movies))
            }
        }

        val pinnedMovies = doc.select("#IndexPinned .ItemPinnedField").mapNotNull { item ->
            val aTag = item.selectFirst("a[href]") ?: return@mapNotNull null
            val name = item.select(".NewlyTitle").text().trim().ifBlank { aTag.attr("title").trim() }
            if (name.isBlank()) return@mapNotNull null
            val link = normalizeUrl(aTag.attr("href"))
            val poster = item.selectFirst(".NewlyCover")?.posterOrNull()
            newMovieSearchResponse(name, link, TvType.Movie) {
                this.posterUrl = poster
            }
        }

        if (pinnedMovies.isNotEmpty()) {
            homePageList.add(0, HomePageList("مثبتات", pinnedMovies))
        }

        return newHomePageResponse(homePageList)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        installDohDns()
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        val url = "$searchApi?value=$encodedQuery"
        val response = fetchText(url, referer = "$mainUrl/") ?: return emptyList()

        return try {
            val jsonList = tryParseJson<List<Any>>(response)
            if (jsonList == null || jsonList.size < 2) return emptyList()

            val rawResults = jsonList[1]
            val mapper = com.fasterxml.jackson.databind.ObjectMapper()
            val jsonString = mapper.writeValueAsString(rawResults)
            val results = parseJson<List<SearchResultJson>>(jsonString)

            results.mapNotNull { item ->
                val fullLink = normalizeUrl(item.url)
                if (fullLink.isBlank()) return@mapNotNull null
                val poster = normalizeUrl(item.cover.orEmpty())
                val category = item.category.orEmpty()
                val isMovie = category.contains("فيلم") || category.contains("movie", true) ||
                    category.contains("أفلام") || category.contains("افلام")
                val type = if (isMovie) TvType.Movie else TvType.TvSeries
                if (isMovie) {
                    newMovieSearchResponse(item.title.orEmpty(), fullLink, type) {
                        this.posterUrl = poster
                    }
                } else {
                    newTvSeriesSearchResponse(item.title.orEmpty(), fullLink, type) {
                        this.posterUrl = poster
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse {
        installDohDns()
        val pageUrl = normalizeUrl(url)
        var doc = Jsoup.parse(fetchText(pageUrl, referer = "$mainUrl/") ?: "", pageUrl)

        val isCategoryPage = doc.select("#ListEpisodes").isEmpty() && doc.select("#AreaNewly .ItemNewly a").isNotEmpty()
        if (isCategoryPage) {
            val firstEpLink = doc.select("#AreaNewly .ItemNewly a").firstOrNull()?.attr("href")
            if (!firstEpLink.isNullOrBlank()) {
                val newDoc = Jsoup.parse(fetchText(normalizeUrl(firstEpLink), referer = pageUrl) ?: "", pageUrl)
                if (newDoc.select("#ListEpisodes").isNotEmpty() || newDoc.select("#AreaWetch").isNotEmpty()) {
                    doc = newDoc
                }
            }
        }

        var title = doc.select("h1#PrimaryTitle").text().trim().ifBlank { doc.title().trim() }
        val episodeTitleRegex = Regex("""\s*[-]*\s*(\d+|\d+\s*|)\s*(الحلقة|حلقة)\s*\d+.*""")
        title = title.replace(episodeTitleRegex, "").trim()

        val description = doc.select("#ContentDetails p").joinToString("\n") { it.text().trim() }.trim()
        val poster = doc.selectFirst("#CoverSingle")?.posterOrNull()
            ?: doc.selectFirst(".ItemNewly .NewlyCover")?.posterOrNull()
            ?: ""

        val ribbonTags = doc.select(".NewlyRibbon").map { it.text().trim() }
        val categoryTags = doc.select("#ListCategories li a").map { it.text().trim() }
        val tags = (categoryTags + ribbonTags).filter { it.isNotBlank() }.distinct()

        val year = doc.select("#DateDetails").attr("content").take(4).toIntOrNull()
        val episodes = ArrayList<Episode>()
        val sliderElements = doc.select("#ListEpisodes .ItemEpisode, #ListEpisodes .CurrentEpisode")

        val recommendations = doc.select("#RelatedNewly .ItemNewly").mapNotNull {
            val a = it.selectFirst("a[href]") ?: return@mapNotNull null
            val recName = it.select(".NewlyTitle").text().trim().ifBlank { a.attr("title").trim() }
            if (recName.isBlank()) return@mapNotNull null
            val recLink = normalizeUrl(a.attr("href"))
            val recPoster = it.selectFirst(".NewlyCover")?.posterOrNull()
            if (recLink.contains("-film", true) || recLink.contains("فيلم")) {
                newMovieSearchResponse(recName, recLink, TvType.Movie) { this.posterUrl = recPoster }
            } else {
                newTvSeriesSearchResponse(recName, recLink, TvType.TvSeries) { this.posterUrl = recPoster }
            }
        }

        if (sliderElements.isNotEmpty()) {
            sliderElements.forEach { element ->
                val epLink = normalizeUrl(element.attr("href"), pageUrl)
                if (epLink.isBlank()) return@forEach
                val epName = element.text().trim()
                val epNum = element.attr("id").replace("Ep", "").toIntOrNull()
                    ?: Regex("(\\d+)").find(epName)?.groupValues?.get(1)?.toIntOrNull()
                episodes.add(newEpisode(epLink) {
                    this.name = epName
                    this.episode = epNum
                    this.posterUrl = poster
                })
            }

            return newTvSeriesLoadResponse(title, pageUrl, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = description
                this.year = year
                this.tags = tags
                this.recommendations = recommendations
            }
        } else {
            return newMovieLoadResponse(title, pageUrl, TvType.Movie, pageUrl) {
                this.posterUrl = poster
                this.plot = description
                this.year = year
                this.tags = tags
                this.recommendations = recommendations
            }
        }
    }

    private fun extractJsonArrayAfter(text: String, key: String): String? {
        val keyIdx = text.indexOf(key)
        if (keyIdx < 0) return null
        val start = text.indexOf('[', keyIdx + key.length)
        if (start < 0) return null
        var depth = 0
        var inString = false
        var quote = '"'
        var escape = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                if (escape) {
                    escape = false
                } else if (c == '\\') {
                    escape = true
                } else if (c == quote) {
                    inString = false
                }
                continue
            }
            when (c) {
                '"', '\'' -> {
                    inString = true
                    quote = c
                }
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) return text.substring(start, i + 1)
                }
            }
        }
        return null
    }

    private fun parseServers(pageHtml: String): List<ServerJson> {
        val out = ArrayList<ServerJson>()
        val matchResult = Regex("""ServersWatch\s*:""").find(pageHtml)
        val scriptText = matchResult?.let { m ->
            val idx = m.range.first
            val arrStart = pageHtml.indexOf('[', idx)
            if (arrStart >= 0) extractJsonArrayAfter(pageHtml.substring(idx), "ServersWatch") else null
        }
        if (!scriptText.isNullOrBlank()) {
            runCatching {
                val arr = JSONArray(scriptText)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    out.add(
                        ServerJson(
                            name = obj.optString("Name").takeIf { it.isNotBlank() },
                            embed = obj.optString("Embed").takeIf { it.isNotBlank() },
                            id = if (obj.has("Id")) obj.optInt("Id") else null,
                            encrypted = obj.optBoolean("Encrypted", false)
                        )
                    )
                }
            }
        }
        if (out.isEmpty()) {
            val doc = Jsoup.parse(pageHtml)
            doc.select("#AllServerWatch button").forEach { btn ->
                val serverId = Regex("""SwitchServer\(this,\s*(\d+)""")
                    .find(btn.attr("onclick"))?.groupValues?.get(1)?.toIntOrNull()
                if (serverId != null) {
                    out.add(ServerJson(btn.text().trim(), "", serverId, true))
                }
            }
        }
        return out
    }

    private fun appendQueryToken(url: String, token: String): String {
        val t = token.trim()
        if (t.isEmpty()) return url
        return when {
            url.contains("?") -> url + (if (t.startsWith("?")) "&" + t.substring(1) else if (t.startsWith("&")) t else "&$t")
            t.startsWith("?") -> url + t
            t.startsWith("&") -> url + "?" + t.substring(1)
            else -> "$url?$t"
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        installDohDns()
        val pageUrl = normalizeUrl(data)
        val pageHtml = fetchText(pageUrl, referer = "$mainUrl/") ?: return false
        val doc = Jsoup.parse(pageHtml, pageUrl)
        val currentBaseUrl = runCatching {
            val uri = URI(pageUrl)
            "${uri.scheme}://${uri.host}"
        }.getOrDefault(mainUrl)

        val dynamicEmbedApi = "$currentBaseUrl/wp-content/themes/Lodynet2020/Api/RequestServerEmbed.php"

        val tokenVidlo = Regex(""""TokenVidlo"\s*:\s*"([^"]*)"""").find(pageHtml)?.groupValues?.get(1).orEmpty()
        val tokenPlus1 = Regex(""""TokenPlus1"\s*:\s*"([^"]*)"""").find(pageHtml)?.groupValues?.get(1).orEmpty()

        val postId = Regex("""SeoData\.Id\s*=\s*(\d+)""").find(pageHtml)?.groupValues?.get(1)
            ?: Regex(""""ID"\s*:\s*(\d+)""").find(pageHtml)?.groupValues?.get(1)

        val serversList = parseServers(pageHtml)
        if (serversList.isEmpty()) {
            Log.d(TAG, "No playback servers on $pageUrl")
            return false
        }

        var emittedAny = false
        val counter = java.util.concurrent.atomic.AtomicInteger(0)
        val countingCallback: (ExtractorLink) -> Unit = { link ->
            counter.incrementAndGet()
            emittedAny = true
            callback(link)
        }

        serversList.forEach { server: ServerJson ->
            withTimeoutOrNull(45_000L) {
                try {
                    var embedUrl = ""

                    if (!server.embed.isNullOrBlank()) {
                        embedUrl = decodeBase64(server.embed)
                    } else if (server.encrypted == true && server.id != null && postId != null) {
                        val apiResponse = app.post(
                            dynamicEmbedApi,
                            data = mapOf(
                                "PostID" to postId,
                                "ServerID" to server.id.toString()
                            ),
                            headers = mapOf(
                                "X-Requested-With" to "XMLHttpRequest",
                                "Referer" to pageUrl,
                                "Origin" to currentBaseUrl,
                                "Accept" to "*/*",
                                "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8"
                            )
                        ).text
                        embedUrl = apiResponse.trim().replace("\"", "").replace("\\/", "/")
                    }

                    embedUrl = embedUrl.trim().replace("\\/", "/").replace("&amp;", "&")
                    if (embedUrl.startsWith("//")) embedUrl = "https:$embedUrl"
                    if (!embedUrl.startsWith("http")) return@withTimeoutOrNull

                    // Some servers need a dynamic token appended by server id (see SwitchServer in theme JS).
                    when (server.id) {
                        73 -> if (tokenPlus1.isNotBlank()) embedUrl = appendQueryToken(embedUrl, tokenPlus1)
                        116413 -> if (tokenVidlo.isNotBlank()) embedUrl = appendQueryToken(embedUrl, tokenVidlo)
                    }
                    if (embedUrl.contains("vidlo.us", true) && tokenVidlo.isNotBlank() && !embedUrl.contains("st=")) {
                        embedUrl = appendQueryToken(embedUrl, tokenVidlo)
                    }

                    if (embedUrl.contains("lodynet") && embedUrl.contains("/embed")) {
                        val embedDoc = runCatching {
                            Jsoup.parse(fetchText(embedUrl, referer = pageUrl) ?: "", embedUrl)
                        }.getOrNull()
                        val realSource = embedDoc?.selectFirst("iframe")?.attr("src").orEmpty()
                        if (realSource.isNotBlank()) {
                            embedUrl = normalizeUrl(realSource, embedUrl)
                        }
                    }

                    val before = counter.get()
                    val serverName = server.name ?: "سيرفر"

                    // 1) Built-in extractors (VidLo/MegaMax/Vinovo/Uqload/Vidmoly/StreamTape/Larhu + universal set)
                    val localOk = runCatching {
                        LodyExtractors.extract(
                            url = embedUrl,
                            referer = pageUrl,
                            serverName = serverName,
                            tokenVidlo = tokenVidlo,
                            tokenPlus1 = tokenPlus1,
                            subtitleCallback = subtitleCallback,
                            callback = countingCallback
                        )
                    }.getOrDefault(false)

                    // 2) CloudStream built-in extractors fallback
                    if (!localOk && counter.get() == before) {
                        runCatching {
                            loadExtractor(embedUrl, pageUrl, subtitleCallback, countingCallback)
                        }
                    }

                    // Some players expose an iframe inside the embed page; try one hop if still empty.
                    if (counter.get() == before) {
                        val html = fetchText(embedUrl, referer = pageUrl, timeout = 20)
                        val iframe = html?.let { Jsoup.parse(it, embedUrl).selectFirst("iframe[src]")?.attr("src") }.orEmpty()
                        if (iframe.isNotBlank() && iframe.startsWith("http")) {
                            LodyExtractors.extract(
                                url = iframe,
                                referer = embedUrl,
                                serverName = serverName,
                                tokenVidlo = tokenVidlo,
                                tokenPlus1 = tokenPlus1,
                                subtitleCallback = subtitleCallback,
                                callback = countingCallback
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.d(TAG, "server ${server.name} failed: ${e.message}")
                }
            }
        }

        return emittedAny
    }

    data class SearchResultJson(
        @JsonProperty("Title") val title: String?,
        @JsonProperty("Url") val url: String,
        @JsonProperty("Category") val category: String?,
        @JsonProperty("Cover") val cover: String?
    )

    data class ServerJson(
        @JsonProperty("Name") val name: String?,
        @JsonProperty("Embed") val embed: String?,
        @JsonProperty("Id") val id: Int?,
        @JsonProperty("Encrypted") val encrypted: Boolean?
    )
}
