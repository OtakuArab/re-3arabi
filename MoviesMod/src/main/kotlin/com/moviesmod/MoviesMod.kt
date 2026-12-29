package com.moviesmod

import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebSettings
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvSeriesLoadResponse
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
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.NiceResponse
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.FileNotFoundException
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class MoviesMod : MainAPI() {
    // moviesmod.ceo is the real MoviesMod site (WordPress + Cloudflare); it is the primary source.
    // moviesmod.sbs (modern mirror with direct MP4 links) and moviesmod.cfd (old mirror) are fallbacks.
    override var mainUrl = CEO_URL
    override var name = "MoviesMod"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override val hasDownloadSupport = true

    override val mainPage = mainPageOf(
        "" to "الرئيسية",
        "movies/" to "أفلام",
        "web-series/" to "مسلسلات ويب",
        "tv-series/" to "مسلسلات TV",
        "movies/latest-released/" to "أحدث الأفلام",
        "movies/hollywood/" to "هوليوود",
        "movies/hindi-movies/" to "أفلام هندية",
        "dual-audio/" to "ثنائية اللغة",
        "multi-audio/" to "متعددة اللغات",
        "anime/" to "أنمي",
        "movies-by-genre/action/" to "أكشن",
        "movies-by-genre/comedy/" to "كوميديا",
        "movies-by-genre/horror/" to "رعب",
        "tv-shows-by-genre/drama-series/" to "دراما TV",
        "tv-shows-by-genre/comedy-series/" to "كوميديا TV",
        "tv-shows-by-genre/crime-series/" to "جريمة TV",
        "quality/480p/" to "جودة 480p",
        "quality/720p/" to "جودة 720p",
        "quality/1080p/" to "جودة 1080p",
        "language/hindi/" to "لغة هندية",
        "language/korean/" to "لغة كورية",
        "language/arabian/" to "لغة عربية",
        "year/2025/" to "أفلام 2025",
        "year/2024/" to "أفلام 2024"
    )

    private val ceoBypassLock = Mutex()
    private val ceoDirectSemaphore = Semaphore(4)

    @Volatile
    private var lastCeoBypassFailureAt = 0L

    // User-Agent of the WebView that solved the last challenge; cf_clearance is bound to it.
    @Volatile
    private var ceoSolvedUserAgent: String? = null

    // CloudStream 4.9.1 defaults video playback to CronetDataSource, which resolves hostnames
    // with the system resolver and ignores the DoH fallback installed on app.baseClient. Returning
    // an interceptor makes CS3IPlayer pick OkHttpDataSource instead. Extractor links must use this
    // provider's exact name as source for the lookup in CS3IPlayer
    // (getApiFromNameNull(link.source)?.getVideoInterceptor(link)) to find us.
    //
    // The interceptor itself does two jobs:
    //  1. Cloudflare workers/r2 requests are executed through videoTransportClient, which always
    //     resolves with dohDns. On hotspots that blackhole *.workers.dev in the system resolver the
    //     player's own client (app.baseClient) used to fail with UnknownHostException / error 2001
    //     even though the exact same mirror was reachable from the plugin through DoH.
    //  2. Download-only links (zip/rar/7z archives and G-Drive/Pixeldrain/GoFile pages) are refused
    //     instantly. The player auto-switches to the next link on any error, so a download link used
    //     to be handed to ExoPlayer and buffer a black screen for 20+ seconds; now it fails in
    //     milliseconds and the player moves on (or stops) without a black screen.
    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor {
        // Re-assert the DoH DNS: CloudStream can rebuild app.baseClient (plugin reload, settings
        // change) after loadLinks ran, which used to drop the DoH fallback before playback.
        installDohDns()
        return Interceptor { chain ->
            val request = chain.request()
            val url = request.url
            val host = url.host.lowercase(Locale.US)
            if (isDownloadOnlyPlayerUrl(url.toString())) {
                Log.i(TAG, "player tried download-only link on $host; refused fast")
                // FileNotFoundException (not a plain IOException) is treated as non-retriable by
                // media3's DefaultLoadErrorHandlingPolicy (it walks the cause chain), so ExoPlayer
                // fails over to the next link immediately instead of retrying 4 times.
                throw FileNotFoundException("Download-only link (ZIP/RAR/7Z/G-Drive) - use Download")
            }
            if (host == "workers.dev" || host.endsWith(".workers.dev") ||
                host == "r2.dev" || host.endsWith(".r2.dev")
            ) {
                Log.d(TAG, "video via DoH client: $host (baseDoh=${app.baseClient.dns === dohDns})")
                val response = videoTransportClient.newCall(request).execute()
                // A healthy DriveSeed worker answers with the video itself (video/matroska, 206).
                // When its Google Drive quota is exceeded it answers 301 -> driveseed.org/404,
                // an HTML page; ExoPlayer would spend seconds sniffing it and fail with
                // UnrecognizedInputFormatException. Detect that page here and fail over at once.
                // FileNotFoundException is non-retriable for media3's DefaultLoadErrorHandlingPolicy
                // (plain IOException would be retried 4 times, keeping the black screen up), so the
                // player jumps to the next mirror immediately. The host is also remembered as broken
                // for a few minutes so reopening the links does not offer it again.
                val finalHost = response.request.url.host.lowercase(Locale.US)
                val contentType = response.header("Content-Type").orEmpty().lowercase(Locale.US)
                val htmlPage = contentType.contains("text/html") ||
                    contentType.contains("application/xhtml") ||
                    finalHost.contains("driveseed.org")
                if (htmlPage) {
                    response.close()
                    if (host.endsWith(".workers.dev")) {
                        workerHostFailedUntil[host] = System.currentTimeMillis() + WORKER_HOST_FAIL_TTL_MS
                    }
                    Log.i(
                        TAG,
                        "mirror $host answered with HTML ($contentType via $finalHost); failing fast to next mirror, marked broken for ${WORKER_HOST_FAIL_TTL_MS / 1000}s"
                    )
                    throw FileNotFoundException("Mirror unavailable (error page instead of video) - switching")
                }
                return@Interceptor response
            }
            chain.proceed(request)
        }
    }

    // Used only by the in-player interceptor above. Built with dohDns and no call timeout (the
    // stream can stay open for a whole movie); read timeout is generous because cold workers can
    // take several seconds before sending the next chunk.
    private val videoTransportClient by lazy {
        OkHttpClient.Builder()
            .dns(dohDns)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    private fun isDownloadOnlyPlayerUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val host = uri.host.orEmpty().lowercase(Locale.US)
        if (host.contains("drive.google.com") || host.contains("drive.usercontent.google.com") ||
            host.contains("docs.google.com") || host.contains("pixeldrain") || host.contains("gofile.io")
        ) return true
        val path = uri.path.orEmpty().lowercase(Locale.US).trimEnd('/')
        return path.endsWith(".zip") || path.endsWith(".rar") || path.endsWith(".7z")
    }

    @Volatile
    private var ceoRetryAfter = 0L

    data class LinkSource(
        val url: String = "",
        val label: String = "",
        val button: String = "",
        val flow: String = "",
        // For "ceo-ref" flows this is the episodes.modpro.blog archive page URL to fetch lazily,
        // and targetEpisode selects which anchors to use (0 = All Episodes Batch, N = Episode N).
        val targetEpisode: Int = -1
    )

    data class LoadData(
        val pageUrl: String = "",
        val title: String = "",
        val sources: List<LinkSource> = emptyList()
    )

    private data class FetchedPage(
        val url: String,
        val text: String,
        val cookies: Map<String, String> = emptyMap()
    ) {
        val document: Document get() = Jsoup.parse(text, url)
    }

    private data class CeoEpisodeAnchor(
        val episode: Int,
        val label: String,
        val url: String
    )

    private data class CeoParsedPage(
        val batches: List<CeoEpisodeAnchor> = emptyList(),
        val episodes: Map<Int, List<CeoEpisodeAnchor>> = emptyMap()
    )

    private data class CeoBlock(
        val label: String,
        val url: String,
        val kind: String,
        val button: String = "",
        val season: Int? = null
    )

    private val modproCache = ConcurrentHashMap<String, Pair<FetchedPage, Long>>()
    @Volatile
    private var modproDirectCooldownUntil = 0L
    @Volatile
    private var modproTranslateCooldownUntil = 0L
    private val dnsFallbackHosts = ConcurrentHashMap.newKeySet<String>()
    private val hostResolvableCache = ConcurrentHashMap<String, Pair<Boolean, Long>>()
    private val sidCache = ConcurrentHashMap<String, Pair<ResolvedDrivePage, Long>>()
    // Driveseed throttles/hangs when hammered (a batch pack recursively touches dozens of /file/
    // pages plus their /wfile/ and /zfile/ endpoints), so bound all driveseed requests globally.
    private val drivePermits = Semaphore(DRIVE_CONCURRENCY)

    private data class ResolvedDrivePage(
        val url: String,
        val page: FetchedPage
    )

    // links.modpro.blog is blocked by some ISP DNS resolvers while episodes.modpro.blog
    // (same Cloudflare zone) resolves fine, so resolve that subdomain through the sibling hosts
    // instead of waiting on the broken system resolver.
    private val modproDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val lower = hostname.lowercase()
            if (!lower.startsWith("links.") || !lower.endsWith("modpro.blog")) {
                val system = runCatching { Dns.SYSTEM.lookup(hostname) }.getOrNull()
                if (!system.isNullOrEmpty()) return system
            }
            if (lower.endsWith("modpro.blog")) {
                // Remember which subdomains need the DNS fallback so later requests skip NiceHttp.
                dnsFallbackHosts.add(lower)
                for (fallbackHost in listOf("episodes.modpro.blog", "www.modpro.blog")) {
                    val fallback = runCatching { Dns.SYSTEM.lookup(fallbackHost) }.getOrNull()
                    if (!fallback.isNullOrEmpty()) return fallback
                }
                // Cloudflare IPs for the modpro.blog zone (SNI/Host stay the requested hostname).
                val known = runCatching {
                    listOf("104.21.4.20", "172.67.131.141").map { InetAddress.getByName(it) }
                }.getOrNull()
                if (!known.isNullOrEmpty()) return known
            }
            throw UnknownHostException("Unable to resolve $hostname")
        }
    }

    private val modproClient by lazy {
        OkHttpClient.Builder()
            .dns(modproDns)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    // Some ISPs blackhole the whole workers.dev zone (and public DoH hostnames) in DNS while
    // Cloudflare's shared edge IPs stay reachable. CloudStream's player (CS3IPlayer) resolves
    // video URLs through app.baseClient, so installing this DoH-aware Dns lets ExoPlayer play
    // worker mirrors too. Other hosts keep using the system resolver.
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

    private data class WorkerCandidate(
        val href: String,
        val label: String,
        val badgeOverride: String? = null
    )

    private data class WorkerProbe(
        val ok: Boolean = false,
        val video: Boolean = false,
        val ranged: Boolean = false,
        val code: Int = 0,
        // 2xx response whose body is an HTML/JSON page (error page, quota page): definite rejection,
        // no point in sending a second GET probe (which on quota workers also takes 10s+).
        val errorPage: Boolean = false,
        // Definite rejection (e.g. HEAD ok but the real GET is an HTML error page): never retry it.
        val rejected: Boolean = false
    ) {
        val ambiguous: Boolean get() = !rejected && !errorPage &&
            (code == 0 || code in 200..299 || code == 403 || code == 405 || code == 501)
    }

    private data class CachedWorkers(
        val candidates: List<WorkerCandidate>,
        val referer: String,
        val savedAt: Long
    )

    private val workerProbeCache = ConcurrentHashMap<String, Pair<WorkerProbe, Long>>()
    private val workerListCache = ConcurrentHashMap<String, CachedWorkers>()
    // Worker hosts that answered the player with an HTML error page (e.g. a mirror whose Google
    // Drive quota is exceeded redirects to driveseed's 404 page, or a token expired). They are
    // skipped for a few minutes so reopening the links does not offer the same broken mirror again
    // (the cached worker lists would otherwise re-emit it with its cached "ok" probe).
    private val workerHostFailedUntil = ConcurrentHashMap<String, Long>()

    // Probes worker mirrors and reads only the response headers, so dead or expired Cloudflare
    // workers (which resolve via wildcard DNS but hang or return 404/HTML) are never offered as
    // playable sources (that caused black screens / ExoPlayer 2001/3003 errors).
    // A HEAD request is tried first: it answers in 1-3s even for az-stream cold starts (a Range
    // GET can take 15s+ to send the first byte although the file streams fine), and dead tokens
    // answer 404 immediately. When HEAD is unsupported/inconclusive a Range GET with a longer
    // budget confirms the link instead of dropping a working slow mirror.
    private val probeClient by lazy {
        OkHttpClient.Builder()
            .dns(dohDns)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(9, TimeUnit.SECONDS)
            .callTimeout(11, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val slowProbeClient by lazy {
        OkHttpClient.Builder()
            .dns(dohDns)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(22, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(false)
            .build()
    }

    private fun buildProbeRequest(url: String, referer: String, head: Boolean): Request {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "*/*")
            .header("Referer", referer)
        if (head) builder.head() else builder.header("Range", "bytes=0-1023")
        return builder.build()
    }

    private fun evaluateProbe(response: okhttp3.Response): WorkerProbe {
        val code = response.code
        val contentType = response.header("Content-Type").orEmpty().lowercase(Locale.US)
        val acceptRanges = response.header("Accept-Ranges").orEmpty().lowercase(Locale.US)
        // Only real binary/media payloads count; HTML error pages, JSON errors and text/plain
        // "not found" bodies must never become player sources.
        val binaryType = contentType.startsWith("video/") ||
            contentType.contains("octet-stream") || contentType.contains("matroska") ||
            contentType.contains("mp4") || contentType.contains("zip") ||
            contentType.contains("rar") || contentType.contains("7z") ||
            contentType.contains("binary")
        return WorkerProbe(
            ok = code in 200..299 && binaryType,
            video = contentType.startsWith("video/") ||
                contentType.contains("matroska") ||
                contentType.contains("mp4"),
            ranged = code == 206 || acceptRanges.contains("bytes"),
            code = code,
            errorPage = code in 200..299 && (contentType.contains("text/html") ||
                contentType.contains("application/xhtml") ||
                contentType.contains("application/json"))
        )
    }

    // Real media containers start with a known signature: Matroska/WebM (EBML), MP4/MOV (ftyp),
    // RIFF (AVI/WAV), FLV, Ogg, MPEG-TS (0x47 sync every 188 bytes) or an HLS playlist.
    private fun isMediaMagic(bytes: ByteArray): Boolean {
        if (bytes.size >= 4) {
            fun at(i: Int) = bytes[i].toInt() and 0xFF
            if (at(0) == 0x1A && at(1) == 0x45 && at(2) == 0xDF && at(3) == 0xA3) return true
            if (at(0) == 0x52 && at(1) == 0x49 && at(2) == 0x46 && at(3) == 0x46) return true // RIFF
            if (at(0) == 0x46 && at(1) == 0x4C && at(2) == 0x56) return true // FLV
            if (at(0) == 0x4F && at(1) == 0x67 && at(2) == 0x67 && at(3) == 0x53) return true // OggS
            if (at(0) == 0x47 && bytes.size >= 189 && at(188) == 0x47) return true // MPEG-TS
        }
        if (bytes.size >= 8) {
            fun at(i: Int) = bytes[i].toInt() and 0xFF
            if (at(4) == 0x66 && at(5) == 0x74 && at(6) == 0x79 && at(7) == 0x70) return true // ....ftyp
        }
        val prefix = String(bytes, Charsets.US_ASCII).trimStart()
        return prefix.startsWith("#EXTM3U")
    }

    // Confirms with a real Range GET that a worker which passed HEAD really streams a video file.
    // Returns true (media bytes), false (definite error page/404) or null (inconclusive -> keep HEAD).
    private fun verifyWorkerMedia(url: String, referer: String): Boolean? {
        val host = hostOf(url)
        return runCatching {
            slowProbeClient.newCall(buildProbeRequest(url, referer, head = false)).execute().use { response ->
                val evaluated = evaluateProbe(response)
                val contentType = response.header("Content-Type").orEmpty().lowercase(Locale.US)
                when {
                    evaluated.ok -> runCatching { isMediaMagic(response.peekBody(64).bytes()) }.getOrNull()
                    response.code == 404 || response.code == 410 ||
                        contentType.contains("html") || contentType.contains("json") ||
                        contentType.contains("text/plain") -> false
                    else -> null
                }
            }
        }.onFailure { Log.d(TAG, "worker media verify failed $host: ${it.message}") }.getOrNull()
    }

    private suspend fun probeWorker(url: String, referer: String): WorkerProbe = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        workerProbeCache[url]?.let { (probe, savedAt) ->
            if (now - savedAt < WORKER_PROBE_TTL_MS) return@withContext probe
        }
        val host = hostOf(url)
        val head = runCatching {
            probeClient.newCall(buildProbeRequest(url, referer, head = true)).execute().use { evaluateProbe(it) }
        }.onFailure { Log.d(TAG, "worker HEAD probe failed $host: ${it.message}") }.getOrNull()
        var probe = head ?: WorkerProbe()
        // DriveSeed /wfile mirrors (their URLs carry "/driveseed.org/") can answer HEAD with
        // video/matroska while a real GET is an HTML page, so a mirror that passed HEAD is verified
        // against the actual bytes. A transport failure during verification keeps the HEAD verdict
        // so a slow cold worker is not dropped; only a definite error page/404 invalidates it.
        // The az-stream "DriveSeed Original" worker is deliberately excluded: its Range GET can
        // take 15s+ on a cold start although the file streams fine (kept fast by the HEAD probe).
        val driveSeedMirror = host.endsWith(".workers.dev") && url.contains("/driveseed.org/")
        if (probe.ok && driveSeedMirror && verifyWorkerMedia(url, referer) == false) {
            Log.d(TAG, "worker $host passed HEAD but GET is an error page; dropped")
            probe = WorkerProbe(code = probe.code, rejected = true)
        }
        if (!probe.ok && probe.ambiguous) {
            val get = runCatching {
                slowProbeClient.newCall(buildProbeRequest(url, referer, head = false)).execute().use { evaluateProbe(it) }
            }.onFailure { Log.d(TAG, "worker GET probe failed $host: ${it.message}") }.getOrNull()
            if (get != null && (get.ok || head == null)) probe = get
        }
        if (workerProbeCache.size > 500) workerProbeCache.clear()
        workerProbeCache[url] = probe to now
        probe
    }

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

    // Idempotent: checks identity every time so the fallback is re-installed if CloudStream
    // rebuilt app.baseClient after loadLinks (plugin reload, DNS setting change, ...).
    private fun installDohDns() {
        synchronized(this) {
            runCatching {
                val current = app.baseClient
                if (current.dns !== dohDns) {
                    app.baseClient = current.newBuilder().dns(dohDns).build()
                    Log.i(TAG, "Installed DoH fallback DNS on app.baseClient")
                }
            }.onFailure { Log.e(TAG, "Failed to install DoH DNS: ${it.message}") }
        }
    }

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
        private const val SBS_URL = "https://moviesmod.sbs"
        private const val MMDL_URL = "https://mmdl.fun"
        private const val CEO_RETRY_COOLDOWN_MS = 60 * 1000L
        private const val CEO_BYPASS_BACKOFF_MS = 45 * 1000L
        private const val CEO_WEBVIEW_TIMEOUT_MS = 35_000L
        private const val MODPRO_CACHE_MS = 10 * 60 * 1000L
        private const val THENAUKRI_URL = "https://en.thenaukriadda.in"
        private const val DRIVESEED_URL = "https://driveseed.org"
        private const val JINA_URL = "https://r.jina.ai/"
        private const val FILESDL_REFERER = "https://new1.filesdl.one/"
        private const val PIXELDRAIN_REFERER = "https://pixeldrain.com/"
        private const val GOFILE_WT_SECRET = "12af056dacea0b"
        private const val GOFILE_LANG = "en-US"
        private const val GOFILE_BUCKET_MS = 14_400_000L
        private const val CHAIN_CONCURRENCY = 24
        private const val SOURCE_TIMEOUT_MS = 40_000L
        private const val BATCH_SOURCE_TIMEOUT_MS = 65_000L
        private const val SID_CHAIN_TIMEOUT_MS = 30_000L
        private const val CEO_EPISODES_TIMEOUT_MS = 60_000L
        private const val MODPRO_FETCH_DEADLINE_MS = 20_000L
        // zfile generation is only used for download mirrors (worker Original/Zip); watchable
        // streams (r2.dev + wfile mirrors) are ready in a few seconds, so do not block on it long.
        private const val ZFILE_POLL_BUDGET_MS = 12_000L
        private const val BATCH_ZFILE_POLL_BUDGET_MS = 20_000L
        private const val ZFILE_POLL_FIRST_MS = 800L
        private const val ZFILE_POLL_NEXT_MS = 1_400L
        private const val WORKER_PROBE_TTL_MS = 3 * 60 * 1000L
        private const val WORKER_LIST_CACHE_TTL_MS = 4 * 60 * 1000L
        private const val WORKER_HOST_FAIL_TTL_MS = 3 * 60 * 1000L
        private const val DRIVE_CONCURRENCY = 10
        private const val MODPRO_CACHE_MAX = 400
        private const val HOST_RESOLVE_OK_TTL_MS = 10 * 60 * 1000L
        private const val HOST_RESOLVE_FAIL_TTL_MS = 60 * 1000L
        private const val SID_CACHE_MS = 10 * 60 * 1000L
        private const val DOH_CACHE_MS = 5 * 60 * 1000L
        private const val DOH_FAIL_CACHE_MS = 15 * 1000L
        private const val MAX_CHAIN_STEPS = 10
        private val IPV4_REGEX = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")
        private val ADDED_EPISODE_REGEX =
            Regex("""\s*\[\s*E\d+(?:\s*[-–]\s*E?\d+)?\s+Added\s*]""", RegexOption.IGNORE_CASE)
        private val TRAILING_AUDIO_REGEX =
            Regex("""\s*\(\s*(?:\p{L}+\s+)?Audio\s*\)\s*$""", RegexOption.IGNORE_CASE)
        private val SERIES_TITLE_REGEX =
            Regex("""(?i)(?:\(\s*season\b|\bseason\s*\d|\bS\d{1,2}\b)""")
        private val SEASON_NUMBER_REGEX =
            Regex("""(?i)(?:\bseason|\bS)\s*0*(\d{1,2})\b""")
        private val EPISODE_LABEL_REGEX =
            Regex("""(?i)\b(?:episode|ep\.?|e)\s*0*(\d{1,4})\b""")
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
        private val QUALITY_WORD_REGEX =
            Regex("""(?<!\d)(?:2160p|1440p|1080p|720p|540p|480p|360p|4k|uhd)\b""", RegexOption.IGNORE_CASE)
        private val ADDED_EPISODE_PAREN_REGEX =
            Regex("""(?i)\s*\(\s*E\d+(?:\s*[-–]\s*E?\d+)?\s+Added\s*\)""")
        private val EPS_MODPRO_HOST_REGEX = Regex("""(?i)modpro\.blog""")
        private val SBS_EP_KEY_REGEX = Regex("""(?i)[?&]ep=S(\d{1,2})E(\d{1,4})\b""")
        private val SPACES_REGEX = Regex("""\s+""")
        private val SIZE_REGEX = Regex("""(?i)(\d+(?:\.\d+)?)\s*(TB|GB|MB|KB|B)\b""")
        private val ARCHIVE_REGEX = Regex("""\.(?:zip|rar|7z)(?:\?|$)""", RegexOption.IGNORE_CASE)
        private val ARCHIVE_NAME_REGEX = Regex("""\.(zip|rar|7z)(?=$|[^a-z0-9])""", RegexOption.IGNORE_CASE)
        private val SLUG_STOP_REGEX = Regex(
            """(?i)\b(?:480p|540p|720p|1080p|1440p|2160p|4k|hdrip|webrip|web-dl|webdl|bluray|blu-ray|brrip|dvdrip|hdcam|camrip|hdts|telesync|hindi|english|tamil|telugu|malayalam|kannada|punjabi|bengali|dual|multi|audio|esubs|msub|subs|hevc|x264|x265|10bit|avc|aac|ddp|zip|batch)\b.*$"""
        )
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

    // Extracts the text inside the first {...} group without a regex: Android's ICU regex
    // engine rejects the unescaped ``}`` that Java accepts, which would crash class init.
    private fun braceGroup(text: String): String {
        val start = text.indexOf('{')
        if (start < 0) return ""
        val end = text.indexOf('}', start + 1)
        if (end <= start + 1) return ""
        return text.substring(start + 1, end).trim()
    }

    private fun baseHeaders(): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept-Language" to "en-US,en;q=0.9"
    )

    private fun isCeoHost(url: String): Boolean = hostOf(url).contains("moviesmod.ceo")

    private data class CeoHttpResponse(
        val code: Int,
        val url: String,
        val text: String
    )

    private data class CeoDocResult(
        val document: Document? = null,
        val failed: Boolean = false
    )

    private val ceoClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    // Dedicated client for user-initiated page loads: its own dispatcher means a tapped article
    // never waits behind the 24 home-tab requests, and a longer call timeout tolerates slow edges.
    private val ceoLoadClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(18, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private fun isCloudflareChallenge(document: Document): Boolean {
        val title = document.title().lowercase()
        return title.contains("just a moment") ||
            title.contains("attention required") ||
            title.contains("checking your browser") ||
            title.contains("لحظة")
    }

    private fun parseCookieHeader(raw: String?): Map<String, String> {
        val cookieMap = linkedMapOf<String, String>()
        raw.orEmpty().split(';').forEach { part ->
            val idx = part.indexOf('=')
            if (idx > 0) {
                val name = part.substring(0, idx).trim()
                val value = part.substring(idx + 1).trim()
                if (name.isNotEmpty() && value.isNotEmpty()) cookieMap[name] = value
            }
        }
        return cookieMap
    }

    // Reads the cookies straight from CookieManager (the WebView cookie jar) and never touches
    // CloudflareKiller: constructing CloudflareKiller wipes CookieManager once, which used to throw
    // away a persisted cf_clearance at the start of every session.
    private fun ceoCookieHeaders(url: String): Map<String, String> {
        val cookieMap = parseCookieHeader(runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull())
        if (cookieMap.isEmpty()) return emptyMap()
        val headers = linkedMapOf<String, String>()
        // cf_clearance is bound to the WebView user agent that solved the challenge.
        webViewUserAgent()?.let { ua -> if (ua.isNotBlank()) headers["User-Agent"] = ua }
        headers["Cookie"] = cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
        return headers
    }

    private fun webViewUserAgent(): String? {
        ceoSolvedUserAgent?.takeIf { it.isNotBlank() }?.let { return it }
        val ctx = runCatching { CommonActivity.activity }.getOrNull() ?: return null
        return runCatching { WebSettings.getDefaultUserAgent(ctx) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun snapshotCeoCookie(url: String): String? =
        runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun restoreCeoCookie(url: String, snapshot: String?) {
        if (snapshot.isNullOrBlank()) return
        runCatching {
            val cm = CookieManager.getInstance()
            snapshot.split(';').forEach { part ->
                val kv = part.trim()
                if (kv.contains('=')) cm.setCookie(url, kv)
            }
            cm.flush()
        }.onFailure { Log.e(TAG, "ceo cookie restore failed: ${it.message}") }
    }

    // Plain OkHttp clients for moviesmod.ceo. They use their own dispatchers so they never compete
    // with CloudflareKiller's internal call on app.baseClient (the old interceptor per-request
    // setup deadlocked when the 24 main page tabs hit Cloudflare at the same time).
    private suspend fun ceoDirectGet(
        url: String,
        referer: String?,
        priority: Boolean = false
    ): CeoHttpResponse? {
        suspend fun doGet(): CeoHttpResponse? = withContext(Dispatchers.IO) {
            runCatching {
                val builder = Request.Builder()
                    .url(url)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .header("Accept-Language", "en-US,en;q=0.9")
                val merged = baseHeaders() + ceoCookieHeaders(url)
                for ((name, value) in merged) builder.header(name, value)
                if (!referer.isNullOrBlank()) builder.header("Referer", referer)
                val client = if (priority) ceoLoadClient else ceoClient
                client.newCall(builder.build()).execute().use { response ->
                    CeoHttpResponse(
                        code = response.code,
                        url = response.request.url.toString(),
                        text = response.body?.string().orEmpty()
                    )
                }
            }.onFailure { Log.e(TAG, "ceo GET failed: $url (${it.message})") }.getOrNull()
        }
        // Loads (user tapped an item) skip the semaphore so they never queue behind the home tabs.
        return if (priority) doGet() else ceoDirectSemaphore.withPermit { doGet() }
    }

    private fun ceoDocOrNull(res: CeoHttpResponse?): Document? {
        if (res == null || res.code !in 200..299) return null
        val document = runCatching { Jsoup.parse(res.text, res.url) }.getOrNull() ?: return null
        return if (isCloudflareChallenge(document)) null else document
    }

    private fun looksLikeCloudflareChallenge(res: CeoHttpResponse): Boolean {
        if (res.code == 403 || res.code == 503) return true
        val sample = res.text.take(30_000).lowercase()
        return sample.contains("just a moment") ||
            sample.contains("cf-chl") ||
            sample.contains("challenge-platform") ||
            sample.contains("checking your browser")
    }

    // Solves the Cloudflare challenge for `url` in the attached WebView (single-flight).
    // With captureHtml the page rendered by the WebView is also parsed: the /search/ results are
    // protected by a WAF rule that plain HTTP requests (even with a valid cf_clearance) cannot pass.
    // Cookies are snapshotted first and restored if the bypass fails, so a working article session
    // is never destroyed by a search or a failed challenge.
    private suspend fun fetchCeoViaWebView(
        url: String,
        referer: String?,
        force: Boolean = false,
        captureHtml: Boolean = false
    ): Document? {
        val lockResult = ceoBypassLock.withLock {
            // A concurrent request may have refreshed the cookie while this one was waiting.
            if (!captureHtml) {
                val warmed = ceoDocOrNull(ceoDirectGet(url, referer, priority = true))
                if (warmed != null) return@withLock CeoDocResult(warmed)
            }
            if (!force && System.currentTimeMillis() - lastCeoBypassFailureAt < CEO_BYPASS_BACKOFF_MS) {
                return@withLock CeoDocResult(failed = true)
            }
            val snapshot = snapshotCeoCookie("$CEO_URL/")
            Log.i(TAG, "ceo: solving Cloudflare challenge for $url (captureHtml=$captureHtml)")
            val solved = runCatching {
                CeoSolver.solve(CommonActivity.activity, url, CEO_WEBVIEW_TIMEOUT_MS, captureHtml)
            }.onFailure { Log.e(TAG, "ceo webview solver failed: $url (${it.message})") }.getOrNull()
            solved?.userAgent?.takeIf { it.isNotBlank() }?.let { ceoSolvedUserAgent = it }
            var doc: Document? = null
            val rendered = solved?.html
            if (captureHtml && !rendered.isNullOrBlank()) {
                val baseUrl = solved.finalUrl.ifBlank { url }
                doc = runCatching { Jsoup.parse(rendered, baseUrl) }.getOrNull()
                    ?.takeIf { !isCloudflareChallenge(it) }
            }
            // Read the page again with the cookies the WebView collected.
            if (doc == null) {
                doc = ceoDocOrNull(ceoDirectGet(url, referer, priority = true))
            }
            if (doc == null) {
                val finalUrl = solved?.finalUrl
                if (!finalUrl.isNullOrBlank() && finalUrl != url) {
                    doc = ceoDocOrNull(ceoDirectGet(finalUrl, referer, priority = true))
                }
            }
            if (doc != null) {
                lastCeoBypassFailureAt = 0L
                ceoRetryAfter = 0L
                Log.i(TAG, "ceo: Cloudflare bypass succeeded for $url")
                return@withLock CeoDocResult(doc)
            }
            // Never leave the session without its previous cookies after a failed bypass attempt.
            restoreCeoCookie("$CEO_URL/", snapshot)
            lastCeoBypassFailureAt = System.currentTimeMillis()
            CeoDocResult(failed = true)
        }
        return lockResult.document
    }

    private suspend fun fetchCeoDocument(
        url: String,
        referer: String? = "$CEO_URL/",
        forceBypass: Boolean = false,
        priority: Boolean = false
    ): CeoDocResult {
        val first = ceoDirectGet(url, referer, priority = priority)
        if (first == null) return CeoDocResult(failed = true)
        if (first.code == 404) return CeoDocResult()
        ceoDocOrNull(first)?.let { return CeoDocResult(it) }
        if (!looksLikeCloudflareChallenge(first)) return CeoDocResult(failed = true)
        // A challenge can be an edge hiccup: retry the plain request once before opening a WebView.
        val retry = ceoDirectGet(url, referer, priority = priority)
        if (retry != null) {
            if (retry.code == 404) return CeoDocResult()
            ceoDocOrNull(retry)?.let { return CeoDocResult(it) }
        }
        // Still challenged: refresh cf_clearance in a real WebView (single-flight; on failure the
        // previous cookies are restored so a working session is never destroyed).
        val bypassed = fetchCeoViaWebView(url, referer, force = forceBypass || priority)
        return CeoDocResult(bypassed, failed = bypassed == null)
    }

    // Avoids stalling every request on the Cloudflare WebView when the .ceo site is unreachable.
    private suspend fun fetchCeoDocumentSafe(url: String, referer: String? = "$CEO_URL/"): Document? {
        if (System.currentTimeMillis() < ceoRetryAfter) return null
        val result = fetchCeoDocument(url, referer)
        if (result.document != null) {
            ceoRetryAfter = 0L
            return result.document
        }
        if (result.failed) ceoRetryAfter = System.currentTimeMillis() + CEO_RETRY_COOLDOWN_MS
        return null
    }

    // User-initiated page loads must never be blocked by the home-tab cooldown, and they get the
    // dedicated client so they do not queue behind background tab requests.
    private suspend fun fetchCeoDocumentForLoad(url: String): Document? {
        ceoRetryAfter = 0L
        val first = fetchCeoDocument(url, "$CEO_URL/", forceBypass = true, priority = true)
        first.document?.let { return it }
        // One cheap direct retry: a challenge/refresh can finish while the first call was failing.
        delay(350L)
        val retry = ceoDocOrNull(ceoDirectGet(url, "$CEO_URL/", priority = true))
        if (retry != null) {
            ceoRetryAfter = 0L
            return retry
        }
        return null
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
        title = ADDED_EPISODE_REGEX.replace(title, "")
        title = TRAILING_AUDIO_REGEX.replace(title, "")
        title = title.trim().trimEnd('-', ':', '|', '/', ',', '(', '[').trim()
        return title.ifBlank { normalized }
    }

    private fun ceoTitleType(rawTitle: String): TvType {
        return if (SERIES_TITLE_REGEX.containsMatchIn(rawTitle)) TvType.TvSeries else TvType.Movie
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

    private fun ceoArticleRawTitle(article: Element): String {
        val link = article.selectFirst("a.post-image[href], h2.title a[href], h2 a[href], a[href]")
        return link?.attr("title")?.trim()?.takeIf { it.isNotBlank() }
            ?: article.selectFirst("h2.title, h2")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: article.selectFirst("img[alt]")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
            ?: article.selectFirst("a[href]")?.text()?.trim().orEmpty()
    }

    private fun Element.toCeoSearchResponse(): SearchResponse? {
        val link = selectFirst("a.post-image[href], h2.title a[href], h2 a[href], a[href]") ?: return null
        val rawHref = link.attr("href").trim().takeIf { it.isNotBlank() } ?: return null
        val rawTitle = ceoArticleRawTitle(this).takeIf { it.isNotBlank() } ?: return null
        val title = cleanDisplayTitle(rawTitle).ifBlank { rawTitle }
        val poster = selectFirst("img.wp-post-image, img")?.let { img ->
            img.attr("data-src").ifBlank { img.attr("src") }.trim()
        }?.takeIf { it.isNotBlank() && !it.startsWith("data:") }?.let { absoluteUrl("$CEO_URL/", it) }

        return newMovieSearchResponse(title, absoluteUrl("$CEO_URL/", rawHref), ceoTitleType(rawTitle)) {
            this.posterUrl = poster
        }
    }

    private fun sbsCardTitle(card: Element): String {
        return card.selectFirst(".mo-title")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: card.selectFirst("a[href]")?.attr("title")?.trim()?.takeIf { it.isNotBlank() }
            ?: card.text().trim()
    }

    private fun Element.toSbsSearchResponse(): SearchResponse? {
        val link = selectFirst("a.mo-title[href], a.mo-poster[href], a[href]") ?: return null
        val href = absoluteUrl("$SBS_URL/", link.attr("href").trim())
        if (!href.startsWith("http")) return null
        val rawTitle = sbsCardTitle(this).takeIf { it.isNotBlank() } ?: return null
        val title = cleanDisplayTitle(rawTitle).ifBlank { rawTitle }
        val poster = selectFirst("img")?.let { img ->
            img.attr("data-src").ifBlank { img.attr("src") }.trim()
        }?.takeIf { it.isNotBlank() && !it.startsWith("data:") }?.let { absoluteUrl("$SBS_URL/", it) }
        val type = if (SERIES_TITLE_REGEX.containsMatchIn(rawTitle)) TvType.TvSeries else TvType.Movie
        return newMovieSearchResponse(title, href, type) {
            this.posterUrl = poster
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // 1) moviesmod.ceo (Cloudflare solved through an attached WebView)
        val ceo = runCatching { fetchCeoMainPage(page, request.data) }
            .onFailure { Log.e(TAG, "ceo main page failed: ${it.message}") }
            .getOrNull()
        if (ceo != null && ceo.items.isNotEmpty()) {
            return newHomePageResponse(request.name, ceo.items, ceo.hasNext)
        }
        // 2) moviesmod.sbs mirror (no Cloudflare challenge, direct MP4 links)
        val sbs = runCatching { fetchSbsMainPage(page, request.data) }
            .onFailure { Log.e(TAG, "sbs main page failed: ${it.message}") }
            .getOrNull()
        if (sbs != null && sbs.items.isNotEmpty()) {
            return newHomePageResponse(request.name, sbs.items, sbs.hasNext)
        }
        // 3) last resort: old moviesmod.cfd home page
        if (request.data.isBlank()) {
            val legacy = fetchLegacyMainPage(page, "")
            if (legacy != null) {
                return newHomePageResponse(request.name, legacy.items, legacy.hasNext)
            }
        }
        return newHomePageResponse(request.name, emptyList(), false)
    }

    private suspend fun fetchCeoMainPage(page: Int, tab: String): MainPageResult? {
        val path = tab.trim().trim('/')
        val base = if (path.isBlank()) "$CEO_URL/" else "$CEO_URL/$path/"
        val url = if (page <= 1) base else "${base}page/$page/"
        val document = fetchCeoDocumentSafe(url, "$CEO_URL/") ?: return null
        val items = document.select("article.latestPost").mapNotNull { it.toCeoSearchResponse() }.distinctBy { it.url }
        if (items.isEmpty()) return null
        val nextMarker = "/page/${page + 1}/"
        val hasNext = document.selectFirst("a.next.page-numbers[href], a.nextpostslink[href], .pagination a.next[href]") != null ||
            document.select(".pagination a[href], .nav-links a[href]").any { a ->
                val href = a.attr("href")
                val text = a.text().trim().lowercase()
                href.contains(nextMarker) || text == "next" || text == "›" || text == "»" || text == "التالي"
            }
        return MainPageResult(items, hasNext)
    }

    private fun sbsCategoryFor(tab: String): String {
        return when (tab.trim().trim('/')) {
            "web-series" -> "category/hindi-web-series"
            "tv-series" -> "category/popular-tv-shows"
            "movies/hollywood", "movies/hollywood/english-movies" -> "category/hollywood-english-movies"
            "movies/hindi-movies" -> "category/bollywood-movies"
            "dual-audio", "multi-audio" -> "category/hollywood-hindi-dubbed-movies"
            "anime" -> "category/cartoon-movies"
            "tv-shows-by-genre/drama-series" -> "category/popular-tv-shows"
            else -> ""
        }
    }

    private suspend fun sbsGetDocument(url: String): Pair<String, Document>? {
        val res = runCatching {
            app.get(url, headers = baseHeaders(), referer = "$SBS_URL/", timeout = 15)
        }.onFailure { Log.e(TAG, "sbs get failed $url: ${it.message}") }.getOrNull() ?: return null
        if (res.code !in 200..299) return null
        val document = res.document
        if (isCloudflareChallenge(document)) return null
        return res.url.ifBlank { url } to document
    }

    private suspend fun fetchSbsMainPage(page: Int, tab: String): MainPageResult? {
        val category = sbsCategoryFor(tab)
        val base = if (category.isBlank()) "$SBS_URL/" else "$SBS_URL/$category/"
        val url = if (page <= 1) base else "$base?page=$page"
        val document = sbsGetDocument(url)?.second ?: return null
        val items = document.select("article.mo-card").mapNotNull { it.toSbsSearchResponse() }.distinctBy { it.url }
        if (items.isEmpty()) return null
        val nextMarker = "page=${page + 1}"
        val hasNext = document.select("a[href]").any { a ->
            val href = a.attr("href")
            val rel = a.attr("rel").lowercase()
            href.contains(nextMarker) || rel == "next" || a.hasClass("next")
        }
        return MainPageResult(items, hasNext)
    }

    private suspend fun fetchSbsSearch(query: String): List<RawSearchItem> {
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val document = sbsGetDocument("$SBS_URL/?q=$encoded")?.second ?: return emptyList()
        return document.select("article.mo-card").mapNotNull { el ->
            val response = el.toSbsSearchResponse() ?: return@mapNotNull null
            RawSearchItem(response, sbsCardTitle(el).lowercase())
        }.distinctBy { it.response.url }
    }

    private suspend fun fetchLegacyMainPage(page: Int, tab: String): MainPageResult? {
        val path = tab.trim().trimStart('/')
        val url = when {
            path.isBlank() -> if (page <= 1) "$LEGACY_URL/" else "$LEGACY_URL/?page=$page"
            path.contains("?") -> "$LEGACY_URL/$path" + if (page <= 1) "" else "&page=$page"
            else -> "$LEGACY_URL/$path" + if (page <= 1) "" else "?page=$page"
        }
        val document = runCatching {
            app.get(url, headers = baseHeaders(), referer = "$LEGACY_URL/", timeout = 15).document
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
                timeout = 15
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

    private fun parseCeoSearchDocument(document: Document): List<RawSearchItem> {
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

    private suspend fun fetchCeoSearch(query: String): List<RawSearchItem> {
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        // Plain request first: some queries/edges let it through. When Cloudflare challenges the
        // search path, return empty without touching cookies or the WebView;
        // fetchCeoSearchViaWebView handles that case non-destructively.
        val res = ceoDirectGet("$CEO_URL/?s=$encoded", "$CEO_URL/", priority = true) ?: return emptyList()
        if (res.code !in 200..299) return emptyList()
        val document = runCatching { Jsoup.parse(res.text, res.url) }.getOrNull() ?: return emptyList()
        if (isCloudflareChallenge(document)) return emptyList()
        return parseCeoSearchDocument(document)
    }

    // moviesmod.ceo search is protected by a Cloudflare WAF managed challenge that a valid
    // cf_clearance does not bypass for plain HTTP requests. Load the search URL in the attached
    // WebView, solve the challenge there, and parse the results page the WebView rendered.
    private suspend fun fetchCeoSearchViaWebView(query: String): List<RawSearchItem> {
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val document = fetchCeoViaWebView(
            url = "$CEO_URL/search/$encoded",
            referer = "$CEO_URL/",
            captureHtml = true
        ) ?: return emptyList()
        return parseCeoSearchDocument(document)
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
        // 1) moviesmod.ceo is the real live site, so search it first: plain request, then the
        //    attached-WebView flow when Cloudflare challenges the /search/ path.
        val ceoDirect = runCatching { fetchCeoSearch(q) }
            .onFailure { Log.e(TAG, "ceo search failed: ${it.message}") }
            .getOrDefault(emptyList())
        if (ceoDirect.isNotEmpty()) return ceoDirect.map { it.response }.distinctBy { it.url }
        val ceoWebView = runCatching { fetchCeoSearchViaWebView(q) }
            .onFailure { Log.e(TAG, "ceo webview search failed: ${it.message}") }
            .getOrDefault(emptyList())
        if (ceoWebView.isNotEmpty()) return ceoWebView.map { it.response }.distinctBy { it.url }
        // 2) moviesmod.sbs mirror (plain HTTP, same catalogue)
        val sbsDirect = runCatching { fetchSbsSearch(q) }.getOrDefault(emptyList())
        if (sbsDirect.isNotEmpty()) return sbsDirect.map { it.response }.distinctBy { it.url }
        // 3) old moviesmod.cfd mirror
        val legacyDirect = fetchSearch(q)
        if (legacyDirect.isNotEmpty()) return legacyDirect.map { it.response }.distinctBy { it.url }
        // 4) token-by-token fallback (matches e.g. "king 2026" -> "king")
        val ceoTokens = tokenSearch(q) { fetchCeoSearch(it) }
        if (ceoTokens.isNotEmpty()) return ceoTokens.distinctBy { it.url }
        val sbsTokens = tokenSearch(q) { fetchSbsSearch(it) }
        if (sbsTokens.isNotEmpty()) return sbsTokens.distinctBy { it.url }
        return tokenSearch(q) { fetchSearch(it) }.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val host = hostOf(url)
        if (host.contains("moviesmod.sbs")) {
            val res = runCatching {
                app.get(url, headers = baseHeaders(), referer = "$SBS_URL/", timeout = 20)
            }.getOrNull() ?: throw Exception("تعذر تحميل الصفحة: $url")
            if (res.code !in 200..299) throw Exception("تعذر تحميل الصفحة: $url")
            return loadSbs(url, res.document)
        }
        val ceoHost = isCeoHost(url)
        val document = if (ceoHost) {
            fetchCeoDocumentForLoad(url)
        } else {
            runCatching {
                app.get(url, headers = baseHeaders(), referer = "$LEGACY_URL/", timeout = 20).document
            }.getOrNull()
        }
        if (document == null) {
            // Could not read the .ceo article (Cloudflare): serve the same title from a mirror.
            if (ceoHost) loadMirrorBySlug(url)?.let { return it }
            if (ceoHost) {
                throw Exception("تعذر تحميل الصفحة: $url\nفشل تجاوز حماية Cloudflare على moviesmod.ceo ولم تتوفر نسخة بديلة على المرايا. أعد المحاولة بعد قليل.")
            }
            throw Exception("تعذر تحميل الصفحة: $url")
        }

        val looksLikeCeo = ceoHost || document.selectFirst(
            ".entry-content a.maxbutton[href], .entry-content a[href*='modpro.blog'], .entry-content a[href*='modrefer.in']"
        ) != null
        return if (looksLikeCeo) loadCeo(url, document) else loadLegacy(url, document)
    }

    // "https://moviesmod.ceo/download-harry-potter-season-1-english-hindi-480p-720p-1080p/"
    // -> "harry potter season 1": drop "download", languages, qualities and release tags.
    private fun slugQueryFromCeoUrl(url: String): String {
        val slug = runCatching { URI(url).path.orEmpty() }.getOrNull().orEmpty()
            .trim('/').substringAfterLast('/')
        if (slug.isBlank()) return ""
        var text = runCatching { URLDecoder.decode(slug.replace('-', ' '), "UTF-8") }
            .getOrDefault(slug.replace('-', ' '))
        text = SPACES_REGEX.replace(text, " ").trim()
            .replace(Regex("""^(?i)download\s+"""), "").trim()
        val stop = SLUG_STOP_REGEX.find(text)?.range?.first ?: text.length
        return text.substring(0, stop).trim().trimEnd('-', ':', '|', '/', ',').trim()
    }

    private fun queryTokens(text: String): Set<String> =
        SEARCH_TOKEN_REGEX.findAll(text.lowercase()).map { it.value }
            .filter { it.length >= 2 && it !in SEARCH_STOP_WORDS }.toSet()

    private fun pickBestSearchMatch(query: String, items: List<SearchResponse>): SearchResponse? {
        val wanted = queryTokens(query)
        if (wanted.isEmpty()) return items.firstOrNull()
        return items.maxByOrNull { item ->
            val have = queryTokens(item.name)
            val overlap = wanted.count { it in have }
            overlap * 10 - (have.size - overlap).coerceAtLeast(0)
        }?.takeIf { item -> queryTokens(item.name).any { it in wanted } }
    }

    private fun hasPlayableSources(loaded: LoadResponse): Boolean {
        if (loaded is TvSeriesLoadResponse) return loaded.episodes.any { !it.data.isNullOrBlank() }
        val data = (loaded as? MovieLoadResponse)?.dataUrl ?: return false
        val parsed = runCatching { parseJson<LoadData>(data) }.getOrNull() ?: return false
        return parsed.sources.isNotEmpty()
    }

    private suspend fun loadMirrorBySlug(ceoUrl: String): LoadResponse? {
        val query = slugQueryFromCeoUrl(ceoUrl)
        if (query.length < 3) return null
        Log.i(TAG, "ceo article fetch failed, trying mirrors for \"$query\"")
        // 1) moviesmod.sbs (modern mirror, direct MP4 links through mmdl.fun)
        runCatching {
            val candidates = fetchSbsSearch(query).map { it.response }
            val best = pickBestSearchMatch(query, candidates) ?: return@runCatching null
            val (finalUrl, doc) = sbsGetDocument(best.url) ?: return@runCatching null
            loadSbs(finalUrl, doc).takeIf { hasPlayableSources(it) }
        }.onFailure { Log.e(TAG, "sbs fallback failed for $ceoUrl: ${it.message}") }.getOrNull()?.let { return it }
        // 2) moviesmod.cfd (legacy mirror)
        runCatching {
            val candidates = fetchSearch(query).map { it.response }
            val best = pickBestSearchMatch(query, candidates) ?: return@runCatching null
            val res = app.get(best.url, headers = baseHeaders(), referer = "$LEGACY_URL/", timeout = 20)
            if (res.code !in 200..299) return@runCatching null
            val doc = res.document
            if (isCloudflareChallenge(doc)) return@runCatching null
            loadLegacy(best.url, doc).takeIf { hasPlayableSources(it) }
        }.onFailure { Log.e(TAG, "legacy fallback failed for $ceoUrl: ${it.message}") }.getOrNull()?.let { return it }
        return null
    }

    private suspend fun loadSbs(url: String, document: Document): LoadResponse {
        val rawTitle = document.selectFirst("h1")?.text()?.trim().orEmpty()
        val title = cleanDisplayTitle(rawTitle).ifBlank { document.title().substringBefore(" - ").trim().ifBlank { "Unknown" } }
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
        val plot = document.selectFirst("meta[name=description]")?.attr("content")?.trim()
        val yearRegex = Regex("""\b(19|20)\d{2}\b""")
        val year = yearRegex.find(title)?.value?.toIntOrNull()

        // Series pages list every episode as an mmdl.fun?ep=SxxEyy link.
        val groups = java.util.TreeMap<Int, java.util.TreeMap<Int, MutableList<LinkSource>>>()
        for (a in document.select("a[href*='mmdl.fun'][href*='ep=']")) {
            val href = absoluteUrl(url, a.attr("href").trim())
            val epMatch = SBS_EP_KEY_REGEX.find(href) ?: continue
            val season = epMatch.groupValues[1].toIntOrNull() ?: 1
            val epNum = epMatch.groupValues[2].toIntOrNull() ?: continue
            if (epNum <= 0) continue
            val label = if (a.hasClass("mo-dlbtn")) "Download Links" else "MMDL"
            val source = LinkSource(url = href, label = label, button = "Fast Server", flow = "mmdl")
            val list = groups.getOrPut(season) { java.util.TreeMap() }.getOrPut(epNum) { mutableListOf() }
            if (list.none { urlKey(it.url) == urlKey(href) }) list.add(source)
        }
        if (groups.isNotEmpty()) {
            val episodes = mutableListOf<Episode>()
            for (seasonEntry in groups.entries) {
                val season = seasonEntry.key
                for (epEntry in seasonEntry.value.entries) {
                    val epNum = epEntry.key
                    val epName = "Episode $epNum"
                    val data = LoadData(url, "$title · $epName", epEntry.value).toJson()
                    episodes.add(newEpisode(data) {
                        this.name = epName
                        this.season = season
                        this.episode = epNum
                        this.posterUrl = poster
                    })
                }
            }
            if (episodes.isNotEmpty()) {
                return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.plot = plot
                    this.year = year
                }
            }
        }

        // Movie pages: h3 "<Title> {Hindi} 720p x264 [3.64 GB]" followed by a.mo-dlbtn -> mmdl.fun/download/...
        val sources = mutableListOf<LinkSource>()
        var heading = ""
        for (el in document.select("h1, h2, h3, h4, a.mo-dlbtn[href]")) {
            if (el.tagName().lowercase() in listOf("h1", "h2", "h3", "h4")) {
                val clean = SPACES_REGEX.replace(el.text().trim(), " ")
                if (clean.isNotBlank()) heading = clean
                continue
            }
            val href = absoluteUrl(url, el.attr("href").trim())
            if (!href.startsWith("http") || href.contains("?ep=", true)) continue
            val label = ceoQualityLabel(heading).ifBlank { "Download" }
            if (sources.none { urlKey(it.url) == urlKey(href) }) {
                sources.add(LinkSource(url = href, label = label, button = cleanServerText(el.text()), flow = "mmdl"))
            }
        }
        val data = LoadData(url, title, sources).toJson()
        return newMovieLoadResponse(title, url, TvType.Movie, data) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
        }
    }

    // Builds a short quality label (e.g. "480p x264 [210MB] · Hindi-English") from a .ceo heading.
    private fun ceoQualityLabel(raw: String): String {
        var s = SPACES_REGEX.replace(raw.trim(), " ")
        if (s.isBlank()) return ""
        s = s.replace(Regex("""(?i)^Download\s+"""), "")
        s = ADDED_EPISODE_REGEX.replace(s, "")
        s = ADDED_EPISODE_PAREN_REGEX.replace(s, "")
        s = SPACES_REGEX.replace(s, " ").trim()
        val q = QUALITY_WORD_REGEX.find(s)
        if (q != null && q.range.first > 0) {
            val prefix = s.substring(0, q.range.first)
            val tail = s.substring(q.range.first).trim()
            val audio = braceGroup(prefix)
            val combined = if (audio.isNotBlank() && !tail.contains(audio, true)) "$tail · $audio" else tail
            return combined.trim('-', '|', '/', ',', '·').trim().ifBlank { tail }
        }
        s = s.replace(Regex("""(?i)^(?:S\d{1,2}|Season\s*\d+(?:\s*[-–]\s*\d+)?)\s*"""), "")
        s = s.replace("{", "").replace("}", "")
        return SPACES_REGEX.replace(s, " ").trim().trim('-', '|', '/', ',')
    }

    // Parses the heading + maxbutton pairs of a .ceo article:
    //   movies:   h4 "Download <title> ... 480p ..." + a.maxbutton-download-links  -> links.modpro.blog
    //   series:   h3 "S01 / Season 1 ... 720p ..."   + a.maxbutton-episode-links/batch-zip -> episodes.modpro.blog
    private fun extractCeoBlocks(document: Document, pageUrl: String): List<CeoBlock> {
        val content = document.selectFirst(".entry-content") ?: document.body() ?: return emptyList()
        val blocks = mutableListOf<CeoBlock>()
        val seen = mutableSetOf<String>()
        var heading = ""
        for (el in content.select("h1, h2, h3, h4, h5, a[href]")) {
            if (el.tagName().lowercase() in listOf("h1", "h2", "h3", "h4", "h5")) {
                val clean = SPACES_REGEX.replace(el.text().trim(), " ")
                if (clean.isNotBlank()) heading = clean
                continue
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
            val classes = el.className().lowercase()
            val button = cleanServerText(el.text())
            if (button.contains("comment", true) || button.contains("login", true)) continue
            val kind = when {
                classes.contains("episode-links") -> "episode"
                classes.contains("batch-zip") -> "batch"
                classes.contains("download-links") -> "movie"
                classes.contains("maxbutton") && (host.contains("modpro.blog") || host.contains("thenaukriadda")) -> {
                    if (heading.contains("season", true) || SERIES_TITLE_REGEX.containsMatchIn(heading)) "episode" else "movie"
                }
                host.contains("modpro.blog") && EPS_MODPRO_HOST_REGEX.containsMatchIn(abs) -> {
                    if (host.startsWith("episodes.")) "episode" else "movie"
                }
                else -> continue
            }
            val label = ceoQualityLabel(heading).ifBlank { button }.ifBlank { "Server" }
            val key = "$abs|$kind|$label"
            if (!seen.add(key)) continue
            blocks.add(
                CeoBlock(
                    label = label,
                    url = abs,
                    kind = kind,
                    button = button,
                    season = SEASON_NUMBER_REGEX.find(heading)?.groupValues?.getOrNull(1)?.toIntOrNull()
                )
            )
        }
        return blocks
    }

    // Parses an episodes.modpro.blog/archives/NNN page: hidden per-episode links live in h3 anchors
    // ("Episode 1", "Episode 2", ...) while unreachable episode pages carry "All Episodes Batch"
    // (and, on Batch/Zip pages, "Fast Server 1/2 (G-Drive)" mirrors) anchors.
    // A page can list several servers for the same episode, so every anchor is kept.
    private fun parseModproEpisodes(page: FetchedPage): CeoParsedPage {
        val doc = page.document
        val base = page.url.ifBlank { "$CEO_URL/" }
        val batches = mutableListOf<CeoEpisodeAnchor>()
        val episodes = linkedMapOf<Int, MutableList<CeoEpisodeAnchor>>()
        val seen = mutableSetOf<String>()
        for (a in doc.select("a[href]")) {
            val href = a.attr("href").trim()
            if (href.isBlank() || href.startsWith("#")) continue
            val abs = absoluteUrl(base, unwrapTranslateUrl(href))
            if (!abs.startsWith("http") || !abs.contains("sid=", true)) continue
            if (!hostOf(abs).contains("thenaukriadda")) continue
            if (a.parents().any { it.hasClass("alert-danger") }) continue
            val ownText = SPACES_REGEX.replace(a.text().trim(), " ")
            val headingText = a.parents()
                .firstOrNull { it.tagName().lowercase() in listOf("h2", "h3", "h4") }
                ?.let { SPACES_REGEX.replace(it.text().trim(), " ") }.orEmpty()
            val text = ownText.ifBlank { headingText }
            if (text.contains("comment", true)) continue
            if (!seen.add(abs)) continue
            val epNum = EPISODE_LABEL_REGEX.find(ownText)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: EPISODE_LABEL_REGEX.find(headingText)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (epNum != null && epNum > 0) {
                episodes.getOrPut(epNum) { mutableListOf() }
                    .add(CeoEpisodeAnchor(epNum, text.ifBlank { "Episode $epNum" }, abs))
            } else {
                batches.add(CeoEpisodeAnchor(0, text.ifBlank { "Batch" }, abs))
            }
        }
        return CeoParsedPage(
            batches = batches.distinctBy { it.url },
            episodes = episodes.mapValues { (_, list) -> list.distinctBy { it.url } }
        )
    }

    // Loads one representative archive page of a season just to discover the episode numbers.
    private suspend fun discoverSeasonPage(seasonBlocks: List<CeoBlock>): CeoParsedPage? {
        val episodeRefs = seasonBlocks.filter { it.kind == "episode" }
        var fallback: CeoParsedPage? = null
        if (episodeRefs.isNotEmpty()) {
            for (ref in episodeRefs) {
                val page = runCatching { fetchModproPage(ref.url) }.getOrNull() ?: continue
                val parsed = runCatching { parseModproEpisodes(page) }.getOrNull() ?: continue
                if (parsed.episodes.isNotEmpty()) return parsed
                if (fallback == null && parsed.batches.isNotEmpty()) fallback = parsed
            }
            if (fallback != null) return fallback
        }
        for (ref in seasonBlocks.filter { it.kind != "episode" }) {
            val page = runCatching { fetchModproPage(ref.url) }.getOrNull() ?: continue
            val parsed = runCatching { parseModproEpisodes(page) }.getOrNull() ?: continue
            if (parsed.episodes.isNotEmpty() || parsed.batches.isNotEmpty()) return parsed
        }
        return null
    }

    private suspend fun buildCeoEpisodes(
        pageUrl: String,
        seriesTitle: String,
        episodeBlocks: List<CeoBlock>,
        batchBlocks: List<CeoBlock>,
        poster: String?
    ): List<Episode> {
        if (episodeBlocks.isEmpty() && batchBlocks.isEmpty()) return emptyList()

        // episodes.modpro.blog rate-limits bursts (~5 requests/10s per IP), and a 38-season page
        // has 145 quality/batch blocks. So at load time fetch only ONE reference page per season to
        // learn the episode list; every quality/batch page stays a lazily-resolved "ceo-ref" source
        // that is fetched only when that episode is actually opened.
        val blocksBySeason = (episodeBlocks + batchBlocks).groupBy { it.season ?: 1 }
        val discovered = coroutineScope {
            val semaphore = Semaphore(12)
            blocksBySeason.entries.map { (season, seasonBlocks) ->
                async {
                    semaphore.withPermit { season to discoverSeasonPage(seasonBlocks) }
                }
            }.awaitAll().toMap()
        }

        val bySeason = java.util.TreeMap<Int, java.util.TreeMap<Int, MutableList<LinkSource>>>()
        for ((season, seasonBlocks) in blocksBySeason) {
            val parsed = discovered[season] ?: continue
            val seasonEpisodes = seasonBlocks.filter { it.kind == "episode" }
            val seasonBatches = seasonBlocks.filter { it.kind != "episode" }
            val seasonMap = bySeason.getOrPut(season) { java.util.TreeMap() }

            val episodeNumbers = parsed.episodes.keys.filter { it > 0 }.sorted()
            for (epNum in episodeNumbers) {
                val list = seasonMap.getOrPut(epNum) { mutableListOf() }
                for (block in seasonEpisodes) {
                    list.add(
                        LinkSource(
                            url = block.url,
                            label = block.label,
                            button = "Episode $epNum",
                            flow = "ceo-ref",
                            targetEpisode = epNum
                        )
                    )
                }
            }
            // "All Episodes Batch" is the full-season pack, so expose it as episode 0 before E01.
            // Include both the Batch/Zip blocks (ZIP pack) and the episode blocks' batch anchors (MKV pack).
            if (parsed.batches.isNotEmpty() || seasonBatches.isNotEmpty()) {
                val batchList = seasonMap.getOrPut(0) { mutableListOf() }
                for (block in seasonBlocks) {
                    batchList.add(
                        LinkSource(
                            url = block.url,
                            label = block.label,
                            button = "All Episodes Batch",
                            flow = "ceo-ref",
                            targetEpisode = 0
                        )
                    )
                }
            }
        }

        val episodes = mutableListOf<Episode>()
        for (seasonEntry in bySeason.entries) {
            val season = seasonEntry.key
            for (epEntry in seasonEntry.value.entries) {
                val epNum = epEntry.key
                val unique = epEntry.value.distinctBy { "${it.url}|${it.targetEpisode}" }
                if (unique.isEmpty()) continue
                val epName = if (epNum == 0) "جميع الحلقات" else "Episode $epNum"
                val data = LoadData(pageUrl, "$seriesTitle · $epName", unique).toJson()
                episodes.add(newEpisode(data) {
                    this.name = epName
                    this.season = season
                    this.episode = epNum
                    this.posterUrl = poster
                })
            }
        }

        return episodes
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

        val blocks = runCatching { extractCeoBlocks(document, url) }.getOrDefault(emptyList())
        val episodeBlocks = blocks.filter { it.kind == "episode" }
        val batchBlocks = blocks.filter { it.kind == "batch" }
        val movieBlocks = blocks.filter { it.kind == "movie" }
        val hasEpisodeButtons = document.selectFirst("a.maxbutton-episode-links, a.maxbutton-batch-zip") != null

        if (episodeBlocks.isNotEmpty() || batchBlocks.isNotEmpty() || hasEpisodeButtons) {
            val seriesTitle = title.replace(
                Regex("""(?i)\s*\(\s*season\s*[\d\s\-–&,]+\s*\)\s*$"""), ""
            ).trim().ifBlank { title }
            val episodes = withTimeoutOrNull(CEO_EPISODES_TIMEOUT_MS) {
                runCatching {
                    buildCeoEpisodes(url, seriesTitle, episodeBlocks, batchBlocks, poster)
                }.onFailure { Log.e(TAG, "ceo episodes failed for $url: ${it.message}") }.getOrDefault(emptyList())
            } ?: emptyList()
            if (episodes.isNotEmpty()) {
                return newTvSeriesLoadResponse(seriesTitle, url, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.plot = plot
                    this.tags = genres
                    this.year = year
                }
            }
        }

        val sources = (movieBlocks.ifEmpty { episodeBlocks + batchBlocks }).map {
            LinkSource(url = it.url, label = it.label, button = it.button, flow = "ceo")
        }.ifEmpty { extractCeoSources(document, url) }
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
        val sources = loadData.sources.distinctBy { "${it.url}|${it.targetEpisode}" }
        if (sources.isEmpty()) return false
        installDohDns()
        val emitted = ConcurrentHashMap.newKeySet<String>()
        val semaphore = Semaphore(CHAIN_CONCURRENCY)
        val collected = java.util.concurrent.ConcurrentLinkedQueue<ExtractorLink>()
        val collect: (ExtractorLink) -> Unit = { collected.add(it) }
        val results = coroutineScope {
            sources.map { source ->
                async {
                    val timeoutMs = if (
                        loadData.title.contains("جميع الحلقات") ||
                        source.button.contains("batch", true) ||
                        source.targetEpisode == 0
                    ) {
                        BATCH_SOURCE_TIMEOUT_MS
                    } else {
                        SOURCE_TIMEOUT_MS
                    }
                    runCatching {
                        withTimeoutOrNull(timeoutMs) {
                            when {
                                source.flow == "mmdl" -> processMmdlSource(source, loadData.title, collect, semaphore, emitted)
                                source.flow == "ceo" || source.flow == "ceo-ref" ->
                                    processCeoSource(source, loadData.title, collect, semaphore, emitted)
                                isLegacyFlowSource(source) -> processSource(source, collect)
                                else -> processCeoSource(source, loadData.title, collect, semaphore, emitted)
                            }
                        } ?: false
                    }.onFailure {
                        Log.e(TAG, "source failed ${source.url.take(100)}: ${it.message}")
                    }.getOrDefault(false)
                }
            }.awaitAll()
        }
        // Higher quality first; archives (zip/rar/7z) always go to the end of the list.
        val sortedLinks = collected.toList().sortedWith(
            compareBy<ExtractorLink> { isArchiveExtractorLink(it) }
                .thenByDescending { it.quality }
                .thenBy { it.name }
        )
        sortedLinks.forEach { callback(it) }
        return results.any { it } || sortedLinks.isNotEmpty()
    }

    private fun isArchiveExtractorLink(link: ExtractorLink): Boolean {
        val name = link.name.uppercase(Locale.US)
        if (name.contains("[ZIP]") || name.contains("[RAR]") || name.contains("[7Z]")) return true
        val path = runCatching { URI(link.url).path.orEmpty() }.getOrDefault("").lowercase(Locale.US)
        return path.endsWith(".zip") || path.endsWith(".rar") || path.endsWith(".7z")
    }

    private fun isLegacyFlowSource(source: LinkSource): Boolean {
        if (source.flow == "legacy") return true
        if (source.flow == "ceo" || source.flow == "ceo-ref" || source.flow == "mmdl") return false
        val host = hostOf(source.url)
        return !(host.contains("modpro.blog") || host.contains("thenaukriadda") ||
            host.contains("driveseed") || host.contains("modrefer"))
    }

    private suspend fun processMmdlSource(
        source: LinkSource,
        pageTitle: String,
        callback: (ExtractorLink) -> Unit,
        semaphore: Semaphore,
        emitted: MutableSet<String>
    ): Boolean {
        val mmdlUrl = source.url.trim()
        if (!mmdlUrl.startsWith("http")) return false
        val res = semaphore.withPermit {
            runCatching { app.get(mmdlUrl, headers = baseHeaders(), referer = "$SBS_URL/", timeout = 10) }.getOrNull()
        } ?: return false
        if (res.code !in 200..299) return false
        val doc = res.document
        val h1 = doc.selectFirst("h1")?.text()?.trim().orEmpty()
        val qh = doc.selectFirst(".qh")?.text()?.trim().orEmpty()
        val switch = doc.selectFirst(".mo-switch .on")?.text()?.trim().orEmpty()
        val pageText = SPACES_REGEX.replace(doc.body()?.text().orEmpty(), " ")
        val size = extractSizeLabel(qh) ?: extractSizeLabel(h1) ?: extractSizeLabel(pageText) ?: source.label
        val quality = qualityFromText(source.label, switch, qh, h1, pageTitle)
        val goAnchors = doc.select("a[href*='/go/']")
        var found = false
        for (a in goAnchors) {
            val goUrl = absoluteUrl(mmdlUrl, a.attr("href").trim())
            if (!goUrl.startsWith("http")) continue
            val loc = semaphore.withPermit {
                runCatching {
                    app.get(goUrl, headers = baseHeaders(), referer = mmdlUrl, allowRedirects = false, timeout = 8)
                }.getOrNull()
            } ?: continue
            val target = when {
                loc.code in 300..399 -> loc.headers["location"]?.trim()?.takeIf { it.isNotBlank() }
                    ?.let { absoluteUrl(goUrl, it) }
                loc.code in 200..299 -> goUrl
                else -> null
            } ?: continue
            if (!emitted.add(target)) continue
            val isDownloader = isVideoDownloaderLink(target, goUrl)
            val rawBadge = linkBadge(target, qh.ifBlank { h1 })
            val badge = if (isDownloader && rawBadge == "M3U8 / HLS") "VIDEO" else rawBadge
            val mode = if (isDownloader || isArchiveBadge(badge)) "Download" else "Watch"
            val titleLabel = listOf(h1.ifBlank { pageTitle }, size).filter { it.isNotBlank() }.joinToString(" · ")
            callback(newExtractorLink(
                source = "MoviesMod",
                name = "$titleLabel · [$mode] · [$badge]",
                url = target,
                type = if (badge == "M3U8 / HLS" && mode == "Watch") ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = goUrl
                this.quality = quality
                this.headers = mapOf("User-Agent" to UA, "Referer" to goUrl)
            })
            found = true
        }
        return found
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

    private suspend fun fetchModproPage(url: String): FetchedPage? {
        val now = System.currentTimeMillis()
        modproCache[url]?.let { (page, savedAt) ->
            if (now - savedAt < MODPRO_CACHE_MS) return page
        }
        val page = fetchModproPageNetwork(url) ?: return null
        if (modproCache.size > MODPRO_CACHE_MAX) modproCache.clear()
        modproCache[url] = page to now
        return page
    }

    private fun translateGoogUrl(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        val path = uri.path.orEmpty()
        val query = uri.query.orEmpty()
        val proxyHost = host.replace('.', '-')
        val sb = StringBuilder("https://$proxyHost.translate.goog$path")
        sb.append('?')
        if (query.isNotBlank()) sb.append(query).append('&')
        sb.append("_x_tr_sl=auto&_x_tr_tl=en&_x_tr_hl=en")
        return sb.toString()
    }

    // Links on translate.goog pages are rewritten to translate.google.com/website?...&u=<encoded>;
    // decode the real upstream URL so sid/episode parsing sees the same links as the direct page.
    private fun unwrapTranslateUrl(raw: String): String {
        val url = raw.trim()
        if (!url.contains("translate.google.com/website", true)) return url
        val query = url.substringAfter('?', "")
        for (part in query.split('&')) {
            val idx = part.indexOf('=')
            if (idx <= 0) continue
            if (part.substring(0, idx) != "u") continue
            val value = part.substring(idx + 1)
            // Keep literal '+' characters (sid tokens are URL-safe base64) instead of turning them into spaces.
            val decoded = runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrNull()
            if (!decoded.isNullOrBlank() && decoded.startsWith("http")) return decoded
        }
        return url
    }

    private fun noteModproRateLimit(retryAfter: String?, translate: Boolean) {
        val secs = retryAfter?.trim()?.toLongOrNull()?.takeIf { it > 0L } ?: 10L
        val waitMs = secs.coerceIn(1L, 12L) * 1000L + 250L
        val until = System.currentTimeMillis() + waitMs
        if (translate) {
            if (until > modproTranslateCooldownUntil) modproTranslateCooldownUntil = until
        } else {
            if (until > modproDirectCooldownUntil) modproDirectCooldownUntil = until
        }
    }

    private data class ModproFetchResult(
        val page: FetchedPage? = null,
        val fatal: Boolean = false
    )

    private data class ModproRawResponse(
        val code: Int,
        val body: String?,
        val retryAfter: String?
    )

    private suspend fun fetchModproClientRaw(url: String): ModproRawResponse? = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Referer", "$CEO_URL/")
                .build()
            modproClient.newCall(request).execute().use { response ->
                ModproRawResponse(
                    code = response.code,
                    body = if (response.code in 200..299) response.body?.string() else null,
                    retryAfter = response.header("Retry-After")
                )
            }
        }.onFailure { Log.e(TAG, "modpro client failed $url: ${it.message}") }.getOrNull()
    }

    private suspend fun tryModproDirect(url: String, skipNiceHttp: Boolean): ModproFetchResult {
        if (System.currentTimeMillis() < modproDirectCooldownUntil) return ModproFetchResult()
        if (!skipNiceHttp) {
            val res = runCatching {
                app.get(url, headers = baseHeaders(), referer = "$CEO_URL/", timeout = 10)
            }.getOrNull()
            if (res != null) {
                if (res.code == 429) {
                    noteModproRateLimit(res.headers["retry-after"], translate = false)
                    return ModproFetchResult()
                }
                if (res.code == 404 || res.code == 410) return ModproFetchResult(fatal = true)
                if (res.code in 200..299) {
                    val doc = runCatching { res.document }.getOrNull()
                    if (doc != null && !isCloudflareChallenge(doc)) {
                        return ModproFetchResult(page = FetchedPage(url = res.url.ifBlank { url }, text = res.text))
                    }
                }
            }
        }
        // Dedicated client: needed for links.modpro.blog when the ISP resolver drops that subdomain.
        val raw = fetchModproClientRaw(url) ?: return ModproFetchResult()
        if (raw.code == 429) {
            noteModproRateLimit(raw.retryAfter, translate = false)
            return ModproFetchResult()
        }
        if (raw.code == 404 || raw.code == 410) return ModproFetchResult(fatal = true)
        val body = raw.body
        if (raw.code in 200..299 && !body.isNullOrBlank()) {
            val doc = runCatching { Jsoup.parse(body, url) }.getOrNull()
            if (doc != null && !isCloudflareChallenge(doc)) {
                return ModproFetchResult(page = FetchedPage(url = url, text = body))
            }
        }
        return ModproFetchResult()
    }

    private suspend fun tryModproTranslate(url: String): ModproFetchResult {
        if (System.currentTimeMillis() < modproTranslateCooldownUntil) return ModproFetchResult()
        val proxyUrl = translateGoogUrl(url) ?: return ModproFetchResult()
        val res = runCatching {
            app.get(
                proxyUrl,
                headers = baseHeaders() + mapOf(
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
                ),
                referer = "$CEO_URL/",
                timeout = 10
            )
        }.getOrNull() ?: return ModproFetchResult()
        if (res.code == 429) {
            noteModproRateLimit(res.headers["retry-after"], translate = true)
            return ModproFetchResult()
        }
        if (res.code == 404 || res.code == 410) return ModproFetchResult(fatal = true)
        if (res.code !in 200..299) return ModproFetchResult()
        val text = res.text
        if (text.isBlank()) return ModproFetchResult()
        if (!text.contains("thenaukriadda", true) && !text.contains("sid=", true) &&
            !text.contains("entry-content", true)
        ) return ModproFetchResult()
        val doc = runCatching { Jsoup.parse(text, url) }.getOrNull() ?: return ModproFetchResult()
        if (isCloudflareChallenge(doc)) return ModproFetchResult()
        return ModproFetchResult(page = FetchedPage(url = url, text = text))
    }

    private suspend fun fetchModproPageNetwork(url: String): FetchedPage? {
        val host = hostOf(url)
        // links.modpro.blog (and any modpro host already seen failing system DNS) stalls on broken
        // ISP resolvers, so skip NiceHttp and go straight to the dedicated client.
        val skipNiceHttp = host.endsWith("modpro.blog") &&
            (host.startsWith("links.") || host in dnsFallbackHosts)
        val deadline = System.currentTimeMillis() + MODPRO_FETCH_DEADLINE_MS
        var attempt = 0
        while (true) {
            val direct = tryModproDirect(url, skipNiceHttp)
            direct.page?.let { return it }
            if (direct.fatal) return null
            // episodes.modpro.blog enforces Cloudflare 429 after ~5 hits/10s per IP; translate.goog
            // fetches the same page through Google's infrastructure and returns identical sid links.
            val translated = tryModproTranslate(url)
            translated.page?.let { return it }
            if (translated.fatal) return null

            val now = System.currentTimeMillis()
            if (now >= deadline) return null
            val waitDirect = (modproDirectCooldownUntil - now).coerceAtLeast(0L)
            val waitTranslate = (modproTranslateCooldownUntil - now).coerceAtLeast(0L)
            val waitMs = when {
                waitDirect == 0L && waitTranslate == 0L -> 400L + attempt * 250L
                waitDirect == 0L -> waitTranslate
                waitTranslate == 0L -> waitDirect
                else -> minOf(waitDirect, waitTranslate)
            }
            delay(waitMs.coerceIn(150L, 2500L))
            attempt++
        }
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
                timeout = 10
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
            app.get(sidUrl, headers = baseHeaders(), timeout = 10)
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
                    if (name.isNotEmpty()) goCookies[name] = rawValue
                }
                val next = runCatching {
                    app.get(
                        goUrl,
                        headers = baseHeaders(),
                        referer = "$THENAUKRI_URL/",
                        cookies = goCookies.toMap(),
                        timeout = 12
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
                // driveseed.org /r occasionally stalls for several seconds before answering,
                // so give it a longer budget and one retry instead of dropping the whole source.
                var next = runCatching {
                    app.get(
                        nextUrl,
                        headers = baseHeaders(),
                        referer = pageUrl,
                        cookies = jar.toMap(),
                        timeout = 12
                    )
                }.getOrNull()
                if (next == null || next.code !in 200..399) {
                    next = runCatching {
                        app.get(
                            nextUrl,
                            headers = baseHeaders(),
                            referer = pageUrl,
                            cookies = jar.toMap(),
                            timeout = 12
                        )
                    }.getOrNull()
                }
                if (next == null || next.code !in 200..399) return null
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

    // Caches resolved driveseed /file pages for a few minutes so reopening an episode/movie
    // does not repeat the whole sid -> landing -> hop -> driveseed chain.
    private suspend fun resolveSidPage(sidUrl: String): ResolvedDrivePage? {
        val now = System.currentTimeMillis()
        sidCache[sidUrl]?.let { (hit, savedAt) ->
            if (now - savedAt < SID_CACHE_MS) return hit
        }
        val (url, res) = withTimeoutOrNull(SID_CHAIN_TIMEOUT_MS) { resolveSidChain(sidUrl) } ?: return null
        val resolved = ResolvedDrivePage(url = url, page = FetchedPage(url = url, text = res.text))
        if (sidCache.size > 200) sidCache.clear()
        sidCache[sidUrl] = resolved to now
        return resolved
    }

    private fun collectSidLinks(page: FetchedPage, out: MutableSet<String>) {
        val base = page.url.ifBlank { "$THENAUKRI_URL/" }
        page.document.select("a[href]").forEach { a ->
            val href = a.attr("href").trim()
            if (href.isBlank() || href.startsWith("#")) return@forEach
            val abs = absoluteUrl(base, unwrapTranslateUrl(href))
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
        fileDoc: Document,
        source: LinkSource,
        pageTitle: String,
        callback: (ExtractorLink) -> Unit,
        emitted: MutableSet<String>,
        pollBudgetMs: Long = ZFILE_POLL_BUDGET_MS
    ): Boolean {
        val filePath = runCatching { URI(fileUrl).path.orEmpty() }.getOrDefault("")
        if (filePath.startsWith("/list/")) {
            // Batch page: a list of /file/<id> entries (e.g. all episodes of a season or zip mirrors)
            val listAnchors = fileDoc.select("a[href]").mapNotNull { a ->
                val abs = absoluteUrl(fileUrl, a.attr("href").trim())
                if (!abs.startsWith("http") || !hostOf(abs).contains("driveseed.org")) return@mapNotNull null
                val p = runCatching { URI(abs).path.orEmpty() }.getOrDefault("")
                if (p.startsWith("/file/") && p.length > "/file/".length) abs to a.text().trim() else null
            }.distinctBy { urlKey(it.first) }
            if (listAnchors.isEmpty()) return false
            val headingText = fileDoc.selectFirst("h3, h1, h2")?.text()?.trim().orEmpty()
            val listTitle = headingText.takeUnless { it.isBlank() || it.toLongOrNull() != null }
                ?: listAnchors.first().second.ifBlank { pageTitle }.ifBlank { source.label }
            val results = coroutineScope {
                listAnchors.map { (listFileUrl, _) ->
                    async {
                        val res = drivePermits.withPermit {
                            runCatching {
                                app.get(listFileUrl, headers = baseHeaders(), referer = fileUrl, timeout = 14)
                            }.getOrNull()
                        }
                        if (res == null || res.code !in 200..299) return@async false
                        runCatching {
                            collectDriveLinks(listFileUrl, res.document, source, listTitle, callback, emitted, pollBudgetMs)
                        }.onFailure { Log.e(TAG, "list file failed $listFileUrl: ${it.message}") }.getOrDefault(false)
                    }
                }.awaitAll()
            }
            return results.any { it }
        }

        val info = parseDriveFileInfo(fileDoc)
        val fileName = info.name.ifBlank { pageTitle }.ifBlank { source.label }.ifBlank { "Video" }
        val sizeText = extractSizeLabel(info.size) ?: info.size
        val quality = qualityFromText(source.label, fileName, fileDoc.title())
        val fileId = if (filePath.startsWith("/file/")) filePath.removePrefix("/file/").trim('/') else ""
        var found = false

        fun hasWorkers(doc: Document): Boolean =
            doc.select("a[href*='workers.dev'], [data-url*='workers.dev']").isNotEmpty()

        fun wfileCandidates(doc: Document, base: String, fallbackLabel: String): List<WorkerCandidate> {
            val out = mutableListOf<WorkerCandidate>()
            doc.select("a[href]").forEach { a ->
                val href = absoluteUrl(base, a.attr("href").trim())
                if (!href.startsWith("http") || !hostOf(href).contains("workers.dev")) return@forEach
                val text = cleanServerText(a.text())
                val label = text.takeIf {
                    it.isNotBlank() && !it.contains("download", true) && !it.contains("login", true)
                } ?: fallbackLabel
                out.add(WorkerCandidate(href, label))
            }
            // Some pages expose the direct URL only in data-url attributes.
            doc.select("[data-url]").forEach { el ->
                val href = absoluteUrl(base, el.attr("data-url").trim())
                if (!href.startsWith("http") || !hostOf(href).contains("workers.dev")) return@forEach
                out.add(WorkerCandidate(href, fallbackLabel))
            }
            return out.distinctBy { it.href }
        }

        fun zfileCandidates(doc: Document, base: String): List<WorkerCandidate> {
            val out = mutableListOf<WorkerCandidate>()
            doc.select("a[href]").forEach { a ->
                val href = absoluteUrl(base, a.attr("href").trim())
                if (!href.startsWith("http") || !hostOf(href).contains("workers.dev")) return@forEach
                val text = cleanServerText(a.text())
                // "Cloud Resume Download (Zip)" is a zipped copy (download only); "Original Download"
                // is the raw worker file (no Range support, often octet-stream/slow, so the probe
                // below demotes it to [Download] unless it really is a range-capable video stream).
                val isZip = text.contains("zip", true) || text.contains("resume", true)
                val label = if (isZip) "DriveSeed Zip" else "DriveSeed Original"
                val badge = if (isZip) "ZIP" else linkBadge(href, fileName)
                out.add(WorkerCandidate(href, label, badge))
            }
            doc.select("[data-url]").forEach { el ->
                val href = absoluteUrl(base, el.attr("data-url").trim())
                if (!href.startsWith("http") || !hostOf(href).contains("workers.dev")) return@forEach
                out.add(WorkerCandidate(href, "DriveSeed Original", linkBadge(href, fileName)))
            }
            return out.distinctBy { it.href }
        }

        suspend fun emitCandidate(candidate: WorkerCandidate, referer: String) {
            if (!emitted.add(candidate.href)) return
            val host = hostOf(candidate.href)
            // Some ISPs blackhole the whole workers.dev zone in DNS. app.baseClient gets a DoH
            // fallback (installDohDns) so the player can resolve them.
            if (host.endsWith(".workers.dev") && !isHostResolvable(host)) {
                Log.d(TAG, "skip unresolved worker host $host")
                return
            }
            // The player already saw this worker answer with an HTML error page (quota exceeded /
            // expired token); do not offer it again for a few minutes even if its probe was cached.
            if (host.endsWith(".workers.dev")) {
                val failedUntil = workerHostFailedUntil[host]
                if (failedUntil != null) {
                    if (System.currentTimeMillis() < failedUntil) {
                        Log.d(TAG, "skip recently failed worker host $host")
                        return
                    }
                    workerHostFailedUntil.remove(host, failedUntil)
                }
            }
            val badge = candidate.badgeOverride ?: linkBadge(candidate.href, fileName)
            // Cloudflare workers.dev wildcard DNS resolves even for dead workers, so an HTTP probe
            // is required: dead/expired/hanging workers are dropped instead of becoming black-screen
            // sources in the player.
            val probe = probeWorker(candidate.href, referer)
            if (!probe.ok) {
                Log.d(TAG, "skip dead worker host $host")
                return
            }
            // [Watch] when the probe returns a real binary payload of a video file (video/*,
            // range-capable, or octet-stream for a known video extension). Archives always stay
            // [Download] because no player can open a zip/rar/7z.
            val videoBadge = badge == "MKV" || badge == "MP4" || badge == "WEBM" || badge == "MOV" ||
                badge == "AVI" || badge == "M3U8 / HLS"
            val playable = !isArchiveBadge(badge) && probe.ok && (probe.video || probe.ranged || videoBadge)
            val mode = if (playable) "Watch" else "Download"
            callback(newExtractorLink(
                source = "MoviesMod",
                name = buildLinkName(fileName, candidate.label, sizeText, mode, badge),
                url = candidate.href,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = referer
                this.quality = quality
                this.headers = mapOf("User-Agent" to UA, "Referer" to referer)
            })
            found = true
        }

        suspend fun emitCandidates(candidates: List<WorkerCandidate>, referer: String) {
            if (candidates.isEmpty()) return
            coroutineScope {
                candidates.distinctBy { it.href }.map { candidate ->
                    async { emitCandidate(candidate, referer) }
                }.awaitAll()
            }
        }

        fun cachedWorkers(key: String): CachedWorkers? {
            val saved = workerListCache[key] ?: return null
            if (System.currentTimeMillis() - saved.savedAt >= WORKER_LIST_CACHE_TTL_MS) return null
            return saved
        }

        fun cacheWorkers(key: String, candidates: List<WorkerCandidate>, referer: String) {
            if (candidates.isEmpty()) return
            if (workerListCache.size > 300) workerListCache.clear()
            workerListCache[key] = CachedWorkers(candidates, referer, System.currentTimeMillis())
        }

        // Direct "Cloud Download" (r2.dev) links are progressive video streams (206 + video/*),
        // which the player plays reliably, so they are [Watch]. Archive payloads stay [Download].
        fileDoc.select("a[href]").forEach { a ->
            val href = absoluteUrl(fileUrl, a.attr("href").trim())
            if (!href.startsWith("http")) return@forEach
            val host = hostOf(href)
            if (!(host.endsWith(".r2.dev") || host.contains("r2.cloudflarestorage.com"))) return@forEach
            if (!emitted.add(href)) return@forEach
            val badge = linkBadge(href, fileName)
            val mode = if (isArchiveBadge(badge)) "Download" else "Watch"
            callback(newExtractorLink(
                source = "MoviesMod",
                name = buildLinkName(fileName, "DriveSeed Cloud", sizeText, mode, badge),
                url = href,
                type = if (badge == "M3U8 / HLS") ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = fileUrl
                this.quality = quality
                this.headers = mapOf("User-Agent" to UA, "Referer" to fileUrl)
            })
            found = true
        }

        // G-Drive mirrors are download-only links.
        fileDoc.select("a[href]").forEach { a ->
            val href = absoluteUrl(fileUrl, a.attr("href").trim())
            if (!href.startsWith("http")) return@forEach
            val host = hostOf(href)
            if (!(host.contains("drive.google.com") || host.contains("drive.usercontent.google.com") ||
                    host.contains("docs.google.com"))
            ) return@forEach
            if (!emitted.add(href)) return@forEach
            val badge = linkBadge(href, fileName)
            callback(newExtractorLink(
                source = "MoviesMod",
                name = buildLinkName(fileName, "G-Drive", sizeText, "Download", badge),
                url = href,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = fileUrl
                this.quality = quality
                this.headers = mapOf("User-Agent" to UA, "Referer" to fileUrl)
            })
            found = true
        }

        // Worker links exposed directly on the /file/ page (if any)
        emitCandidates(wfileCandidates(fileDoc, fileUrl, "DriveSeed Worker"), fileUrl)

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
        // The /wfile/ page exists only for files whose /file/ page links to it (older files answer
        // "Server or Feature is not Available"), so do not probe it blindly. /zfile/ is the
        // generation entry point and is probed by id when the /file/ page does not link it.
        if (fileId.isNotBlank() && zfileUrls.isEmpty()) {
            zfileUrls.add("$DRIVESEED_URL/zfile/$fileId")
        }

        // /wfile (worker mirrors + refresh form) and /zfile (original + zip mirrors) are independent
        // pages, so fetch them in parallel instead of one after the other.
        coroutineScope {
            val wfileJobs = wfileEntries.map { (wUrl, label) ->
                async {
                    val wKey = "w:$wUrl"
                    cachedWorkers(wKey)?.let { saved ->
                        emitCandidates(saved.candidates, saved.referer)
                        return@async
                    }
                    val subRes = drivePermits.withPermit {
                        runCatching {
                            app.get(wUrl, headers = baseHeaders(), referer = fileUrl, timeout = 14)
                        }.getOrNull()
                    } ?: return@async
                    if (subRes.code !in 200..299) return@async
                    var subDoc = subRes.document
                    var subFinalUrl = subRes.url.ifBlank { wUrl }
                    var workersReady = hasWorkers(subDoc)
                    if (!workersReady) {
                        val refreshForm = subDoc.selectFirst("form#refreshfile, form[action*='/refresh/']")
                        if (refreshForm != null) {
                            val action = absoluteUrl(subFinalUrl, refreshForm.attr("action"))
                            val refreshed = drivePermits.withPermit {
                                runCatching {
                                    app.post(
                                        action,
                                        data = encodeFormData(formFields(refreshForm)),
                                        headers = baseHeaders(),
                                        referer = subFinalUrl,
                                        cookies = subRes.cookies,
                                        timeout = 14
                                    )
                                }.getOrNull()
                            }
                            if (refreshed != null && refreshed.code in 200..299) {
                                val candidate = refreshed.document
                                if (hasWorkers(candidate)) {
                                    subDoc = candidate
                                    subFinalUrl = refreshed.url.ifBlank { action }
                                    workersReady = true
                                } else {
                                    extractJsRedirect(refreshed.text)?.let { redir ->
                                        val nextUrl = absoluteUrl(refreshed.url.ifBlank { action }, redir)
                                        val next = drivePermits.withPermit {
                                            runCatching {
                                                app.get(
                                                    nextUrl,
                                                    headers = baseHeaders(),
                                                    referer = refreshed.url.ifBlank { action },
                                                    cookies = refreshed.cookies,
                                                    timeout = 14
                                                )
                                            }.getOrNull()
                                        }
                                        if (next != null && next.code in 200..299) {
                                            subDoc = next.document
                                            subFinalUrl = next.url.ifBlank { nextUrl }
                                            workersReady = hasWorkers(subDoc)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (workersReady) {
                        val cands = wfileCandidates(subDoc, subFinalUrl, label)
                        cacheWorkers(wKey, cands, subFinalUrl)
                        emitCandidates(cands, subFinalUrl)
                    }
                }
            }
            val zfileJobs = zfileUrls.map { zUrl ->
                async {
                    val zKey = "z:$zUrl"
                    cachedWorkers(zKey)?.let { saved ->
                        emitCandidates(saved.candidates, saved.referer)
                        return@async
                    }
                    val subRes = drivePermits.withPermit {
                        runCatching {
                            app.get(zUrl, headers = baseHeaders(), referer = fileUrl, timeout = 14)
                        }.getOrNull()
                    } ?: return@async
                    if (subRes.code !in 200..299) return@async
                    val subDoc = subRes.document
                    if (hasWorkers(subDoc)) {
                        val zBase = subRes.url.ifBlank { zUrl }
                        val cands = zfileCandidates(subDoc, zBase)
                        cacheWorkers(zKey, cands, zBase)
                        emitCandidates(cands, zBase)
                        return@async
                    }
                    // Old /zfile/ pages show a "Generate Cloud Link" button that POSTs action=cloud
                    // with a per-page key; driveseed then prepares the link asynchronously (~10-40s).
                    val html = subRes.text
                    val key = Regex("""formData\.append\(\s*["']key["']\s*,\s*["']([^"']+)["']\s*\)""")
                        .find(html)?.groupValues?.getOrNull(1)
                    val canGenerate = subDoc.selectFirst("#cloud") != null || html.contains("Generate Cloud Link")
                    val initialText = subDoc.body()?.text().orEmpty()
                    val preparing = initialText.contains("Preparing", true) || initialText.contains("Starting...", true) ||
                        initialText.contains("Queued", true)
                    var posted = false
                    if (canGenerate && !key.isNullOrBlank()) {
                        val postRes = drivePermits.withPermit {
                            runCatching {
                                app.post(
                                    zUrl,
                                    data = encodeFormData(mapOf("action" to "cloud", "key" to key, "action_token" to "")),
                                    headers = baseHeaders() + mapOf(
                                        "x-token" to "driveseed.org",
                                        "Origin" to DRIVESEED_URL,
                                        "Referer" to zUrl,
                                        "Accept" to "*/*"
                                    ),
                                    referer = zUrl,
                                    cookies = subRes.cookies,
                                    timeout = 15
                                )
                            }.onFailure { Log.e(TAG, "zfile generate failed $zUrl: ${it.message}") }.getOrNull()
                        }
                        posted = postRes != null && postRes.code in 200..299 &&
                            !postRes.text.contains("\"error\":true", true)
                        if (postRes != null && postRes.code !in 200..299) {
                            Log.e(TAG, "zfile generate code=${postRes.code} $zUrl")
                        }
                    }
                    // Nothing to wait for (feature unavailable / login required / POST rejected).
                    if (!posted && !preparing) return@async
                    val started = System.currentTimeMillis()
                    val deadline = started + pollBudgetMs
                    var waitMs = ZFILE_POLL_FIRST_MS
                    while (System.currentTimeMillis() < deadline) {
                        delay(waitMs)
                        waitMs = ZFILE_POLL_NEXT_MS
                        val poll = drivePermits.withPermit {
                            runCatching {
                                app.get(
                                    zUrl,
                                    headers = baseHeaders() + mapOf("Cache-Control" to "no-cache"),
                                    referer = fileUrl,
                                    timeout = 14
                                )
                            }.getOrNull()
                        } ?: continue
                        if (poll.code !in 200..299) continue
                        val pollDoc = poll.document
                        if (hasWorkers(pollDoc)) {
                            val zBase = poll.url.ifBlank { zUrl }
                            val cands = zfileCandidates(pollDoc, zBase)
                            cacheWorkers(zKey, cands, zBase)
                            emitCandidates(cands, zBase)
                            break
                        }
                        // The Preparing page always contains a hidden "Failed to generate" template
                        // text, so only treat it as finished/failed when the page is back at its
                        // initial "Generate Cloud Link" state.
                        val pollText = pollDoc.body()?.text().orEmpty()
                        val backToGenerate = pollDoc.selectFirst("#cloud") != null ||
                            pollText.contains("Generate Cloud Link")
                        if (backToGenerate && System.currentTimeMillis() - started >= 5000L) break
                    }
                }
            }
            (wfileJobs + zfileJobs).awaitAll()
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
        if (source.flow == "ceo-ref" && source.targetEpisode >= 0) {
            // Deferred source: fetch the block page now and pick only the anchors for this episode
            // (targetEpisode == 0 means All Episodes Batch).
            val blockPage = semaphore.withPermit { fetchModproPage(startUrl) } ?: return false
            val parsed = runCatching { parseModproEpisodes(blockPage) }.getOrNull() ?: return false
            val anchors = if (source.targetEpisode == 0) {
                // All-Episodes (ZIP batch): every batch anchor is used (All Episodes Batch plus
                // Fast Server / G-Drive mirrors) so no download mirror is missed; duplicates are
                // removed by urlKey after resolving the chains below.
                parsed.batches
            } else {
                parsed.episodes[source.targetEpisode].orEmpty()
            }
            for (anchor in anchors) sidLinks.add(anchor.url)
            if (sidLinks.isEmpty()) return false
        } else if (startHost.contains("thenaukriadda")) {
            sidLinks.add(unwrapTranslateUrl(startUrl))
        } else if (isDriveTargetUrl(startUrl)) {
            directFiles.add(startUrl)
        } else {
            val startPage = semaphore.withPermit { fetchModproPage(startUrl) } ?: return false
            val finalUrl = startPage.url.ifBlank { startUrl }
            val finalHost = hostOf(finalUrl)
            if (finalHost.contains("thenaukriadda")) {
                sidLinks.add(finalUrl)
            } else if (isDriveTargetUrl(finalUrl)) {
                directFiles.add(finalUrl)
            }
            collectSidLinks(startPage, sidLinks)
            if (sidLinks.isEmpty() && directFiles.isEmpty()) {
                val raw = startPage.text.replace("\\/", "/")
                Regex("""https?://[^"'\s<>]+thenaukriadda[^"'\s<>]*\?sid=[^"'\s<>&]+""")
                    .findAll(raw)
                    .forEach { m ->
                        val cleaned = unescapeJsString(m.value).trim()
                        if (cleaned.startsWith("http")) sidLinks.add(cleaned)
                    }
            }
        }
        if (sidLinks.isEmpty() && directFiles.isEmpty()) return false
        val isBatchSource = source.targetEpisode == 0 ||
            source.button.contains("batch", true) ||
            pageTitle.contains("جميع الحلقات")
        val pollBudgetMs = if (isBatchSource) BATCH_ZFILE_POLL_BUDGET_MS else ZFILE_POLL_BUDGET_MS

        // Phase 1: resolve every sid chain in parallel (one translate hop + redirect each).
        val resolvedTargets = coroutineScope {
            sidLinks.map { sid ->
                async {
                    semaphore.withPermit {
                        runCatching { resolveSidPage(sid) }
                            .onFailure { Log.e(TAG, "sid chain failed $sid: ${it.message}") }
                            .getOrNull()
                    }
                }
            }.awaitAll().filterNotNull()
        }
        // Phase 2: group targets. A /list/ page already covers every /file/<id> it lists, so those
        // /file/ targets (and Fast Server / G-Drive mirrors that resolve to the same /file/<id>)
        // are skipped instead of being fetched and zfile-polled twice.
        val listFileKeys = ConcurrentHashMap.newKeySet<String>()
        val listTargets = LinkedHashMap<String, ResolvedDrivePage>()
        val fileTargets = LinkedHashMap<String, String>()
        for (target in resolvedTargets) {
            val key = urlKey(target.url)
            val path = runCatching { URI(target.url).path.orEmpty() }.getOrDefault("")
            if (path.startsWith("/list/")) {
                listTargets.putIfAbsent(key, target)
                target.page.document.select("a[href]").forEach { a ->
                    val abs = absoluteUrl(target.url, a.attr("href").trim())
                    if (!isDriveTargetUrl(abs)) return@forEach
                    val ap = runCatching { URI(abs).path.orEmpty() }.getOrDefault("")
                    if (ap.startsWith("/file/")) listFileKeys.add(urlKey(abs))
                }
            } else if (path.startsWith("/file/")) {
                fileTargets.putIfAbsent(key, target.url)
            }
        }
        for (fileUrl in directFiles) {
            val key = urlKey(fileUrl)
            if (key !in listFileKeys) fileTargets.putIfAbsent(key, fileUrl)
        }
        val extraFileUrls = fileTargets.filterKeys { it !in listFileKeys }.values.toList()
        if (listTargets.isEmpty() && extraFileUrls.isEmpty()) return false
        // Phase 3: collect drive pages once per unique target.
        val collectResults = coroutineScope {
            val jobs = mutableListOf<Deferred<Boolean>>()
            for (target in listTargets.values) {
                jobs += async {
                    semaphore.withPermit {
                        runCatching {
                            collectDriveLinks(target.url, target.page.document, source, pageTitle, callback, emitted, pollBudgetMs)
                        }.onFailure { Log.e(TAG, "driveseed collect failed ${target.url}: ${it.message}") }.getOrDefault(false)
                    }
                }
            }
            for (fileUrl in extraFileUrls) {
                jobs += async {
                    semaphore.withPermit {
                        val res = runCatching {
                            app.get(fileUrl, headers = baseHeaders(), referer = "$DRIVESEED_URL/", timeout = 10)
                        }.getOrNull()
                        if (res == null || res.code !in 200..299) return@withPermit false
                        runCatching {
                            collectDriveLinks(fileUrl, res.document, source, pageTitle, callback, emitted, pollBudgetMs)
                        }.onFailure { Log.e(TAG, "driveseed collect failed $fileUrl: ${it.message}") }.getOrDefault(false)
                    }
                }
            }
            jobs.awaitAll()
        }
        return collectResults.any { it }
    }

    private suspend fun processSource(source: LinkSource, callback: (ExtractorLink) -> Unit): Boolean {
        val cloudUrl = source.url
        val doc = runCatching {
            app.get(cloudUrl, headers = baseHeaders(), referer = "$LEGACY_URL/", timeout = 20).document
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
                app.get(href, headers = baseHeaders(), referer = cloudUrl, timeout = 15).url
            }.getOrNull()
            if (goFileUrl.isNullOrBlank()) return false
            return extractGoFile(goFileUrl, serverLabel, fileName, quality, sizeLabel, callback)
        }

        val res = runCatching {
            app.get(href, headers = baseHeaders(), referer = cloudUrl, allowRedirects = false, timeout = 15)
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
                timeout = 10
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
                timeout = 8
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
                headers = mapOf("User-Agent" to UA),
                timeout = 10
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
                timeout = 15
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
            // GoFile links are account-gated downloads (not plain progressive streams).
            val mode = "Download"
            val sizeText = if (item.size > 0) formatBytes(item.size) else sizeLabel.ifBlank { extractSizeLabel(item.name).orEmpty() }
            val fileQuality = if (isArchive) quality else qualityFromText(primary, item.name, fileName).let {
                if (it != Qualities.Unknown.value) it else quality
            }
            callback(newExtractorLink(
                source = "MoviesMod",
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
            app.get(url, headers = baseHeaders(), referer = referer, timeout = 15)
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
        val host = hostOf(url)
        // G-Drive / pixeldrain / GoFile are download pages rather than playable video streams.
        // r2.dev (DriveSeed Cloud) serves 206 video/* progressive streams and plays in ExoPlayer,
        // so it stays [Watch] when the file is a video and [Download] only for archives.
        val downloadOnlyHost = host.contains("drive.google.com") || host.contains("drive.usercontent.google.com") ||
            host.contains("docs.google.com") || host.contains("pixeldrain") || host.contains("gofile.io")
        // [Watch] is only for links the player can actually open: HLS manifests and progressive video files.
        val watchable = !isDownloader && !isArchiveBadge(badge) && !downloadOnlyHost &&
            (badge == "M3U8 / HLS" || badge == "MP4" || badge == "MKV" || badge == "WEBM" ||
                badge == "MOV" || badge == "AVI")
        val isM3u8 = watchable && badge == "M3U8 / HLS"
        val mode = if (watchable) "Watch" else "Download"
        val primary = fileName.ifBlank { label }.ifBlank { "Video" }
        val headers = mutableMapOf("User-Agent" to UA)
        if (!referer.isNullOrBlank()) headers["Referer"] = referer
        callback(newExtractorLink(
            source = "MoviesMod",
            name = buildLinkName(primary, serverLabel, sizeLabel, mode, badge),
            url = url,
            type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        ) {
            this.referer = referer ?: ""
            this.quality = quality
            this.headers = headers
        })
    }

    private fun isArchiveBadge(badge: String): Boolean =
        badge == "ZIP" || badge == "RAR" || badge == "7Z"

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
        // Archives are checked first: worker zips often carry names like "file.mkv.zip" and
        // "Cloud Resume Download (Zip)" workers carry the archive name only in the URL tail.
        val archive = ARCHIVE_NAME_REGEX.find(cleanName)?.groupValues?.getOrNull(1)
            ?: ARCHIVE_NAME_REGEX.find(cleanUrl)?.groupValues?.getOrNull(1)
        if (archive != null) {
            return when (archive) {
                "zip" -> "ZIP"
                "rar" -> "RAR"
                else -> "7Z"
            }
        }
        return when {
            cleanUrl.contains(".m3u8") || cleanName.contains(".m3u8") || cleanName.contains("hls") -> "M3U8 / HLS"
            cleanUrl.contains(".mp4") || cleanName.contains(".mp4") -> "MP4"
            cleanUrl.contains(".mkv") || cleanName.contains(".mkv") -> "MKV"
            cleanUrl.contains(".webm") || cleanName.contains(".webm") -> "WEBM"
            cleanUrl.contains(".mov") || cleanName.contains(".mov") -> "MOV"
            cleanUrl.contains(".avi") || cleanName.contains(".avi") -> "AVI"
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

    private suspend fun isHostResolvable(host: String): Boolean {
        val lower = host.trim().lowercase()
        if (lower.isBlank()) return false
        val now = System.currentTimeMillis()
        hostResolvableCache[lower]?.let { (ok, savedAt) ->
            val ttl = if (ok) HOST_RESOLVE_OK_TTL_MS else HOST_RESOLVE_FAIL_TTL_MS
            if (now - savedAt < ttl) return ok
        }
        val ok = withContext(Dispatchers.IO) {
            runCatching { dohDns.lookup(lower).isNotEmpty() }.getOrDefault(false)
        }
        if (hostResolvableCache.size > 300) hostResolvableCache.clear()
        hostResolvableCache[lower] = ok to now
        return ok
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
