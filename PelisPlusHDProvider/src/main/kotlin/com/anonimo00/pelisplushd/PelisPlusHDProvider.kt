package com.anonimo00.pelisplushd

import android.util.Base64
import android.util.Log
import com.anonimo00.shared.SearchHelper
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Proveedor de PelisPlusHD (peliculas, series y animes en espanol latino).
 *
 * El dominio `pelisplushd.la` y sus subdominios rotos quedan protegidos por
 * Cloudflare y ya no sirven el catalogo de forma estable. El sitio actual,
 * `pelisplushd1.ws`, publica el mismo catalogo y los reproductores sin reto
 * anti-bot, por lo que se usa como origen principal.
 *
 * La plantilla actual tiene estas rutas:
 *
 *  - Catalogo: `/peliculas`, `/series`, `/peliculas/estrenos`, `/genero/...`.
 *  - Busqueda: `/search?s=`.
 *  - Ficha: `/pelicula/<slug>` o `/serie/<slug>`.
 *  - Temporadas: `/temporada/<slug>-<season>/`.
 *  - Episodios: `/episodio/<slug>-<season>x<episode>/`.
 *  - Reproductores: `li[data-server]`, con una URL codificada en base64.
 */
class PelisPlusHDProvider : MainAPI() {
    override var mainUrl = "https://pelisplushd1.ws"
    override var name = "PelisPlusHD"
    override var lang = "es"
    override val hasMainPage = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    /** La busqueda es una sola peticion: sirve para la busqueda rapida de la app. */
    override val hasQuickSearch = true

    /** La busqueda rapida reutiliza la busqueda normal. */
    override suspend fun quickSearch(query: String): List<SearchResponse> =
        SearchHelper.quickSearch(name, query) { searchPage(it, 1) }
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
    )

    /** Margen para la carga de enlaces: cada reproductor se resuelve por separado. */
    override val loadLinksTimeoutMs: Long = 180_000

    override val mainPage = mainPageOf(
        "peliculas" to "Peliculas",
        "peliculas/estrenos" to "Peliculas estrenos",
        "series" to "Series",
        "genero/anime" to "Anime",
        "genero/dorama" to "Doramas",
    )

    // ---------- helpers ----------

    /** Traduce la url de la ficha al tipo de contenido de CloudStream. */
    private fun urlType(url: String): TvType = when {
        url.contains("/pelicula/") -> TvType.Movie
        url.contains("/anime/") -> TvType.Anime
        url.contains("/serie/") -> TvType.TvSeries
        else -> TvType.Movie
    }

    /** Resuelve URLs relativas y direcciones que empiezan por `//`. */
    private fun absoluteUrl(url: String): String = when {
        url.startsWith("//") -> "https:$url"
        url.startsWith("/") -> "$mainUrl$url"
        else -> url
    }

    /** La nota del sitio viene como "7.6/10". */
    private fun String.toScore(): Score? {
        val value = this.substringBefore("/").trim().toDoubleOrNull() ?: return null
        return Score.from(value, 10)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val link = this.selectFirst("a[href]")?.attr("href")
            ?.takeIf { it.isNotBlank() }
            ?.let(::absoluteUrl)
            ?: return null
        if (link.contains("/genero/") || link.contains("/buscar/")) return null

        val title = this.selectFirst(".item-detail p")?.text()?.trim()
            ?: this.selectFirst("img.poster")?.attr("alt")?.trim()
                ?.removePrefix("Poster ")
                ?.trim()
            ?: return null
        val poster = this.selectFirst("img.poster")?.attr("src")?.let(::absoluteUrl)
        val year = this.selectFirst("span.year")?.text()?.trim()?.toIntOrNull()
        val score = this.selectFirst(".card-hover-rating")?.text()?.trim()?.toScore()
        val type = urlType(link)
        return when (type) {
            TvType.TvSeries -> newTvSeriesSearchResponse(title, link, type) {
                this.posterUrl = fixUrlNull(poster)
                this.year = year
                this.score = score
            }

            TvType.Anime -> newAnimeSearchResponse(title, link, type) {
                this.posterUrl = fixUrlNull(poster)
                this.year = year
                this.score = score
            }

            else -> newMovieSearchResponse(title, link, type) {
                this.posterUrl = fixUrlNull(poster)
                this.year = year
                this.score = score
            }
        }
    }

    private fun cards(document: Element): List<SearchResponse> =
        document.select("div.movie-item").mapNotNull { it.toSearchResult() }

    // ---------- main page ----------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = request.data.trim('/')
        val url = if (page > 1) "$mainUrl/$path/page/$page" else "$mainUrl/$path"
        val document = app.get(url).document
        val hasNext = document.selectFirst("a[href*=\"/page/${page + 1}\"]") != null
        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = cards(document),
                isHorizontalImages = false,
            ),
            hasNext = hasNext,
        )
    }

    // ---------- search ----------

    override suspend fun search(query: String): List<SearchResponse> =
        SearchHelper.smartSearch(name, query) { searchPage(it, 1) }

    /** La plantilla actual devuelve todos los resultados en una sola pagina. */
    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val list = if (page == 1) SearchHelper.smartSearch(name, query) { searchPage(it, 1) }
                   else searchPage(query, page)
        return newSearchResponseList(list, hasNext = false)
    }

    private suspend fun searchPage(query: String, page: Int): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val separator = if (page > 1) "&page=$page" else ""
        val document = app.get("$mainUrl/search?s=$encoded$separator").document
        return cards(document)
    }

    // ---------- load ----------

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url).document
        val info = document.selectFirst(".backdrop-info")
        val rawTitle = info?.selectFirst(".title span[itemprop=name]")?.text()?.trim()
            ?: info?.selectFirst(".title")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.trim()
            ?: return null
        val title = rawTitle
            .replace(Regex("""^Ver\s+(?:Pel[ií]cula|Serie)\s+""", RegexOption.IGNORE_CASE), "")
            .trim()
        val poster = info?.selectFirst(".poster img")?.attr("src")?.let(::absoluteUrl)
        val description = info?.selectFirst(".description p")?.text()?.trim()
            ?: info?.selectFirst(".description")?.text()?.trim()
        val year = info?.selectFirst("[itemprop=datePublished]")?.text()?.trim()?.toIntOrNull()
        val tags = info?.select("a[href*='/genero/'] [itemprop=genre]")
            ?.map { it.text().trim().trimEnd(',') }
            ?.filter { it.isNotBlank() }
            ?.distinct()
            .orEmpty()
        val score = info?.selectFirst(".score-rating")?.text()?.trim()?.toScore()
        val actors = info?.select(".info-list li")
            ?.firstOrNull {
                it.selectFirst("strong")?.text()?.trim()
                    ?.startsWith("Actores", ignoreCase = true) == true
            }
            ?.select("a")
            ?.map { it.text().trim().trimEnd(',') }
            ?.filter { it.isNotBlank() }
            .orEmpty()

        val parsedEpisodes = if (url.contains("/serie/")) {
            parseEpisodes(document)
        } else {
            emptyList()
        }
        val episodes = parsedEpisodes.map { episode ->
            newEpisode(episode.url) {
                this.name = episode.name
                this.season = episode.season
                this.episode = episode.episode
            }
        }

        return if (url.contains("/pelicula/")) {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = fixUrlNull(poster)
                this.plot = description ?: ""
                this.tags = tags
                this.year = year
                this.score = score
                this.actors = actors.map { ActorData(Actor(it)) }
            }
        } else {
            newTvSeriesLoadResponse(title, url, urlType(url), episodes) {
                this.posterUrl = fixUrlNull(poster)
                this.plot = description ?: ""
                this.tags = tags
                this.year = year
                this.score = score
                this.actors = actors.map { ActorData(Actor(it)) }
            }
        }
    }

    /** Datos minimos de un capitulo. */
    private data class ParsedEpisode(
        val url: String,
        val name: String,
        val season: Int,
        val episode: Int,
    )

    /**
     * Lee los capitulos. La ficha de una serie solo enlaza sus temporadas;
     * cada pagina de temporada contiene los capitulos de esa temporada.
     */
    private suspend fun parseEpisodes(document: Element): List<ParsedEpisode> {
        val result = LinkedHashMap<String, ParsedEpisode>()

        // Formato anterior: la ficha incluia directamente los capitulos.
        for (link in document.select("a[href*='/capitulo/']")) {
            val url = absoluteUrl(link.attr("href"))
            val season = Regex("""/temporada/(\d+)""").find(url)?.groupValues?.get(1)
                ?.toIntOrNull() ?: 1
            val episode = Regex("""/capitulo/(\d+)""").find(url)?.groupValues?.get(1)
                ?.toIntOrNull() ?: 1
            result.putIfAbsent(url, ParsedEpisode(url, link.text().trim(), season, episode))
        }

        val seasonUrls = document.select(".backdrop-info a[href*='/temporada/'], .item-season a[href*='/temporada/']")
            .map { absoluteUrl(it.attr("href")) }
            .filter { it.isNotBlank() }
            .distinct()
        for (seasonUrl in seasonUrls) {
            val seasonDocument = runCatching { app.get(seasonUrl).document }.getOrNull() ?: continue
            for (link in seasonDocument.select("a[href*='/episodio/']")) {
                val url = absoluteUrl(link.attr("href"))
                val match = Regex("""-(\d+)x(\d+)(?:/|$)""").find(url)
                val season = match?.groupValues?.get(1)?.toIntOrNull()
                    ?: Regex("""\b(\d+)x\d+\b""").find(link.text())?.groupValues?.get(1)?.toIntOrNull()
                    ?: 1
                val episode = match?.groupValues?.get(2)?.toIntOrNull()
                    ?: Regex("""\b\d+x(\d+)\b""").find(link.text())?.groupValues?.get(1)?.toIntOrNull()
                    ?: 1
                val name = link.text().trim()
                    .replace(Regex("""\s+\d+x\d+$""", RegexOption.IGNORE_CASE), "")
                    .trim()
                    .ifBlank { "Episodio $episode" }
                result.putIfAbsent(url, ParsedEpisode(url, name, season, episode))
            }
        }
        return result.values.toList()
    }

    // ---------- links ----------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val document = app.get(data).document
        val links = LinkedHashMap<String, String>()

        // Plantilla actual: cada grupo tiene su idioma y una o mas opciones.
        for (group in document.select("li.tab-video-item")) {
            val groupName = group.selectFirst(".tab-item-name")?.text()?.trim()
                ?.substringBefore("Calidad")?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: "Server"
            for (item in group.select("li[data-server]")) {
                val encoded = item.attr("data-server")
                val decoded = decodeServer(encoded) ?: continue
                links.putIfAbsent(decoded, groupName)
            }
        }

        // Plantilla anterior: URLs planas en el <li> o en #link_url.
        val oldNames = document.select("ul.TbVideoNv li").map { it.text().trim() }
        document.select("ul.TbVideoNv li[data-url]").forEachIndexed { index, item ->
            val url = item.attr("data-url")
            if (url.isNotBlank()) links.putIfAbsent(url, oldNames.getOrElse(index) { "Server" })
        }
        document.select("#link_url span[url]").forEachIndexed { index, item ->
            val url = item.attr("url")
            if (url.isNotBlank()) links.putIfAbsent(url, oldNames.getOrElse(index) { "Server" })
        }

        if (links.isEmpty()) {
            Log.w(name, "La pagina $data no tiene ningun reproductor")
            return false
        }

        var emitted = 0
        val linkCallback: (ExtractorLink) -> Unit = { link ->
            emitted++
            callback(link)
        }

        for ((rawUrl, serverName) in links) {
            val url = unwrapNupload(rawUrl)
            try {
                if (url.contains("nupload.my/watch/")) {
                    val source = resolveNupload(url)
                    if (source != null) {
                        linkCallback.invoke(
                            newExtractorLink(serverName, serverName, source, ExtractorLinkType.M3U8) {
                                this.referer = "https://nupload.my/"
                                this.headers = mapOf("Referer" to "https://nupload.my/")
                            }
                        )
                        continue
                    }
                }

                // Los reproductores (Voe, Streamwish, Vidhide, Vidara...) los
                // resuelve el extractor que CloudStream ya trae.
                val loaded = loadExtractor(url, data, subtitleCallback, linkCallback)
                if (!loaded) {
                    Log.w(name, "Ningun extractor pudo resolver el reproductor $url ($serverName)")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(name, "Fallo al resolver el reproductor $url: ${e.message}")
            }
        }
        if (emitted == 0) {
            Log.w(name, "No se obtuvo ningun enlace para $data")
        }
        return emitted > 0
    }

    /** Decodifica el valor base64 de `data-server`. */
    private fun decodeServer(encoded: String): String? = runCatching {
        String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
            .trim()
            .takeIf { it.startsWith("http") }
    }.getOrNull()

    /**
     * `nupload.my/iframe/?url=...` solo envuelve al reproductor real. Se
     * devuelve el destino original para que CloudStream lo extraiga.
     */
    private fun unwrapNupload(url: String): String {
        if (!url.contains("nupload.my/iframe/")) return url
        val query = runCatching { URI(url).rawQuery }.getOrNull() ?: return url
        val encoded = query.split('&')
            .firstOrNull { it.startsWith("url=") }
            ?.substringAfter('=')
            ?: return url
        return runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrDefault(url)
    }

    /**
     * Resuelve el reproductor directo de Nuupload.
     *
     * La pagina codifica la URL de la playlist y un token de sesion en dos
     * scripts. Al decodificarlos se obtiene la playlist HLS que exige el
     * referer `https://nupload.my/`.
     */
    private suspend fun resolveNupload(url: String): String? {
        val html = app.get(
            url,
            headers = mapOf("Referer" to "https://nupload.my/"),
        ).text
        val offset = NUUPLOAD_OFFSET_REGEX.find(html)?.groupValues?.get(1)?.toIntOrNull()
            ?: return null
        val values = NUUPLOAD_ARRAY_REGEX.findAll(html)
            .mapNotNull { runCatching { JSONArray(it.groupValues[1]) }.getOrNull() }
            .firstOrNull { array ->
                array.length() > 0 && (0 until array.length()).all { index ->
                    val value = array.optString(index)
                    value.isNotBlank() && runCatching {
                        String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8)
                            .filter(Char::isDigit)
                            .isNotEmpty()
                    }.getOrDefault(false)
                }
            }
            ?: return null
        val session = NUUPLOAD_SESSION_REGEX.find(html)?.groupValues?.get(1) ?: return null

        val source = buildString {
            for (index in 0 until values.length()) {
                val decoded = runCatching {
                    String(Base64.decode(values.optString(index), Base64.DEFAULT), Charsets.UTF_8)
                }.getOrNull() ?: return null
                val number = decoded.filter(Char::isDigit).take(9).toIntOrNull() ?: return null
                append((number - offset).toChar())
            }
        }
        if (!source.startsWith("http")) return null
        val separator = if (source.contains('?')) '&' else '?'
        return "$source${separator}s=$session"
    }

    companion object {
        private const val SEARCH_PAGE_SIZE = 40
        private val NUUPLOAD_ARRAY_REGEX = Regex("""var\s+\w+\s*=\s*(\[[^\]]+\]);""")
        private val NUUPLOAD_OFFSET_REGEX = Regex(
            """String\.fromCharCode\(parseInt\(atob\(value\)\.replace\(/\D/g,''\)\)\s*-\s*(\d+)\)""",
        )
        private val NUUPLOAD_SESSION_REGEX = Regex("""var\s+sesz\s*=\s*["']([^"']+)""")
    }
}
