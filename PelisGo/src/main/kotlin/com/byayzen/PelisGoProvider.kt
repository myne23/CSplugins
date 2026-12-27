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
        if (!emitted) {
            runCatching {
                loadExtractor(embedUrl, "$mainUrl/", subtitleCallback) { link ->
                    emitted = true
                    callback(link)
                }
            }
        }
        if (!emitted) {
            emitted = runCatching { emitFilemoonByse(embedUrl, name, quality, referer, callback) }.getOrDefault(false)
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
        val code = Regex("""/(?:e|embed|sovm9|boh)/([a-z0-9_-]+)""", RegexOption.IGNORE_CASE)
            .find(uri.path.orEmpty())?.groupValues?.getOrNull(1) ?: return false
        val ua = "Mozilla/5.0 (Linux; Android 6.0.1; SM-G5510 Build/MMB29M) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/59.0.3071.125 Mobile Safari/537.36 SamsungBrowser/7.2"
        val pageHeaders = mapOf("User-Agent" to ua, "Referer" to referer.ifBlank { "$mainUrl/" })
        val page = app.get(embedUrl, headers = pageHeaders, timeout = 12)
        if (page.code !in 200..399) return false
        val pageUrl = page.url.ifBlank { embedUrl }
        val origin = runCatching { java.net.URI(pageUrl).let { "${it.scheme}://${it.authority}" } }.getOrDefault("${uri.scheme}://${uri.authority}")
        val pagePath = runCatching { java.net.URI(pageUrl).path.orEmpty() }.getOrDefault(uri.path.orEmpty())
        val embedMode = Regex("""/(?:e|embed|sovm9|boh)/""", RegexOption.IGNORE_CASE).containsMatchIn(pagePath)
        val apiPrefix = "$origin/api/videos/$code" + if (embedMode) "/embed" else ""
        val headers = pageHeaders + mapOf(
            "Origin" to origin,
            "Referer" to pageUrl,
            "X-Embed-Origin" to mainUrl,
            "X-Embed-Referer" to "$mainUrl/",
            "X-Embed-Parent" to embedUrl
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
                data = mapOf<String, String>(),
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

        var sources = playback.optJSONArray("sources")
        if (sources == null) {
            val encrypted = playback.optJSONObject("playback")
            val parts = encrypted?.optJSONArray("key_parts")
            if (encrypted != null && parts != null && parts.length() > 0) {
                var keys = (0 until parts.length()).mapNotNull { parts.optString(it).takeIf { s -> s.isNotBlank() } }
                val version = encrypted.optInt("version", 0)
                if (version in 1..keys.size) keys = listOf(keys[version - 1], keys[keys.size - version])
                val key = keys.flatMap { b64DecodeUrlSafe(it).toList() }.toByteArray()
                val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    javax.crypto.Cipher.DECRYPT_MODE,
                    javax.crypto.spec.SecretKeySpec(key, "AES"),
                    javax.crypto.spec.GCMParameterSpec(128, b64DecodeUrlSafe(encrypted.optString("iv")))
                )
                val decrypted = String(cipher.doFinal(b64DecodeUrlSafe(encrypted.optString("payload"))), Charsets.UTF_8)
                sources = runCatching { JSONObject(decrypted).optJSONArray("sources") }.getOrNull()
            }
        }
        if (sources == null || sources.length() == 0) return false

        val streamHeaders = mapOf(
            "User-Agent" to ua, "Referer" to pageUrl, "Origin" to origin,
            "X-Embed-Origin" to mainUrl, "X-Embed-Referer" to "$mainUrl/", "X-Embed-Parent" to embedUrl
        )
        var emitted = false
        for (i in 0 until sources.length()) {
            val item = sources.optJSONObject(i) ?: continue
            val src = item.optString("url").trim()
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
