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
            var emittedForSource = 0
            fun emitOnce(link: ExtractorLink): Boolean {
                val key = link.url.trim()
                if (key.isBlank()) return false
                val norm = key.substringBefore("#")
                // Extra dedupe for voe: same video can appear as different CDN urls.
                val voeId = Regex("""/(?:e|hls|embed)/([A-Za-z0-9]+)""").find(norm)?.groupValues?.getOrNull(1)
                    ?: Regex("""[?&]id=([A-Za-z0-9]+)""").find(norm)?.groupValues?.getOrNull(1)
                val dedupeKey = when {
                    norm.contains("voe", true) || norm.contains("brittanytotalunder", true) || norm.contains("jilliandescribecompany", true) -> {
                        if (!voeId.isNullOrBlank()) "voe:$voeId" else "voe:${norm.substringAfter("://").substringBefore("?")}" 
                    }
                    else -> norm
                }
                if (!seen.add(dedupeKey)) return false
                callback(link)
                emittedForSource++
                return true
            }

            val isKeki = isLuluHost(url1) || isLuluHost(url2) || serverName.equals("KeKi", true) || serverName.contains("lulu", true)
            val isFilemoon = isFilemoonHost(url1) || isFilemoonHost(url2) || serverName.contains("filemoon", true)
            val isOkru = listOf(url1, url2, serverName).any { it.contains("ok.ru", true) || it.contains("okru", true) || it.contains("odnoklassniki", true) }
            val isVoe = listOf(url1, url2, serverName).any { it.contains("voe", true) }
            val fallback = listOf(url2, url1).firstOrNull { it.isNotBlank() }.orEmpty()

            runCatching {
                when {
                    isKeki -> {
                        val embed = listOf(url2, url1).firstOrNull { isLuluHost(it) } ?: fallback
                        if (embed.isNotBlank()) emitLulu(embed, label, quality, subtitleCallback, ::emitOnce)
                        // Do NOT emit raw tnmr m3u8 directly; it is often 403 without the right session.
                    }
                    isFilemoon -> {
                        val embed = listOf(url1, url2).firstOrNull { isFilemoonHost(it) } ?: fallback
                        if (embed.isNotBlank()) emitFilemoon(embed, label, quality, referer, subtitleCallback, ::emitOnce)
                    }
                    isOkru -> {
                        val embed = listOf(url1, url2).firstOrNull { it.contains("ok.ru", true) || it.contains("okru", true) } ?: fallback
                        if (embed.isNotBlank()) emitOkru(embed, label, referer, subtitleCallback, ::emitOnce)
                    }
                    isVoe -> {
                        val candidates = listOf(url1, url2).filter { it.isNotBlank() }.distinct()
                        for (candidate in candidates) {
                            val before = emittedForSource
                            emitVoe(candidate, label, quality, referer, subtitleCallback, ::emitOnce)
                            if (emittedForSource > before) break
                        }
                    }
                    else -> {
                        // Try extractors; stop after the first candidate that actually yields links.
                        val candidates = listOf(url2, url1).filter { it.isNotBlank() }.distinct()
                        for (candidate in candidates) {
                            val before = emittedForSource
                            emitGeneric(candidate, label, quality, referer, subtitleCallback, ::emitOnce)
                            if (emittedForSource > before) break
                        }
                    }
                }
            }

            if (emittedForSource == 0 && fallback.isNotBlank()) {
                runCatching {
                    callback(
                        newExtractorLink(
                            source = this.name,
                            name = "$label (embed)",
                            url = fallback,
                            type = INFER_TYPE
                        ) {
                            this.referer = if (isKeki) "$mainUrl/" else referer
                            this.quality = quality
                        }
                    )
                    emittedForSource++
                }
            }

            if (emittedForSource > 0) found = true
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

    private fun normalizeVoeUrl(url: String): String {
        return when {
            url.startsWith("//") -> "https:$url"
            url.startsWith("http") -> url
            else -> "https://$url"
        }
    }

    private suspend fun emitVoe(
        url: String,
        name: String,
        quality: Int,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (url.isBlank()) return false
        val collected = ArrayList<ExtractorLink>()
        val initial = normalizeVoeUrl(url)
        val page = runCatching {
            app.get(initial, headers = mapOf("User-Agent" to headers["User-Agent"].orEmpty(), "Referer" to referer.ifBlank { "$mainUrl/" }))
        }.getOrNull()
        val body = page?.text.orEmpty()
        val finalUrl = page?.url?.takeIf { it.isNotBlank() } ?: initial

        val redirect = Regex("""window\.location\.href\s*=\s*'([^']+)'""").find(body)?.groupValues?.getOrNull(1)
            ?: Regex("""window\.location\.href\s*=\s*"([^"]+)"""").find(body)?.groupValues?.getOrNull(1)
        val realUrl = normalizeVoeUrl((redirect ?: finalUrl)).let { u ->
            val id = Regex("""/(?:e|embed)/([A-Za-z0-9]+)""").find(initial)?.groupValues?.getOrNull(1)
                ?: Regex("""/(?:e|embed)/([A-Za-z0-9]+)""").find(u)?.groupValues?.getOrNull(1)
            if (id != null) {
                val base = runCatching { java.net.URI(u).let { uri -> "${uri.scheme}://${uri.host}" } }.getOrDefault(u.substringBefore("/e/"))
                "$base/e/$id"
            } else u
        }

        val candidates = listOf(realUrl, finalUrl, initial).map { normalizeVoeUrl(it) }.filter { it.isNotBlank() }.distinct()
        for (candidate in candidates) {
            runCatching { loadExtractor(candidate, referer.ifBlank { "$mainUrl/" }, subtitleCallback) { link -> collected.add(link) } }
            if (collected.isEmpty()) {
                runCatching { loadExtractor(candidate, "https://voe.sx/", subtitleCallback) { link -> collected.add(link) } }
            }
            if (collected.isNotEmpty()) break
        }

        // Keep only one Voe link: prefer M3U8, drop MP4 duplicates.
        val hasM3u8 = collected.any { it.url.contains(".m3u8", true) || it.type == ExtractorLinkType.M3U8 }
        val chosen = when {
            hasM3u8 -> collected.filter { it.url.contains(".m3u8", true) || it.type == ExtractorLinkType.M3U8 }.take(1)
            else -> collected.take(1)
        }
        var emitted = false
        for (link in chosen) {
            callback(link)
            emitted = true
        }
        if (!emitted) {
            callback(
                newExtractorLink(
                    source = this.name,
                    name = "$name (embed)",
                    url = realUrl,
                    type = INFER_TYPE
                ) {
                    this.referer = referer.ifBlank { "$mainUrl/" }
                    this.quality = quality
                }
            )
            emitted = true
        }
        return emitted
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
                url.contains("ok.ru", true) || url.contains("okru", true) || url.contains("odnoklassniki", true) -> {
                    emitOkru(url, name, referer, subtitleCallback, callback)
                }
                else -> {
                    val collected = ArrayList<com.lagradost.cloudstream3.utils.ExtractorLink>()
                    runCatching {
                        loadExtractor(url, referer, subtitleCallback) { link -> collected.add(link) }
                    }
                    if (collected.isEmpty()) {
                        runCatching {
                            loadExtractor(url, "$mainUrl/", subtitleCallback) { link -> collected.add(link) }
                        }
                    }
                    val hasVoeHls = collected.any { it.name.contains("voe", true) && (it.url.contains(".m3u8", true) || it.type == ExtractorLinkType.M3U8) }
                    val filtered = if (hasVoeHls) collected.filterNot { it.name.contains("voe", true) && it.name.contains("mp4", true) } else collected
                    var emitted = false
                    for (link in filtered) {
                        callback(link)
                        emitted = true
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
                        emitted = true
                    }
                    emitted
                }
            }
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun emitOkru(
        url: String,
        name: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var emitted = false
        // 1) Manual parse first (gives stable HLS when available).
        emitted = runCatching { emitOkruManual(url, name, referer, callback) }.getOrDefault(false)

        // 2) CloudStream built-in extractor fallback (also try if manual failed).
        if (!emitted) {
            runCatching {
                loadExtractor(url, referer, subtitleCallback) { link ->
                    emitted = true
                    callback(link)
                }
            }
        }
        if (!emitted) {
            runCatching {
                loadExtractor(url, "https://ok.ru/", subtitleCallback) { link ->
                    emitted = true
                    callback(link)
                }
            }
        }
        // 3) Direct embed fallback so source is never hidden.
        if (!emitted) {
            val embed = when {
                url.contains("/videoembed/") -> url
                else -> {
                    val id = Regex("""(?:video/|videoembed/|/)(\d{6,})""").find(url)?.groupValues?.getOrNull(1)
                    if (id != null) "https://ok.ru/videoembed/$id" else url
                }
            }
            callback(
                newExtractorLink(
                    source = this.name,
                    name = "$name (embed)",
                    url = embed,
                    type = INFER_TYPE
                ) {
                    this.referer = "https://ok.ru/"
                    this.quality = getQualityFromName(name)
                }
            )
            emitted = true
        }
        return emitted
    }

    private suspend fun emitOkruManual(
        url: String,
        name: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val embedUrl = when {
            url.contains("/videoembed/") -> url
            else -> {
                val id = Regex("""(?:video/|videoembed/|/)(\d{6,})""").find(url)?.groupValues?.getOrNull(1)
                if (id != null) "https://ok.ru/videoembed/$id" else url
            }
        }
        val ua = headers["User-Agent"].orEmpty()
        val okHeaders = mapOf("User-Agent" to ua, "Referer" to "https://ok.ru/", "Origin" to "https://ok.ru")

        // A) Prefer metadata from embed HTML (often yields HLS master; MP4 links can be session-bound).
        val html = runCatching {
            app.get(
                embedUrl,
                headers = mapOf(
                    "User-Agent" to ua,
                    "Referer" to referer.ifBlank { "$mainUrl/" },
                    "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8"
                ),
                timeout = 20
            ).text
        }.getOrDefault("")

        fun decodeOkHtml(s: String): String = s
            .replace("&quot;", "\"")
            .replace("&#34;", "\"")
            .replace("&amp;", "&")
            .replace("\\/", "/")
            .replace("\\u0026", "&")

        val optionsRaw = Regex("""data-options\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)
            ?: Regex("""data-options\s*=\s*'([^']+)'""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)
        val metadataJson = runCatching {
            val flashvars = optionsRaw?.let { JSONObject(decodeOkHtml(it)) }?.optJSONObject("flashvars")
            when (val raw = flashvars?.opt("metadata")) {
                is JSONObject -> raw
                is String -> JSONObject(decodeOkHtml(raw))
                else -> null
            }
        }.getOrNull()

        val hlsUrl = metadataJson?.let { m ->
            sequenceOf(m.optString("hlsManifestUrl"), m.optString("hlsMasterPlaylistUrl"), m.optString("ondemandHls"))
                .firstOrNull { it.startsWith("http", true) }
        }
        if (!hlsUrl.isNullOrBlank()) {
            callback(
                newExtractorLink(
                    source = this.name,
                    name = name,
                    url = hlsUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = "https://ok.ru/"
                    this.quality = getQualityFromName(name)
                    this.headers = okHeaders
                }
            )
            return true
        }

        // B) Fallback: metadata/videos from embed page HTML (and API as backup)
        var text = html
            .replace("&quot;", "\"")
            .replace("&#34;", "\"")
            .replace("&amp;", "&")
            .replace("\\/", "/")
        text = Regex("""\\u([0-9A-Fa-f]{4})""").replace(text) { m ->
            val code = m.groupValues[1].toIntOrNull(16)
            if (code != null) code.toChar().toString() else m.value
        }

        if (text.isBlank()) {
            val res = app.get(
            embedUrl,
            headers = mapOf(
                "User-Agent" to ua,
                "Accept" to "*/*",
                "Origin" to "https://ok.ru",
                "Referer" to (referer.ifBlank { "https://ok.ru/" }),
                "Sec-Fetch-Dest" to "empty",
                "Sec-Fetch-Mode" to "cors",
                "Sec-Fetch-Site" to "cross-site"
            ),
            timeout = 20
        )
            if (res.code !in 200..299) return false
            text = res.text
                .replace("&quot;", "\"")
                .replace("&#34;", "\"")
                .replace("&amp;", "&")
                .replace("\\/", "/")
            text = Regex("""\\u([0-9A-Fa-f]{4})""").replace(text) { m ->
                val code = m.groupValues[1].toIntOrNull(16)
                if (code != null) code.toChar().toString() else m.value
            }
        }

        var emitted = false
        val videosRaw = Regex(""""videos"\s*:\s*(\[[^\]]*])""").find(text)?.groupValues?.getOrNull(1)
        if (videosRaw != null) {
            val videos = runCatching { org.json.JSONArray(videosRaw) }.getOrNull()
            if (videos != null) {
                val best = ArrayList<Pair<Int, String>>()
                for (i in 0 until videos.length()) {
                    val v = videos.optJSONObject(i) ?: continue
                    val stream = v.optString("url").trim()
                    if (stream.isBlank()) continue
                    val q = when (v.optString("name").lowercase()) {
                        "mobile" -> 144
                        "lowest" -> 240
                        "low" -> 360
                        "sd" -> 480
                        "hd" -> 720
                        "full" -> 1080
                        "quad" -> 1440
                        "ultra" -> 2160
                        else -> getQualityFromName(v.optString("name"))
                    }
                    best.add(q to stream)
                }
                best.sortedByDescending { it.first }.distinctBy { it.second }.take(1).forEach { (q, stream) ->
                    callback(
                        newExtractorLink(
                            source = this.name,
                            name = if (q > 0) "$name ${q}p" else name,
                            url = stream,
                            type = if (stream.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        ) {
                            this.referer = "https://ok.ru/"
                            this.quality = q
                            this.headers = okHeaders
                        }
                    )
                    emitted = true
                }
            }
        }

        if (!emitted) {
            val metadata = Regex(""""metadataUrl"\s*:\s*"([^"]+)""").find(text)?.groupValues?.getOrNull(1)
            if (!metadata.isNullOrBlank()) {
                callback(
                    newExtractorLink(
                        source = this.name,
                        name = name,
                        url = metadata,
                        type = ExtractorLinkType.DASH
                    ) {
                        this.referer = "https://ok.ru/"
                        this.quality = Qualities.Unknown.value
                        this.headers = okHeaders
                    }
                )
                emitted = true
            }
        }
        return emitted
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

        // 1) Manual unpack first (reliable for luplay/lulustream embeds used by PelisGO).
        val manualOk = runCatching {
            val page = app.get(
                embedUrl,
                headers = mapOf("User-Agent" to headers["User-Agent"].orEmpty(), "Referer" to "$mainUrl/")
            ).text
            val m3u8 = unpackJuicyM3u8(page)
            if (!m3u8.isNullOrBlank()) {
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
            } else false
        }.getOrDefault(false)
        if (manualOk) return true

        // 2) Try built-in extractors.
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

        // 3) Last resort: expose embed so the source is never hidden.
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
        return true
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

        // 1) Manual Byse resolver first (filemoon.sx embeds on PelisGO use Byse + captcha/PoW).
        emitted = runCatching { emitFilemoonByse(embedUrl, name, quality, referer, callback) }.getOrDefault(false)
        if (emitted) return true

        // 2) Built-in extractors.
        runCatching {
            loadExtractor(embedUrl, referer, subtitleCallback) { link ->
                emitted = true
                callback(link)
            }
        }
        if (!emitted) {
            runCatching {
                loadExtractor(embedUrl, "$mainUrl/", subtitleCallback) { link ->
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
                    url = embedUrl,
                    type = INFER_TYPE
                ) {
                    this.referer = referer.ifBlank { "$mainUrl/" }
                    this.quality = quality
                }
            )
            emitted = true
        }
        return emitted
    }

    // -----------------------
    // Filemoon / Byse resolver
    // -----------------------
    private fun b64DecodeUrlSafe(value: String): ByteArray {
        val normalized = value.replace('-', '+').replace('_', '/')
        val pad = (4 - normalized.length % 4) % 4
        return java.util.Base64.getDecoder().decode(normalized + "=".repeat(pad))
    }

    private fun b64EncodeUrlSafe(value: ByteArray): String =
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(value)

    private fun sha256Bytes(value: String): ByteArray =
        java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))

    private fun rotl(v: Int, n: Int): Int = Integer.rotateLeft(v, n)

    private fun byseMix(state: IntArray) {
        state[0] += state[1]; state[3] = rotl(state[3] xor state[0], 16)
        state[2] += state[3]; state[1] = rotl(state[1] xor state[2], 12)
        state[0] += state[1]; state[3] = rotl(state[3] xor state[0], 8)
        state[2] += state[3]; state[1] = rotl(state[1] xor state[2], 7)
    }

    private fun byseWorkHash(input: String): IntArray {
        val state = intArrayOf(1779033703, 3144134277L.toInt(), 1013904242, 2773480762L.toInt())
        val memory = IntArray(512)
        for (ch in input) { state[0] = rotl(state[0] + ch.code, 7); byseMix(state) }
        repeat(8) { byseMix(state) }
        for (i in 0 until 512) { byseMix(state); memory[i] = state[0] xor state[2] }
        repeat(2) {
            for (i in 0 until 512) {
                val a = memory[i] and 511
                var c = memory[i] + memory[a]
                c = rotl(c, 13)
                c = c xor (memory[(i + 1) and 511] * 2654435761L.toInt())
                memory[i] = c
                state[0] = state[0] xor c
                byseMix(state)
            }
        }
        return IntArray(8) { i ->
            byseMix(state)
            var v = state[0]
            for (j in i * 64 until (i + 1) * 64) {
                val d = memory[j]; v += d; v = rotl(v, 5); v = v xor (d * 2246822519L.toInt())
            }
            v xor state[2]
        }
    }

    private fun byseLeadingZeroBits(words: IntArray): Int {
        var count = 0
        for (w in words) {
            if (w == 0) count += 32 else return count + Integer.numberOfLeadingZeros(w)
        }
        return count
    }

    private fun solveBysePow(nonce: String, difficulty: Int): String? {
        if (difficulty < 0 || difficulty > 32) return null
        if (difficulty <= 0) return "0"
        val started = System.nanoTime()
        var counter = 0
        while (counter < 200000 && (System.nanoTime() - started) / 1000000 < 14000) {
            if (byseLeadingZeroBits(byseWorkHash("$nonce:$counter")) >= difficulty) return counter.toString()
            counter++
        }
        return null
    }

    private fun byseFixedUnsigned(value: java.math.BigInteger): ByteArray {
        val raw = value.toByteArray().let { if (it.size > 32 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
        val out = ByteArray(32)
        val copy = raw.takeLast(32).toByteArray()
        System.arraycopy(copy, 0, out, 32 - copy.size, copy.size)
        return out
    }

    private fun byseDerToP1363(der: ByteArray): ByteArray {
        var off = 0
        if (der.isEmpty() || der[off++].toInt() != 0x30) error("bad der")
        var seqLen = der[off++].toInt() and 0xff
        if (seqLen and 0x80 != 0) { val n = seqLen and 0x7f; seqLen = 0; repeat(n) { seqLen = (seqLen shl 8) or (der[off++].toInt() and 0xff) } }
        if (der[off++].toInt() != 0x02) error("bad r")
        val rLen = der[off++].toInt() and 0xff
        val r = der.copyOfRange(off, off + rLen); off += rLen
        if (der[off++].toInt() != 0x02) error("bad s")
        val sLen = der[off++].toInt() and 0xff
        val ss = der.copyOfRange(off, off + sLen)
        fun fit(bytes: ByteArray): ByteArray {
            val u = if (bytes.size > 32 && bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes
            return ByteArray(32).also { out -> val v = u.takeLast(32).toByteArray(); System.arraycopy(v, 0, out, 32 - v.size, v.size) }
        }
        return fit(r) + fit(ss)
    }

    private suspend fun emitFilemoonByse(
        embedUrl: String,
        name: String,
        quality: Int,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val uri = runCatching { java.net.URI(embedUrl) }.getOrNull() ?: return false
        val code = Regex("""/(?:e|d|embed|sovm9|boh)/([a-z0-9_-]+)""", RegexOption.IGNORE_CASE)
            .find(uri.path.orEmpty())?.groupValues?.getOrNull(1) ?: return false
        val ua = "Mozilla/5.0 (Linux; Android 6.0.1; SM-G5510 Build/MMB29M) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/59.0.3071.125 Mobile Safari/537.36 SamsungBrowser/7.2"
        val pageHeaders = mapOf("User-Agent" to ua, "Referer" to referer.ifBlank { "$mainUrl/" }, "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        val page = app.get(embedUrl, headers = pageHeaders, timeout = 12)
        if (page.code !in 200..399) return false
        val pageUrl = page.url.ifBlank { embedUrl }
        val origin = runCatching { java.net.URI(pageUrl).let { "${it.scheme}://${it.authority}" } }.getOrDefault("${uri.scheme}://${uri.authority}")
        val pagePath = runCatching { java.net.URI(pageUrl).path.orEmpty() }.getOrDefault(uri.path.orEmpty())
        val embedMode = Regex("""/(?:e|d|embed|sovm9|boh)/""", RegexOption.IGNORE_CASE).containsMatchIn(pagePath)
        val apiPrefix = "$origin/api/videos/$code" + if (embedMode) "/embed" else ""
        val headers = pageHeaders + mapOf(
            "Origin" to origin,
            "Referer" to pageUrl,
            "X-Embed-Origin" to mainUrl,
            "X-Embed-Referer" to "$mainUrl/",
            "X-Embed-Parent" to embedUrl,
            "Accept" to "application/json, text/plain, */*"
        )

        val settingsResp = app.get("$apiPrefix/settings", headers = headers, timeout = 12)
        if (settingsResp.code !in 200..299) return false
        val settings = runCatching { JSONObject(settingsResp.text) }.getOrNull() ?: return false

        var fingerprint: JSONObject? = null
        var captchaToken = ""
        if (settings.optBoolean("captcha_required", false)) {
            val challengeResp = app.post(
                "$origin/api/videos/access/challenge",
                headers = headers + mapOf("Content-Type" to "application/json", "Accept" to "application/json"),
                json = com.lagradost.nicehttp.JsonAsString("{}"),
                timeout = 15
            )
            val challenge = runCatching { JSONObject(challengeResp.text) }.getOrNull() ?: return false
            val nonce = challenge.optString("nonce")
            val challengeId = challenge.optString("challenge_id")
            if (nonce.isBlank() || challengeId.isBlank()) return false

            val gen = java.security.KeyPairGenerator.getInstance("EC")
            gen.initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
            val pair = gen.generateKeyPair()
            val publicKey = pair.public as java.security.interfaces.ECPublicKey
            val signer = java.security.Signature.getInstance("SHA256withECDSA")
            signer.initSign(pair.private)
            signer.update(nonce.toByteArray(Charsets.UTF_8))
            val signature = b64EncodeUrlSafe(byseDerToP1363(signer.sign()))
            val random = java.security.SecureRandom().nextInt().toUInt().toLong() / 4294967295.0
            fun fpHash(n: Double): String = b64EncodeUrlSafe(sha256Bytes(n.toString()))

            val client = JSONObject()
                .put("user_agent", ua).put("architecture", "arm").put("bitness", "32")
                .put("platform", "Android").put("platform_version", "6.0.1").put("model", "SM-G5510")
                .put("ua_full_version", "59.0.3071.125")
                .put("brand_full_versions", org.json.JSONArray().put(JSONObject().put("brand", "SamsungBrowser").put("version", "7.2")))
                .put("pixel_ratio", 1).put("screen_width", 1280).put("screen_height", 720).put("color_depth", 24)
                .put("languages", org.json.JSONArray().put("en-US")).put("timezone", "America/New_York")
                .put("hardware_concurrency", 4).put("device_memory", 2).put("touch_points", 1)
                .put("canvas_hash", fpHash(random)).put("audio_hash", fpHash(random + 1))
                .put("fonts_hash", fpHash(random + 3)).put("codecs_hash", fpHash(random + 4))
                .put("media_devices", "ai1ao1vi3").put("pointer_type", "coarse")
                .put("extra", JSONObject().put("vendor", "Samsung").put("appVersion", "7.2"))

            val jwk = JSONObject().put("kty", "EC").put("crv", "P-256")
                .put("x", b64EncodeUrlSafe(byseFixedUnsigned(publicKey.w.affineX)))
                .put("y", b64EncodeUrlSafe(byseFixedUnsigned(publicKey.w.affineY)))
                .put("ext", true).put("key_ops", org.json.JSONArray().put("verify"))

            val attestPayload = JSONObject()
                .put("viewer_id", "").put("device_id", "")
                .put("challenge_id", challengeId).put("nonce", nonce)
                .put("signature", signature).put("public_key", jwk)
                .put("client", client).put("storage", JSONObject())
                .put("attributes", JSONObject().put("entropy", "high"))

            val attestResp = app.post(
                "$origin/api/videos/access/attest",
                headers = headers + mapOf("Content-Type" to "application/json", "Accept" to "application/json"),
                json = com.lagradost.nicehttp.JsonAsString(attestPayload.toString()),
                timeout = 20
            )
            val attest = runCatching { JSONObject(attestResp.text) }.getOrNull() ?: return false
            if (attest.optString("token").isBlank() || attest.optString("viewer_id").isBlank() || attest.optString("device_id").isBlank()) return false
            fingerprint = JSONObject().put("token", attest.optString("token"))
                .put("viewer_id", attest.optString("viewer_id"))
                .put("device_id", attest.optString("device_id"))
            if (attest.has("confidence")) fingerprint.put("confidence", attest.opt("confidence"))

            val captchaResp = app.post(
                "$apiPrefix/captcha",
                headers = headers + mapOf("Content-Type" to "application/json", "Accept" to "application/json"),
                json = com.lagradost.nicehttp.JsonAsString(JSONObject().put("fingerprint", fingerprint).toString()),
                timeout = 15
            )
            val captcha = runCatching { JSONObject(captchaResp.text) }.getOrNull() ?: return false
            val powNonce = captcha.optString("pow_nonce")
            val powToken = captcha.optString("pow_token")
            if (powNonce.isBlank() || powToken.isBlank()) return false
            val solution = solveBysePow(powNonce, captcha.optInt("pow_difficulty", -1)) ?: return false
            val verifyResp = app.post(
                "$apiPrefix/captcha/verify",
                headers = headers + mapOf("Content-Type" to "application/json", "Accept" to "application/json"),
                json = com.lagradost.nicehttp.JsonAsString(JSONObject().put("pow_token", powToken).put("solution", solution).put("fingerprint", fingerprint).toString()),
                timeout = 15
            )
            captchaToken = runCatching { JSONObject(verifyResp.text).optString("token") }.getOrDefault("")
            if (captchaToken.isBlank()) return false
        }

        val playbackHeaders = headers + if (captchaToken.isBlank()) emptyMap() else mapOf("X-Captcha-Token" to captchaToken)
        val playbackBody = if (settings.optBoolean("captcha_required", false)) JSONObject().put("fingerprint", fingerprint) else JSONObject()
        val playbackResp = app.post(
            "$apiPrefix/playback",
            headers = playbackHeaders + mapOf("Content-Type" to "application/json", "Accept" to "application/json"),
            json = com.lagradost.nicehttp.JsonAsString(playbackBody.toString()),
            timeout = 20
        )
        val playback = runCatching { JSONObject(playbackResp.text) }.getOrNull() ?: return false

        val directSources = playback.optJSONArray("sources")
        val sourcePairs = ArrayList<Pair<String, String>>() // label,url
        if (directSources != null) {
            for (i in 0 until directSources.length()) {
                val item = directSources.optJSONObject(i) ?: continue
                val src = item.optString("url").trim()
                if (src.isNotBlank()) sourcePairs.add((item.optString("label").ifBlank { item.optString("name") }) to src)
            }
        }
        if (sourcePairs.isEmpty()) {
            val enc = playback.optJSONObject("playback")
            if (enc != null) {
                val encText = enc.toString()
                val keyRegex = Regex("\"key_parts\"\\s*:\\s*\\[(.*?)\\]", RegexOption.DOT_MATCHES_ALL)
                val keys = keyRegex.find(encText)?.groupValues?.getOrNull(1)
                    ?.let { Regex("\"([^\"]+)\"").findAll(it).map { m -> m.groupValues[1] }.toList() }
                    ?: emptyList()
                if (keys.isNotEmpty()) {
                    var finalKeys: List<String> = keys
                    val version = Regex("\"version\"\\s*:\\s*(\\d+)").find(encText)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                    if (version in 1..finalKeys.size) finalKeys = listOf(finalKeys[version - 1], finalKeys[finalKeys.size - version])
                    val keyBytes = finalKeys.flatMap { b64DecodeUrlSafe(it).toList() }.toByteArray()
                    val ivStr = Regex("\"iv\"\\s*:\\s*\"([^\"]+)\"").find(encText)?.groupValues?.getOrNull(1).orEmpty()
                    val payloadStr = Regex("\"payload\"\\s*:\\s*\"([^\"]+)\"").find(encText)?.groupValues?.getOrNull(1).orEmpty()
                    val iv = b64DecodeUrlSafe(ivStr)
                    val payload = b64DecodeUrlSafe(payloadStr)
                    val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(
                        javax.crypto.Cipher.DECRYPT_MODE,
                        javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
                        javax.crypto.spec.GCMParameterSpec(128, iv)
                    )
                    val decrypted = String(cipher.doFinal(payload), Charsets.UTF_8)
                    val srcRegex = Regex("\"url\"\\s*:\\s*\"([^\"]+)\"")
                    val labelRegex = Regex("\"(?:label|name)\"\\s*:\\s*\"([^\"]*)\"")
                    val labels = labelRegex.findAll(decrypted).map { it.groupValues[1] }.toList()
                    val urls = srcRegex.findAll(decrypted).map { it.groupValues[1].replace("\\/", "/") }.toList()
                    for (i in urls.indices) {
                        val lab = labels.getOrNull(i).orEmpty()
                        sourcePairs.add(lab to urls[i])
                    }
                }
            }
        }
        if (sourcePairs.isEmpty()) return false

        val streamHeaders = mapOf(
            "User-Agent" to ua, "Referer" to pageUrl, "Origin" to origin,
            "X-Embed-Origin" to mainUrl, "X-Embed-Referer" to "$mainUrl/", "X-Embed-Parent" to embedUrl
        )
        var emitted = false
        for ((_, rawSrc) in sourcePairs) {
            val src = rawSrc.trim()
            if (src.isBlank()) continue
            val streamUrl = runCatching { java.net.URI(origin).resolve(src).toString() }.getOrDefault(src)
            val isHls = streamUrl.contains(".m3u8", true) || streamUrl.contains(".mpd", true)
            callback(
                newExtractorLink(
                    source = this.name,
                    name = name,
                    url = streamUrl,
                    type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = pageUrl
                    this.quality = quality
                    this.headers = streamHeaders
                }
            )
            emitted = true
        }
        return emitted
    }
}
