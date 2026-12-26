package com.moviesmod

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
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale

class MoviesMod : MainAPI() {
    override var mainUrl = "https://moviesmod.cfd"
    override var name = "MoviesMod"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie)
    override val hasDownloadSupport = true

    override val mainPage = mainPageOf(
        "" to "الرئيسية",
        "category.php?s=bollywood-movies" to "أفلام بوليوود",
        "category.php?s=hollywood-movies" to "أفلام هوليوود",
        "category.php?s=south-dubbed-movies" to "أفلام جنوب الهند",
        "category.php?s=web-series" to "مسلسلات ويب",
        "category.php?s=anime" to "أنمي",
        "browse.php?type=lang&v=Hindi" to "لغة هندية",
        "browse.php?type=lang&v=English" to "لغة إنجليزية"
    )

    data class LinkSource(
        val url: String = "",
        val label: String = ""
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

    private data class GoFileItem(
        val link: String,
        val name: String,
        val size: Long
    )

    companion object {
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val FILESDL_REFERER = "https://new1.filesdl.one/"
        private const val PIXELDRAIN_REFERER = "https://pixeldrain.com/"
        private const val GOFILE_WT_SECRET = "12af056dacea0b"
        private const val GOFILE_LANG = "en-US"
        private const val GOFILE_BUCKET_MS = 14_400_000L
        private val TITLE_PREFIX_REGEX =
            Regex("""^(?:(?:4K|2K|UHD|FHD|HD|HQ|CAM|HDCAM|HDTC|HDTS|PRE-?DVD)\s+)*Download\s+""", RegexOption.IGNORE_CASE)
        private val TITLE_STOP_REGEX = Regex(
            """(?i)\s*(?:[\(\[]\s*)?\b(?:hindi|tamil|telugu|malayalam|kannada|english|urdu|punjabi|bollywood|hollywood|south|dual\s*audio|multi\s*audio|hqcam|hdcam|hdts|hdtc|hdtv|web-?dl|webrip|bluray|brrip|dvdrip|predvd|pre-?dvd|camrip|cam|x264|x265|hevc|esub|esubs|subbed|dubbed|480p|540p|720p|1080p|2160p|4k|2k|uhd|fhd|web\s*series|complete)\b.*$"""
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

    private fun cleanDisplayTitle(raw: String): String {
        val normalized = SPACES_REGEX.replace(raw.trim(), " ")
        if (normalized.isBlank()) return ""
        var title = TITLE_PREFIX_REGEX.replace(normalized, "").trim()
        TITLE_STOP_REGEX.findAll(title).firstOrNull { it.range.first > 0 }?.let { match ->
            title = title.substring(0, match.range.first)
        }
        title = title.trim().trimEnd('-', ':', '|', '/', ',', '(', '[').trim()
        return title.ifBlank { normalized }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val rawHref = attr("href").trim().takeIf { it.isNotBlank() } ?: return null
        val href = fixUrl(rawHref)
        val rawTitle = selectFirst(".mt")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: selectFirst("img[alt]")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
            ?: return null
        val title = cleanDisplayTitle(rawTitle)
        val poster = selectFirst("img")?.let { img ->
            img.attr("data-src").ifBlank { img.attr("src") }.trim()
        }?.takeIf { it.isNotBlank() }?.let { fixUrl(it) }

        return newMovieSearchResponse(title, href, TvType.Movie) {
            this.posterUrl = poster
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = request.data.trim().trimStart('/')
        val url = when {
            path.isBlank() -> if (page <= 1) "$mainUrl/" else "$mainUrl/?page=$page"
            path.contains("?") -> "$mainUrl/$path" + if (page <= 1) "" else "&page=$page"
            else -> "$mainUrl/$path" + if (page <= 1) "" else "?page=$page"
        }
        val document = app.get(url, headers = baseHeaders(), referer = "$mainUrl/").document
        val items = document.select("a.mc").mapNotNull { it.toSearchResponse() }.distinctBy { it.url }
        val nextMarker = "page=${page + 1}"
        val hasNext = items.isNotEmpty() && document.select("nav.pager a, .pager a, .pagination a").any { a ->
            val href = a.attr("href")
            val text = a.text().trim().lowercase()
            href.contains(nextMarker) || text == "›" || text == "»" || text == "next" || text == "التالي"
        }
        return newHomePageResponse(request.name, items, hasNext)
    }

    private suspend fun fetchSearch(query: String): List<RawSearchItem> {
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val document = runCatching {
            app.get(
                "$mainUrl/search.php?q=$encoded",
                headers = baseHeaders(),
                referer = "$mainUrl/",
                timeout = 35
            ).document
        }.getOrNull() ?: return emptyList()
        return document.select("a.mc").mapNotNull { el ->
            val rawHref = el.attr("href").trim().takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val rawTitle = el.selectFirst(".mt")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: el.selectFirst("img[alt]")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val title = cleanDisplayTitle(rawTitle)
            val poster = el.selectFirst("img")?.let { img ->
                img.attr("data-src").ifBlank { img.attr("src") }.trim()
            }?.takeIf { it.isNotBlank() }?.let { fixUrl(it) }
            val response = newMovieSearchResponse(title, fixUrl(rawHref), TvType.Movie) {
                this.posterUrl = poster
            }
            RawSearchItem(response, rawTitle.lowercase())
        }.distinctBy { it.response.url }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val direct = fetchSearch(q)
        if (direct.isNotEmpty()) return direct.map { it.response }.distinctBy { it.url }
        val allTokens = SEARCH_TOKEN_REGEX.findAll(q.lowercase())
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
            val found = fetchSearch(token)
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

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, headers = baseHeaders(), referer = "$mainUrl/").document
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
                    sources.add(LinkSource(fixUrl(href), label))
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

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val loadData = runCatching { parseJson<LoadData>(data) }.getOrNull() ?: return false
        val sources = loadData.sources.distinctBy { it.url }
        if (sources.isEmpty()) return false
        val results = sources.amap { source -> processSource(source, callback) }
        return results.any { it }
    }

    private suspend fun processSource(source: LinkSource, callback: (ExtractorLink) -> Unit): Boolean {
        val cloudUrl = source.url
        val doc = runCatching {
            app.get(cloudUrl, headers = baseHeaders(), referer = "$mainUrl/", timeout = 40).document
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
        val badge = linkBadge(url, fileName)
        val isM3u8 = badge == "M3U8 / HLS"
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
