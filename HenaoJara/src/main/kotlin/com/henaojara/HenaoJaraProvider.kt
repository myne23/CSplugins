package com.henaojara

import android.util.Log
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDubStatus
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.JsonAsString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/* ====================================================================
 * HenaoJara (ww1.henaojara.net) - catálogo + reproducción
 *
 * El catálogo es HTML normal. Cada ficha trae la lista de episodios en
 * `var eps = [[numero, tieneImagen, codigo], ...]` y la página de cada
 * episodio genera las opciones de reproducción con una petición POST a
 * /hj. Esa respuesta trae las URLs de los servidores en hexadecimal
 * dentro del atributo `encrypt` de cada <li>.
 *
 * Los servidores se resuelven en paralelo: FileLions/VidHide a mano
 * (para elegir el hls4 que funciona), Byse con su flujo de
 * challenge/attest/PoW/AES-GCM, y el resto con los extractores de
 * CloudStream y un respaldo manual de .m3u8.
 * ==================================================================== */

private const val DEBUG = true
private const val TAG = "HenaoJara"

private const val WEB = "https://ww1.henaojara.net"
private const val UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

/**
 * Tope de seguridad: el sitio suele listar entre 6 y 10 servidores. Se
 * emiten todos los que respondan, no solo los primeros.
 */
private const val MAX_LINKS = 20

/** Tiempo máximo aproximado resolviendo enlaces (ms). */
private const val LINKS_BUDGET_MS = 45_000L

/** Tiempo máximo para resolver un servidor normal y uno de Byse (ms). */
private const val SERVER_TIMEOUT_MS = 18_000L
private const val BYSE_TIMEOUT_MS = 30_000L

private val HEADERS = mapOf(
    "User-Agent" to UA,
    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
    "Accept-Language" to "es-ES,es;q=0.9,en;q=0.8"
)

/** Servidores que se intentan primero (los más estables en la app). */
private val PRIORITY_HOSTS = listOf(
    "byse", "filelions", "vidhide", "streamwish", "uqload", "mxdrop",
    "mixdrop", "voe.sx", "hgcloud", "streamtape", "mp4upload",
    "dooodster", "doodstream"
)

/** Hosts que la app no sabe resolver o que no aportan nada. */
private val IGNORED_HOSTS = listOf("savefiles", "luluvdo", "lulustream")

/** Hosts donde vale la pena buscar un .m3u8 a mano. */
private val MANUAL_HOSTS = listOf(
    "uqload", "filelions", "vidhide", "streamwish", "hgcloud", "voe"
)

/** Familia Byse (bysekoze y mirrors). */
private val BYSE_EMBED = Regex(
    """^https?://(?:www\.)?byse[a-z0-9-]*\.[a-z]+/(.*)$""",
    RegexOption.IGNORE_CASE
)

private val BYSE_UA =
    "Mozilla/5.0 (Linux; Android 6.0.1; SM-G5510 Build/MMB29M) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/59.0.3071.125 Mobile Safari/537.36 SamsungBrowser/7.2"

/** Resoluciones declaradas en un máster HLS (`RESOLUTION=1920x1080`). */
private val RESOLUTION_REGEX = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE)

/** Límites globales para no saturar el teléfono al abrir muchas fuentes. */
private val SERVER_GATE = Semaphore(6)
private val BYSE_GATE = Semaphore(1)

private fun log(msg: () -> String) {
    if (DEBUG) Log.d(TAG, msg())
}

private fun short(value: String, max: Int = 160): String =
    if (value.length <= max) value else value.take(max) + "…"

private fun hostOf(url: String): String = try {
    java.net.URI(url.trim()).host ?: url.substringAfter("://").substringBefore('/')
} catch (e: Exception) {
    url.substringAfter("://").substringBefore('/')
}

private fun qualityLabelOf(quality: Int): String = when {
    quality >= 2160 -> "2160p"
    quality >= 1440 -> "1440p"
    quality >= 1080 -> "1080p"
    quality >= 720 -> "720p"
    quality >= 480 -> "480p"
    quality >= 360 -> "360p"
    else -> "Auto"
}

/**
 * Lee las resoluciones reales de un máster HLS. Algunos servidores (Byse)
 * declaran 1080p en sus datos pero sirven un máster de 720p; así la app
 * muestra la calidad que de verdad se reproduce.
 */
private suspend fun manifestHeights(
    url: String,
    headers: Map<String, String>
): List<Int> = try {
    RESOLUTION_REGEX.findAll(app.get(url, headers = headers, timeout = 6).text)
        .mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }
        .toList()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    emptyList()
}

/** Convierte una URL relativa de HenaoJara (`./anime/x`) en absoluta. */
private fun absHref(raw: String): String {
    val href = raw.trim().substringBefore('#')
    if (href.isEmpty()) return href
    return when {
        href.startsWith("http") -> href
        href.startsWith("//") -> "https:$href"
        href.startsWith("/") -> WEB + href
        href.startsWith("./") -> "$WEB/${href.removePrefix("./")}"
        href.startsWith("?") -> "$WEB/animes$href"
        else -> "$WEB/$href"
    }
}

private fun absolute(raw: String?): String? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty() || value.startsWith("data:")) return null
    return when {
        value.startsWith("http") -> value
        value.startsWith("//") -> "https:$value"
        value.startsWith("/") -> WEB + value
        value.startsWith("./") -> "$WEB/${value.removePrefix("./")}"
        else -> "$WEB/$value"
    }
}

/** Lee la URL de una imagen teniendo en cuenta la carga diferida (lazy). */
private fun imageUrl(el: Element?): String? {
    if (el == null) return null
    for (attr in listOf("data-src", "data-lazy-src", "data-original", "src")) {
        val raw = el.attr(attr).trim()
        if (raw.isEmpty() || raw.startsWith("data:")) continue
        if (raw.contains("cdn/img/anime.png") || raw.contains("cdn/img/episode.png")) continue
        return absolute(raw)
    }
    return null
}

/** true para las fichas de audio latino o castellano. */
private fun isDubTitle(vararg values: String): Boolean = values.any { value ->
    value.contains("latino", true) || value.contains("castellano", true) ||
        value.contains("español", true) || value.contains("espanol", true)
}

private fun tvType(raw: String): TvType = when {
    raw.contains("pel", true) || raw.contains("movie", true) -> TvType.AnimeMovie
    raw.contains("ova", true) -> TvType.OVA
    else -> TvType.Anime
}

/**
 * Convierte una URL de episodio (`/ver/slug-12`, `/ver/slug-12-cod` o
 * `/ver/slug-2-1` donde la ficha termina en número) en `/anime/slug`.
 * Cuando se conoce el número de episodio se quita ese sufijo exacto.
 */
private fun seriesUrlFromWatch(url: String, episode: String? = null): String {
    var path = url.substringAfter("/ver/", "").substringBefore('?').substringBefore('#')
        .trimEnd('/')
    if (path.isEmpty()) return url

    // El sufijo "cod" del sitio no es un número (latino, castellano, etc.).
    path = path.replace(Regex("""-[A-Za-z]+$"""), "")

    val exact = episode?.trim()?.takeIf { it.isNotEmpty() }?.let { "-$it" }
    if (exact != null && path.endsWith(exact)) {
        path = path.dropLast(exact.length)
    } else {
        path = path.replace(Regex("""-\d+(?:\.\d+)?$"""), "")
    }

    return "$WEB/anime/$path"
}

/**
 * Extrae el primer array JSON que aparece después de [key]. Se recorre el
 * texto contando corchetes y respetando las cadenas, para no cortar el JSON
 * en un "]" que esté dentro de una sinopsis.
 */
private fun extractJsonArray(html: String, vararg keys: String): String? {
    for (key in keys) {
        val keyIndex = html.indexOf(key)
        if (keyIndex < 0) continue
        val start = html.indexOf('[', keyIndex + key.length)
        if (start < 0) continue
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until html.length) {
            val c = html[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else when (c) {
                    '\\' -> escaped = true
                    '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) return html.substring(start, i + 1)
                    }
                }
            }
        }
    }
    return null
}

/** Decodifica el atributo encrypt del listado de servidores. */
private fun hexToAscii(hex: String): String? {
    val clean = hex.trim()
    if (clean.length < 2 || clean.length % 2 != 0) return null
    if (clean.any { it !in '0'..'9' && it.lowercaseChar() !in 'a'..'f' }) return null
    return try {
        val bytes = ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        String(bytes, Charsets.UTF_8)
    } catch (e: Exception) {
        null
    }
}

// --------------------------------------------------------------------
// Modelos internos
// --------------------------------------------------------------------

private data class HenaoEpisode(
    val number: String,
    val numberInt: Int?,
    val cod: String
) {
    val codPart: String get() = if (cod.isBlank()) "" else "-$cod"
}

private data class ServerCandidate(
    val name: String,
    val url: String,
    val embed: String
)

private data class ServerResult(
    val service: String,
    val link: ExtractorLink
)

private data class ManualLink(
    val url: String,
    val referer: String
)

class HenaoJaraProvider : MainAPI() {

    override var mainUrl = WEB
    override var name = "HenaoJara"
    override var lang = "es"

    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA
    )

    override val hasMainPage = true
    override val hasQuickSearch = true

    override val mainPage = mainPageOf(
        "inicio" to "Inicio",
        "animes" to "Animes",
        "peliculas" to "Películas",
        "latino" to "Anime latino",
        "castellano" to "Anime castellano"
    )

    /* ------------------------------------------------------------
     * HTTP
     * ------------------------------------------------------------ */

    private suspend fun getDoc(url: String, referer: String? = null): Document? {
        return try {
            val headers = if (referer == null) HEADERS else HEADERS + mapOf("Referer" to referer)
            val response = app.get(url, headers = headers, timeout = 30L)
            if (response.code !in 200..299) {
                log { "GET | HTTP ${response.code} (se procesa igual) | ${short(url)}" }
            }
            response.document
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log { "GET ERROR | ${e.javaClass.simpleName}: ${e.message} | ${short(url)}" }
            null
        }
    }

    /* ------------------------------------------------------------
     * Home
     * ------------------------------------------------------------ */

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        if (request.data == "inicio") {
            if (page > 1) {
                return newHomePageResponse(request.name, emptyList(), hasNext = false)
            }
            return homePage()
        }
        return catalogPage(page, request)
    }

    private suspend fun homePage(): HomePageResponse {
        val doc = getDoc("$WEB/")
        if (doc == null) {
            log { "HOME FAIL | no se pudo leer la portada" }
            return newHomePageResponse(emptyList(), hasNext = false)
        }

        val sections = ArrayList<HomePageList>()

        // El primer bloque .ul.hm son los episodios recientes; el segundo
        // son noticias de Somos Kudasai (enlaces externos, se descartan).
        val latestSection = doc.select("div.ul.hm").firstOrNull()
        val latest = latestSection?.select("article.li")
            ?.mapNotNull { latestCard(it) }
            .orEmpty()
        log { "HOME | ultimos episodios=${latest.size}" }
        if (latest.isNotEmpty()) {
            sections.add(HomePageList("Últimos episodios", latest))
        }

        val newSection = doc.select("div.ul.blq").firstOrNull()
        val newItems = newSection?.select("article.li")
            ?.mapNotNull { animeCard(it) }
            .orEmpty()
        log { "HOME | nuevos animes=${newItems.size}" }
        if (newItems.isNotEmpty()) {
            sections.add(HomePageList("Nuevos animes", newItems))
        }

        val airing = doc.select("ul.list > li > a").mapNotNull { airingCard(it) }
        log { "HOME | en emision=${airing.size}" }
        if (airing.isNotEmpty()) {
            sections.add(HomePageList("Animes en emisión", airing))
        }

        return newHomePageResponse(sections, hasNext = false)
    }

    private suspend fun catalogPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val base = when (request.data) {
            "animes" -> "$WEB/animes?tipo=anime"
            "peliculas" -> "$WEB/animes?tipo=pelicula"
            "latino" -> "$WEB/animes?genero=latino"
            "castellano" -> "$WEB/animes?genero=castellano"
            else -> "$WEB/animes"
        }
        val url = if (page > 1) "$base&pag=$page" else base
        val doc = getDoc(url)
        if (doc == null) {
            return newHomePageResponse(request.name, emptyList(), hasNext = false)
        }

        val items = doc.select("div.ul article.li").mapNotNull { animeCard(it) }
        val hasNext = doc.select("ul.pag a").any { link ->
            link.attr("href").contains("pag=${page + 1}") ||
                link.text().trim() == (page + 1).toString()
        }
        log {
            "CATALOGO | ${request.name} | pagina=$page | items=${items.size} | next=$hasNext"
        }
        return newHomePageResponse(
            request.name,
            items,
            hasNext = hasNext && items.isNotEmpty()
        )
    }

    /** Tarjeta de "Últimos episodios". Enlaza a la ficha de la serie. */
    private fun latestCard(el: Element): SearchResponse? {
        val link = el.selectFirst("h3.h a") ?: el.selectFirst("figure.i a")
        val href = absHref(link?.attr("href").orEmpty())
        if (!href.contains("/ver/")) return null

        val title = link?.text()?.trim().orEmpty()
            .ifBlank { el.selectFirst("figure.i img")?.attr("alt")?.trim().orEmpty() }
        if (title.isBlank()) return null

        val poster = imageUrl(el.selectFirst("figure.i img"))
        val epText = el.selectFirst("b.e")?.text()?.trim().orEmpty()
        val epNumberText = Regex("""(\d+)""").find(epText)?.groupValues?.get(1)
        val epNumber = epNumberText?.toIntOrNull()
        val seriesUrl = seriesUrlFromWatch(href, epNumberText)
        val dub = isDubTitle(title, seriesUrl)

        return newAnimeSearchResponse(title, seriesUrl, TvType.Anime) {
            posterUrl = poster
            addDubStatus(if (dub) DubStatus.Dubbed else DubStatus.Subbed, epNumber)
        }
    }

    /** Tarjeta de serie/película (home, catálogo y buscador). */
    private fun animeCard(el: Element): SearchResponse? {
        val link = el.selectFirst("h3.h a") ?: el.selectFirst("figure.i a")
        val href = absHref(link?.attr("href").orEmpty())
        if (!href.contains("/anime/")) return null

        val title = link?.text()?.trim().orEmpty()
            .ifBlank { el.selectFirst("figure.i img")?.attr("alt")?.trim().orEmpty() }
        if (title.isBlank()) return null

        val poster = imageUrl(el.selectFirst("figure.i img"))
        val typeText = el.selectFirst("figure.i b.t")?.text()?.trim().orEmpty()
        val type = tvType(typeText)
        val dub = isDubTitle(title, href)

        if (type == TvType.AnimeMovie) {
            return newMovieSearchResponse(title, href, type) {
                posterUrl = poster
            }
        }

        return newAnimeSearchResponse(title, href, type) {
            posterUrl = poster
            addDubStatus(if (dub) DubStatus.Dubbed else DubStatus.Subbed)
        }
    }

    /** Fila de "Animes en emisión" (ul.list, sin póster). */
    private fun airingCard(a: Element): SearchResponse? {
        val href = absHref(a.attr("href"))
        if (!href.contains("/anime/")) return null

        val typeText = a.selectFirst("i")?.text()?.trim().orEmpty()
        val title = a.text().removeSuffix(typeText).trim()
        if (title.isBlank()) return null

        val slug = href.substringAfter("/anime/").substringBefore('/').substringBefore('?')
        val poster = if (slug.isBlank()) null else "$WEB/cdn/img/anime/$slug.webp"
        val type = tvType(typeText)
        val dub = isDubTitle(title, href)

        if (type == TvType.AnimeMovie) {
            return newMovieSearchResponse(title, href, type) {
                posterUrl = poster
            }
        }

        return newAnimeSearchResponse(title, href, type) {
            posterUrl = poster
            addDubStatus(if (dub) DubStatus.Dubbed else DubStatus.Subbed)
        }
    }

    /* ------------------------------------------------------------
     * Buscador
     * ------------------------------------------------------------ */

    override suspend fun search(query: String): List<SearchResponse>? {
        val clean = query.trim()
        if (clean.isEmpty()) return emptyList()

        val encoded = try {
            URLEncoder.encode(clean, "UTF-8")
        } catch (e: Exception) {
            clean.replace(" ", "+")
        }
        val doc = getDoc("$WEB/animes?buscar=$encoded") ?: return emptyList()
        val out = doc.select("div.ul article.li").mapNotNull { animeCard(it) }
        log { "SEARCH | q=$clean | resultados=${out.size}" }
        return out
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

    /* ------------------------------------------------------------
     * Ficha (serie / película)
     * ------------------------------------------------------------ */

    override suspend fun load(url: String): LoadResponse? {
        val target = if (url.contains("/ver/")) seriesUrlFromWatch(url) else url.trim()
        if (target.isEmpty()) return null

        val doc = getDoc(target) ?: return null

        val title = doc.selectFirst(".info-b h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")
                ?.substringBefore(" - ")?.trim()
        if (title.isNullOrBlank()) {
            log { "LOAD FAIL | sin título | ${short(target)}" }
            return null
        }

        val poster = imageUrl(doc.selectFirst(".info .info-a figure.i img"))
            ?: imageUrl(doc.selectFirst(".info figure.i img"))
        val plotText = doc.selectFirst(".info-b .tx")?.text()?.trim()
        val tagList = doc.select(".info-b .gn a")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
        val statusText = doc.selectFirst(".info-b span.e")?.text()?.trim().orEmpty()
        val statusValue = when {
            statusText.contains("emisi", true) || statusText.contains("emisión", true) ->
                ShowStatus.Ongoing
            statusText.contains("finaliz", true) || statusText.contains("complet", true) ->
                ShowStatus.Completed
            else -> null
        }

        val meta = doc.select(".info-b .dt li").map { it.text().trim() }
        val typeText = meta.firstOrNull { it.startsWith("Tipo:", true) }
            ?.substringAfter(":")?.trim().orEmpty()
        val isMovie = typeText.contains("pel", true) || typeText.contains("movie", true)
        val type = if (isMovie) TvType.AnimeMovie else tvType(typeText)

        val th = doc.selectFirst(".th[data-sl]")
        val slug = th?.attr("data-sl")?.trim()?.takeIf { it.isNotEmpty() }
            ?: target.substringAfter("/anime/", "").substringBefore('/').substringBefore('?')
        val parsed = parseEpisodes(doc)
        val dub = isDubTitle(title, target)

        log {
            "LOAD | title=$title | tipo=${typeText.ifBlank { "-" }} | " +
                "slug=$slug | episodios=${parsed.size} | audio=${if (dub) "dub" else "sub"}"
        }

        if (isMovie) {
            val first = parsed.minByOrNull { it.numberInt ?: Int.MAX_VALUE }
            val dataUrl = if (first != null) {
                "$WEB/ver/$slug-${first.number}${first.codPart}"
            } else {
                target
            }
            return newMovieLoadResponse(title, target, TvType.AnimeMovie, dataUrl) {
                posterUrl = poster
                backgroundPosterUrl = poster
                plot = plotText
                tags = tagList
            }
        }

        val sorted = parsed.sortedBy { it.numberInt ?: Int.MAX_VALUE }
        val episodes = sorted.mapIndexed { index, ep ->
            newEpisode("$WEB/ver/$slug-${ep.number}${ep.codPart}") {
                name = "Episodio ${ep.number}"
                episode = ep.numberInt ?: (index + 1)
                season = 1
            }
        }

        return newAnimeLoadResponse(title, target, type) {
            posterUrl = poster
            backgroundPosterUrl = poster
            plot = plotText
            tags = tagList
            showStatus = statusValue
            addEpisodes(if (dub) DubStatus.Dubbed else DubStatus.Subbed, episodes)
        }
    }

    /** Lee `var eps = [[numero, imagen, codigo], ...]` de la ficha. */
    private fun parseEpisodes(doc: Document): List<HenaoEpisode> {
        val json = extractJsonArray(
            doc.html(),
            "var eps =",
            "var eps=",
            "var eps",
            "eps ="
        )
        if (json == null) {
            log { "LOAD | lista de episodios no encontrada" }
            return emptyList()
        }

        val array = try {
            JSONArray(json)
        } catch (e: Exception) {
            log { "LOAD | lista de episodios inválida: ${e.message}" }
            return emptyList()
        }

        val out = ArrayList<HenaoEpisode>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONArray(i)
            val raw = when {
                item != null -> item.optString(0).trim()
                else -> array.optString(i).trim()
            }
            if (raw.isEmpty()) continue
            val cod = item?.optString(2)?.trim().orEmpty()
            out.add(
                HenaoEpisode(
                    number = raw,
                    numberInt = raw.toDoubleOrNull()?.toInt(),
                    cod = cod
                )
            )
        }
        return out
    }

    /* ------------------------------------------------------------
     * Reproducción
     * ------------------------------------------------------------ */

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val rawData = data.trim()
        log { "LINKS | $rawData" }

        return try {
            val watchUrl = resolveWatchUrl(rawData)
            if (watchUrl == null) {
                log { "LINKS FAIL | no se pudo resolver el episodio | ${short(rawData)}" }
                return false
            }

            val doc = getDoc(watchUrl) ?: return false
            val encrypt = doc.selectFirst("ul.opt")?.attr("data-encrypt")?.trim().orEmpty()
            val candidates = LinkedHashMap<String, ServerCandidate>()

            if (encrypt.isNotEmpty()) {
                for (server in fetchOptionServers(encrypt, watchUrl)) {
                    candidates.putIfAbsent(server.url, server)
                }
            }

            // Episodios antiguos no traen opciones en /hj, solo descargas.
            if (candidates.isEmpty()) {
                val rawDownloads = doc.selectFirst(".dwn")?.attr("data-dwn").orEmpty()
                for (server in parseDownloads(rawDownloads, watchUrl)) {
                    candidates.putIfAbsent(server.url, server)
                }
            }

            if (candidates.isEmpty()) {
                log { "LINKS FAIL | sin servidores | ${short(watchUrl)}" }
                return false
            }

            val ordered = orderServers(candidates.values.toList())
            log {
                "LINKS SERVIDORES | ${ordered.size} | " +
                    ordered.joinToString { it.name.ifBlank { hostOf(it.url) } }
            }

            val emitted = ConcurrentHashMap.newKeySet<String>()
            val total = AtomicInteger(0)
            val emitLock = Any()
            val emit: (ExtractorLink) -> Unit = { link ->
                synchronized(emitLock) { callback(link) }
                total.incrementAndGet()
            }

            withTimeoutOrNull(LINKS_BUDGET_MS) {
                coroutineScope {
                    val channel = Channel<ServerResult?>(Channel.UNLIMITED)
                    val jobs = ordered.map { candidate ->
                        launch {
                            val result = try {
                                if (isByseUrl(candidate.url)) {
                                    withTimeoutOrNull(BYSE_TIMEOUT_MS) {
                                        BYSE_GATE.withPermit {
                                            resolveServer(candidate, watchUrl, subtitleCallback)
                                        }
                                    }
                                } else {
                                    withTimeoutOrNull(SERVER_TIMEOUT_MS) {
                                        SERVER_GATE.withPermit {
                                            resolveServer(candidate, watchUrl, subtitleCallback)
                                        }
                                    }
                                }
                            } catch (e: CancellationException) {
                                channel.trySend(null)
                                return@launch
                            } catch (e: Exception) {
                                log {
                                    "LINKS ERROR | ${hostOf(candidate.url)} | " +
                                        "${e.javaClass.simpleName}: ${e.message}"
                                }
                                null
                            }
                            channel.trySend(result)
                        }
                    }

                    var count = 0
                    var pending = jobs.size
                    while (pending > 0 && count < MAX_LINKS) {
                        val result = channel.receive()
                        pending--
                        if (result == null) continue
                        // Solo se evita repetir la misma URL: dos mirrors del
                        // mismo servicio con URLs distintas sí se muestran.
                        if (!emitted.add(result.link.url)) continue
                        emit(result.link)
                        count++
                        log {
                            "LINKS OK | ${result.service} | " +
                                short(result.link.url)
                        }
                    }

                    jobs.forEach { it.cancel() }
                    channel.close()
                }
            }

            log { "LINKS FIN | emitidos=${total.get()} | ${short(watchUrl)}" }
            total.get() > 0
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log { "LINKS ERROR | ${e.javaClass.simpleName}: ${e.message}" }
            false
        }
    }

    /** Acepta la URL del episodio o la de la ficha y devuelve `/ver/...`. */
    private suspend fun resolveWatchUrl(target: String): String? {
        if (target.contains("/ver/")) return target
        if (!target.contains("/anime/")) return null

        val doc = getDoc(target) ?: return null
        val slug = doc.selectFirst(".th[data-sl]")?.attr("data-sl")?.trim().orEmpty()
        if (slug.isEmpty()) return null
        val first = parseEpisodes(doc).minByOrNull { it.numberInt ?: Int.MAX_VALUE }
            ?: return null
        return "$WEB/ver/$slug-${first.number}${first.codPart}"
    }

    /** POST /hj: devuelve la lista de servidores con la URL en hexadecimal. */
    private suspend fun fetchOptionServers(
        encrypt: String,
        referer: String
    ): List<ServerCandidate> {
        return try {
            val response = app.post(
                "$WEB/hj",
                headers = HEADERS + mapOf(
                    "Referer" to referer,
                    "Origin" to WEB,
                    "X-Requested-With" to "XMLHttpRequest",
                    "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
                    "Accept" to "*/*"
                ),
                data = mapOf("acc" to "opt", "i" to encrypt),
                timeout = 20L
            )
            if (response.code !in 200..299) {
                log { "LINKS /hj | HTTP ${response.code}" }
                return emptyList()
            }
            val body = response.text.trim()
            if (body.isEmpty()) {
                log { "LINKS /hj | respuesta vacía" }
                return emptyList()
            }

            val fragment = Jsoup.parseBodyFragment(body)
            val out = ArrayList<ServerCandidate>()
            for (li in fragment.select("li[encrypt]")) {
                val url = hexToAscii(li.attr("encrypt"))
                if (url == null || !url.startsWith("http")) continue
                val name = li.selectFirst("span")?.text()?.trim().orEmpty()
                    .ifBlank { li.attr("title").removePrefix("Opción ").trim() }
                out.add(ServerCandidate(name, url, referer))
            }
            log { "LINKS /hj | servidores=${out.size}" }
            out.distinctBy { it.url }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log { "LINKS /hj ERROR | ${e.javaClass.simpleName}: ${e.message}" }
            emptyList()
        }
    }

    /** Enlaces de descarga (data-dwn) como último respaldo. */
    private fun parseDownloads(raw: String, referer: String): List<ServerCandidate> {
        if (raw.isBlank()) return emptyList()
        val decoded = raw.replace("&quot;", "\"")
            .replace("&#34;", "\"")
            .replace("\\/", "/")
        val array = try {
            JSONArray(decoded)
        } catch (e: Exception) {
            log { "LINKS DWN | JSON inválido: ${e.message}" }
            return emptyList()
        }
        val out = ArrayList<ServerCandidate>(array.length())
        for (i in 0 until array.length()) {
            val url = array.optString(i).trim()
            if (!url.startsWith("http")) continue
            out.add(ServerCandidate(hostOf(url).substringBefore('.'), url, referer))
        }
        return out.distinctBy { it.url }
    }

    private suspend fun resolveServer(
        candidate: ServerCandidate,
        sourcePage: String,
        subtitleCallback: (SubtitleFile) -> Unit
    ): ServerResult? {
        val host = hostOf(candidate.url)
        val label = candidate.name.ifBlank { host }

        if (isByseUrl(candidate.url)) {
            log { "LINKS BYSE | $label | ${short(candidate.url)}" }
            val link = resolveByse(candidate.url, label, sourcePage) ?: return null
            return ServerResult("byse", link)
        }

        var manualTried = false
        if (isFileLionsHost(host)) {
            // El extractor de la app devuelve hls3/hls2: uno está muerto y el
            // otro a veces no inicia. Se resuelve a mano y se prefiere hls4.
            log { "LINKS FILELIONS | $label | ${short(candidate.url)}" }
            val manual = tryManual(candidate.url, candidate.embed, host)
            manualTried = true
            if (manual != null) {
                return ServerResult(
                    "filelions",
                    henaoLink(label, "FileLions", manual.url, ExtractorLinkType.M3U8, manual.referer)
                )
            }
            log { "LINKS FILELIONS FAIL | $label | se prueba el extractor" }
        }

        val collected = ArrayList<ExtractorLink>()
        try {
            log {
                "LINKS EXTRACTOR | $label | ${candidate.name.ifBlank { host }} | " +
                    short(candidate.url)
            }
            loadExtractor(candidate.url, candidate.embed, subtitleCallback) { link ->
                collected.add(link)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log {
                "LINKS EXTRACTOR ERROR | $label | $host | " +
                    "${e.javaClass.simpleName}: ${e.message}"
            }
        }

        val best = pickBestLink(collected)
        if (best != null) {
            val tagged = newExtractorLink(
                source = "HenaoJara",
                name = "HenaoJara · $label · ${best.name}",
                url = best.url,
                type = best.type
            ) {
                referer = best.referer
                headers = best.headers
                quality = best.quality
                extractorData = best.extractorData
            }
            return ServerResult(serviceKey(host), tagged)
        }

        if (!manualTried && MANUAL_HOSTS.any { host.contains(it, true) }) {
            val manual = tryManual(candidate.url, candidate.embed, host)
            if (manual != null) {
                return ServerResult(
                    serviceKey(host),
                    henaoLink(label, host, manual.url, ExtractorLinkType.M3U8, manual.referer)
                )
            }
        }

        log { "LINKS SIN RESULTADO | $label | $host" }
        return null
    }

    /** Normaliza el nombre del servicio para no repetir mirrors del mismo host. */
    private fun serviceKey(host: String): String {
        val clean = host.lowercase().removePrefix("www.")
        return when {
            clean.contains("filelions") || clean.contains("vidhide") ||
                clean.contains("streamwish") -> "filelions"
            clean.contains("uqload") -> "uqload"
            clean.contains("mxdrop") || clean.contains("mixdrop") -> "mxdrop"
            clean.contains("hgcloud") -> "hgcloud"
            clean.contains("voe") -> "voe"
            clean.contains("streamtape") -> "streamtape"
            clean.contains("mp4upload") -> "mp4upload"
            clean.contains("doodstream") -> "doodstream"
            clean.contains("byse") -> "byse"
            else -> clean.substringBefore('.')
        }
    }

    private fun isFileLionsHost(host: String): Boolean {
        val clean = host.lowercase()
        return clean.contains("filelions") || clean.contains("vidhide") ||
            clean.contains("streamwish")
    }

    private fun isByseUrl(url: String): Boolean = BYSE_EMBED.containsMatchIn(url)

    private suspend fun henaoLink(
        label: String,
        sourceName: String,
        url: String,
        type: ExtractorLinkType,
        referer: String?
    ): ExtractorLink = newExtractorLink(
        source = "HenaoJara",
        name = "HenaoJara · $label · $sourceName",
        url = url,
        type = type
    ) {
        this.referer = referer.orEmpty()
        quality = Qualities.Unknown.value
        headers = mapOf(
            "User-Agent" to UA,
            "Referer" to referer.orEmpty()
        ).filterValues { it.isNotBlank() }
    }

    /** De varios enlaces del mismo extractor elige uno solo y de la mejor calidad. */
    private fun pickBestLink(links: List<ExtractorLink>): ExtractorLink? {
        val valid = links.filter { it.url.startsWith("http") }.distinctBy { it.url }
        if (valid.isEmpty()) return null
        return valid.maxWithOrNull(
            compareBy<ExtractorLink> {
                when (it.type) {
                    ExtractorLinkType.M3U8 -> 2
                    ExtractorLinkType.VIDEO -> 1
                    else -> 0
                }
            }.thenBy { it.quality }
        )
    }

    private fun orderServers(servers: List<ServerCandidate>): List<ServerCandidate> {
        val filtered = ArrayList<ServerCandidate>()
        for (server in servers) {
            val host = hostOf(server.url)
            if (IGNORED_HOSTS.any { host.contains(it, true) }) {
                log { "LINKS | servidor omitido | $host" }
                continue
            }
            filtered.add(server)
        }
        return filtered.sortedBy { server ->
            val index = PRIORITY_HOSTS.indexOfFirst { server.url.contains(it, true) }
            if (index < 0) PRIORITY_HOSTS.size else index
        }
    }

    /**
     * Respaldo manual: pide la página del servidor, la desempaqueta si está
     * ofuscada y devuelve un único enlace de vídeo. Para FileLions/VidHide
     * prefiere hls4, que es el que usa su propio reproductor (hls3 suele ser
     * un host muerto y hls2 a veces no inicia).
     */
    private suspend fun tryManual(
        serverUrl: String,
        embedUrl: String,
        host: String
    ): ManualLink? {
        return try {
            val response = app.get(
                serverUrl,
                headers = HEADERS + mapOf("Referer" to embedUrl),
                timeout = 12L
            )
            val raw = response.text
            val unpacked = try {
                getAndUnpack(raw)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                raw
            }

            val searchIn = if (unpacked.length > raw.length) "$raw\n$unpacked" else unpacked
            val finalPage = response.url.ifBlank { serverUrl }
            val stream = extractManualStream(searchIn, finalPage) ?: return null
            log { "LINKS MANUAL | $host | ${short(stream.url)}" }
            stream
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log { "LINKS MANUAL ERROR | $host | ${e.javaClass.simpleName}: ${e.message}" }
            null
        }
    }

    private fun extractManualStream(script: String, base: String): ManualLink? {
        val linksBlock = Regex("""links\s*=\s*\{([^}]*)\}""", RegexOption.DOT_MATCHES_ALL)
            .find(script)?.groupValues?.getOrNull(1)
        if (linksBlock != null) {
            val map = LinkedHashMap<String, String>()
            for (match in Regex(
                """["']?(hls\d+|hls|file|src)["']?\s*:\s*["']([^"']+)["']"""
            ).findAll(linksBlock)) {
                map[match.groupValues[1]] = match.groupValues[2]
            }
            for (key in listOf("hls4", "hls3", "hls2", "hls1", "hls", "file", "src")) {
                val value = map[key]?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val url = resolveMediaUrl(base, value)
                log { "LINKS MANUAL PICK | $key | ${short(url)}" }
                return ManualLink(url, base)
            }
        }

        val candidates = ArrayList<String>()
        for (match in Regex("""["']?file["']?\s*:\s*["']([^"']+)["']""").findAll(script)) {
            candidates.add(match.groupValues[1])
        }
        for (match in Regex(
            """https?://[^"'\\\s]+?\.m3u8[^"'\\\s]*""",
            RegexOption.IGNORE_CASE
        ).findAll(script)) {
            candidates.add(match.value)
        }
        for (match in Regex(
            """["'](/[^"']+?\.(?:m3u8|txt)[^"']*)["']""",
            RegexOption.IGNORE_CASE
        ).findAll(script)) {
            candidates.add(match.groupValues[1])
        }

        val chosen = candidates
            .map { it.replace("\\/", "/").trim() }
            .firstOrNull { value ->
                value.isNotEmpty() && !value.contains("links.", ignoreCase = true) &&
                    (value.startsWith("http") || value.startsWith("/")) &&
                    (value.contains(".m3u8", ignoreCase = true) ||
                        value.contains(".txt", ignoreCase = true) ||
                        value.contains("master", ignoreCase = true))
            } ?: return null
        return ManualLink(resolveMediaUrl(base, chosen), base)
    }

    private fun resolveMediaUrl(base: String, raw: String): String {
        val value = raw.trim().replace("\\/", "/")
        return try {
            URI(base).resolve(value).toString()
        } catch (e: Exception) {
            when {
                value.startsWith("//") -> "https:$value"
                value.startsWith("/") -> {
                    val origin = runCatching {
                        URI(base).let { "${it.scheme}://${it.authority}" }
                    }.getOrNull() ?: WEB
                    origin + value
                }
                else -> value
            }
        }
    }

    /* ------------------------------------------------------------
     * Byse (bysekoze y mirrors): misma resolución manual que AnimeLHD
     * ------------------------------------------------------------ */

    private fun byseB64Decode(value: String): ByteArray {
        val normalized = value.replace('-', '+').replace('_', '/')
        return java.util.Base64.getDecoder()
            .decode(normalized + "=".repeat((4 - normalized.length % 4) % 4))
    }

    private fun byseB64Encode(value: ByteArray): String =
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(value)

    private fun byseSha256(value: String): ByteArray =
        java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))

    private fun byseRotate(value: Int, count: Int): Int = Integer.rotateLeft(value, count)

    private fun byseMix(state: IntArray) {
        state[0] += state[1]
        state[3] = byseRotate(state[3] xor state[0], 16)
        state[2] += state[3]
        state[1] = byseRotate(state[1] xor state[2], 12)
        state[0] += state[1]
        state[3] = byseRotate(state[3] xor state[0], 8)
        state[2] += state[3]
        state[1] = byseRotate(state[1] xor state[2], 7)
    }

    private fun byseWorkHash(input: String): IntArray {
        val state = intArrayOf(
            1779033703,
            3144134277L.toInt(),
            1013904242,
            2773480762L.toInt()
        )
        val memory = IntArray(512)
        for (ch in input) {
            state[0] = byseRotate(state[0] + ch.code, 7)
            byseMix(state)
        }
        repeat(8) { byseMix(state) }
        for (i in 0 until 512) {
            byseMix(state)
            memory[i] = state[0] xor state[2]
        }
        repeat(2) {
            for (i in 0 until 512) {
                val a = memory[i] and 511
                var c = memory[i] + memory[a]
                c = byseRotate(c, 13)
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
                val d = memory[j]
                v += d
                v = byseRotate(v, 5)
                v = v xor (d * 2246822519L.toInt())
            }
            v xor state[2]
        }
    }

    private fun byseLeadingZeroBits(words: IntArray): Int {
        var count = 0
        for (word in words) {
            if (word == 0) count += 32
            else return count + Integer.numberOfLeadingZeros(word)
        }
        return count
    }

    /** PoW con varios hilos: en el teléfono tarda la mitad o menos. */
    private suspend fun solveBysePow(nonce: String, difficulty: Int): String? {
        if (difficulty < 0 || difficulty > 32) return null
        if (difficulty <= 0) return "0"
        val started = System.nanoTime()
        val counter = AtomicInteger(0)
        val found = AtomicBoolean(false)
        val solution = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val workers = Runtime.getRuntime().availableProcessors().coerceIn(2, 3)

        coroutineScope {
            (0 until workers).map {
                async(Dispatchers.Default) {
                    while (!found.get() && solution.get() == null) {
                        if ((System.nanoTime() - started) / 1_000_000 > 12_000) break
                        val current = counter.getAndIncrement()
                        if (current >= 300_000) break
                        if (byseLeadingZeroBits(byseWorkHash("$nonce:$current")) >= difficulty) {
                            if (found.compareAndSet(false, true)) {
                                solution.set(current.toString())
                            }
                            break
                        }
                        if (current % 256 == 0) yield()
                    }
                }
            }.awaitAll()
        }

        val value = solution.get()
        log {
            "BYSE PoW | bits=$difficulty | intentos=${counter.get()} | " +
                "ms=${(System.nanoTime() - started) / 1_000_000} | solucion=${value ?: "no"}"
        }
        return value
    }

    private fun byseFixedUnsigned(value: java.math.BigInteger): ByteArray {
        val raw = value.toByteArray().let {
            if (it.size > 32 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it
        }
        val out = ByteArray(32)
        val copy = raw.takeLast(32).toByteArray()
        System.arraycopy(copy, 0, out, 32 - copy.size, copy.size)
        return out
    }

    private fun byseDerSignatureToP1363(der: ByteArray): ByteArray {
        var offset = 0
        if (der.isEmpty() || der[offset++].toInt() != 0x30) error("firma ECDSA DER inválida")
        var sequenceLength = der[offset++].toInt() and 0xff
        if (sequenceLength and 0x80 != 0) {
            val count = sequenceLength and 0x7f
            sequenceLength = 0
            repeat(count) {
                sequenceLength = (sequenceLength shl 8) or (der[offset++].toInt() and 0xff)
            }
        }
        if (der[offset++].toInt() != 0x02) error("firma ECDSA r inválida")
        val rLength = der[offset++].toInt() and 0xff
        val r = der.copyOfRange(offset, offset + rLength)
        offset += rLength
        if (der[offset++].toInt() != 0x02) error("firma ECDSA s inválida")
        val sLength = der[offset++].toInt() and 0xff
        val s = der.copyOfRange(offset, offset + sLength)

        fun fit(bytes: ByteArray): ByteArray {
            val unsigned = if (bytes.size > 32 && bytes[0] == 0.toByte()) {
                bytes.copyOfRange(1, bytes.size)
            } else {
                bytes
            }
            return ByteArray(32).also { out ->
                val value = unsigned.takeLast(32).toByteArray()
                System.arraycopy(value, 0, out, 32 - value.size, value.size)
            }
        }
        return fit(r) + fit(s)
    }

    private suspend fun bysePostJson(
        url: String,
        headers: Map<String, String>,
        payload: JSONObject,
        timeoutSeconds: Long = 15L
    ): JSONObject {
        val response = app.post(
            url,
            headers = headers + mapOf(
                "Content-Type" to "application/json",
                "Accept" to "application/json"
            ),
            json = JsonAsString(payload.toString()),
            timeout = timeoutSeconds
        )
        if (response.code !in 200..299) error("HTTP ${response.code} ${URI(url).path}")
        return JSONObject(response.text)
    }

    private suspend fun resolveByse(
        embed: String,
        label: String,
        sourcePage: String
    ): ExtractorLink? {
        val input = runCatching { URI(embed) }.getOrNull() ?: return null
        val code = Regex("""/(?:e|embed|sovm9|boh)/([a-z0-9_-]+)""", RegexOption.IGNORE_CASE)
            .find(input.path.orEmpty())?.groupValues?.getOrNull(1) ?: return null
        val initialHeaders = mapOf("User-Agent" to BYSE_UA, "Referer" to sourcePage)

        try {
            val page = app.get(embed, headers = initialHeaders, timeout = 9)
            if (page.code !in 200..399) error("embed HTTP ${page.code}")
            val pageUrl = page.url.ifBlank { embed }
            val origin = runCatching {
                URI(pageUrl).let { "${it.scheme}://${it.authority}" }
            }.getOrDefault("${input.scheme}://${input.authority}")
            val pagePath = runCatching { URI(pageUrl).path.orEmpty() }
                .getOrDefault(input.path.orEmpty())
            val embedMode = Regex(
                """/(?:e|embed|sovm9|boh)/""",
                RegexOption.IGNORE_CASE
            ).containsMatchIn(pagePath)
            val apiPrefix = origin + "/api/videos/" + code + if (embedMode) "/embed" else ""
            val headers = initialHeaders + mapOf(
                "Origin" to origin,
                "Referer" to pageUrl,
                "X-Embed-Origin" to "https://mytsumi.com",
                "X-Embed-Referer" to "https://mytsumi.com/",
                "X-Embed-Parent" to embed
            )

            val settingsResponse = app.get(apiPrefix + "/settings", headers = headers, timeout = 10)
            if (settingsResponse.code !in 200..299) {
                error("settings HTTP ${settingsResponse.code}")
            }
            val settings = JSONObject(settingsResponse.text)
            val captchaRequired = settings.optBoolean("captcha_required", false)
            var fingerprint: JSONObject? = null
            var captchaToken = ""

            if (captchaRequired) {
                val challenge = bysePostJson(
                    origin + "/api/videos/access/challenge",
                    headers,
                    JSONObject(),
                    12
                )
                val nonce = challenge.optString("nonce")
                val challengeId = challenge.optString("challenge_id")
                if (nonce.isBlank() || challengeId.isBlank()) error("challenge incompleto")

                val generator = java.security.KeyPairGenerator.getInstance("EC")
                generator.initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
                val pair = generator.generateKeyPair()
                val publicKey = pair.public as java.security.interfaces.ECPublicKey
                val signer = java.security.Signature.getInstance("SHA256withECDSA")
                signer.initSign(pair.private)
                signer.update(nonce.toByteArray(Charsets.UTF_8))
                val signature = byseB64Encode(byseDerSignatureToP1363(signer.sign()))
                val random = java.security.SecureRandom().nextInt().toUInt().toLong() / 4294967295.0
                fun fpHash(n: Double): String = byseB64Encode(byseSha256(n.toString()))

                val client = JSONObject()
                    .put("user_agent", BYSE_UA).put("architecture", "arm").put("bitness", "32")
                    .put("platform", "Android").put("platform_version", "6.0.1")
                    .put("model", "SM-G5510").put("ua_full_version", "59.0.3071.125")
                    .put(
                        "brand_full_versions",
                        JSONArray().put(JSONObject().put("brand", "SamsungBrowser").put("version", "7.2"))
                    )
                    .put("pixel_ratio", 1).put("screen_width", 1280).put("screen_height", 720)
                    .put("color_depth", 24).put("languages", JSONArray().put("en-US"))
                    .put("timezone", "America/New_York").put("hardware_concurrency", 4)
                    .put("device_memory", 2).put("touch_points", 1)
                    .put("canvas_hash", fpHash(random)).put("audio_hash", fpHash(random + 1))
                    .put("fonts_hash", fpHash(random + 3)).put("codecs_hash", fpHash(random + 4))
                    .put("media_devices", "ai1ao1vi3").put("pointer_type", "coarse")
                    .put("extra", JSONObject().put("vendor", "Samsung").put("appVersion", "7.2"))

                val jwk = JSONObject().put("kty", "EC").put("crv", "P-256")
                    .put("x", byseB64Encode(byseFixedUnsigned(publicKey.w.affineX)))
                    .put("y", byseB64Encode(byseFixedUnsigned(publicKey.w.affineY)))
                    .put("ext", true).put("key_ops", JSONArray().put("verify"))

                val attest = bysePostJson(
                    origin + "/api/videos/access/attest",
                    headers,
                    JSONObject().put("viewer_id", "").put("device_id", "")
                        .put("challenge_id", challengeId).put("nonce", nonce)
                        .put("signature", signature).put("public_key", jwk)
                        .put("client", client).put("storage", JSONObject())
                        .put("attributes", JSONObject().put("entropy", "high")),
                    18
                )
                val viewerId = attest.optString("viewer_id")
                val deviceId = attest.optString("device_id")
                if (attest.optString("token").isBlank() || viewerId.isBlank() || deviceId.isBlank()) {
                    error("atestación incompleta")
                }
                fingerprint = JSONObject().put("token", attest.optString("token"))
                    .put("viewer_id", viewerId).put("device_id", deviceId)
                if (attest.has("confidence")) {
                    fingerprint.put("confidence", attest.opt("confidence"))
                }

                val captcha = bysePostJson(
                    apiPrefix + "/captcha",
                    headers,
                    JSONObject().put("fingerprint", fingerprint),
                    12
                )
                val powNonce = captcha.optString("pow_nonce")
                val powToken = captcha.optString("pow_token")
                if (powNonce.isBlank() || powToken.isBlank()) error("desafío PoW incompleto")
                val solution = solveBysePow(powNonce, captcha.optInt("pow_difficulty", -1))
                    ?: error("PoW agotó el tiempo")
                val verified = bysePostJson(
                    apiPrefix + "/captcha/verify",
                    headers,
                    JSONObject().put("pow_token", powToken)
                        .put("solution", solution).put("fingerprint", fingerprint),
                    12
                )
                captchaToken = verified.optString("token")
                if (captchaToken.isBlank()) error("verificación CAPTCHA sin token")
            }

            val playbackHeaders = headers + if (captchaToken.isBlank()) {
                emptyMap()
            } else {
                mapOf("X-Captcha-Token" to captchaToken)
            }
            val playback = bysePostJson(
                apiPrefix + "/playback",
                playbackHeaders,
                if (captchaRequired) JSONObject().put("fingerprint", fingerprint) else JSONObject(),
                18
            )

            var sources = playback.optJSONArray("sources")
            if (sources == null) {
                val encrypted = playback.optJSONObject("playback")
                val parts = encrypted?.optJSONArray("key_parts")
                if (encrypted != null && parts != null && parts.length() > 0) {
                    var keys = (0 until parts.length())
                        .mapNotNull { parts.optString(it).takeIf(String::isNotBlank) }
                    val version = encrypted.optInt("version", 0)
                    if (version in 1..keys.size) {
                        keys = listOf(keys[version - 1], keys[keys.size - version])
                    }
                    val key = keys.flatMap { byseB64Decode(it).toList() }.toByteArray()
                    val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(
                        javax.crypto.Cipher.DECRYPT_MODE,
                        javax.crypto.spec.SecretKeySpec(key, "AES"),
                        javax.crypto.spec.GCMParameterSpec(
                            128,
                            byseB64Decode(encrypted.optString("iv"))
                        )
                    )
                    sources = JSONObject(
                        String(
                            cipher.doFinal(byseB64Decode(encrypted.optString("payload"))),
                            Charsets.UTF_8
                        )
                    ).optJSONArray("sources")
                }
            }
            val sourceArray = sources ?: error("playback sin fuentes")
            if (sourceArray.length() == 0) error("playback sin fuentes")

            val choices = (0 until sourceArray.length()).mapNotNull { i ->
                val item = sourceArray.optJSONObject(i) ?: return@mapNotNull null
                val url = item.optString("url").trim()
                if (url.isBlank()) return@mapNotNull null
                val sourceLabel = item.optString("label", item.optString("name", "Auto"))
                val height = item.optInt("height", 0).takeIf { it in 144..4320 }
                    ?: Regex("""(\d{3,4})\s*[pP]?""")
                        .find(sourceLabel)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: 0
                Triple(sourceLabel, url, height)
            }.sortedByDescending { it.third }
            val chosen = choices.firstOrNull { it.second.startsWith("http", true) }
                ?: choices.firstOrNull()
                ?: error("fuentes sin URL")

            val streamUrl = URI(origin).resolve(chosen.second).toString()
            // El CDN de Byse solo espera lo que enviaría el navegador; las
            // cabeceras X-Embed-* que agregaba la app podían romper segmentos.
            val streamHeaders = mapOf(
                "User-Agent" to BYSE_UA,
                "Referer" to pageUrl,
                "Accept" to "*/*"
            )
            val isHls = Regex(
                """\.m3u8(?:$|[?#])""",
                RegexOption.IGNORE_CASE
            ).containsMatchIn(streamUrl)
            val isDash = Regex(
                """\.mpd(?:$|[?#])""",
                RegexOption.IGNORE_CASE
            ).containsMatchIn(streamUrl)

            var actualQuality = chosen.third
            if (isHls) {
                val heights = manifestHeights(streamUrl, streamHeaders)
                if (heights.isNotEmpty()) {
                    actualQuality = heights.maxOrNull() ?: actualQuality
                }
            }
            val qualityLabel = qualityLabelOf(actualQuality)

            log {
                "BYSE OK | $label | ${chosen.first} | calidad=$qualityLabel | " +
                    short(streamUrl)
            }
            return newExtractorLink(
                source = "HenaoJara",
                name = "HenaoJara · $label · Byse · $qualityLabel",
                url = streamUrl,
                type = when {
                    isHls -> ExtractorLinkType.M3U8
                    isDash -> ExtractorLinkType.DASH
                    else -> ExtractorLinkType.VIDEO
                }
            ) {
                this.referer = pageUrl
                quality = if (actualQuality > 0) actualQuality else Qualities.Unknown.value
                this.headers = streamHeaders
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log {
                "BYSE ERROR | $label | ${input.host} | " +
                    "${e.javaClass.simpleName}: ${e.message}"
            }
            return null
        }
    }
}
