package com.kisskh

import android.util.Base64
import android.util.Log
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
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.net.InetAddress
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class KissKH : MainAPI() {
    // kisskh.co redirects/talks to the same backend as kisskh.id; both hosts are NXDOMAIN on many
    // ISPs, so every request (API, media, subtitles, third-party embeds) goes through DoH DNS.
    override var mainUrl = SITE_URL
    override var name = "KissKH"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes =
        setOf(TvType.Anime, TvType.AnimeMovie, TvType.Movie, TvType.TvSeries)
    override val hasDownloadSupport = true

    override val mainPage = mainPageOf(
        "last" to "أحدث الحلقات",
        "most1" to "الأكثر مشاهدة",
        "most2" to "الأكثر مشاهدة 2",
        "anime" to "أنمي",
        "search" to "الأكثر بحثاً",
        "show" to "عروض مختارة",
        "upcoming" to "قادم قريباً"
    )

    private data class EpisodePayload(
        val video: String = "",
        val videoTmp: String = "",
        val thirdParty: String = "",
        val type: Int = 0,
        val dataSaver: String = ""
    )

    private data class SubEntry(
        val src: String,
        val label: String,
        val land: String
    )

    private data class EpInfo(
        val id: Long,
        val number: Double,
        val subs: Int
    )

    private data class SubCryptoKey(
        val key: ByteArray,
        val iv: ByteArray
    )

    // epId -> (savedAt, payload), cached for 10 minutes (only parsed, non-empty payloads).
    private val videoCache = ConcurrentHashMap<Long, Pair<Long, EpisodePayload>>()
    // epId -> (savedAt, subtitles), cached for 10 minutes (empty lists are cached too).
    private val subsCache = ConcurrentHashMap<Long, Pair<Long, List<SubEntry>>>()

    // ---------------------------------------------------------------------
    // DoH DNS: DoH-first for every host (kisskh.co, kisskh.id, hls*.cdnvideo11.shop,
    // sub.cdnvideo11.shop, r2.cloudflarestorage.com, dood.yt, awish.pro, dwish.pro, sbasian.pro...).
    // On the phone's network the system resolver returns NXDOMAIN for kisskh.co, dood.yt and
    // workers.dev while Cloudflare's DoH answers immediately. If DoH fails, non-blocked hosts fall
    // back to the system resolver; known-blocked hosts fail fast with UnknownHostException.
    // ---------------------------------------------------------------------
    // Cloudflare's DoH endpoint is reachable through several anycast IPs. Some ISPs blackhole a
    // subset of them, so every DoH query races the IPs in parallel and takes the first answer
    // (otherwise one dead IP would add its full timeout to every new media host lookup).
    private val dohBootstrapIps = listOf(
        "104.18.54.45", "104.18.50.34", "104.16.0.1", "104.21.0.1",
        "1.1.1.1", "1.0.0.1", "104.16.248.249", "104.16.249.249"
    )
    private val googleDohIps = listOf("8.8.8.8", "8.8.4.4")
    private val dohIpClients = ConcurrentHashMap<String, OkHttpClient>()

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
    private val dohCache = ConcurrentHashMap<String, Pair<List<InetAddress>, Long>>()
    private val dohFailCache = ConcurrentHashMap<String, Long>()

    private fun isKnownBlockedHost(lower: String): Boolean {
        return lower == "workers.dev" || lower.endsWith(".workers.dev") ||
            lower == "dood.yt" || lower.endsWith(".dood.yt") ||
            lower == "kisskh.co" || lower.endsWith(".kisskh.co") ||
            lower == "kisskh.id" || lower.endsWith(".kisskh.id")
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
        val winner = java.util.concurrent.atomic.AtomicReference<List<InetAddress>?>(null)
        val done = java.util.concurrent.CountDownLatch(1)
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
                    name = "kisskh-doh"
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
            val lower = hostname.trim().lowercase(Locale.US).trimEnd('.')
            val resolved = dohLookup(lower)
            if (resolved.isNotEmpty()) return resolved
            if (!isKnownBlockedHost(lower)) {
                val system = runCatching { Dns.SYSTEM.lookup(hostname) }.getOrNull()
                if (!system.isNullOrEmpty()) return system
            }
            throw UnknownHostException("Unable to resolve $hostname")
        }
    }

    // Idempotent: checks identity every time so the DNS/timeouts are re-installed if CloudStream
    // rebuilt app.baseClient after loadLinks / plugin reload. Media segments are large (a 10s HLS
    // chunk is ~1.2 MB) and the CDN is slow, so use generous connect/read timeouts for the player.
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

    // CS3IPlayer builds its player client as app.baseClient.newBuilder().addInterceptor(this).build()
    // right after calling getVideoInterceptor(), so app.baseClient already carries dohDns (installed
    // above). Returning an interceptor makes CS3IPlayer use OkHttpDataSource instead of
    // CronetDataSource (which uses the system resolver only). Letting chain.proceed() perform the
    // request keeps ExoPlayer's Call cancellation, Range handling and HTTP connection reuse intact;
    // proxying through a second OkHttpClient made seeks hang because the old segment download kept
    // running after ExoPlayer cancelled the call. Link source must equal this provider's name for
    // CS3IPlayer's getApiFromNameNull(link.source) lookup to find us.
    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor {
        installDohDns()
        return Interceptor { chain ->
            val request = chain.request()
            val kind = subtitleCryptoKind(request.url)
            if (kind != null) {
                return@Interceptor interceptEncryptedSubtitle(chain, request, kind)
            }
            chain.proceed(request)
        }
    }

    // ---------------------------------------------------------------------
    // KissKH subtitle files: newer uploads are AES-128-CBC encrypted line by line inside an SRT
    // skeleton (.srt.txt -> key "txt", .srt.txt1 -> key "txt1", any other non-.srt -> "other").
    // The site decrypts each text line in the browser; ExoPlayer never sees plain text, so the
    // player interceptor fetches, decrypts and returns a plain SubRip document for the same URL.
    // ---------------------------------------------------------------------
    private fun subtitleCryptoKind(url: HttpUrl): String? {
        val last = url.pathSegments.lastOrNull().orEmpty().lowercase(Locale.US)
        val ext = last.substringAfterLast('.', "")
        return when (ext) {
            "txt" -> "txt"
            "txt1" -> "txt1"
            else -> if (last.contains(".srt.") && ext != "srt") "other" else null
        }
    }

    private fun interceptEncryptedSubtitle(
        chain: Interceptor.Chain,
        request: Request,
        kind: String
    ): okhttp3.Response {
        val response = chain.proceed(request)
        if (!response.isSuccessful) return response
        val text = response.body.string()
        if (text.isNullOrEmpty()) {
            return response.newBuilder()
                .body(ByteArray(0).toResponseBody(SubRipMediaType))
                .build()
        }
        val decrypted = runCatching { decryptSubtitleText(text, kind) }
            .onFailure { Log.d(TAG, "subtitle decrypt failed (${request.url.host}): ${it.message}") }
            .getOrDefault(text)
        return response.newBuilder()
            .body(decrypted.toByteArray(Charsets.UTF_8).toResponseBody(SubRipMediaType))
            .removeHeader("Content-Length")
            .removeHeader("Content-Encoding")
            .removeHeader("Transfer-Encoding")
            .header("Content-Type", "application/x-subrip; charset=utf-8")
            .build()
    }

    private fun cryptoKeyFor(kind: String): SubCryptoKey {
        return when (kind) {
            "txt" -> SubCryptoKey(
                "8056483646328763".toByteArray(Charsets.UTF_8),
                "6852612370185273".toByteArray(Charsets.UTF_8)
            )
            "txt1" -> SubCryptoKey(
                "AmSmZVcH93UQUezi".toByteArray(Charsets.UTF_8),
                "ReBKWW8cqdjPEnF6".toByteArray(Charsets.UTF_8)
            )
            else -> SubCryptoKey(
                "sWODXX04QRTkHdlZ".toByteArray(Charsets.UTF_8),
                "8pwhapJeC4hrS9hO".toByteArray(Charsets.UTF_8)
            )
        }
    }

    private fun decryptSubtitleText(text: String, kind: String): String {
        val cryptoKey = cryptoKeyFor(kind)
        val lines = text.removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .split('\n')
        val out = StringBuilder(text.length)
        lines.forEachIndexed { index, line ->
            if (index > 0) out.append('\n')
            out.append(decryptSubtitleLine(line, cryptoKey))
        }
        return out.toString()
    }

    private fun decryptSubtitleLine(line: String, cryptoKey: SubCryptoKey): String {
        val t = line.trim()
        if (t.isEmpty() || t.contains("-->") || t.all { it.isDigit() }) return line
        if (t.length % 4 != 0 || !BASE64_REGEX.matches(t)) return line
        val cipherText = runCatching { Base64.decode(t, Base64.DEFAULT) }.getOrNull() ?: return line
        if (cipherText.isEmpty() || cipherText.size % 16 != 0) return line
        val plain = runCatching {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(cryptoKey.key, "AES"),
                IvParameterSpec(cryptoKey.iv)
            )
            cipher.doFinal(cipherText)
        }.getOrNull() ?: return line
        val decoded = String(plain, Charsets.UTF_8)
        return if (decoded.contains('\uFFFD')) line else decoded
    }

    // ---------------------------------------------------------------------
    // API
    // ---------------------------------------------------------------------
    private suspend fun apiGet(path: String): String? {
        installDohDns()
        val cleanPath = path.trimStart('/')
        for (base in API_BASES) {
            val url = base + cleanPath
            for (attempt in 0 until API_ATTEMPTS) {
                val res = try {
                    app.get(url, headers = apiHeaders(), timeout = 20)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.d(TAG, "API request failed ($url): ${e.message}")
                    if (attempt < API_ATTEMPTS - 1) {
                        delay(700L * (attempt + 1))
                        continue
                    }
                    break
                }
                val code = res.code
                val text = res.text
                if (code in 200..299 && looksLikeJson(text)) return text
                if (code == 429 || code == 503) {
                    Log.d(TAG, "API rate limited ($code) on $url (attempt ${attempt + 1})")
                    if (attempt < API_ATTEMPTS - 1) {
                        delay(1800L + attempt * 300L)
                        continue
                    }
                    break
                }
                if (code == 404) return null
                Log.d(TAG, "API HTTP $code on $url")
                break
            }
        }
        return null
    }

    private fun apiHeaders(): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept" to "application/json, text/plain, */*",
        "Accept-Language" to "en-US,en;q=0.9",
        "Referer" to "$SITE_URL/",
        "Origin" to SITE_URL
    )

    private fun looksLikeJson(text: String): Boolean {
        val trimmed = text.trimStart()
        return trimmed.startsWith("{") || trimmed.startsWith("[")
    }

    private fun makeKey(episodeId: Long, guid: String): String {
        val parts = arrayListOf(
            "", episodeId.toString(), "", KKEY_SALT, APP_VERSION, guid, PLATFORM_VERSION,
            APP_NAME, APP_NAME, APP_NAME, APP_NAME, APP_NAME, APP_NAME, "00", ""
        )
        val hash = jsHash(parts.joinToString("|"))
        parts.add(1, hash)
        val raw = parts.joinToString("|")
        val pad = 16 - raw.length % 16
        val plain = raw + pad.toChar().toString().repeat(pad)
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(KKEY_KEY, "AES"),
            IvParameterSpec(KKEY_IV)
        )
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.ISO_8859_1))
        val hex = StringBuilder(encrypted.size * 2)
        for (b in encrypted) hex.append(String.format(Locale.US, "%02X", b.toInt() and 0xFF))
        return hex.toString()
    }

    private fun jsHash(s: String): String {
        var h = 0.0
        for (ch in s) {
            val shifted = h.toLong().toInt() shl 5
            h = shifted.toDouble() - h + ch.code.toDouble()
        }
        return h.toLong().toString()
    }

    // ---------------------------------------------------------------------
    // Home / Search
    // ---------------------------------------------------------------------
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        if (page > 1) return null
        val path = when (request.data) {
            "last" -> "DramaList/LastUpdate?ispc=false"
            "most1" -> "DramaList/MostView?ispc=false&c=1"
            "most2" -> "DramaList/MostView?ispc=false&c=2"
            "anime" -> "DramaList/Animate?ispc=false"
            "search" -> "DramaList/MostSearch?ispc=false"
            "show" -> "DramaList/Show"
            "upcoming" -> "DramaList/Upcoming?ispc=false"
            else -> return null
        }
        val items = parseListItems(apiGet(path), anime = request.data == "anime")
        if (items.isEmpty()) return null
        return newHomePageResponse(request.name, items, false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8").replace("+", "%20")
        return parseListItems(apiGet("DramaList/Search?q=$encoded&type=0"))
    }

    private fun parseListItems(json: String?, anime: Boolean = false): List<SearchResponse> {
        val array = runCatching { JSONArray(json ?: return emptyList()) }.getOrNull()
            ?: return emptyList()
        val out = ArrayList<SearchResponse>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val id = obj.optLong("id", 0L)
            if (id <= 0L) continue
            val title = obj.str("title")
            if (title.isBlank()) continue
            val poster = obj.str("thumbnail").toHttps().takeIf { it.startsWith("http") }
            val episodesCount = obj.optInt("episodesCount", -1)
            val url = dramaUrl(id)
            val item = when {
                anime -> newAnimeSearchResponse(title, url, TvType.Anime) {
                    this.posterUrl = poster
                }
                episodesCount == 1 -> newMovieSearchResponse(title, url, TvType.Movie) {
                    this.posterUrl = poster
                }
                else -> newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                    this.posterUrl = poster
                }
            }
            out.add(item)
        }
        return out.distinctBy { it.url }
    }

    // ---------------------------------------------------------------------
    // Load
    // ---------------------------------------------------------------------
    override suspend fun load(url: String): LoadResponse? {
        val id = dramaIdFromUrl(url) ?: return null
        val json = apiGet("DramaList/Drama/$id?isq=false") ?: return null
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null

        val title = obj.str("title").ifBlank { "KissKH" }
        val poster = obj.str("thumbnail").toHttps().takeIf { it.startsWith("http") }
        val plot = obj.str("description").takeIf { it.isNotBlank() }
        val year = YEAR_REGEX.find(obj.str("releaseDate"))?.value?.toIntOrNull()
        val tags = listOf(obj.str("country"), obj.str("status"))
            .filter { it.isNotBlank() }
            .distinct()
        val listedType = when (obj.str("type").lowercase(Locale.US)) {
            "movie" -> TvType.Movie
            "anime" -> TvType.Anime
            else -> TvType.TvSeries
        }

        val epsArray = obj.optJSONArray("episodes") ?: JSONArray()
        val eps = ArrayList<EpInfo>(epsArray.length())
        for (i in 0 until epsArray.length()) {
            val ep = epsArray.optJSONObject(i) ?: continue
            val epId = ep.optLong("id", 0L)
            if (epId <= 0L) continue
            val number = if (ep.isNull("number")) 0.0 else ep.optDouble("number", 0.0)
            eps.add(EpInfo(id = epId, number = if (number.isNaN()) 0.0 else number, subs = ep.optInt("sub", 0)))
        }
        val sorted = eps.sortedWith(compareBy<EpInfo> { it.number }.thenBy { it.id })

        if (sorted.isEmpty()) {
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, emptyList()) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        }

        if (listedType == TvType.Movie && sorted.size == 1) {
            return newMovieLoadResponse(title, url, TvType.Movie, sorted.first().id.toString()) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        }

        val episodes = sorted.map { info ->
            newEpisode(info.id.toString()) {
                this.name = "الحلقة ${formatNumber(info.number)}"
                this.season = 1
                this.episode = info.number.toInt()
                this.posterUrl = poster
            }
        }
        // A title flagged as Movie on the site but carrying multiple episodes is a series.
        val responseType = if (listedType == TvType.Anime) TvType.Anime else TvType.TvSeries
        return newTvSeriesLoadResponse(title, url, responseType, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.tags = tags
        }
    }

    // ---------------------------------------------------------------------
    // Load links
    // ---------------------------------------------------------------------
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        installDohDns()
        // newEpisode()/newMovieLoadResponse() resolve the stored data string against mainUrl,
        // so the episode id arrives as "https://kisskh.co/231280" instead of "231280".
        val epId = episodeIdFromData(data) ?: return false
        val payload = getEpisodePayload(epId) ?: return false

        try {
            emitSubtitles(epId, subtitleCallback)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "subtitles failed for $epId: ${e.message}")
        }

        var found = false
        val emitted = HashSet<String>()

        // Primary server (Video / Video_tmp). Type 1 = HLS unless the URL is a progressive file
        // (.mp4 on r2.cloudflarestorage.com). Type 2 carries a countdown widget instead of media
        // and is skipped unless the URL is itself a real .m3u8/.mp4.
        for (raw in linkedSetOf(payload.video, payload.videoTmp)) {
            val videoUrl = normalizeMediaUrl(raw)
            if (videoUrl.isBlank()) continue
            val type = classifyPrimary(videoUrl, payload.type) ?: continue
            if (!emitted.add(videoUrl)) continue
            callback(newExtractorLink(
                source = name,
                name = buildLinkName("KissKH", "Watch", linkBadge(videoUrl, type)),
                url = videoUrl,
                type = type
            ) {
                this.referer = "$SITE_URL/"
                this.quality = if (type == ExtractorLinkType.VIDEO) Qualities.P1080.value else Qualities.P720.value
                this.headers = mediaHeaders()
            })
            found = true
        }

        // Optional lower quality "Data Saver" HLS stream.
        val saverUrl = normalizeMediaUrl(payload.dataSaver)
        if (saverUrl.isNotBlank() && emitted.add(saverUrl)) {
            val type = if (isVideoFileExt(pathOf(saverUrl).lowercase(Locale.US))) {
                ExtractorLinkType.VIDEO
            } else {
                ExtractorLinkType.M3U8
            }
            callback(newExtractorLink(
                source = name,
                name = buildLinkName("KissKH · Data Saver", "Watch", linkBadge(saverUrl, type)),
                url = saverUrl,
                type = type
            ) {
                this.referer = "$SITE_URL/"
                this.quality = Qualities.P480.value
                this.headers = mediaHeaders()
            })
            found = true
        }

        // Third-party embeds (dood.yt, awish.pro, dwish.pro, sbasian.pro...). The bundled extractor
        // resolves the embed to a direct stream; we re-emit it under this provider's name so the
        // player uses our DoH interceptor, keeping the extractor's headers/type/quality.
        for (tpUrl in splitThirdParty(payload.thirdParty)) {
            if (emitThirdParty(tpUrl, emitted, subtitleCallback, callback)) found = true
        }

        return found
    }

    private suspend fun emitThirdParty(
        tpUrl: String,
        emitted: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val extracted = mutableListOf<ExtractorLink>()
        try {
            withTimeoutOrNull(THIRD_PARTY_TIMEOUT_MS) {
                loadExtractor(
                    tpUrl,
                    "$SITE_URL/",
                    { sub -> subtitleCallback(sub) },
                    { link -> extracted.add(link) }
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "third-party extractor failed (${hostOf(tpUrl)}): ${e.message}")
        }
        if (extracted.isEmpty()) {
            Log.d(TAG, "third-party extractor returned no links (${hostOf(tpUrl)})")
            return false
        }
        var found = false
        val fallbackName = hostOf(tpUrl).ifBlank { "Third-Party" }
        for (link in extracted.distinctBy { it.url }) {
            if (link.url.isBlank() || !emitted.add(link.url)) continue
            val provider = link.name.ifBlank { fallbackName }
            val headers = LinkedHashMap<String, String>()
            headers.putAll(link.headers)
            if (headers.keys.none { it.equals("User-Agent", true) }) headers["User-Agent"] = UA
            if (headers.keys.none { it.equals("Referer", true) }) {
                headers["Referer"] = link.referer.takeIf { it.isNotBlank() } ?: tpUrl
            }
            callback(newExtractorLink(
                source = name,
                name = buildLinkName("KissKH · $provider", "Watch", linkBadge(link.url, link.type)),
                url = link.url,
                type = link.type
            ) {
                this.referer = link.referer.takeIf { it.isNotBlank() } ?: tpUrl
                this.quality = link.quality
                this.headers = headers
            })
            found = true
        }
        return found
    }

    private suspend fun emitSubtitles(epId: Long, subtitleCallback: (SubtitleFile) -> Unit) {
        val entries = getSubtitleEntries(epId)
        if (entries.isEmpty()) return
        val seen = HashSet<String>()
        for (entry in entries) {
            val url = normalizeMediaUrl(entry.src)
            if (url.isBlank() || !seen.add(url)) continue
            val mapped = LANGUAGE_NAMES[entry.land.trim().lowercase(Locale.US)]
            val lang = mapped ?: entry.label.trim().ifBlank { languageName(entry.land) }
            subtitleCallback(newSubtitleFile(lang, url) {
                this.headers = mediaHeaders()
            })
        }
    }

    private suspend fun getEpisodePayload(epId: Long): EpisodePayload? {
        val now = System.currentTimeMillis()
        videoCache[epId]?.let { (savedAt, payload) ->
            if (now - savedAt < CACHE_TTL_MS) return payload
        }
        val key = makeKey(epId, VI_GUID)
        val json = apiGet("DramaList/Episode/$epId.png?err=false&ts=&time=&kkey=$key") ?: return null
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val payload = EpisodePayload(
            video = obj.str("Video"),
            videoTmp = obj.str("Video_tmp"),
            thirdParty = obj.str("ThirdParty"),
            type = obj.optInt("Type", 0),
            dataSaver = obj.str("dataSaver")
        )
        val hasAnything = listOf(payload.video, payload.videoTmp, payload.thirdParty, payload.dataSaver)
            .any { it.isNotBlank() }
        if (!hasAnything) return payload
        if (videoCache.size > CACHE_LIMIT) videoCache.clear()
        videoCache[epId] = now to payload
        return payload
    }

    private suspend fun getSubtitleEntries(epId: Long): List<SubEntry> {
        val now = System.currentTimeMillis()
        subsCache[epId]?.let { (savedAt, entries) ->
            if (now - savedAt < CACHE_TTL_MS) return entries
        }
        val key = makeKey(epId, SUB_GUID)
        val json = apiGet("Sub/$epId?kkey=$key") ?: return emptyList()
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val out = ArrayList<SubEntry>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val src = obj.str("src")
            if (src.isBlank()) continue
            out.add(SubEntry(src = src, label = obj.str("label"), land = obj.str("land")))
        }
        if (subsCache.size > CACHE_LIMIT) subsCache.clear()
        subsCache[epId] = now to out
        return out
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------
    private fun buildLinkName(server: String, mode: String, badge: String): String =
        "$server · [$mode] · [$badge]"

    private fun mediaHeaders(): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Referer" to "$SITE_URL/"
    )

    private fun classifyPrimary(url: String, type: Int): ExtractorLinkType? {
        val path = pathOf(url).lowercase(Locale.US)
        return when {
            path.endsWith(".m3u8") -> ExtractorLinkType.M3U8
            isVideoFileExt(path) -> ExtractorLinkType.VIDEO
            type == 1 -> ExtractorLinkType.M3U8
            else -> null
        }
    }

    private fun isVideoFileExt(path: String): Boolean {
        return path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".webm") ||
            path.endsWith(".m4v") || path.endsWith(".mov")
    }

    private fun linkBadge(url: String, type: ExtractorLinkType): String {
        val path = pathOf(url).lowercase(Locale.US)
        return when {
            type == ExtractorLinkType.M3U8 || path.endsWith(".m3u8") -> "M3U8 / HLS"
            path.endsWith(".mp4") -> "MP4"
            path.endsWith(".mkv") -> "MKV"
            path.endsWith(".webm") -> "WEBM"
            path.endsWith(".m4v") -> "M4V"
            path.endsWith(".mov") -> "MOV"
            type == ExtractorLinkType.DASH -> "DASH"
            else -> "VIDEO"
        }
    }

    private fun normalizeMediaUrl(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty() || s.equals("null", ignoreCase = true)) return ""
        if (s.startsWith("//")) s = "https:$s"
        if (!s.startsWith("http://") && !s.startsWith("https://")) return ""
        return s
    }

    private fun splitThirdParty(raw: String): List<String> {
        val clean = raw.trim()
        if (clean.isEmpty() || clean.equals("null", ignoreCase = true)) return emptyList()
        val direct = normalizeMediaUrl(clean)
        if (direct.startsWith("http") && clean.none { it.isWhitespace() }) return listOf(direct)
        return clean.split(WHITESPACE_REGEX)
            .map { normalizeMediaUrl(it) }
            .filter { it.startsWith("http") }
    }

    private fun dramaUrl(id: Long): String = "$SITE_URL/drama/$id"

    private fun episodeIdFromData(data: String): Long? {
        val trimmed = data.trim()
        if (trimmed.isEmpty()) return null
        trimmed.toLongOrNull()?.let { return it }
        val lastSegment = trimmed.substringAfterLast('/').substringBefore('?').substringBefore('#')
        lastSegment.toLongOrNull()?.let { return it }
        return Regex("""(\d+)""").findAll(trimmed).lastOrNull()?.groupValues?.getOrNull(1)?.toLongOrNull()
    }

    private fun dramaIdFromUrl(url: String): Long? {
        val trimmed = url.trim()
        DRAMA_ID_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { return it }
        return Regex("""(\d+)""").findAll(trimmed).lastOrNull()?.groupValues?.getOrNull(1)?.toLongOrNull()
    }

    private fun formatNumber(value: Double): String {
        if (!value.isInfinite() && !value.isNaN() && value == Math.floor(value)) {
            return value.toLong().toString()
        }
        return runCatching { BigDecimal.valueOf(value).stripTrailingZeros().toPlainString() }
            .getOrDefault(value.toString())
    }

    private fun languageName(code: String): String {
        val key = code.trim().lowercase(Locale.US)
        return LANGUAGE_NAMES[key] ?: key.ifBlank { "Unknown" }
    }

    private fun hostOf(url: String): String =
        runCatching { url.toHttpUrlOrNull()?.host.orEmpty() }.getOrDefault("")

    private fun pathOf(url: String): String =
        runCatching { url.toHttpUrlOrNull()?.encodedPath.orEmpty() }.getOrDefault("")

    private fun String.toHttps(): String {
        val s = trim()
        return if (s.startsWith("http://")) "https://" + s.removePrefix("http://") else s
    }

    private fun JSONObject.str(key: String): String =
        if (isNull(key)) "" else optString(key, "").trim()

    companion object {
        private const val TAG = "KissKH"
        private const val SITE_URL = "https://kisskh.co"
        private val API_BASES = listOf(
            "$SITE_URL/api/",
            "https://kisskh.id/api/",
            "https://www.kisskh.co/api/"
        )
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private const val CACHE_TTL_MS = 10 * 60 * 1000L
        private const val CACHE_LIMIT = 100
        private const val DOH_CACHE_MS = 5 * 60 * 1000L
        private const val DOH_FAIL_CACHE_MS = 15 * 1000L
        private const val DOH_RACE_TIMEOUT_MS = 4500L
        private const val MEDIA_CONNECT_TIMEOUT_MS = 15_000
        private const val MEDIA_READ_TIMEOUT_MS = 45_000
        private const val API_ATTEMPTS = 3
        private const val THIRD_PARTY_TIMEOUT_MS = 15_000L

        private const val SUB_GUID = "VgV52sWhwvBSf8BsM3BRY9weWiiCbtGp"
        private const val VI_GUID = "62f176f3bb1b5b8e70e39932ad34a0c7"
        private const val APP_VERSION = "2.8.10"
        private const val PLATFORM_VERSION = "4830201"
        private const val APP_NAME = "kisskh"
        private const val KKEY_SALT = "mg3c3b04ba"

        private val SubRipMediaType = "application/x-subrip; charset=utf-8".toMediaType()

        private val IPV4_REGEX = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")
        private val BASE64_REGEX = Regex("""^[A-Za-z0-9+/]+={0,2}$""")
        private val YEAR_REGEX = Regex("""\b(19|20)\d{2}\b""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val DRAMA_ID_REGEX = Regex("""/drama/(\d+)""", RegexOption.IGNORE_CASE)

        private fun hexToBytes(hex: String): ByteArray =
            ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }

        private val KKEY_KEY = hexToBytes("4f6bdaa39e2f8cb07f5e722d9edef314")
        private val KKEY_IV = hexToBytes("01504af356e619cf2e42bba68c3f70f9")

        private val LANGUAGE_NAMES = mapOf(
            "ar" to "Arabic", "en" to "English", "id" to "Indonesian", "ms" to "Malay",
            "km" to "Khmer", "th" to "Thai", "vi" to "Vietnamese", "zh" to "Chinese",
            "my" to "Burmese", "ja" to "Japanese", "ko" to "Korean", "tl" to "Filipino",
            "fil" to "Filipino", "es" to "Spanish", "fr" to "French", "pt" to "Portuguese",
            "tr" to "Turkish", "hi" to "Hindi", "bn" to "Bengali", "ur" to "Urdu",
            "fa" to "Persian", "ru" to "Russian", "de" to "German"
        )
    }
}
