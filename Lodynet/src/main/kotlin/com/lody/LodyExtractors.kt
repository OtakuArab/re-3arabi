package com.lody

import android.util.Log
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Built-in extractors for Lodynet playback servers.
 * Every embed is resolved locally (no dependency on external extractor APIs).
 */
object LodyExtractors {
    private const val TAG = "LodyExtractors"
    const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private fun clean(raw: String): String = raw.trim()
        .replace("\\/", "/")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("\\u0026", "&")
        .replace("\\u002F", "/")
        .replace("\\u002f", "/")
        .let { if (it.startsWith("//")) "https:$it" else it }

    private fun hostOf(url: String): String = runCatching { URI(url).host.orEmpty().lowercase() }.getOrDefault("")

    private fun originOf(url: String): String = runCatching {
        val uri = URI(url)
        val port = if (uri.port > 0) ":${uri.port}" else ""
        "${uri.scheme}://${uri.host}$port"
    }.getOrDefault("")

    private fun appendToken(url: String, token: String): String {
        val t = token.trim()
        if (t.isEmpty()) return url
        return when {
            url.contains("?") -> url + (if (t.startsWith("?")) "&" + t.substring(1) else if (t.startsWith("&")) t else "&$t")
            t.startsWith("?") -> url + t
            t.startsWith("&") -> url + "?" + t.substring(1)
            else -> "$url?$t"
        }
    }

    private fun qualityFromHeight(height: Int): Int = when {
        height >= 2160 -> Qualities.P2160.value
        height >= 1440 -> Qualities.P1440.value
        height >= 1080 -> Qualities.P1080.value
        height >= 720 -> Qualities.P720.value
        height >= 480 -> Qualities.P480.value
        height >= 360 -> Qualities.P360.value
        height >= 240 -> Qualities.P240.value
        else -> Qualities.Unknown.value
    }

    private fun qualityOf(text: String?): Int {
        if (text.isNullOrBlank()) return Qualities.Unknown.value
        Regex("""(2160|1440|1080|800|720|480|360|240)\s*[pP]""").find(text)?.groupValues?.get(1)?.toIntOrNull()?.let {
            return qualityFromHeight(it)
        }
        return runCatching { getQualityFromName(text) }.getOrDefault(Qualities.Unknown.value)
    }

    private suspend fun emit(
        callback: (ExtractorLink) -> Unit,
        source: String,
        name: String,
        url: String,
        type: ExtractorLinkType,
        referer: String,
        quality: Int,
        headers: Map<String, String> = emptyMap()
    ) {
        if (url.isBlank() || !url.startsWith("http")) return
        val finalHeaders = LinkedHashMap<String, String>()
        finalHeaders.putAll(headers)
        finalHeaders["User-Agent"] = headers["User-Agent"] ?: UA
        if (referer.isNotBlank()) finalHeaders["Referer"] = referer
        callback(
            newExtractorLink(
                source = source,
                name = name,
                url = url,
                type = type
            ) {
                this.referer = referer
                this.quality = quality
                this.headers = finalHeaders
            }
        )
    }

    private fun findMediaUrls(text: String): List<String> {
        val out = LinkedHashSet<String>()
        val normalized = text.replace("\\/", "/").replace("&amp;", "&")
        Regex("""file\s*:\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE).findAll(normalized).forEach {
            val u = clean(it.groupValues[1])
            if (u.contains(".m3u8", true) || u.contains(".mp4", true)) out.add(u)
        }
        Regex("""["']?(?:hls4|hls3|hls2|hls|file|src|url)["']?\s*[:=]\s*["']([^"']+\.(?:m3u8|mp4)[^"']*)["']""", RegexOption.IGNORE_CASE).findAll(normalized).forEach {
            out.add(clean(it.groupValues[1]))
        }
        Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE).findAll(normalized).forEach {
            out.add(clean(it.value))
        }
        Regex("""(?<![:\w])/[^\s"'<>\\]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE).findAll(normalized).forEach {
            out.add(it.value)
        }
        return out.filter { it.isNotBlank() && !it.contains("/srt/") }.toList()
    }

    suspend fun extract(
        url: String,
        referer: String? = null,
        serverName: String? = null,
        tokenVidlo: String = "",
        tokenPlus1: String = "",
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val emitted = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        var any = false
        val dedup: (ExtractorLink) -> Unit = { link ->
            val key = link.url.trim()
            if (key.isNotEmpty() && emitted.add(key)) {
                any = true
                callback(link)
            }
        }
        runCatching {
            extractInternal(
                rawUrl = clean(url),
                referer = referer?.let { clean(it) },
                serverName = serverName,
                tokenVidlo = tokenVidlo,
                tokenPlus1 = tokenPlus1,
                subtitleCallback = subtitleCallback,
                callback = dedup,
                depth = 0
            )
        }.onFailure { Log.d(TAG, "extract failed for $url: ${it.message}") }
        return any
    }

    /** Maps host patterns to exact Lodynet server display names. */
    private fun resolveLodynetServerName(host: String, originalName: String?): String {
        val lower = host.lowercase()
        return when {
            lower.contains("vidlo.") || lower == "vidlo.us" -> "ViD LO"
            lower.contains("nuvorel.") || lower.contains("rubyvidhub.") -> "watchvideo"
            lower.contains("megamax.") -> "Megamx"
            lower.contains("vinovo.") -> "Vinovo"
            lower.contains("uqload.") -> "Uqload"
            lower.contains("vidmoly.") -> "Listeamed"
            lower.contains("adblocktape.") || lower.contains("streamtape.") || lower.contains("shavetape.") -> "Jaw"
            lower.contains("embedorigin.") || lower.contains("larhu") -> "Larhu"
            lower.contains("voe.sx") -> "Upnshare"
            lower.contains("ok.ru") -> "ok.ru"
            lower.contains("dsvplay.") || lower.contains("my3cloud.") -> "Doodws"
            lower.contains("hgcloud.") || lower.contains("mixdrop.top") -> "Playersb"
            lower.contains("morencius.") || lower.contains("vidhidevip.") -> "VidHide"
            lower.contains("mixdrop.st") || lower.contains("mixdroop.") -> "Ninjastm"
            lower.contains("vk.ru") -> "Fembed"
            lower.contains("bysezejataos.") -> "playtube"
            else -> originalName?.takeIf { it.isNotBlank() } ?: lower.removePrefix("www.").substringBefore(".")
        }
    }

    private suspend fun extractInternal(
        rawUrl: String,
        referer: String?,
        serverName: String?,
        tokenVidlo: String,
        tokenPlus1: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        depth: Int
    ): Boolean {
        var counted = false
        val tracked: (ExtractorLink) -> Unit = { counted = true; callback(it) }
        if (rawUrl.isBlank() || !rawUrl.startsWith("http")) return false
        val host = hostOf(rawUrl)
        val origin = originOf(rawUrl).ifBlank { "https://$host" }
        val refererSafe = referer?.takeIf { it.isNotBlank() } ?: "$origin/"
        // Use the exact Lodynet server name for display
        val displayName = resolveLodynetServerName(host, serverName)

        val handled = when {
            host.contains("vidlo.") || host == "vidlo.us" -> {
                val target = if (tokenVidlo.isNotBlank()) appendToken(rawUrl, tokenVidlo) else rawUrl
                extractVidLo(target, refererSafe, displayName, tracked)
            }
            host.contains("nuvorel.") || host.contains("rubyvidhub.") -> {
                val target = if (tokenVidlo.isNotBlank()) appendToken(rawUrl, tokenVidlo) else rawUrl
                extractVidLo(target, refererSafe, displayName, tracked)
            }
            host.contains("megamax.") -> {
                if (depth < 2) extractMegaMax(rawUrl, refererSafe, displayName, subtitleCallback, tracked, depth)
                else false
            }
            host.contains("vinovo.") -> extractVinovo(rawUrl, refererSafe, displayName, tracked)
            host.contains("uqload.") -> extractUqload(rawUrl, refererSafe, displayName, tracked)
            host.contains("vidmoly.") -> extractVidmoly(rawUrl, refererSafe, displayName, tracked)
            host.contains("adblocktape.") || host.contains("streamtape.") || host.contains("shavetape.") -> {
                extractStreamTape(rawUrl, refererSafe, displayName, tracked)
            }
            host.contains("embedorigin.") || host.contains("larhu") -> extractLarhu(rawUrl, refererSafe, displayName, tracked)
            else -> false
        }
        if (handled || counted) return true
        if (depth > 1) return false

        val universalOk = runCatching {
            UniversalExtractor.extract(
                url = rawUrl,
                referer = refererSafe,
                subtitleCallback = subtitleCallback,
                callback = tracked,
                serverName = serverName
            )
        }.getOrDefault(false)
        return universalOk || counted
    }

    // ------------------------------------------------------------------
    // VidLo / watchvideo (VidHide-like HLS/MP4 setup)
    // ------------------------------------------------------------------
    private suspend fun extractVidLo(
        url: String,
        referer: String,
        label: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val origin = originOf(url)
        val res = runCatching {
            app.get(
                url,
                headers = mapOf(
                    "User-Agent" to UA,
                    "Referer" to referer,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    "Accept-Language" to "ar,en;q=0.9"
                ),
                timeout = 30
            )
        }.getOrNull() ?: return false
        val html = res.text
        val combined = runCatching { ArabicExtractorUtils.unpackScripts(html) }.getOrDefault(html)
        val links = (findMediaUrls(html) + findMediaUrls(combined)).distinct()
        var emitted = false
        for (link in links) {
            val full = clean(link)
                .let { if (it.startsWith("/")) origin + it else it }
            val q = qualityOf(full)
            val isHls = full.contains(".m3u8", true)
            emit(
                callback, "LodyNet", "$label [${if (isHls) "HLS" else "MP4"}]", full,
                if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
                origin + "/", q
            )
            emitted = true
        }
        return emitted
    }

    // ------------------------------------------------------------------
    // MegaMax (Laravel + Inertia; /iframe/HASH partial reload streams)
    // ------------------------------------------------------------------
    private suspend fun extractMegaMax(
        url: String,
        referer: String,
        label: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        depth: Int
    ): Boolean {
        val res = runCatching {
            app.get(
                url,
                headers = mapOf(
                    "User-Agent" to UA,
                    "Referer" to referer,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
                ),
                timeout = 30
            )
        }.getOrNull() ?: return false
        val origin = originOf(res.url.ifBlank { url })
        var pageJson: JSONObject? = parseInertiaPage(res.text)
        if (pageJson == null) return false
        var component = pageJson.optString("component")
        var version = pageJson.optString("version")
        var streams = pageJson.optJSONObject("props")?.optJSONObject("streams")

        if (streams == null || streams.optJSONArray("data") == null) {
            val inertiaJson = runCatching {
                app.get(
                    res.url.ifBlank { url },
                    headers = mapOf(
                        "User-Agent" to UA,
                        "Referer" to url,
                        "Accept" to "text/html, application/xhtml+xml",
                        "X-Inertia" to "true",
                        "X-Inertia-Version" to version,
                        "X-Inertia-Partial-Component" to component,
                        "X-Inertia-Partial-Data" to "streams",
                        "X-Requested-With" to "XMLHttpRequest"
                    ),
                    timeout = 30
                )
            }.getOrNull()
            if (inertiaJson != null) {
                val body = inertiaJson.text.trim()
                val obj = runCatching { JSONObject(body) }.getOrNull()
                if (obj != null) {
                    pageJson = obj
                    component = obj.optString("component", component)
                    version = obj.optString("version", version)
                    streams = obj.optJSONObject("props")?.optJSONObject("streams")
                    if (body.startsWith("<")) {
                        val parsed = parseInertiaPage(body)
                        if (parsed != null) streams = parsed.optJSONObject("props")?.optJSONObject("streams")
                    }
                } else if (body.startsWith("<")) {
                    val parsed = parseInertiaPage(body)
                    if (parsed != null) streams = parsed.optJSONObject("props")?.optJSONObject("streams")
                }
            }
        }
        val data = streams?.optJSONArray("data") ?: return false

        data class Candidate(val quality: Int, val label: String, val driver: String, val link: String)
        val candidates = ArrayList<Candidate>()
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val resText = item.optString("resolution")
            val itemLabel = item.optString("label").ifBlank { resText }
            val height = resText.substringAfter("x", "").toIntOrNull()
                ?: Regex("""(\d{3,4})""").find(itemLabel)?.groupValues?.get(1)?.toIntOrNull()
                ?: 0
            val q = qualityFromHeight(height)
            val mirrors = item.optJSONArray("mirrors") ?: continue
            for (j in 0 until mirrors.length()) {
                val m = mirrors.optJSONObject(j) ?: continue
                val raw = m.optString("link").trim()
                if (raw.isBlank()) continue
                val link = if (raw.startsWith("//")) "https:$raw" else raw
                if (!link.startsWith("http")) continue
                val driver = m.optString("driver").ifBlank { "mirror" }
                candidates.add(Candidate(q, itemLabel, driver, link))
            }
        }
        if (candidates.isEmpty()) return false

        // Prefer higher quality labels, take the best two qualities and up to 10 mirrors.
        val bestLabels = candidates.sortedByDescending { it.quality }
            .map { it.label }.distinct().take(2).toSet()
        val selected = candidates.filter { it.label in bestLabels }
            .sortedByDescending { it.quality }
            .distinctBy { it.link }
            .take(10)

        var any = false
        selected.amap { c ->
            val ok = withTimeoutOrNull(22_000L) {
                try {
                    extractInternal(
                        rawUrl = c.link,
                        referer = "$origin/",
                        serverName = "MegaMax ${c.label} ${c.driver}",
                        tokenVidlo = "",
                        tokenPlus1 = "",
                        subtitleCallback = subtitleCallback,
                        callback = { link ->
                            any = true
                            callback(link)
                        },
                        depth = depth + 1
                    )
                } catch (_: Exception) {
                    false
                }
            } ?: false
            ok
        }
        return any
    }

    private fun parseInertiaPage(html: String): JSONObject? {
        val regex = Regex(
            """<script[^>]*data-page\s*=\s*["']app["'][^>]*>(.*?)</script>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        )
        val raw = regex.find(html)?.groupValues?.get(1)?.trim()
            ?: Regex(
                """<[^>]*data-page\s*=\s*["'](\{[^"']*\})["'][^>]*>""",
                RegexOption.IGNORE_CASE
            ).find(html)?.groupValues?.get(1)?.replace("&quot;", "\"")?.replace("&amp;", "&")
            ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    // ------------------------------------------------------------------
    // Vinovo: POST /api/file/url/CODE -> token -> data-base/stream/token (MP4)
    // ------------------------------------------------------------------
    private suspend fun extractVinovo(
        url: String,
        referer: String,
        label: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val origin = originOf(url)
        val res = runCatching {
            app.get(url, headers = mapOf("User-Agent" to UA, "Referer" to referer), timeout = 30)
        }.getOrNull() ?: return false
        val html = res.text
        val activeOrigin = originOf(res.url.ifBlank { url }).ifBlank { origin }
        val token = Regex("""<meta\s+name=["']token["']\s+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)
            ?: Regex("""["']token["']\s*:\s*["']([^"']+)["']""").find(html)?.groupValues?.get(1)
            ?: return false
        val code = Regex("""<meta\s+name=["']file_code["']\s+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)
            ?: Regex("""/e/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.get(1)
            ?: return false
        val base = Regex("""data-base=["']([^"']+)["']""").find(html)?.groupValues?.get(1)?.trim()
            ?: origin
        val api = runCatching {
            app.post(
                "$activeOrigin/api/file/url/$code",
                data = mapOf("recaptcha" to "", "token" to token),
                headers = mapOf(
                    "User-Agent" to UA,
                    "Referer" to res.url.ifBlank { url },
                    "Origin" to activeOrigin,
                    "X-Requested-With" to "XMLHttpRequest",
                    "Accept" to "application/json, text/javascript, */*; q=0.01"
                ),
                timeout = 30
            ).text
        }.getOrNull() ?: return false
        val streamToken = runCatching { JSONObject(api).optString("token") }.getOrDefault("")
        if (streamToken.isBlank()) return false
        val streamUrl = "${base.trimEnd('/')}/stream/$streamToken"
        val title = Regex("""data-title=["']([^"']+)["']""").find(html)?.groupValues?.get(1).orEmpty()
        val q = qualityOf(title)
        emit(
            callback, "LodyNet", "$label [MP4]", streamUrl, ExtractorLinkType.VIDEO,
            res.url.ifBlank { url }, q,
            mapOf("Referer" to res.url.ifBlank { url }, "Accept" to "*/*")
        )
        return true
    }

    // ------------------------------------------------------------------
    // Uqload: GET embed -> POST /dl (op=embed&file_code=CODE&auto=1&referer=..)
    // ------------------------------------------------------------------
    private suspend fun extractUqload(
        url: String,
        referer: String,
        label: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val origin = originOf(url)
        val res = runCatching {
            app.get(url, headers = mapOf("User-Agent" to UA, "Referer" to referer), timeout = 30)
        }.getOrNull()
        val path = runCatching { URI(url).path }.getOrDefault("")
        val code = path.substringBeforeLast(".html").trimEnd('/').substringAfterLast("/").substringAfterLast("-")
            .ifBlank { Regex("""/(?:e|embed-)([A-Za-z0-9]+)""").find(url)?.groupValues?.get(1).orEmpty() }
        val action = res?.text?.let {
            Regex("""<form[^>]+action=["']([^"']+)["']""").find(it)?.groupValues?.get(1)
        }?.ifBlank { "/dl" } ?: "/dl"
        if (code.isBlank()) return false
        val postUrl = if (action.startsWith("http")) action else origin + (if (action.startsWith("/")) action else "/$action")
        val postRes = runCatching {
            app.post(
                postUrl,
                data = mapOf(
                    "op" to "embed",
                    "file_code" to code,
                    "auto" to "1",
                    "referer" to referer
                ),
                headers = mapOf(
                    "User-Agent" to UA,
                    "Referer" to url,
                    "Origin" to origin,
                    "X-Requested-With" to "XMLHttpRequest",
                    "Accept" to "*/*",
                    "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8"
                ),
                timeout = 30
            )
        }.getOrNull() ?: return false
        val raw = postRes.text.replace("\\/", "/")
        val combined = runCatching { ArabicExtractorUtils.unpackScripts(raw) }.getOrDefault(raw)
        val links = (findMediaUrls(raw) + findMediaUrls(combined)).distinct()
        var emitted = false
        for (link in links) {
            val full = clean(link).let { if (it.startsWith("/")) origin + it else it }
            val isHls = full.contains(".m3u8", true)
            emit(
                callback, "LodyNet", "$label [${if (isHls) "HLS" else "MP4"}]", full,
                if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
                "$origin/", qualityOf(full)
            )
            emitted = true
        }
        return emitted
    }

    // ------------------------------------------------------------------
    // Vidmoly: sources: [{ file: 'https://.../master.m3u8' }]
    // ------------------------------------------------------------------
    private suspend fun extractVidmoly(
        url: String,
        referer: String,
        label: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val origin = originOf(url)
        val res = runCatching {
            app.get(url, headers = mapOf("User-Agent" to UA, "Referer" to referer), timeout = 30)
        }.getOrNull() ?: return false
        val html = res.text
        val direct = Regex("""sources\s*:\s*\[\s*\{\s*file\s*:\s*['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)
        val combined = runCatching { ArabicExtractorUtils.unpackScripts(html) }.getOrDefault(html)
        val links = LinkedHashSet<String>()
        if (!direct.isNullOrBlank()) links.add(clean(direct))
        links.addAll(findMediaUrls(html))
        links.addAll(findMediaUrls(combined))
        val m3u8 = links.firstOrNull { it.contains(".m3u8", true) }
        if (m3u8 != null) {
            emit(callback, "LodyNet", "$label [HLS]", clean(m3u8), ExtractorLinkType.M3U8, "$origin/", qualityOf(m3u8))
            return true
        }
        val mp4 = links.firstOrNull { it.contains(".mp4", true) }
        if (mp4 != null) {
            emit(callback, "LodyNet", "$label [MP4]", clean(mp4), ExtractorLinkType.VIDEO, "$origin/", qualityOf(mp4))
            return true
        }
        return false
    }

    // ------------------------------------------------------------------
    // StreamTape clones (adblocktape / streamtape / shavetape)
    // ------------------------------------------------------------------
    private suspend fun extractStreamTape(
        url: String,
        referer: String,
        label: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val origin = originOf(url)
        val code = Regex("""/(?:e|v)/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.get(1) ?: return false
        var html = runCatching {
            app.get("$origin/e/$code/", headers = mapOf("User-Agent" to UA, "Referer" to referer), timeout = 30).text
        }.getOrNull().orEmpty()
        if (!html.contains("ideoolink", true) && !html.contains("robotlink", true)) {
            html = runCatching {
                app.get(url, headers = mapOf("User-Agent" to UA, "Referer" to referer), timeout = 30).text
            }.getOrNull().orEmpty()
        }
        if (html.isBlank()) return false
        val targets = ArrayList<String>()
        val assignment = Regex(
            """getElementById\(['"](?:ideoo?link|robotlink|botlink)['"]\)\.innerHTML\s*=\s*(.+?);""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        )
        for (m in assignment.findAll(html)) {
            val value = evalJsConcat(m.groupValues[1])
            if (value != null && (value.contains("get_video", true) || value.contains(".mp4", true) || value.contains(".m3u8", true))) {
                targets.add(value)
            }
        }
        val candidates = targets.distinct().filter {
            val u = if (it.startsWith("//")) "https:$it" else it
            u.startsWith("http") && (u.contains(originOf(u).substringAfter("://").substringBefore("/"), true))
        }
        if (candidates.isEmpty()) return false
        val best = candidates.lastOrNull { it.contains("get_video", true) } ?: candidates.last()
        var full = clean(best)
        val directLink = if (full.contains("&stream=")) full else "$full&stream=1"
        if (!full.contains(".mp4", true) && !full.contains(".m3u8", true)) {
            emit(
                callback, "LodyNet", "$label [MP4]", directLink, ExtractorLinkType.VIDEO,
                "$origin/", Qualities.P720.value,
                mapOf("User-Agent" to UA, "Referer" to "$origin/e/$code/")
            )
            return true
        }
        val isHls = full.contains(".m3u8", true)
        emit(
            callback, "LodyNet", "$label [${if (isHls) "HLS" else "MP4"}]", full,
            if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
            "$origin/", qualityOf(full)
        )
        return true
    }

    /** Evaluates simple JS string concatenations with chained .substring(n) calls. */
    private fun evalJsConcat(expr: String): String? {
        return try {
            val literal = Regex("""'((?:\\.|[^'\\])*)'|"((?:\\.|[^"\\])*)"""")
            val out = StringBuilder()
            var found = false
            for (m in literal.findAll(expr)) {
                found = true
                var value = (m.groups[1]?.value ?: m.groups[2]?.value ?: "")
                    .replace("\\'", "'")
                    .replace("\\\"", "\"")
                    .replace("\\\\", "\\")
                    .replace("\\/", "/")
                var pos = m.range.last + 1
                while (pos < expr.length) {
                    val rest = expr.substring(pos)
                    val sub = Regex("""^\s*\)*\s*\.substring\(\s*(\d+)\s*\)""").find(rest) ?: break
                    val idx = sub.groupValues[1].toIntOrNull() ?: 0
                    value = if (idx in 0..value.length) value.substring(idx) else ""
                    pos += sub.range.last + 1
                }
                out.append(value)
            }
            if (found) out.toString() else null
        } catch (_: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------
    // Larhu (embedorigin.cc): <script id="so-play"> JSON, optional ad gate
    // ------------------------------------------------------------------
    private suspend fun extractLarhu(
        url: String,
        referer: String,
        label: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val origin = originOf(url)
        val res = runCatching {
            app.get(url, headers = mapOf("User-Agent" to UA, "Referer" to referer), timeout = 30)
        }.getOrNull() ?: return false
        val html = res.text
        val payload = parseLarhuPayload(html) ?: return false
        var data = payload.optJSONObject("data")
        var emitted = false
        if (data != null) emitted = emitLarhuData(data, origin, url, label, callback)

        if (!emitted && data != null) {
            val ad = data.optString("ad")
            val f = data.optString("f")
            if (ad.isNotBlank() && f.isNotBlank()) {
                val k = computeLarhuK(ad, f)
                if (k != null) {
                    val q = "ad=${enc(ad)}&k=${enc(k)}"
                    val second = runCatching {
                        app.get(
                            "$url?$q",
                            headers = mapOf(
                                "User-Agent" to UA,
                                "Referer" to referer,
                                "Accept" to "text/html,application/xhtml+xml"
                            ),
                            timeout = 30
                        ).text
                    }.getOrNull()
                    if (second != null) {
                        parseLarhuPayload(second)?.optJSONObject("data")?.let { d2 ->
                            emitted = emitLarhuData(d2, origin, url, label, callback)
                        }
                    }
                }
            }
        }
        return emitted
    }

    private fun parseLarhuPayload(html: String): JSONObject? {
        val raw = Regex(
            """<script[^>]*id=["']so-play["'][^>]*>(.*?)</script>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        ).find(html)?.groupValues?.get(1)?.trim() ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    private suspend fun emitLarhuData(
        data: JSONObject,
        origin: String,
        pageUrl: String,
        label: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val hls = data.optString("hls")
        val mp4 = data.optString("mp4")
        var emitted = false
        if (hls.startsWith("http") || hls.startsWith("//")) {
            val u = clean(hls)
            emit(callback, "LodyNet", "$label [HLS]", u, ExtractorLinkType.M3U8, "$origin/", qualityOf(u))
            emitted = true
        }
        if (mp4.startsWith("http") || mp4.startsWith("//")) {
            val u = clean(mp4)
            emit(callback, "LodyNet", "$label [MP4]", u, ExtractorLinkType.VIDEO, "$origin/", qualityOf(u))
            emitted = true
        }
        return emitted
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    /**
     * Evaluates the small randomized JS hash function used by Larhu's ad gate
     * (`var n=...,b=0,j,q=t.length;for(;b<q;b++){j=t.charCodeAt(b);...}...return n.toString(36)`).
     */
    private fun computeLarhuK(input: String, f: String): String? {
        return try {
            val init = Regex("""var\s+(\w+)\s*=\s*(\d+)""").find(f) ?: return null
            val nVar = init.groupValues[1]
            var n = init.groupValues[2].toLong() and 0xFFFFFFFFL
            val jVar = Regex("""for\s*\(\s*;\s*\w+\s*<\s*\w+\s*;\s*\w+\s*\+\+\s*\)\s*\{\s*(\w+)\s*=\s*t\.charCodeAt""")
                .find(f)?.groupValues?.get(1) ?: "j"
            val loopBody = Regex("""charCodeAt\([^)]*\)\s*;\s*(.*?)\s*\}\s*""", RegexOption.DOT_MATCHES_ALL)
                .find(f)?.groupValues?.get(1) ?: return null
            data class Op(val kind: String, val a: Long, val b: Long)
            val ops = ArrayList<Op>()
            val opRegex = Regex(
                """$nVar\s*=\s*(?:\(\s*$jVar\s*&\s*1\s*\?\s*$nVar\s*\^\s*(\d+)\s*:\s*$nVar\s*\+\s*(\d+)\s*\)|\(\s*$nVar\s*\^\s*\(\s*$jVar\s*\+\s*(\d+)\s*\)\s*\)|Math\.imul\(\s*$nVar\s*,\s*(\d+)\s*\))\s*(?:>>>\s*0)?"""
            )
            var mm = opRegex.findAll(loopBody)
            for (m in mm) {
                val g = m.groupValues
                when {
                    g[1].isNotEmpty() -> ops.add(Op("xor", g[1].toLong(), 0))
                    g[2].isNotEmpty() -> ops.add(Op("add", g[2].toLong(), 0))
                    g[3].isNotEmpty() -> ops.add(Op("xorchar", g[3].toLong(), 0))
                    g[4].isNotEmpty() -> ops.add(Op("mul", g[4].toLong(), 0))
                }
            }
            if (ops.isEmpty()) return null
            for (ch in input) {
                val j = ch.code.toLong()
                for (op in ops) {
                    n = when (op.kind) {
                        "xor" -> if (j and 1L == 1L) (n xor op.a) and 0xFFFFFFFFL else (n + op.a) and 0xFFFFFFFFL
                        "add" -> if (j and 1L == 1L) (n xor op.b) and 0xFFFFFFFFL else (n + op.b) and 0xFFFFFFFFL
                        "xorchar" -> (n xor ((j + op.a) and 0xFFFFFFFFL)) and 0xFFFFFFFFL
                        "mul" -> ((n * op.a) and 0xFFFFFFFFL)
                        else -> n
                    }
                }
            }
            val tail = f.substringAfter(loopBody, "")
            val tailRegex = Regex("""$nVar\s*=\s*(?:Math\.imul\(\s*$nVar\s*,\s*(\d+)\s*\)\s*;?\s*)+""")
            val tailMatch = tailRegex.find(tail)
            if (tailMatch != null) {
                Regex("""Math\.imul\(\s*$nVar\s*,\s*(\d+)\s*\)""").findAll(tailMatch.value).forEach { m ->
                    n = (n * m.groupValues[1].toLong()) and 0xFFFFFFFFL
                }
            }
            java.lang.Long.toString(n, 36)
        } catch (_: Exception) {
            null
        }
    }
}
