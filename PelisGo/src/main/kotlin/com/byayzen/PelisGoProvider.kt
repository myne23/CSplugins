package com.byayzen

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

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
        "User-Agent" to DESKTOP_UA,
        "Referer" to "$mainUrl/",
        "Accept-Language" to "es-419,es;q=0.9"
    )

    companion object {
        const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val BROWSER_UA =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/151.0 Safari/537.36"
        const val BYSE_UA =
            "Mozilla/5.0 (Linux; Android 13; SM-G991B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        const val SEC_CH_UA = "\"Google Chrome\";v=\"131\", \"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\""
        const val ALTCHA_TIMEOUT_NS = 25_000_000_000L
        const val SOURCE_TIMEOUT_MS = 40_000L

        val VOE_REDIRECT = Regex("""window\.location\.href\s*=\s*['"]([^'"]+/e/[^'"]+)['"]""")
        val VOE_CONFIG = Regex(
            """<script[^>]+type=["']application/json["'][^>]*>\s*(?:\[\s*)?["']([^"']+)["']"""
        )
        val VOE_CONFIG_STRICT = Regex(
            """<script[^>]+type=["']application/json["'][^>]*>\s*\[\s*["']([^"']+)["']\s*\]\s*</script>"""
        )
        val VOE_TOKEN = Regex("""name=["']_token["'][^>]+value=["']([^"']+)["']""")
        val VOE_CHALLENGE = Regex("""<altcha-widget[^>]+challenge=["']([^"']+)["']""")
        val VOE_SOURCE = Regex(""""source"\s*:\s*"([^"]+)"""")

        fun ivFor(i: Int): ByteArray {
            val iv = ByteArray(16)
            var x = i
            for (p in 15 downTo 12) {
                iv[p] = (x and 0xff).toByte()
                x = x ushr 8
            }
            return iv
        }

        val OK_HLS_URL = Regex(
            """"(?:hlsManifestUrl|hlsMasterPlaylistUrl|ondemandHls)"\s*:\s*"(https?://[^"]+)"""",
            RegexOption.IGNORE_CASE
        )
    }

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
        return raw
            .replace("\\/", "/")
            .replace("\\u002f", "/")
            .replace("\\u003a", ":")
    }

    private fun findBalancedEnd(text: String, openIdx: Int): Int? {
        val open = text.getOrNull(openIdx) ?: return null
        val close = if (open == '[') ']' else if (open == '{') '}' else return null
        var depth = 0
        var inStr = false
        var esc = false
        for (i in openIdx until text.length) {
            val ch = text[i]
            if (inStr) {
                if (esc) esc = false
                else if (ch == '\\') esc = true
                else if (ch == '"') inStr = false
                continue
            }
            when (ch) {
                '"' -> inStr = true
                open -> depth++
                close -> {
                    depth--
                    if (depth == 0) return i + 1
                }
            }
        }
        return null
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
            // Next.js flight payload trae el JSON escapado: \"seasons\":[{\"number\":1,\"episodes\":[...
            val flightHtml = html
                .replace("\\\"", "\"")
                .replace("\\/", "/")
                .replace("\\u0026", "&")
            val seasonsKey = "\"seasons\":"
            var searchFrom = 0
            while (true) {
                val keyIdx = flightHtml.indexOf(seasonsKey, searchFrom)
                if (keyIdx < 0) break
                var arrStart = keyIdx + seasonsKey.length
                while (arrStart < flightHtml.length && flightHtml[arrStart].isWhitespace()) arrStart++
                searchFrom = arrStart
                if (arrStart >= flightHtml.length || flightHtml[arrStart] != '[') continue
                val arrEnd = findBalancedEnd(flightHtml, arrStart) ?: continue
                searchFrom = arrEnd
                val arr = runCatching { JSONArray(flightHtml.substring(arrStart, arrEnd)) }.getOrNull() ?: continue
                for (s in 0 until arr.length()) {
                    val so = arr.optJSONObject(s) ?: continue
                    val seasonNum = so.optInt("number", -1)
                    val epsArr = so.optJSONArray("episodes") ?: continue
                    for (e in 0 until epsArr.length()) {
                        val eo = epsArr.optJSONObject(e) ?: continue
                        val epId = eo.optString("id").trim()
                        val epNum = eo.optInt("number", -1)
                        if (epId.isBlank() || seasonNum <= 0 || epNum <= 0) continue
                        val epTitle = eo.optString("title").trim()
                        episodes.add(newEpisode("$mainUrl/ep/$epId|episode|$serieSlug|$seasonNum|$epNum") {
                            this.name = epTitle.ifBlank { "Episodio $epNum" }
                            this.season = seasonNum
                            this.episode = epNum
                        })
                    }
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
    private enum class SourceKind { KEKI, FILEMOON, OKRU, VOE, PEESTREAM, GENERIC }

    private class SourceJob(
        val order: Int,
        val kind: SourceKind,
        val cleanServer: String,
        val baseLabel: String,
        var label: String,
        val quality: Int,
        val qualityText: String,
        val langLabel: String,
        val url1: String,
        val url2: String,
        val identity: String
    )

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.split("|")
        val contentId = parts.getOrNull(0).orEmpty().substringAfterLast('/')
        val type = parts.getOrNull(1).orEmpty() // movie | episode
        val serieSlug = parts.getOrNull(2).orEmpty()
        val seasonNum = parts.getOrNull(3).orEmpty()
        val epNum = parts.getOrNull(4).orEmpty()
        if (contentId.isBlank()) return false

        val referer = when {
            type == "episode" && serieSlug.isNotBlank() && seasonNum.isNotBlank() && epNum.isNotBlank() ->
                "$mainUrl/series/$serieSlug/temporada/$seasonNum/episodio/$epNum"
            type == "episode" && serieSlug.isNotBlank() -> "$mainUrl/series/$serieSlug"
            else -> "$mainUrl/"
        }
        val sid = ensureSession(referer) ?: return false

        val apiUrl = if (type == "episode") {
            "$mainUrl/api/series/episode/$contentId/stream"
        } else {
            "$mainUrl/api/movies/$contentId/stream"
        }

        val res = runCatching {
            app.get(
                apiUrl,
                headers = headers + mapOf(
                    "Referer" to referer,
                    "Origin" to mainUrl,
                    "x-session-id" to sid,
                    "Accept" to "application/json"
                )
            )
        }.getOrNull() ?: return false

        val json = runCatching { JSONObject(res.text) }.getOrNull() ?: return false
        val links = json.optJSONArray("links") ?: return false

        // 1) Clasificar, deduplicar por identidad real del video ANTES de lanzar red y asignar nombres únicos.
        val jobs = ArrayList<SourceJob>()
        val seenIdentity = HashSet<String>()
        val labelCounts = HashMap<String, Int>()

        for (i in 0 until links.length()) {
            val linkObj = links.optJSONObject(i) ?: continue
            if (linkObj.optBoolean("locked", false)) continue

            val serverName = linkObj.optString("server").ifBlank {
                linkObj.optString("name").ifBlank { "Server" }
            }.trim()
            val langName = linkObj.optString("language").ifBlank { "Latino" }.trim()
            val langLabel = normalizeLangLabel(langName)
            val qualityText = linkObj.optString("quality").trim()
            val quality = run {
                val digits = Regex("""(\d{3,4})\s*p?""", RegexOption.IGNORE_CASE).find(qualityText)
                    ?.groupValues?.get(1)?.toIntOrNull()
                when {
                    digits != null && digits >= 144 -> digits
                    qualityText.contains("hdts", true) || qualityText.contains("hd", true) -> Qualities.P720.value
                    else -> getQualityFromName(qualityText).takeIf { it != Qualities.Unknown.value } ?: Qualities.P720.value
                }
            }

            val url1 = decodeNextUrl(linkObj.optString("url").trim())
            val url2 = decodeNextUrl(linkObj.optString("fallbackUrl").trim())

            val combined = listOf(serverName, linkObj.optString("name"), url1, url2).joinToString(" ").lowercase()
            val kind: SourceKind
            val cleanServer: String
            val identityCore: String

            when {
                combined.contains("keki") || combined.contains("lulu") || combined.contains("luplay") -> {
                    kind = SourceKind.KEKI
                    cleanServer = "KeKi"
                    val code = extractPathCode(url2)
                        ?: Regex("""[?&]fr=([A-Za-z0-9]+)""").find(url1)?.groupValues?.getOrNull(1)
                        ?: Regex(""",([a-z0-9]+)_[a-z],?""").find(url1)?.groupValues?.getOrNull(1)
                        ?: Regex("""/([a-z0-9]{10,})_[a-z]/""").find(url1)?.groupValues?.getOrNull(1)
                    identityCore = code ?: url2.ifBlank { url1 }
                }
                combined.contains("filemoon") || combined.contains("byse") -> {
                    kind = SourceKind.FILEMOON
                    cleanServer = "Filemoon"
                    identityCore = extractPathCode(url1)
                        ?: extractPathCode(url2)
                        ?: url1
                }
                combined.contains("ok.ru") || combined.contains("okru") || combined.contains("odnoklassniki") -> {
                    kind = SourceKind.OKRU
                    cleanServer = "Okru"
                    val id = Regex("""/(?:videoembed|video)/(\d+)""").find(url1)?.groupValues?.getOrNull(1)
                        ?: Regex("""(\d{8,})""").find(url1)?.groupValues?.getOrNull(1)
                    identityCore = id ?: url1
                }
                combined.contains("voe") -> {
                    kind = SourceKind.VOE
                    cleanServer = "Voe"
                    val id = extractPathCode(url1) ?: extractPathCode(url2)
                    identityCore = id ?: (url2.ifBlank { url1 })
                }
                combined.contains("peestream") || combined.contains("peeplayer") -> {
                    kind = SourceKind.PEESTREAM
                    cleanServer = "PeeStream"
                    identityCore = extractPathCode(url1) ?: extractPathCode(url2) ?: url1
                }
                else -> {
                    kind = SourceKind.GENERIC
                    cleanServer = cleanGenericServerName(serverName)
                    identityCore = extractPathCode(url1) ?: url1
                }
            }

            val identity = "${kind.name}:$identityCore"
            if (identityCore.isBlank() || !seenIdentity.add(identity)) continue

            val baseLabel = "$cleanServer · $langLabel"
            val count = (labelCounts[baseLabel] ?: 0) + 1
            labelCounts[baseLabel] = count
            val assigned = if (count == 1) baseLabel else "$baseLabel $count"

            jobs.add(
                SourceJob(
                    order = i,
                    kind = kind,
                    cleanServer = cleanServer,
                    baseLabel = baseLabel,
                    label = assigned,
                    quality = quality,
                    qualityText = qualityText,
                    langLabel = langLabel,
                    url1 = url1,
                    url2 = url2,
                    identity = identity
                )
            )
        }

        if (jobs.isEmpty()) return false

        val safeSubs: (SubtitleFile) -> Unit = { sub ->
            synchronized(subtitleCallback) { subtitleCallback(sub) }
        }

        // 2) Resolver en paralelo con timeout por fuente para que una fuente lenta no bloquee al resto.
        val results: List<List<ExtractorLink>> = coroutineScope {
            val deferred = jobs.map { job ->
                async(Dispatchers.IO) {
                    try {
                        withTimeoutOrNull(SOURCE_TIMEOUT_MS) {
                            resolveJob(job, referer, safeSubs)
                        } ?: emptyList()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        emptyList()
                    }
                }
            }
            deferred.map { it.await() }
        }

        // 3) Emitir en orden estable del API, deduplicando por URL final y garantizando nombres únicos.
        val seenUrls = HashSet<String>()
        val seenLabels = HashSet<String>()
        var emittedCount = 0
        for (group in results) {
            for (rawLink in group) {
                val norm = rawLink.url.trim()
                if (norm.isBlank() || !norm.startsWith("http")) continue
                if (!isPlayableLink(rawLink)) continue
                if (!seenUrls.add(norm)) continue

                var outLink = rawLink
                if (!seenLabels.add(rawLink.name)) {
                    val base = rawLink.name.ifBlank { "Server" }
                    var n = 2
                    while (!seenLabels.add("$base $n")) n++
                    val newLabel = "$base $n"
                    outLink = newExtractorLink(source = newLabel, name = newLabel, url = rawLink.url, type = rawLink.type) {
                        this.referer = rawLink.referer
                        this.quality = rawLink.quality
                        this.headers = rawLink.headers
                        this.extractorData = rawLink.extractorData
                    }
                }
                runCatching { callback(outLink) }.onSuccess { emittedCount++ }
            }
        }

        return emittedCount > 0
    }

    private fun isPlayableLink(link: ExtractorLink): Boolean {
        if (link.type == ExtractorLinkType.M3U8 || link.type == ExtractorLinkType.VIDEO || link.type == ExtractorLinkType.DASH) {
            return true
        }
        val u = link.url.lowercase()
        return u.contains(".m3u8") || u.contains(".mp4") || u.contains(".mpd")
    }

    private fun normalizeLangLabel(raw: String): String {
        val l = raw.lowercase()
        return when {
            l.contains("cast") || l.contains("español") && l.contains("esp") || l.contains("es-es") -> "Castellano"
            l.contains("sub") -> "Subtitulado"
            l.contains("lat") || l.isBlank() -> "Latino"
            else -> raw.replaceFirstChar { c -> if (c.isLowerCase()) c.titlecase() else c.toString() }
        }
    }

    private fun cleanGenericServerName(raw: String): String {
        return raw.replace(Regex("[^A-Za-z0-9]"), "").ifBlank { "Server" }
            .replaceFirstChar { c -> if (c.isLowerCase()) c.titlecase() else c.toString() }
    }

    private fun extractPathCode(url: String): String? {
        if (url.isBlank()) return null
        val path = runCatching { URI(url).path.orEmpty() }.getOrDefault("")
        return Regex("""/(?:e|d|embed|sovm9|boh)/([A-Za-z0-9]+)""").find(path)?.groupValues?.getOrNull(1)
            ?: Regex("""/([A-Za-z0-9]{8,})/?$""").find(path)?.groupValues?.getOrNull(1)
    }

    private suspend fun resolveJob(
        job: SourceJob,
        pageReferer: String,
        subtitleCallback: (SubtitleFile) -> Unit
    ): List<ExtractorLink> {
        return when (job.kind) {
            SourceKind.KEKI -> resolveKeKi(job, subtitleCallback)
            SourceKind.FILEMOON -> resolveByse(job, subtitleCallback)
            SourceKind.OKRU -> resolveOkRu(job, pageReferer, subtitleCallback)
            SourceKind.VOE -> resolveVoe(job, pageReferer, subtitleCallback)
            SourceKind.PEESTREAM -> resolvePeeStream(job)
            SourceKind.GENERIC -> resolveGeneric(job, pageReferer, subtitleCallback)
        }
    }

    private suspend fun makeM3u8(
        label: String,
        url: String,
        referer: String,
        quality: Int,
        streamHeaders: Map<String, String>
    ): ExtractorLink {
        return newExtractorLink(
            source = label,
            name = label,
            url = url,
            type = ExtractorLinkType.M3U8
        ) {
            this.referer = referer
            this.quality = quality
            this.headers = streamHeaders
        }
    }

    /** Conserva headers, extractorData, referer y type del extractor de CloudStream. */
    private suspend fun wrapExtractorLink(link: ExtractorLink, label: String, fallbackQuality: Int): ExtractorLink {
        val mergedHeaders = LinkedHashMap<String, String>()
        mergedHeaders.putAll(link.headers)
        if (link.referer.isNotBlank() && mergedHeaders.keys.none { it.equals("Referer", ignoreCase = true) }) {
            mergedHeaders["Referer"] = link.referer
        }
        return newExtractorLink(
            source = label,
            name = label,
            url = link.url,
            type = link.type
        ) {
            referer = link.referer
            quality = if (link.quality != Qualities.Unknown.value) link.quality else fallbackQuality
            headers = mergedHeaders
            extractorData = link.extractorData
        }
    }

    private fun bestExtractorLinks(collected: List<ExtractorLink>, maxLinks: Int = 2): List<ExtractorLink> {
        val valid = collected.filter { isPlayableLink(it) }
        if (valid.isEmpty()) return emptyList()
        val m3u8 = valid.filter { it.type == ExtractorLinkType.M3U8 || it.url.contains(".m3u8", true) }
        val pool = if (m3u8.isNotEmpty()) m3u8 else valid
        return pool.distinctBy { it.url }.take(maxLinks)
    }

    private suspend fun loadWrappedExtractor(
        url: String,
        referer: String,
        label: String,
        quality: Int,
        subtitleCallback: (SubtitleFile) -> Unit
    ): List<ExtractorLink> {
        if (url.isBlank()) return emptyList()
        val collected = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
        runCatching {
            loadExtractor(url = url, referer = referer, subtitleCallback = { sub ->
                synchronized(subtitleCallback) { subtitleCallback(sub) }
            }, callback = { link -> collected.add(link) })
        }
        val snapshot = synchronized(collected) { collected.toList() }
        return bestExtractorLinks(snapshot).map { wrapExtractorLink(it, label, quality) }
    }

    // -----------------------
    // KeKi (LuluStream) — unpack de luplaylu.com/e/<id>, nunca el m3u8 crudo de la API (403)
    // -----------------------
    private suspend fun resolveKeKi(
        job: SourceJob,
        subtitleCallback: (SubtitleFile) -> Unit
    ): List<ExtractorLink> {
        val derivedCode = extractPathCode(job.url2)
            ?: Regex("""[?&]fr=([A-Za-z0-9]+)""").find(job.url1)?.groupValues?.getOrNull(1)
            ?: Regex(""",([a-z0-9]+)_[a-z],?""").find(job.url1)?.groupValues?.getOrNull(1)
            ?: Regex("""/([a-z0-9]{10,})_[a-z]/""").find(job.url1)?.groupValues?.getOrNull(1)

        val embed = listOf(job.url2, job.url1).firstOrNull { isLuluEmbed(it) }
            ?: derivedCode?.let { "https://luplaylu.com/e/$it" }
            ?: job.url2.ifBlank { job.url1 }

        if (embed.isBlank() || !embed.startsWith("http")) return emptyList()
        val luluOrigin = runCatching {
            val u = URI(embed)
            "${u.scheme}://${u.authority}"
        }.getOrDefault("https://luplaylu.com")

        // Importante: tnmr.org liga el token al User-Agent exacto que pidió luplaylu.com/e/<id>.
        // Usamos OkHttp directo (no NiceHttp) y el MISMO DESKTOP_UA en embed y stream.
        // NO añadir Accept ni Accept-Language aquí: tnmr.org los liga al token (probado: con ellos da 403).
        val html = rawGet(
            embed,
            mapOf(
                "User-Agent" to DESKTOP_UA,
                "Referer" to "$mainUrl/"
            )
        )?.third.orEmpty()

        val streamHeaders = mapOf(
            "User-Agent" to DESKTOP_UA,
            "Referer" to embed,
            "Origin" to luluOrigin,
            "Accept" to "*/*"
        )

        if (html.isNotBlank()) {
            val m3u8 = runCatching { unpackJuicyM3u8(html) }.getOrNull()
                ?.replace("\\/", "/")?.replace("\\u0026", "&")
            if (!m3u8.isNullOrBlank() && m3u8.startsWith("http")) {
                return listOf(
                    makeM3u8(
                        label = job.label,
                        url = m3u8,
                        referer = embed,
                        quality = job.quality,
                        streamHeaders = streamHeaders
                    )
                )
            }
        }

        // Respaldo: m3u8 de la API (por si no hizo falta unpack) y extractor nativo al final.
        if (job.url1.contains(".m3u8", true)) {
            return listOf(
                makeM3u8(
                    label = job.label,
                    url = job.url1,
                    referer = "$luluOrigin/",
                    quality = job.quality,
                    streamHeaders = streamHeaders + ("Referer" to "$luluOrigin/")
                )
            )
        }

        return loadWrappedExtractor(embed, "$mainUrl/", job.label, job.quality, subtitleCallback).take(1)
    }

    private fun isLuluEmbed(url: String): Boolean {
        if (!url.startsWith("http")) return false
        if (url.contains(".m3u8", true)) return false
        return isLuluHost(url)
    }

    private fun isLuluHost(url: String): Boolean {
        val u = url.lowercase()
        return listOf("luplay", "luluvdo", "lulustream", "lulu.st", "luluvid", "lulu").any { u.contains(it) } &&
            (u.startsWith("http://") || u.startsWith("https://"))
    }

    /**
     * Unpack de Dean Edwards (`}('<p>',<a>,<c>,'<k>'.split('|'))`) sin regex anidados:
     * 100% lineal, inmune a StackOverflowError con HTML de 80 KB y comillas escapadas.
     */
    private fun unpackJuicyM3u8(html: String): String? {
        val packedM3u8 = findM3u8UrlInText(html)
        if (packedM3u8 != null && html.indexOf(".split('|')") < 0) return packedM3u8

        val splitIdx = html.lastIndexOf(".split('|')")
        if (splitIdx < 0) return findM3u8UrlInText(html)

        // 'KSTR'.split('|') -> kStart es la comilla inicial de KSTR
        var pos = splitIdx - 1
        while (pos >= 0 && html[pos].isWhitespace()) pos--
        if (pos < 0 || html[pos] != '\'') return findM3u8UrlInText(html)
        val kEnd = pos
        pos--
        while (pos >= 0 && html[pos] != '\'') pos--
        if (pos < 0) return findM3u8UrlInText(html)
        val kStart = pos
        val kStr = html.substring(kStart + 1, kEnd)

        // Hacia atrás desde la comilla de KSTR: ,c,a,'PAYLOAD
        pos--
        while (pos >= 0 && html[pos].isWhitespace()) pos--
        if (pos < 0 || html[pos] != ',') return findM3u8UrlInText(html)
        pos--
        while (pos >= 0 && html[pos].isWhitespace()) pos--
        val cEnd = pos + 1
        while (pos >= 0 && html[pos].isDigit()) pos--
        val cStr = html.substring(pos + 1, cEnd)
        if (pos < 0 || html[pos] != ',') return findM3u8UrlInText(html)
        pos--
        while (pos >= 0 && html[pos].isWhitespace()) pos--
        val aEnd = pos + 1
        while (pos >= 0 && html[pos].isDigit()) pos--
        val aStr = html.substring(pos + 1, aEnd)
        while (pos >= 0 && html[pos].isWhitespace()) pos--
        if (pos < 0 || html[pos] != ',') return findM3u8UrlInText(html)
        pos--
        while (pos >= 0 && html[pos].isWhitespace()) pos--
        if (pos < 0 || html[pos] != '\'') return findM3u8UrlInText(html)
        val pEnd = pos

        val pStartMarker = html.lastIndexOf("}('", pEnd)
        if (pStartMarker < 0 || pStartMarker + 3 > pEnd) return findM3u8UrlInText(html)
        val p = html.substring(pStartMarker + 3, pEnd)

        val a = aStr.toIntOrNull() ?: return findM3u8UrlInText(html)
        var c = cStr.toIntOrNull() ?: return findM3u8UrlInText(html)
        if (a <= 0 || c <= 0) return findM3u8UrlInText(html)

        val k = kStr.split("|")
        val d = HashMap<String, String>(c + 8)
        val chars = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        fun enc(n: Int, base: Int): String {
            if (n < base) return chars[n].toString()
            val sb = StringBuilder()
            var v = n
            while (v > 0) {
                sb.append(chars[v % base])
                v /= base
            }
            return sb.reverse().toString()
        }
        while (c > 0) {
            c--
            val key = if (a > 10) enc(c, a) else c.toString()
            d[key] = if (c < k.size && k[c].isNotEmpty()) k[c] else key
        }

        val sb = StringBuilder(p.length + 512)
        var i = 0
        while (i < p.length) {
            val ch = p[i]
            if (ch.isLetterOrDigit() || ch == '_') {
                val start = i
                while (i < p.length && (p[i].isLetterOrDigit() || p[i] == '_')) i++
                val word = p.substring(start, i)
                sb.append(d[word] ?: word)
            } else {
                sb.append(ch)
                i++
            }
        }
        val unpacked = sb.toString()
        return findM3u8UrlInText(unpacked)
    }

    /** Busca URLs https?:// linealmente y prioriza master.m3u8. Sin regex recursivos. */
    private fun findM3u8UrlInText(text: String): String? {
        val clean = text.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")
        var firstAnyM3u8: String? = null
        var pos = 0
        while (pos < clean.length) {
            val httpsIdx = clean.indexOf("https://", pos).let { h ->
                val httpIdx = clean.indexOf("http://", pos)
                if (h < 0) httpIdx else if (httpIdx < 0) h else minOf(h, httpIdx)
            }
            if (httpsIdx < 0) break
            var end = httpsIdx
            while (end < clean.length) {
                val c = clean[end]
                if (c == '"' || c == '\'' || c == '\\' || c == '`' || c.isWhitespace() || c == '<' || c == '>' || c == ')') break
                end++
            }
            val u = clean.substring(httpsIdx, end)
            pos = end + 1
            if (u.contains("master.m3u8")) return u
            if (firstAnyM3u8 == null && u.contains(".m3u8")) firstAnyM3u8 = u
        }
        return firstAnyM3u8
    }

    // -----------------------
    // Okru — data-options -> metadata.hlsManifestUrl (solo HLS real, sin MP4 400 ni DASH falso)
    // -----------------------
    private suspend fun resolveOkRu(
        job: SourceJob,
        pageReferer: String,
        subtitleCallback: (SubtitleFile) -> Unit
    ): List<ExtractorLink> {
        val rawUrl = listOf(job.url1, job.url2).firstOrNull {
            it.contains("ok.ru", true) || it.contains("okru", true) || it.contains("odnoklassniki", true)
        } ?: job.url1

        val id = Regex("""/(?:videoembed|video)/(\d+)""", RegexOption.IGNORE_CASE).find(rawUrl)?.groupValues?.getOrNull(1)
            ?: Regex("""(\d{8,})""").find(rawUrl)?.groupValues?.getOrNull(1)

        val okEmbedUrl = when {
            id != null -> "https://ok.ru/videoembed/$id"
            rawUrl.contains("ok.ru") -> rawUrl.replace("://m.ok.ru", "://ok.ru").replace("/video/", "/videoembed/")
            else -> rawUrl
        }

        if (okEmbedUrl.isNotBlank() && okEmbedUrl.startsWith("http")) {
            val okStreamHeaders = mapOf(
                "User-Agent" to DESKTOP_UA,
                "Referer" to "https://ok.ru/",
                "Accept" to "*/*"
            )
            val okHeadersBase = mapOf(
                "User-Agent" to DESKTOP_UA,
                "Accept" to "text/html,application/xhtml+xml,*/*;q=0.8"
            )

            for (ref in listOf(pageReferer, "https://ok.ru/", "$mainUrl/").distinct()) {
                val html = rawGet(okEmbedUrl, okHeadersBase + mapOf("Referer" to ref))?.third.orEmpty()
                if (html.isBlank()) continue

                val optionsRaw = Regex("""data-options\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)
                    ?: Regex("""data-options\s*=\s*'([^']+)'""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)

                fun decodeHtml(s: String) = s
                    .replace("&quot;", "\"")
                    .replace("&#34;", "\"")
                    .replace("&#x22;", "\"", ignoreCase = true)
                    .replace("&amp;", "&")
                    .replace("\\/", "/")
                    .replace("\\u0026", "&")

                val metadata = optionsRaw?.let { raw ->
                    runCatching {
                        val flashvars = JSONObject(decodeHtml(raw)).optJSONObject("flashvars")
                        when (val m = flashvars?.opt("metadata")) {
                            is JSONObject -> m
                            is String -> JSONObject(decodeHtml(m))
                            else -> null
                        }
                    }.getOrNull()
                }

                val hls = metadata?.let { m ->
                    sequenceOf(m.optString("hlsManifestUrl"), m.optString("hlsMasterPlaylistUrl"), m.optString("ondemandHls"))
                        .firstOrNull { it.startsWith("http", true) }
                } ?: OK_HLS_URL.find(unescapePlayerText(html))?.groupValues?.getOrNull(1)

                if (!hls.isNullOrBlank()) {
                    return listOf(
                        makeM3u8(
                            label = job.label,
                            url = hls,
                            referer = "https://ok.ru/",
                            quality = job.quality,
                            streamHeaders = okStreamHeaders
                        )
                    )
                }
            }
        }

        // Respaldo: extractor nativo de CloudStream (conservando headers/extractorData).
        val extracted = loadWrappedExtractor(okEmbedUrl, "https://ok.ru/", job.label, job.quality, subtitleCallback)
        if (extracted.isNotEmpty()) return extracted
        return loadWrappedExtractor(okEmbedUrl, pageReferer, job.label, job.quality, subtitleCallback)
    }

    private fun unescapePlayerText(raw: String): String =
        raw.replace("&quot;", "\"")
            .replace("&amp;", "&")
            .replace(Regex("""\\+\""""), "\"")
            .replace(Regex("""\\+u0026""", RegexOption.IGNORE_CASE), "&")
            .replace(Regex("""\\+u003d""", RegexOption.IGNORE_CASE), "=")
            .replace(Regex("""\\+(?:/|u002f)""", RegexOption.IGNORE_CASE), "/")

    // -----------------------
    // Voe — resolver manual (redirect + ALTCHA PBKDF2 + decode config). 1 M3U8 por ID.
    // -----------------------
    private suspend fun resolveVoe(
        job: SourceJob,
        pageReferer: String,
        subtitleCallback: (SubtitleFile) -> Unit
    ): List<ExtractorLink> {
        val voeId = extractPathCode(job.url1) ?: extractPathCode(job.url2)
        val initial = when {
            voeId != null -> "https://voe.sx/e/$voeId"
            job.url1.startsWith("http") -> job.url1
            else -> job.url2
        }

        for (attempt in 0 until 2) {
            val manual = runCatching { resolveVoeUrl(initial) }.getOrNull()
            if (manual != null) {
                return listOf(
                    makeM3u8(
                        label = job.label,
                        url = manual.first,
                        referer = manual.second,
                        quality = job.quality,
                        streamHeaders = mapOf(
                            "User-Agent" to DESKTOP_UA,
                            "Referer" to manual.second,
                            "Accept" to "*/*"
                        )
                    )
                )
            }
            if (attempt == 0) kotlinx.coroutines.delay(350)
        }

        val candidates = listOf(initial, job.url1, job.url2).filter { it.startsWith("http") }.distinct()
        for (cand in candidates) {
            val links = loadWrappedExtractor(cand, pageReferer, job.label, job.quality, subtitleCallback)
            if (links.isNotEmpty()) return links.take(1)
        }
        return emptyList()
    }

    private fun extractVoeSourceFromHtml(html: String): String? {
        val cands = LinkedHashSet<String>()
        VOE_CONFIG_STRICT.findAll(html).forEach { cands.add(it.groupValues[1]) }
        VOE_CONFIG.findAll(html).forEach { cands.add(it.groupValues[1]) }
        for (cand in cands) {
            val decoded = decodeVoeConfig(cand) ?: continue
            val fromJson = runCatching {
                val o = JSONObject(decoded)
                sequenceOf(o.optString("source"), o.optString("hls")).firstOrNull { it.startsWith("http") }
            }.getOrNull()
            val src = (fromJson ?: VOE_SOURCE.find(decoded)?.groupValues?.getOrNull(1))
                ?.replace("\\\\/", "/")?.replace("\\/", "/")?.replace("\\u0026", "&")
            if (!src.isNullOrBlank() && src.startsWith("http")) return src
        }
        return null
    }

    private suspend fun resolveVoeUrl(embedUrl: String): Pair<String, String>? = withContext(Dispatchers.IO) {
        val pageHdrs = mapOf(
            "User-Agent" to BROWSER_UA,
            "Referer" to "$mainUrl/",
            "Accept" to "text/html,application/xhtml+xml,*/*;q=0.8",
            "Accept-Language" to "es-419,es;q=0.9"
        )
        // OkHttp directo + CookieJar automático por dominio (las cookies __ddg / voe_session deben viajar en orden).
        var r1 = rawGet(embedUrl, pageHdrs) ?: return@withContext null
        if (r1.first !in 200..299 || r1.third.isBlank()) {
            kotlinx.coroutines.delay(400)
            r1 = rawGet(embedUrl, pageHdrs) ?: return@withContext null
        }
        if (r1.first !in 200..299 || r1.third.isBlank()) return@withContext null

        val redirectUrl = VOE_REDIRECT.find(r1.third)?.groupValues?.getOrNull(1)
        val realUrl = redirectUrl ?: r1.second.ifBlank { embedUrl }

        val html = if (realUrl != r1.second) {
            var r2 = rawGet(realUrl, pageHdrs)
            if (r2 == null || r2.first !in 200..299 || r2.third.isBlank()) {
                kotlinx.coroutines.delay(350)
                r2 = rawGet(realUrl, pageHdrs)
            }
            val okR2 = r2 ?: return@withContext null
            if (okR2.first !in 200..299 || okR2.third.isBlank()) return@withContext null
            okR2.third
        } else {
            r1.third
        }

        var source = extractVoeSourceFromHtml(html)
        if (source.isNullOrBlank()) {
            val solvedHtml = solveVoeAltcha(realUrl, html) ?: return@withContext null
            source = extractVoeSourceFromHtml(solvedHtml)
        }
        if (source.isNullOrBlank()) return@withContext null
        Pair(source, realUrl)
    }

    private suspend fun solveVoeAltcha(
        realUrl: String,
        html: String
    ): String? {
        val csrf = VOE_TOKEN.find(html)?.groupValues?.getOrNull(1) ?: return null
        val challengeRaw = VOE_CHALLENGE.find(html)?.groupValues?.getOrNull(1)?.replace("&amp;", "&") ?: return null
        val challengeUrl = runCatching { URI(realUrl).resolve(challengeRaw).toString() }.getOrDefault(challengeRaw)

        val challengeFetch = rawGet(
            challengeUrl,
            mapOf("User-Agent" to BROWSER_UA, "Referer" to realUrl, "Accept" to "*/*")
        ) ?: return null
        if (challengeFetch.first !in 200..299) return null

        val challengeJson = challengeFetch.third
        val root = runCatching { JSONObject(challengeJson) }.getOrNull() ?: return null
        val params = root.optJSONObject("parameters") ?: root

        val cost = params.optInt("cost", jsonInt(challengeJson, "cost") ?: -1)
        val keyLength = params.optInt("keyLength", jsonInt(challengeJson, "keyLength") ?: -1)
        val keyPrefix = params.optString("keyPrefix").ifBlank { jsonString(challengeJson, "keyPrefix") ?: "" }
        val nonce = params.optString("nonce").ifBlank { jsonString(challengeJson, "nonce") ?: "" }
        val salt = params.optString("salt").ifBlank { jsonString(challengeJson, "salt") ?: "" }

        if (cost <= 0 || keyLength <= 0 || keyPrefix.isBlank() || nonce.isBlank() || salt.isBlank()) return null

        val solved = withContext(Dispatchers.Default) {
            val saltBytes = hexToBytes(salt) ?: return@withContext null
            val nonceBytes = hexToBytes(nonce) ?: return@withContext null
            val mac = Mac.getInstance("HmacSHA256")
            var foundCounter = -1
            var foundKey = ""
            val powStart = System.nanoTime()
            val prefix = keyPrefix.lowercase()

            for (counter in 0 until 1_000_000) {
                if ((counter and 0xff) == 0 && System.nanoTime() - powStart > ALTCHA_TIMEOUT_NS) break

                val counterBytes = byteArrayOf(
                    ((counter ushr 24) and 0xff).toByte(),
                    ((counter ushr 16) and 0xff).toByte(),
                    ((counter ushr 8) and 0xff).toByte(),
                    (counter and 0xff).toByte()
                )
                val derived = pbkdf2Sha256(mac, nonceBytes + counterBytes, saltBytes, cost, keyLength)
                val hex = bytesToHex(derived)
                if (hex.startsWith(prefix)) {
                    foundCounter = counter
                    foundKey = hex
                    break
                }
            }
            val elapsedMs = maxOf(1L, (System.nanoTime() - powStart) / 1_000_000L)
            if (foundCounter >= 0) Triple(foundCounter, foundKey, elapsedMs) else null
        } ?: return null

        val altchaPayload =
            """{"challenge":$challengeJson,"solution":{"counter":${solved.first},"derivedKey":"${solved.second}","time":${solved.third}}}"""

        val payloadB64 = Base64.getEncoder().encodeToString(altchaPayload.toByteArray(Charsets.UTF_8))

        val origin = runCatching { URI(realUrl).let { "${it.scheme}://${it.authority}" } }.getOrDefault("https://voe.sx")
        val form = FormBody.Builder()
            .add("_token", csrf)
            .add("access", "0")
            .add("altcha", payloadB64)
            .build()

        return withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder()
                    .url(realUrl)
                    .header("User-Agent", BROWSER_UA)
                    .header("Referer", realUrl)
                    .header("Origin", origin)
                    .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                    .post(form)
                    .build()
                rawClient.newCall(req).execute().use { resp ->
                    if (resp.code !in 200..299) return@use null
                    resp.body.string()
                }
            }.getOrNull()
        }
    }

    private fun jsonString(json: String, key: String): String? =
        Regex("\"" + key + "\"\\s*:\\s*\"([^\"]+)\"").find(json)?.groupValues?.getOrNull(1)

    private fun jsonInt(json: String, key: String): Int? =
        Regex("\"" + key + "\"\\s*:\\s*(\\d+)").find(json)?.groupValues?.getOrNull(1)?.toIntOrNull()

    private fun decodeVoeConfig(encoded: String): String? {
        return try {
            var value = buildString {
                for (char in encoded) {
                    append(
                        when (char) {
                            in 'A'..'Z' -> ((char.code - 'A'.code + 13) % 26 + 'A'.code).toChar()
                            in 'a'..'z' -> ((char.code - 'a'.code + 13) % 26 + 'a'.code).toChar()
                            else -> char
                        }
                    )
                }
            }
            val separators = listOf("@$", "^^", "~@", "%?", "*~", "!!", "#&")
            for (separator in separators) {
                value = value.replace(separator, "_")
            }
            value = value.replace("_", "")
            var bytes = b64Dec(value)
            bytes = bytes.map { (it.toInt() - 3).toByte() }.toByteArray()
            bytes.reverse()
            val decoded = b64Dec(String(bytes, Charsets.UTF_8))
            String(decoded, Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun pbkdf2Sha256(
        mac: Mac,
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        keyLength: Int
    ): ByteArray {
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        val hashLength = mac.macLength
        val blockCount = (keyLength + hashLength - 1) / hashLength
        val output = ByteArray(blockCount * hashLength)

        for (block in 1..blockCount) {
            mac.update(salt)
            mac.update(
                byteArrayOf(
                    ((block ushr 24) and 0xff).toByte(),
                    ((block ushr 16) and 0xff).toByte(),
                    ((block ushr 8) and 0xff).toByte(),
                    (block and 0xff).toByte()
                )
            )
            var u = mac.doFinal()
            val t = u.copyOf()
            for (i in 1 until iterations) {
                u = mac.doFinal(u)
                for (j in t.indices) {
                    t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
                }
            }
            val offset = (block - 1) * hashLength
            System.arraycopy(t, 0, output, offset, minOf(hashLength, output.size - offset))
        }
        return output.copyOf(keyLength)
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            sb.append(HEX_CHARS[v ushr 4]).append(HEX_CHARS[v and 0x0f])
        }
        return sb.toString()
    }

    private fun hexToBytes(hex: String): ByteArray? {
        val clean = hex.trim()
        if (clean.length % 2 != 0) return null
        return try {
            ByteArray(clean.length / 2) { i ->
                ((clean[i * 2].digitToInt(16) shl 4) or clean[i * 2 + 1].digitToInt(16)).toByte()
            }
        } catch (_: Exception) {
            null
        }
    }

    // -----------------------
    // Filemoon / Byse — flujo completo verificado de punta a punta:
    // settings -> challenge -> attest (ECDSA P-256 + purpose watch) -> captcha (PoW ss)
    // -> captcha/verify -> playback POST -> AES-256-GCM decrypt -> master.m3u8 real.
    // -----------------------
    private val rawClient: OkHttpClient by lazy { buildRawClient() }
    private val byseClient: OkHttpClient by lazy { rawClient }

    private fun rawGet(url: String, hdrs: Map<String, String>): Triple<Int, String, String>? {
        return try {
            val rb = Request.Builder().url(url)
            hdrs.forEach { (k, v) -> rb.header(k, v) }
            rawClient.newCall(rb.build()).execute().use { resp ->
                Triple(resp.code, resp.request.url.toString(), resp.body.string())
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun buildRawClient(): OkHttpClient {
        return OkHttpClient.Builder()
            .cookieJar(MemoryCookieJar())
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private class MemoryCookieJar : CookieJar {
        private val store = HashMap<String, MutableList<Cookie>>()

        @Synchronized
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isEmpty()) return
            val list = store.getOrPut(url.host) { mutableListOf() }
            for (c in cookies) {
                list.removeAll { it.name == c.name && it.path == c.path }
                list.add(c)
            }
        }

        @Synchronized
        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            val out = ArrayList<Cookie>()
            val itAll = store.values.iterator()
            while (itAll.hasNext()) {
                val list = itAll.next()
                list.removeAll { it.expiresAt < now }
                if (list.isEmpty()) {
                    itAll.remove()
                    continue
                }
                for (c in list) {
                    if (c.matches(url) && out.none { o -> o.name == c.name && o.domain == c.domain }) {
                        out.add(c)
                    }
                }
            }
            return out
        }
    }

    private fun b64Dec(s: String): ByteArray {
        var n = s.trim().replace('-', '+').replace('_', '/')
        while (n.length % 4 != 0) n += "="
        return Base64.getDecoder().decode(n)
    }

    private fun b64u(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)

    private fun fixed32(v: BigInteger): ByteArray {
        val raw = v.toByteArray()
        val out = ByteArray(32)
        val start = if (raw.size > 32) raw.size - 32 else 0
        val len = raw.size - start
        System.arraycopy(raw, start, out, 32 - len, len)
        return out
    }

    private fun derToRaw(der: ByteArray): ByteArray {
        var off = 1
        var seqLen = der[off++].toInt() and 0xff
        if ((seqLen and 0x80) != 0) {
            val n = seqLen and 0x7f
            seqLen = 0
            for (i in 0 until n) seqLen = (seqLen shl 8) or (der[off++].toInt() and 0xff)
        }
        off++
        val rLen = der[off++].toInt() and 0xff
        val r = der.copyOfRange(off, off + rLen)
        off += rLen
        off++
        val sLen = der[off++].toInt() and 0xff
        val s = der.copyOfRange(off, off + sLen)
        val bos = ByteArrayOutputStream()
        bos.write(fixed32(BigInteger(1, r)), 0, 32)
        bos.write(fixed32(BigInteger(1, s)), 0, 32)
        return bos.toByteArray()
    }

    private fun ssHash(t: ByteArray, e: Int): IntArray {
        var o = 1779033703
        var n = 3144134277L.toInt()
        var r = 1013904242
        var s = 2773480762L.toInt()
        val fe = IntArray(512)
        for (a in 0 until e + 8) {
            if (a < e) {
                o += (t[a].toInt() and 0xff)
                o = (o shl 7) or (o ushr 25)
            }
            o += n
            s = s xor o
            s = (s shl 16) or (s ushr 16)
            r += s
            n = n xor r
            n = (n shl 12) or (n ushr 20)
            o += n
            s = s xor o
            s = (s shl 8) or (s ushr 24)
            r += s
            n = n xor r
            n = (n shl 7) or (n ushr 25)
        }
        for (a in 0 until 512) {
            o += n; s = s xor o; s = (s shl 16) or (s ushr 16)
            r += s; n = n xor r; n = (n shl 12) or (n ushr 20)
            o += n; s = s xor o; s = (s shl 8) or (s ushr 24)
            r += s; n = n xor r; n = (n shl 7) or (n ushr 25)
            fe[a] = o xor r
        }
        repeat(2) {
            for (l in 0 until 512) {
                var p = fe[l] + fe[fe[l] and 511]
                p = (p shl 13) or (p ushr 19)
                p = p xor ((fe[(l + 1) and 511].toLong() and 0xffffffffL) * 2654435761L).toInt()
                fe[l] = p
                o = o xor p
                o += n; s = s xor o; s = (s shl 16) or (s ushr 16)
                r += s; n = n xor r; n = (n shl 12) or (n ushr 20)
                o += n; s = s xor o; s = (s shl 8) or (s ushr 24)
                r += s; n = n xor r; n = (n shl 7) or (n ushr 25)
            }
        }
        val out = IntArray(8)
        for (a in 0 until 8) {
            o += n; s = s xor o; s = (s shl 16) or (s ushr 16)
            r += s; n = n xor r; n = (n shl 12) or (n ushr 20)
            o += n; s = s xor o; s = (s shl 8) or (s ushr 24)
            r += s; n = n xor r; n = (n shl 7) or (n ushr 25)
            var lv = o
            for (g in a * 64 until (a + 1) * 64) {
                val m = fe[g]
                lv += m
                lv = (lv shl 5) or (lv ushr 27)
                lv = lv xor ((m.toLong() and 0xffffffffL) * 2246822519L).toInt()
            }
            out[a] = lv xor r
        }
        return out
    }

    private fun leadingZeros(w: IntArray): Int {
        var c = 0
        for (x in w) {
            if (x == 0) c += 32 else return c + Integer.numberOfLeadingZeros(x)
        }
        return c
    }

    private fun solveSs(nonce: String, diff: Int, budgetMs: Long): String? {
        if (diff <= 0) return "0"
        val t0 = System.currentTimeMillis()
        val nb = (nonce + ":").toByteArray(StandardCharsets.UTF_8)
        var cnt = 0
        while (System.currentTimeMillis() - t0 < budgetMs && cnt < 5_000_000) {
            val cs = cnt.toString()
            val cb = cs.toByteArray(StandardCharsets.US_ASCII)
            val inp = nb + cb
            if (leadingZeros(ssHash(inp, inp.size)) >= diff) return cs
            cnt++
        }
        return null
    }

    private fun byseBaseHeaders(pageUrl: String?, parentHost: String, embedHdrs: Boolean): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        map["User-Agent"] = BYSE_UA
        map["Accept"] = "*/*"
        map["Accept-Language"] = "es-419,es;q=0.9"
        map["Sec-CH-UA"] = SEC_CH_UA
        map["Sec-CH-UA-Mobile"] = "?1"
        map["Sec-CH-UA-Platform"] = "\"Android\""
        map["Sec-Fetch-Dest"] = "empty"
        map["Sec-Fetch-Mode"] = "cors"
        map["Sec-Fetch-Site"] = "same-origin"
        if (!pageUrl.isNullOrBlank()) map["Referer"] = pageUrl
        if (embedHdrs && !pageUrl.isNullOrBlank()) {
            val u = URI(pageUrl)
            val embedOrigin = "${u.scheme}://${u.authority}"
            map["Origin"] = embedOrigin
            map["X-Embed-Origin"] = parentHost
            map["X-Embed-Referer"] = "https://$parentHost/"
            map["X-Embed-Parent"] = pageUrl
        }
        return map
    }

    private suspend fun byseHttp(request: Request): Triple<Int, String, String>? =
        withContext(Dispatchers.IO) {
            try {
                byseClient.newCall(request).execute().use { resp ->
                    val body = runCatching { resp.body.string() }.getOrDefault("")
                    Triple(resp.code, body, resp.request.url.toString())
                }
            } catch (_: Exception) {
                null
            }
        }

    private fun byseGet(url: String, hdrs: Map<String, String>): Request =
        Request.Builder().url(url).apply { hdrs.forEach { (k, v) -> header(k, v) } }.get().build()

    private fun bysePostJson(url: String, hdrs: Map<String, String>, json: JSONObject): Request =
        Request.Builder().url(url)
            .apply { hdrs.forEach { (k, v) -> header(k, v) } }
            .post(json.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

    private suspend fun resolveByse(
        job: SourceJob,
        subtitleCallback: (SubtitleFile) -> Unit
    ): List<ExtractorLink> {
        val embedUrl = listOf(job.url1, job.url2).firstOrNull { u ->
            u.startsWith("http") && !u.contains(".m3u8", true) && isByseHost(u)
        } ?: listOf(job.url1, job.url2).firstOrNull { it.startsWith("http") && !it.contains(".m3u8", true) }
        ?: ""

        val manual = if (embedUrl.isNotBlank()) {
            runCatching { byseFlow(embedUrl, job.label, job.quality, subtitleCallback) }.getOrDefault(emptyList())
        } else emptyList()

        if (manual.isNotEmpty()) return manual

        val fallbackUrls = listOf(job.url1, job.url2).filter { it.startsWith("http") }.distinct()
        for (cand in fallbackUrls) {
            val ext = loadWrappedExtractor(cand, "$mainUrl/", job.label, job.quality) { }
            if (ext.isNotEmpty()) return ext
        }
        return emptyList()
    }

    private fun isByseHost(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("filemoon") || u.contains("byse") || u.contains("/embed/")
    }

    private suspend fun byseFlow(
        embedUrl: String,
        label: String,
        fallbackQuality: Int,
        subtitleCallback: (SubtitleFile) -> Unit
    ): List<ExtractorLink> {
        val parentHost = runCatching {
            URI(mainUrl).host.orEmpty().removePrefix("www.").ifBlank { "pelisgo.online" }
        }.getOrDefault("pelisgo.online")

        // 1) Cargar embed y obtener URL final (con redirecciones) + cookies.
        val initReq = byseGet(embedUrl, byseBaseHeaders("https://$parentHost/", parentHost, false))
        val initRes = withContext(Dispatchers.IO) {
            try {
                byseClient.newCall(initReq).execute().use { resp ->
                    runCatching { resp.body.string() }
                    Pair(resp.code, resp.request.url.toString())
                }
            } catch (_: Exception) {
                null
            }
        } ?: return emptyList()

        var pageUrl = initRes.second
        var uri = URI(pageUrl)
        var code = Regex("""^/(?:e|d|embed|sovm9|boh)/([^/?#]+)""").find(uri.path.orEmpty())
            ?.groupValues?.getOrNull(1)

        // Si redirige a otra página intermedia, intentar seguir Location adicional
        if (initRes.first !in 200..299 || code.isNullOrBlank()) {
            val directCode = extractPathCode(embedUrl)
            if (!directCode.isNullOrBlank() && !uri.path.orEmpty().contains(directCode)) {
                val originGuess = "${uri.scheme}://${uri.authority}"
                pageUrl = "$originGuess/e/$directCode"
                uri = URI(pageUrl)
            }
            code = code ?: extractPathCode(embedUrl)
        }
        if (code.isNullOrBlank()) return emptyList()

        val origin = "${uri.scheme}://${uri.authority}"
        val prefix = "$origin/api/videos/$code/embed"
        val jsonMt = JSON_MEDIA_TYPE

        // 2) settings (deja cookies del embed en el jar)
        val settingsRes = byseHttp(byseGet("$prefix/settings", byseBaseHeaders(pageUrl, parentHost, true)))
        if (settingsRes == null || settingsRes.first != 200) return emptyList()

        // 3) challenge -> attest ECDSA
        var fp: JSONObject? = null
        run {
            val chHdrs = byseBaseHeaders(pageUrl, parentHost, false)
            val chReq = Request.Builder().url("$origin/api/videos/access/challenge")
                .apply { chHdrs.forEach { (k, v) -> header(k, v) } }
                .post(ByteArray(0).toRequestBody(null))
                .build()
            val chRes = byseHttp(chReq)
            if (chRes != null && chRes.first == 200) {
                val chJson = runCatching { JSONObject(chRes.second) }.getOrNull()
                val challengeId = chJson?.optString("challenge_id").orEmpty()
                val nonce = chJson?.optString("nonce").orEmpty()
                if (!challengeId.isNullOrBlank() && !nonce.isNullOrBlank()) {
                    try {
                        val gen = KeyPairGenerator.getInstance("EC")
                        gen.initialize(ECGenParameterSpec("secp256r1"))
                        val pair = gen.generateKeyPair()
                        val pub = pair.public as ECPublicKey
                        val signer = Signature.getInstance("SHA256withECDSA")
                        signer.initSign(pair.private)
                        signer.update(nonce.toByteArray(StandardCharsets.UTF_8))
                        val sigRaw = derToRaw(signer.sign())

                        val jwk = JSONObject()
                            .put("kty", "EC").put("crv", "P-256")
                            .put("x", b64u(fixed32(pub.w.affineX)))
                            .put("y", b64u(fixed32(pub.w.affineY)))
                            .put("ext", true)
                            .put("key_ops", JSONArray().put("verify"))

                        val env = JSONObject()
                            .put("wd", "false").put("gl", 0).put("pt", 25).put("pf", "Linux armv8l")
                            .put("ow", 412).put("oh", 915).put("av", true).put("sc", true)
                            .put("wk", JSONObject().put("ua", BYSE_UA).put("pf", "Linux armv8l"))

                        val brands = JSONArray()
                            .put(JSONObject().put("brand", "Chromium").put("version", "131.0.6778.135"))
                            .put(JSONObject().put("brand", "Google Chrome").put("version", "131.0.6778.135"))
                            .put(JSONObject().put("brand", "Not_A Brand").put("version", "24.0.0.0"))

                        val dummyH = b64u(
                            MessageDigest.getInstance("SHA-256").digest("real-device-salt".toByteArray())
                        )
                        val cl = JSONObject()
                            .put("user_agent", BYSE_UA)
                            .put("architecture", "arm").put("bitness", "64")
                            .put("platform", "Android").put("platform_version", "13.0.0")
                            .put("model", "SM-G991B").put("ua_full_version", "131.0.0.0")
                            .put("brand_full_versions", brands)
                            .put("pixel_ratio", 2.625).put("screen_width", 412).put("screen_height", 915).put("color_depth", 24)
                            .put("languages", JSONArray().put("es-419").put("es"))
                            .put("timezone", "America/Argentina/Buenos_Aires")
                            .put("hardware_concurrency", 8).put("device_memory", 8).put("touch_points", 5)
                            .put("webgl_vendor", "Google Inc. (Qualcomm)")
                            .put("webgl_renderer", "ANGLE (Qualcomm, Adreno (TM) 660, OpenGL ES 3.2)")
                            .put("canvas_hash", dummyH).put("audio_hash", dummyH)
                            .put("webgl_params_hash", dummyH).put("fonts_hash", dummyH).put("codecs_hash", dummyH)
                            .put("media_devices", "ai1ao1vi1")
                            .put("pointer_type", "coarse,fine,touch")
                            .put("extra", JSONObject().put("vendor", "Google Inc.").put("appVersion", BYSE_UA.substring(8)))
                            .put("environment", env)

                        val atBody = JSONObject()
                            .put("purpose", "watch")
                            .put("viewer_id", "").put("device_id", "")
                            .put("challenge_id", challengeId)
                            .put("nonce", nonce)
                            .put("signature", b64u(sigRaw))
                            .put("public_key", jwk)
                            .put("client", cl)
                            .put("storage", JSONObject())
                            .put("attributes", JSONObject().put("entropy", "high"))

                        val atHdrs = chHdrs + mapOf("Content-Type" to "application/json")
                        val atRes = byseHttp(bysePostJson("$origin/api/videos/access/attest", atHdrs, atBody))
                        if (atRes != null && atRes.first == 200) {
                            val aj = JSONObject(atRes.second)
                            val tok = aj.optString("token")
                            if (tok.isNotBlank()) {
                                val built = JSONObject()
                                    .put("token", tok)
                                    .put("viewer_id", aj.optString("viewer_id", ""))
                                    .put("device_id", aj.optString("device_id", ""))
                                if (aj.has("confidence")) built.put("confidence", aj.opt("confidence"))
                                fp = built
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        }

        // 4) captcha PoW ss
        var captchaToken = ""
        val fpObj = fp ?: JSONObject()
        val capRes = byseHttp(bysePostJson("$prefix/captcha", byseBaseHeaders(pageUrl, parentHost, true) + mapOf("Content-Type" to "application/json"), JSONObject().put("fingerprint", fpObj)))
        if (capRes != null && capRes.first == 200) {
            val cj = runCatching { JSONObject(capRes.second) }.getOrNull()
            if (cj != null && !cj.optBoolean("picture", false) && cj.optString("type") != "image") {
                val nonce = cj.optString("pow_nonce")
                val diff = cj.optInt("pow_difficulty", 12)
                val powToken = cj.optString("pow_token")
                if (nonce.isNotBlank() && powToken.isNotBlank()) {
                    val sol = withContext(Dispatchers.Default) { solveSs(nonce, diff, 15_000L) }
                    if (sol != null) {
                        val vb = JSONObject()
                            .put("pow_token", powToken)
                            .put("solution", sol)
                            .put("fingerprint", fpObj)
                        val vr = byseHttp(
                            bysePostJson(
                                "$prefix/captcha/verify",
                                byseBaseHeaders(pageUrl, parentHost, true) + mapOf("Content-Type" to "application/json"),
                                vb
                            )
                        )
                        if (vr != null && vr.first == 200) {
                            val vj = runCatching { JSONObject(vr.second) }.getOrNull()
                            if (vj?.optString("status") == "ok") {
                                captchaToken = vj.optString("token")
                            }
                        }
                    }
                }
            }
        }

        // 5) playback POST con fingerprint y captcha token
        val pbHeaders = LinkedHashMap(byseBaseHeaders(pageUrl, parentHost, true) + mapOf("Content-Type" to "application/json"))
        if (captchaToken.isNotBlank()) pbHeaders["X-Captcha-Token"] = captchaToken
        val pbRes = byseHttp(
            bysePostJson("$prefix/playback", pbHeaders, JSONObject().put("fingerprint", fpObj))
        ) ?: return emptyList()
        if (pbRes.first != 200) return emptyList()

        val pj = runCatching { JSONObject(pbRes.second) }.getOrNull() ?: return emptyList()
        var sources: JSONArray? = pj.optJSONArray("sources")
        var subtitles: JSONArray? = pj.optJSONArray("subtitles")

        if ((sources == null || sources.length() == 0) && pj.optJSONObject("playback") != null) {
            val enc = pj.getJSONObject("playback")
            val kpArr = enc.optJSONArray("key_parts") ?: JSONArray()
            val allKeys = ArrayList<String>()
            for (i in 0 until kpArr.length()) {
                val s = kpArr.optString(i)
                if (s.isNotBlank()) allKeys.add(s)
            }
            val len = allKeys.size
            val ver = enc.optString("version").trim()
            val cands = ArrayList<List<String>>()
            if (ver.matches(Regex("\\d+"))) {
                val v = ver.toIntOrNull() ?: 0
                val a = v
                val b = 31 - v
                if (a >= 1 && b >= 1 && a <= len && b <= len) cands.add(listOf(allKeys[a - 1], allKeys[b - 1]))
                if (v >= 1 && v <= len) cands.add(listOf(allKeys[v - 1], allKeys[len - v]))
            }
            if (len > 0) cands.add(allKeys)
            val ivB = b64Dec(enc.optString("iv"))
            val payloadB = b64Dec(enc.optString("payload"))

            for (cand in cands) {
                try {
                    val kb = ByteArrayOutputStream()
                    for (part in cand) kb.write(b64Dec(part))
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(kb.toByteArray(), "AES"), GCMParameterSpec(128, ivB))
                    val dec = cipher.doFinal(payloadB)
                    val dj = JSONObject(String(dec, StandardCharsets.UTF_8))
                    val sArr = dj.optJSONArray("sources")
                    if (sArr != null && sArr.length() > 0) {
                        sources = sArr
                        if (subtitles == null) subtitles = dj.optJSONArray("subtitles")
                        break
                    }
                } catch (_: Exception) {
                }
            }
        }

        if (subtitles != null) {
            for (i in 0 until subtitles.length()) {
                val so = subtitles.optJSONObject(i) ?: continue
                val su = so.optString("url").ifBlank { so.optString("file") }
                val sl = so.optString("label").ifBlank { so.optString("lang").ifBlank { "Español" } }
                if (su.startsWith("http")) {
                    runCatching { subtitleCallback(newSubtitleFile(sl, su)) }
                }
            }
        }

        val arr = sources ?: return emptyList()
        val streamHeaders = mapOf(
            "User-Agent" to BYSE_UA,
            "Referer" to pageUrl,
            "Origin" to origin,
            "Accept" to "*/*"
        )
        val out = ArrayList<ExtractorLink>()
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val rawU = s.optString("url").ifBlank { s.optString("backup_url") }
            if (rawU.isBlank()) continue
            val fullU = runCatching { URI(origin).resolve(rawU).toString() }.getOrDefault(rawU)
            if (!fullU.startsWith("http") || !seen.add(fullU)) continue
            val isM3u8 = fullU.contains(".m3u8", true) || s.optString("type").contains("hls", true)
            val qLabel = s.optString("label").ifBlank { s.optString("quality") }
            val qNum = getQualityFromName(qLabel).let {
                if (it > 0) it else fallbackQuality
            }
            val linkLabel = if (i == 0) label else "$label · $qLabel"
            if (isM3u8) {
                out.add(makeM3u8(linkLabel, fullU, pageUrl, qNum, streamHeaders))
            } else {
                out.add(
                    newExtractorLink(source = linkLabel, name = linkLabel, url = fullU, type = ExtractorLinkType.VIDEO) {
                        referer = pageUrl
                        quality = qNum
                        headers = streamHeaders
                    }
                )
            }
        }
        return out.sortedByDescending { it.type == ExtractorLinkType.M3U8 }.take(1)
    }

    // -----------------------
    // PeeStream — ECDH P-256 + HKDF + AES-GCM (clave) y AES-128-CBC (segmentos) servido
    // como HLS estándar a través de un mini-servidor local en 127.0.0.1.
    // -----------------------
    private suspend fun resolvePeeStream(job: SourceJob): List<ExtractorLink> {
        val pageInput = listOf(job.url1, job.url2).firstOrNull {
            it.startsWith("http") && (it.contains("peeplayer") || it.contains("peestream") || it.contains("/e/"))
        } ?: job.url1
        if (pageInput.isBlank()) return emptyList()

        val localUrl = fetchPeeLocalUrl(pageInput) ?: return emptyList()
        return listOf(
            makeM3u8(
                label = job.label,
                url = localUrl,
                referer = pageInput,
                quality = job.quality,
                streamHeaders = mapOf("User-Agent" to DESKTOP_UA, "Accept" to "*/*")
            )
        )
    }

    private suspend fun fetchPeeLocalUrl(inputUrl: String): String? = withContext(Dispatchers.IO) {
        try {
            val initReq = Request.Builder().url(inputUrl)
                .header("User-Agent", DESKTOP_UA)
                .header("Referer", "$mainUrl/")
                .header("Accept", "text/html,*/*")
                .build()
            val (code, html, pageUrl) = byseClient.newCall(initReq).execute().use { resp ->
                Triple(resp.code, resp.body.string(), resp.request.url.toString())
            }
            if (code != 200 || html.isBlank()) return@withContext null

            val pageUri = URI(pageUrl)
            val origin = "${pageUri.scheme}://${pageUri.authority}"
            val strimBase = Regex("""var STRIM_BASE\s*=\s*"([^"]+)"""").find(html)?.groupValues?.getOrNull(1) ?: origin
            val msgId = Regex("""var MSG_ID\s*=\s*(\d+)""").find(html)?.groupValues?.getOrNull(1) ?: return@withContext null
            var kart = Regex("""var KART\s*=\s*"([^"]+)"""").find(html)?.groupValues?.getOrNull(1) ?: return@withContext null
            val dursRaw = Regex("""var VID_DURS\s*=\s*(\[.*?\])\s*;""", RegexOption.DOT_MATCHES_ALL).find(html)
                ?.groupValues?.getOrNull(1) ?: return@withContext null
            val arr = JSONArray(dursRaw)
            val durs = ArrayList<Double>(arr.length())
            for (i in 0 until arr.length()) durs.add(arr.optDouble(i, 6.0))
            if (durs.isEmpty()) return@withContext null
            val vidTd = Regex("""var VID_TD\s*=\s*(\d+)""").find(html)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: (durs.maxOrNull() ?: 6.0).toInt()

            val bases = LinkedHashSet<String>()
            bases.add("$origin/b/$msgId")
            bases.add("$strimBase/b/$msgId")

            // Renovar KART si está por expirar (igual que __PPK en el player)
            kart = renewKartIfNeeded(kart, msgId, origin, pageUrl)

            val key = unwrapPeeKey(kart, msgId, origin, pageUrl) ?: return@withContext null
            PeeLocalServer.publish(
                PeeSession(
                    key = key,
                    pageUrl = pageUrl,
                    origin = origin,
                    bases = bases.toList(),
                    durs = durs,
                    targetDuration = vidTd,
                    createdAt = System.currentTimeMillis()
                )
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun renewKartIfNeeded(kart: String, msgId: String, origin: String, pageUrl: String): String {
        val parts = kart.split(".")
        val ts = parts.getOrNull(1)?.toLongOrNull() ?: 0L
        if (ts * 1000L > System.currentTimeMillis() + 30_000L && parts.size == 5) return kart
        return renewKart(kart, msgId, origin, pageUrl) ?: kart
    }

    private fun renewKart(kart: String, msgId: String, origin: String, pageUrl: String): String? {
        val body = JSONObject().put("m", msgId.toLong()).put("k", kart).put("o", 1).toString()
        val hosts = listOf("https://peestream.com", origin).distinct()
        for (host in hosts) {
            try {
                val req = Request.Builder().url("$host/kx")
                    .header("User-Agent", DESKTOP_UA)
                    .header("Content-Type", "text/plain")
                    .header("Origin", origin)
                    .header("Referer", pageUrl)
                    .header("Accept", "*/*")
                    .post(body.toRequestBody(TEXT_PLAIN_MEDIA))
                    .build()
                byseClient.newCall(req).execute().use { resp ->
                    if (resp.code == 200) {
                        val j = JSONObject(resp.body.string())
                        val nk = j.optString("k")
                        if (nk.split(".").size == 5) return nk
                    }
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun unwrapPeeKey(kartIn: String, msgId: String, origin: String, pageUrl: String): ByteArray? {
        var kart = kartIn
        val info = "pp-kx-v1|$msgId".toByteArray(StandardCharsets.UTF_8)
        val msgNum: Any = msgId.toLong()

        val g = KeyPairGenerator.getInstance("EC")
        g.initialize(ECGenParameterSpec("secp256r1"))
        val kp = g.generateKeyPair()
        val pub = kp.public as ECPublicKey
        val pubRaw = ByteArray(65)
        pubRaw[0] = 4
        System.arraycopy(fixed32(pub.w.affineX), 0, pubRaw, 1, 32)
        System.arraycopy(fixed32(pub.w.affineY), 0, pubRaw, 33, 32)
        val pubB64 = Base64.getEncoder().encodeToString(pubRaw)

        val body = JSONObject()
            .put("m", msgNum)
            .put("k", kart)
            .put("p", pubB64)
            .toString()

        for (round in 0 until 2) {
            var saw403 = false
            val nonceHex = kart.split(".").getOrNull(2).orEmpty()
            val salt = hexToBytes(nonceHex) ?: ByteArray(16)
            for (host in listOf("https://peestream.com", origin).distinct()) {
                try {
                    val req = Request.Builder().url("$host/kx")
                        .header("User-Agent", DESKTOP_UA)
                        .header("Content-Type", "text/plain")
                        .header("Origin", origin)
                        .header("Referer", pageUrl)
                        .header("Accept", "*/*")
                        .header("Sec-Fetch-Dest", "empty")
                        .header("Sec-Fetch-Mode", "cors")
                        .post(body.toRequestBody(TEXT_PLAIN_MEDIA))
                        .build()
                    byseClient.newCall(req).execute().use { resp ->
                        val text = resp.body.string()
                        if (resp.code == 200) {
                            val j = JSONObject(text)
                            val sBytes = b64Dec(j.optString("s"))
                            if (sBytes.size < 65) continue
                            val sx = BigInteger(1, sBytes.copyOfRange(1, 33))
                            val sy = BigInteger(1, sBytes.copyOfRange(33, 65))
                            val params = pub.params
                            val srvPub = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(sx, sy), params))
                            val ka = KeyAgreement.getInstance("ECDH")
                            ka.init(kp.private)
                            ka.doPhase(srvPub, true)
                            val bits = ka.generateSecret()
                            val omot = hkdfSha256(bits, salt, info, 32)
                            val cg = Cipher.getInstance("AES/GCM/NoPadding")
                            cg.init(Cipher.DECRYPT_MODE, SecretKeySpec(omot, "AES"), GCMParameterSpec(128, b64Dec(j.optString("i"))))
                            cg.updateAAD(info)
                            val key = cg.doFinal(b64Dec(j.optString("c")))
                            if (key.size == 16) return key
                        } else if (resp.code == 403) {
                            saw403 = true
                        }
                    }
                } catch (_: Exception) {
                }
            }
            if (saw403 && round == 0) {
                val nk = renewKart(kart, msgId, origin, pageUrl)
                if (nk != null) kart = nk
            }
        }
        return null
    }

    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, len: Int): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = m.doFinal(ikm)
        m.init(SecretKeySpec(prk, "HmacSHA256"))
        var t = ByteArray(0)
        var out = ByteArray(0)
        var c = 1
        while (out.size < len) {
            m.update(t); m.update(info); m.update(c.toByte())
            t = m.doFinal()
            val b = ByteArrayOutputStream()
            b.write(out); b.write(t)
            out = b.toByteArray()
            c++
        }
        return out.copyOf(len)
    }

    private class PeeSession(
        val key: ByteArray,
        val pageUrl: String,
        val origin: String,
        val bases: List<String>,
        val durs: List<Double>,
        val targetDuration: Int,
        val createdAt: Long
    ) {
        private val cache = object : LinkedHashMap<Int, ByteArray>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ByteArray>?): Boolean = size > 24
        }

        fun playlist(): String {
            val td = maxOf(targetDuration, (durs.maxOrNull() ?: 6.0).toInt(), 1)
            val sb = StringBuilder()
            sb.append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:").append(td)
                .append("\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:VOD\n")
            for (i in durs.indices) {
                sb.append("#EXTINF:").append(String.format(Locale.US, "%.3f", durs[i])).append(",\nseg").append(i).append(".ts\n")
            }
            sb.append("#EXT-X-ENDLIST\n")
            return sb.toString()
        }

        fun segment(i: Int, client: OkHttpClient): ByteArray? {
            synchronized(cache) {
                cache[i]?.let { return it }
            }
            val pad = String.format(Locale.US, "%05d", i)
            for (attempt in 0 until 3) {
                for (base in bases) {
                    try {
                        val req = Request.Builder().url("$base/seg$pad.ts")
                            .header("User-Agent", DESKTOP_UA)
                            .header("Referer", pageUrl)
                            .header("Origin", origin)
                            .header("Accept", "*/*")
                            .build()
                        client.newCall(req).execute().use { resp ->
                            if (resp.code == 200) {
                                val ct = resp.body.bytes()
                                if (ct.isNotEmpty() && ct.size % 16 == 0) {
                                    val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
                                    c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ivFor(i)))
                                    val pt = c.doFinal(ct)
                                    if (pt.isNotEmpty() && (pt[0].toInt() and 0xff) == 0x47) {
                                        synchronized(cache) { cache[i] = pt }
                                        return pt
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
                try { Thread.sleep(200L * (attempt + 1)) } catch (_: InterruptedException) { return null }
            }
            return null
        }
    }

    private object PeeLocalServer {
        private var socket: ServerSocket? = null
        private val sessions = ConcurrentHashMap<String, PeeSession>()
        private val byseClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .callTimeout(25, TimeUnit.SECONDS)
                .followRedirects(true)
                .build()
        }

        // Exponer cliente para que PeeSession pueda usarlo
        fun client(): OkHttpClient = byseClient

        private val workers = Executors.newFixedThreadPool(10) { r ->
            Thread(r).apply { isDaemon = true; name = "PelisGo-PeeServer" }
        }

        @Synchronized
        private fun ensureStarted(): ServerSocket? {
            socket?.let { if (!it.isClosed) return it }
            return try {
                val created = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
                socket = created
                Thread {
                    while (!created.isClosed) {
                        try {
                            val client = created.accept()
                            workers.execute { serve(client) }
                        } catch (_: Exception) {
                            if (created.isClosed) break
                        }
                    }
                }.apply { isDaemon = true; name = "PelisGo-PeeAccept" }.start()
                created
            } catch (_: Exception) {
                null
            }
        }

        fun publish(session: PeeSession): String? {
            val srv = ensureStarted() ?: return null
            if (sessions.size > 8) {
                val cutoff = System.currentTimeMillis() - 2 * 60 * 60 * 1000L
                sessions.entries.removeIf { it.value.createdAt < cutoff }
            }
            val token = UUID.randomUUID().toString().replace("-", "")
            sessions[token] = session
            return "http://127.0.0.1:${srv.localPort}/pee/$token/playlist.m3u8"
        }

        private fun serve(client: Socket) {
            try {
                client.soTimeout = 20_000
                client.tcpNoDelay = true
                val reader = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val requestLine = reader.readLine() ?: return
                var rangeHeader: String? = null
                var line = reader.readLine()
                while (line != null && line.isNotEmpty()) {
                    if (line.startsWith("Range:", ignoreCase = true)) rangeHeader = line.substring(6).trim()
                    line = reader.readLine()
                }
                val parts = requestLine.split(" ")
                val method = parts.getOrNull(0) ?: "GET"
                val path = (parts.getOrNull(1) ?: "/").substringBefore("?")
                val segs = path.trim('/').split("/")
                val out = client.getOutputStream()

                if (segs.size != 3 || segs[0] != "pee") {
                    writeEmpty(out, 404, "Not Found")
                    return
                }
                val session = sessions[segs[1]]
                if (session == null) {
                    writeEmpty(out, 404, "Not Found")
                    return
                }

                when {
                    segs[2].endsWith(".m3u8") -> {
                        val body = session.playlist().toByteArray(StandardCharsets.UTF_8)
                        writeBytes(out, 200, "application/vnd.apple.mpegurl; charset=utf-8", body, method != "HEAD")
                    }
                    segs[2].startsWith("seg") && segs[2].endsWith(".ts") -> {
                        val idx = segs[2].removePrefix("seg").removeSuffix(".ts").toIntOrNull()
                        val data = if (idx != null && idx >= 0 && idx < session.durs.size) session.segment(idx, PeeLocalServer.client()) else null
                        if (data == null) {
                            writeEmpty(out, 502, "Bad Gateway")
                        } else {
                            // Soportar peticiones Range del reproductor
                            var start = 0
                            var end = data.size - 1
                            var status = 200
                            var extra = ""
                            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                                val spec = rangeHeader.removePrefix("bytes=").split(",")[0].split("-")
                                val rs = spec.getOrNull(0)?.trim()?.toIntOrNull()
                                val re = spec.getOrNull(1)?.trim()?.toIntOrNull()
                                if (rs != null && rs in data.indices) {
                                    start = rs
                                    end = minOf(re ?: (data.size - 1), data.size - 1)
                                    if (end >= start) {
                                        status = 206
                                        extra = "Content-Range: bytes $start-$end/${data.size}\r\n"
                                    } else {
                                        start = 0; end = data.size - 1
                                    }
                                }
                            }
                            val slice = if (start == 0 && end == data.size - 1) data else data.copyOfRange(start, end + 1)
                            val hdr = "HTTP/1.1 $status ${if (status == 206) "Partial Content" else "OK"}\r\n" +
                                "Content-Type: video/mp2t\r\n" +
                                "Content-Length: ${slice.size}\r\n" +
                                "Accept-Ranges: bytes\r\n" +
                                extra +
                                "Access-Control-Allow-Origin: *\r\n" +
                                "Connection: close\r\n\r\n"
                            out.write(hdr.toByteArray(StandardCharsets.ISO_8859_1))
                            if (method != "HEAD") out.write(slice)
                            out.flush()
                        }
                    }
                    else -> writeEmpty(out, 404, "Not Found")
                }
            } catch (_: Exception) {
                // El reproductor cortó la conexión (seek/abort): normal
            } finally {
                try { client.close() } catch (_: Exception) {}
            }
        }

        private fun writeEmpty(out: java.io.OutputStream, status: Int, text: String) {
            out.write("HTTP/1.1 $status $text\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
            out.flush()
        }

        private fun writeBytes(out: java.io.OutputStream, status: Int, mime: String, body: ByteArray, includeBody: Boolean) {
            val hdr = "HTTP/1.1 $status OK\r\nContent-Type: $mime\r\nContent-Length: ${body.size}\r\n" +
                "Access-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
            out.write(hdr.toByteArray(StandardCharsets.ISO_8859_1))
            if (includeBody) out.write(body)
            out.flush()
        }
    }

    // -----------------------
    // Generic (Doo / playmogo y otros) — solo loadExtractor válido, sin links HTML falsos
    // -----------------------
    private suspend fun resolveGeneric(
        job: SourceJob,
        pageReferer: String,
        subtitleCallback: (SubtitleFile) -> Unit
    ): List<ExtractorLink> {
        val candidates = listOf(job.url1, job.url2).filter { it.startsWith("http") }.distinct()
        for (cand in candidates) {
            if (cand.contains(".m3u8", true) && !isLuluHost(cand)) {
                return listOf(
                    makeM3u8(
                        label = job.label,
                        url = cand,
                        referer = pageReferer,
                        quality = job.quality,
                        streamHeaders = mapOf("User-Agent" to DESKTOP_UA, "Referer" to pageReferer, "Accept" to "*/*")
                    )
                )
            }
        }

        for (cand in candidates) {
            val collected = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
            runCatching {
                loadExtractor(
                    url = cand,
                    referer = pageReferer,
                    subtitleCallback = subtitleCallback,
                    callback = { link -> collected.add(link) }
                )
            }
            val snapshot = synchronized(collected) { collected.toList() }
            val picked = bestExtractorLinks(snapshot)
            if (picked.isNotEmpty()) {
                return listOf(wrapExtractorLink(picked.first(), job.label, job.quality))
            }
        }
        return emptyList()
    }

    private val JSON_MEDIA_TYPE = "application/json".toMediaType()
    private val TEXT_PLAIN_MEDIA = "text/plain".toMediaType()
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}
