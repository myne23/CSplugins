package com.byayzen

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject

class PelisGoProvider : MainAPI() {

    override var mainUrl = "https://pelisgo.online"
    override var name = "PelisGo"
    override var lang = "es"
    override val hasMainPage = true

    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries
    )

    override val mainPage = mainPageOf(
        "$mainUrl/movies" to "Películas",
        "$mainUrl/series" to "Series"
    )

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Referer" to "$mainUrl/",
        "Accept-Language" to "es-419,es;q=0.9"
    )

    private var cachedSessionId: String? = null
    private var sessionTs: Long = 0L

    private suspend fun ensureSession(referer: String = mainUrl): String? {
        val now = System.currentTimeMillis()
        val current = cachedSessionId
        if (current != null && (now - sessionTs) < 10 * 60 * 1000) return current

        return try {
            val res = app.post(
                "$mainUrl/api/session/sync",
                headers = headers + mapOf("Referer" to referer, "Origin" to mainUrl),
                data = mapOf("path" to "/")
            )
            val sid = runCatching { JSONObject(res.text).optString("sid").takeIf { it.isNotBlank() } }.getOrNull()
            if (sid != null) {
                cachedSessionId = sid
                sessionTs = now
            }
            sid
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeNextUrl(raw: String): String {
        // Next.js flight payload escapes slashes as \/
        val unescaped = raw
            .replace("\\/", "/")
            .replace("\\u002f", "/")
            .replace("\\u003a", ":")
        return unescaped
    }

    private fun fixUrl(url: String): String {
        if (url.startsWith("http")) return url
        if (url.startsWith("//")) return "https:$url"
        if (url.startsWith("/")) return mainUrl + url
        return "$mainUrl/$url"
    }

    private fun slugToTitle(slug: String): String {
        return slug.replace("-", " ").split(" ").joinToString(" ") { w ->
            if (w.isBlank()) w else w.replaceFirstChar { c -> if (c.isLowerCase()) c.titlecase() else c.toString() }
        }
    }

    // -----------------------
    // Main page
    // -----------------------
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = request.data.removeSuffix("/")
        val url = if (page <= 1) base else "$base?page=$page"
        val doc = app.get(url, headers = headers).document

        val items = ArrayList<SearchResponse>()
        val seen = HashSet<String>()

        val selector = if (request.data.contains("/movies")) "a[href^='/movies/']" else "a[href^='/series/']"
        for (a in doc.select(selector)) {
            val href = a.attr("href").trim()
            if (href.isBlank()) continue
            if (href == "/movies" || href == "/series") continue
            // skip category/filter links
            if (href.count { it == '/' } < 2) continue
            val abs = fixUrl(href)
            if (!seen.add(abs)) continue

            val img = a.selectFirst("img")
            val title = a.selectFirst("h3")?.text()?.trim()
                ?: img?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
                ?: slugToTitle(href.substringAfterLast('/'))

            val poster = if (img == null) null else {
                val src = img.attr("src").ifBlank { img.attr("data-src") }
                if (src.isBlank()) null else fixUrl(decodeNextUrl(src))
            }

            val year = Regex("\\b(19|20)\\d{2}\\b").find(a.text())?.value?.toIntOrNull()

            if (request.data.contains("/movies")) {
                items.add(newMovieSearchResponse(title, abs, TvType.Movie) {
                    this.posterUrl = poster
                    this.year = year
                })
            } else {
                items.add(newTvSeriesSearchResponse(title, abs, TvType.TvSeries) {
                    this.posterUrl = poster
                    this.year = year
                })
            }
        }

        return newHomePageResponse(request.name, items)
    }

    // -----------------------
    // Search
    // -----------------------
    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val url = "$mainUrl/search?q=${java.net.URLEncoder.encode(query, "UTF-8")}"
        val doc = app.get(url, headers = headers).document
        val out = ArrayList<SearchResponse>()
        val seen = HashSet<String>()

        for (a in doc.select("a[href^='/movies/'], a[href^='/series/']")) {
            val href = a.attr("href").trim()
            if (href == "/movies" || href == "/series") continue
            val abs = fixUrl(href)
            if (!seen.add(abs)) continue

            val img = a.selectFirst("img")
            val title = a.selectFirst("h3")?.text()?.trim()
                ?: img?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
                ?: slugToTitle(href.substringAfterLast('/'))
            val poster = if (img == null) null else {
                val src = img.attr("src").ifBlank { img.attr("data-src") }
                if (src.isBlank()) null else fixUrl(decodeNextUrl(src))
            }
            val year = Regex("\\b(19|20)\\d{2}\\b").find(a.text())?.value?.toIntOrNull()

            if (href.startsWith("/movies/")) {
                out.add(newMovieSearchResponse(title, abs, TvType.Movie) {
                    this.posterUrl = poster
                    this.year = year
                })
            } else {
                out.add(newTvSeriesSearchResponse(title, abs, TvType.TvSeries) {
                    this.posterUrl = poster
                    this.year = year
                })
            }
        }
        return out
    }

    // -----------------------
    // Load
    // -----------------------
    override suspend fun load(url: String): LoadResponse {
        val res = app.get(url, headers = headers)
        val doc = res.document
        val html = res.text

        val ogTitle = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim().orEmpty()
        val title = ogTitle.substringBefore(" (").substringBefore(" |").trim()
            .ifBlank { doc.selectFirst("h1")?.text()?.trim().orEmpty() }
            .ifBlank { slugToTitle(url.substringAfterLast('/').substringBefore('?')) }

        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()?.let { fixUrl(it) }
        val backdrop = Regex("""https://image\.tmdb\.org/t/p/w1280/[^"'\s)]+""").find(html)?.value ?: poster
        val plot = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() && !it.startsWith("Disfruta de las mejores") }

        val year = Regex("\\((19|20)\\d{2}\\)").find(ogTitle)?.value?.filter { it.isDigit() }?.toIntOrNull()
            ?: Regex("\\b(19|20)\\d{2}\\b").find(ogTitle)?.value?.toIntOrNull()

        val tags = doc.select("a[href^='/genre/']").map { it.text().trim() }.filter { it.isNotBlank() }.distinct()

        val contentId = Regex("""contentId\\":\\"([a-z0-9]+)\\"""").find(html)?.groupValues?.getOrNull(1)
            ?: Regex(""""movieId":"([a-z0-9]+)"""").find(html)?.groupValues?.getOrNull(1)
            ?: Regex(""""serieId":"([a-z0-9]+)"""").find(html)?.groupValues?.getOrNull(1)

        val isMovie = "/movies/" in url

        return if (isMovie) {
            val movieId = contentId ?: ""
            newMovieLoadResponse(title, url, TvType.Movie, "$movieId|movie") {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        } else {
            val serieSlug = url.substringAfterLast('/').substringBefore('?')

            val episodes = ArrayList<Episode>()
            // Season blocks in Next.js flight payload: "number":<S>,"episodes":[ ... ]
            val seasonRegex = Regex(""""number"\s*:\s*(\d+)\s*,\s*"episodes"\s*:\s*\[(.*?)\](?=\s*[,\}])""", RegexOption.DOT_MATCHES_ALL)
            val epRegex = Regex("""\{"id"\s*:\s*"([a-z0-9]+)"\s*,\s*"number"\s*:\s*(\d+)\s*,\s*"title"\s*:\s*"((?:[^"\\]|\\.)*)"""")

            for (sMatch in seasonRegex.findAll(html)) {
                val seasonNum = sMatch.groupValues[1].toIntOrNull() ?: continue
                val epsBlock = sMatch.groupValues[2]
                for (eMatch in epRegex.findAll(epsBlock)) {
                    val epId = eMatch.groupValues[1]
                    val epNum = eMatch.groupValues[2].toIntOrNull() ?: continue
                    val epTitle = eMatch.groupValues[3]
                        .replace("\\\"", "\"")
                        .replace("\\n", " ")
                        .replace("\\/", "/")
                        .trim()
                    episodes.add(newEpisode("$epId|episode|$serieSlug") {
                        this.name = epTitle.ifBlank { "Episodio $epNum" }
                        this.season = seasonNum
                        this.episode = epNum
                    })
                }
            }

            val unique = episodes.distinctBy { Triple(it.season, it.episode, it.data) }

            newTvSeriesLoadResponse(title, url, TvType.TvSeries, unique) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        }
    }

        // -----------------------
    // Links
    // -----------------------
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.split("|")
        val contentId = parts.getOrNull(0).orEmpty()
        val type = parts.getOrNull(1).orEmpty() // movie | episode
        val serieSlug = parts.getOrNull(2).orEmpty()
        if (contentId.isBlank()) return false

        val referer = if (type == "episode" && serieSlug.isNotBlank()) "$mainUrl/series/$serieSlug" else "$mainUrl/"
        val sid = ensureSession(referer) ?: return false

        val apiUrl = if (type == "episode") {
            "$mainUrl/api/series/episode/$contentId/stream"
        } else {
            "$mainUrl/api/movies/$contentId/stream"
        }

        val res = app.get(
            apiUrl,
            headers = headers + mapOf(
                "Referer" to referer,
                "Origin" to mainUrl,
                "x-session-id" to sid,
                "Accept" to "application/json"
            )
        )

        val json = runCatching { JSONObject(res.text) }.getOrNull() ?: return false
        val links = json.optJSONArray("links") ?: return false

        val seen = HashSet<String>()
        fun emitOnce(link: ExtractorLink): Boolean {
            val key = link.url.trim()
            if (key.isBlank() || !seen.add(key)) return false
            callback(link)
            return true
        }

        var found = false
        for (i in 0 until links.length()) {
            val linkObj = links.optJSONObject(i) ?: continue
            val serverName = linkObj.optString("server").ifBlank { linkObj.optString("name").ifBlank { "Server" } }
            val langName = linkObj.optString("language").ifBlank { "Latino" }
            val qualityText = linkObj.optString("quality")
            val quality = getQualityFromName(qualityText)
            val url1 = decodeNextUrl(linkObj.optString("url").trim())
            val url2 = decodeNextUrl(linkObj.optString("fallbackUrl").trim())
            val label = "$serverName [$langName] $qualityText".trim()

            val ok = runCatching {
                when {
                    isLuluHost(url1) || isLuluHost(url2) || serverName.equals("KeKi", true) || serverName.contains("lulu", true) -> {
                        // KeKi/Lulustream: extract m3u8 from the luplay embed page (API m3u8 token is not directly usable).
                        val embed = listOf(url2, url1).firstOrNull { isLuluHost(it) } ?: url2.ifBlank { url1 }
                        emitLulu(embed, label, quality, subtitleCallback, ::emitOnce)
                    }
                    isFilemoonHost(url1) || isFilemoonHost(url2) || serverName.contains("filemoon", true) -> {
                        val embed = listOf(url1, url2).firstOrNull { isFilemoonHost(it) } ?: url1.ifBlank { url2 }
                        emitFilemoon(embed, label, quality, referer, subtitleCallback, ::emitOnce)
                    }
                    else -> {
                        val candidates = mutableListOf<String>()
                        if (url2.isNotBlank()) candidates.add(url2)
                        if (url1.isNotBlank()) candidates.add(url1)
                        var emittedAny = false
                        for (finalUrl in candidates.distinct()) {
                            val emitted = emitGeneric(finalUrl, label, quality, referer, subtitleCallback, ::emitOnce)
                            if (emitted) {
                                emittedAny = true
                                if (finalUrl.contains(".m3u8")) break
                            }
                        }
                        // Always expose at least one playable/embed option if nothing was emitted.
                        if (!emittedAny) {
                            val fallback = candidates.firstOrNull { it.isNotBlank() }
                            if (!fallback.isNullOrBlank()) {
                                emittedAny = emitOnce(
                                    newExtractorLink(
                                        source = this.name,
                                        name = "$label (embed)",
                                        url = fallback,
                                        type = INFER_TYPE
                                    ) {
                                        this.referer = referer
                                        this.quality = quality
                                    }
                                ) || emittedAny
                            }
                        }
                        // Even if extractor callbacks were swallowed/deduped weirdly, ensure source is visible.
                        if (!emittedAny) {
                            val fallback = candidates.firstOrNull { it.isNotBlank() }
                            if (!fallback.isNullOrBlank()) {
                                callback(
                                    newExtractorLink(
                                        source = this.name,
                                        name = "$label (embed)",
                                        url = fallback,
                                        type = INFER_TYPE
                                    ) {
                                        this.referer = referer
                                        this.quality = quality
                                    }
                                )
                                emittedAny = true
                            }
                        }
                        emittedAny
                    }
                }
            }.getOrDefault(false)

            // Last-resort visibility: never hide a server entry completely.
            if (!ok) {
                val fallback = listOf(url2, url1).firstOrNull { it.isNotBlank() }
                if (!fallback.isNullOrBlank()) {
                    callback(
                        newExtractorLink(
                            source = this.name,
                            name = "$label (embed)",
                            url = fallback,
                            type = INFER_TYPE
                        ) {
                            this.referer = referer
                            this.quality = quality
                        }
                    )
                    found = true
                    continue
                }
            }
            if (ok) found = true
        }

        return found
    }

    private fun isLuluHost(url: String): Boolean {
        val u = url.lowercase()
        return listOf("luplay", "luluvdo", "lulustream", "lulu.st", "luluvid", "lulu").any { u.contains(it) } &&
            (u.startsWith("http://") || u.startsWith("https://"))
    }

    private fun isFilemoonHost(url: String): Boolean {
        val u = url.lowercase()
        return listOf("filemoon", "byse").any { u.contains(it) } && u.startsWith("http")
    }

    private suspend fun emitGeneric(
        url: String,
        name: String,
        quality: Int,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (url.isBlank()) return false
        return try {
            when {
                url.contains(".m3u8") -> {
                    callback(
                        newExtractorLink(
                            source = this.name,
                            name = name,
                            url = url,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = referer
                            this.quality = quality
                            this.headers = mapOf("User-Agent" to headers["User-Agent"].orEmpty(), "Referer" to referer)
                        }
                    )
                    true
                }
                url.contains("ok.ru") || url.contains("okru") -> {
                    var emitted = false
                    runCatching {
                        loadExtractor(url, referer, subtitleCallback) { link ->
                            emitted = true
                            callback(link)
                        }
                    }
                    if (!emitted) {
                        runCatching {
                            loadExtractor(url, "$mainUrl/", subtitleCallback) { link ->
                                emitted = true
                                callback(link)
                            }
                        }
                    }
                    if (!emitted) {
                        callback(
                            newExtractorLink(
                                source = this.name,
                                name = "$name (embed)",
                                url = url,
                                type = INFER_TYPE
                            ) {
                                this.referer = referer
                                this.quality = quality
                            }
                        )
                    }
                    true
                }
                else -> {
                    var emitted = false
                    runCatching {
                        loadExtractor(url, referer, subtitleCallback) { link ->
                            emitted = true
                            callback(link)
                        }
                    }
                    if (!emitted) {
                        runCatching {
                            loadExtractor(url, "$mainUrl/", subtitleCallback) { link ->
                                emitted = true
                                callback(link)
                            }
                        }
                    }
                    if (!emitted) {
                        callback(
                            newExtractorLink(
                                source = this.name,
                                name = "$name (embed)",
                                url = url,
                                type = INFER_TYPE
                            ) {
                                this.referer = referer
                                this.quality = quality
                            }
                        )
                    }
                    true
                }
            }
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun emitLulu(
        embedUrl: String,
        name: String,
        quality: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (embedUrl.isBlank()) return false
        val embedReferer = runCatching { java.net.URI(embedUrl).let { "${it.scheme}://${it.host}/" } }.getOrDefault("$mainUrl/")

        // 1) Try built-in extractors first.
        var emitted = false
        runCatching {
            loadExtractor(embedUrl, "$mainUrl/", subtitleCallback) { link ->
                emitted = true
                callback(link)
            }
        }
        if (!emitted) {
            runCatching {
                loadExtractor(embedUrl, embedReferer, subtitleCallback) { link ->
                    emitted = true
                    callback(link)
                }
            }
        }
        if (emitted) return true

        // 2) Manual unpack (common lulustream/luplay packed player).
        return try {
            val page = app.get(
                embedUrl,
                headers = mapOf("User-Agent" to headers["User-Agent"].orEmpty(), "Referer" to "$mainUrl/")
            ).text
            val m3u8 = unpackJuicyM3u8(page)
            if (m3u8.isNullOrBlank()) {
                // last resort: expose embed
                callback(
                    newExtractorLink(
                        source = this.name,
                        name = "$name (embed)",
                        url = embedUrl,
                        type = INFER_TYPE
                    ) {
                        this.referer = embedReferer
                        this.quality = quality
                    }
                )
                true
            } else {
                callback(
                    newExtractorLink(
                        source = this.name,
                        name = name,
                        url = m3u8,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = embedReferer
                        this.quality = quality
                        this.headers = mapOf("User-Agent" to headers["User-Agent"].orEmpty(), "Referer" to embedReferer)
                    }
                )
                true
            }
        } catch (_: Throwable) {
            // never drop the source completely
            callback(
                newExtractorLink(
                    source = this.name,
                    name = "$name (embed)",
                    url = embedUrl,
                    type = INFER_TYPE
                ) {
                    this.referer = embedReferer
                    this.quality = quality
                }
            )
            true
        }
    }

    private fun unpackJuicyM3u8(html: String): String? {
        val packed = Regex("""}\('(.+?)',(\d+),(\d+),'([^']+)'\.split\('\|'\)""", RegexOption.DOT_MATCHES_ALL).find(html)
            ?: return Regex("""https?://[^\s"']+?master\.m3u8[^\s"']*""").find(html)?.value
        val (p, aStr, cStr, kStr) = packed.destructured
        val a = aStr.toIntOrNull() ?: return null
        var c = cStr.toIntOrNull() ?: return null
        val k = kStr.split("|")
        val d = HashMap<String, String>()
        fun enc(n: Int, base: Int): String {
            val chars = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
            if (n < base) return chars[n].toString()
            return enc(n / base, base) + chars[n % base]
        }
        while (c-- > 0) {
            val key = if (a > 10) enc(c, a) else c.toString()
            d[key] = if (c < k.size && k[c].isNotEmpty()) k[c] else key
        }
        val unpacked = Regex("""\b\w+\b""").replace(p) { mr -> d[mr.value] ?: mr.value }
        return Regex("""https?://[^\s"']+?master\.m3u8[^\s"']*""").find(unpacked)?.value
            ?: Regex("""file\s*:\s*"([^"]+\.m3u8[^"]*)"""").find(unpacked)?.groupValues?.getOrNull(1)
    }

    private suspend fun emitFilemoon(
        embedUrl: String,
        name: String,
        quality: Int,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (embedUrl.isBlank()) return false
        var emitted = false
        runCatching {
            loadExtractor(embedUrl, referer, subtitleCallback) { link ->
                emitted = true
                callback(link)
            }
        }
        if (emitted) return true
        runCatching {
            loadExtractor(embedUrl, "$mainUrl/", subtitleCallback) { link ->
                emitted = true
                callback(link)
            }
        }
        if (emitted) return true
        callback(
            newExtractorLink(
                source = this.name,
                name = "$name (embed)",
                url = embedUrl,
                type = INFER_TYPE
            ) {
                this.referer = referer.ifBlank { "$mainUrl/" }
                this.quality = quality
            }
        )
        return true
    }
}
