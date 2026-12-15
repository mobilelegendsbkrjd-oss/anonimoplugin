package com.anonimo00.sololatino

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.anonimo00.shared.SearchHelper
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Proveedor de sololatino.net (peliculas, series, animes y doramas en
 * espanol latino).
 *
 * El sitio esta protegido por Cloudflare con una regla que bloquea a los
 * clientes que no son navegadores (error 1020), asi que todo el HTML se pide
 * desde dentro de un WebView real (ver [SoloLatinoWeb]). Los enlaces de
 * reproduccion se resuelven a traves de la API del sitio, tambien desde el
 * navegador (ver [SoloLatinoPlayer]).
 */
class SoloLatinoProvider : MainAPI() {
    override var mainUrl = "https://sololatino.net"
    override var name = "SoloLatino"
    override var lang = "es"
    override val hasMainPage = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    /** La busqueda tarda: hay que arrancar el navegador y cargar la pagina. */
    override val searchTimeoutMs: Long = 60_000
    /**
     * Resolver un episodio abre el navegador, carga la ficha y llama a la API
     * del reproductor. Con el limite por defecto de 2 minutos la descarga se
     * cancelaba a medias sin avisar, asi que se pide el maximo que admite
     * CloudStream (4 minutos).
     */
    override val loadLinksTimeoutMs: Long = 240_000
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.Cartoon,
    )

    override val mainPage = mainPageOf(
        "peliculas" to "Peliculas",
        "series" to "Series",
        "animes" to "Animes",
        "doramas" to "Doramas",
    )

    // ---------- helpers ----------

    /**
     * Descarga una pagina del sitio.
     *
     * Cloudflare bloquea con la regla 1020 a cualquier cliente que no sea un
     * navegador, asi que la pagina se pide desde dentro de un WebView. Si el
     * navegador no esta disponible (o falla) se prueba con el cliente HTTP
     * normal, por si Cloudflare deja de bloquear a los clientes scripted.
     *
     * Si las dos vias fallan se lanza el error: devolver un documento vacio
     * haria que un fallo se viese como "no hay resultados".
     */
    private suspend fun document(url: String, waitSelector: String? = null): Document {
        // Cada pagina tiene un limite de tiempo (ver BROWSER_TIMEOUT_MS):
        // si una se queda colgada, las demas tienen que poder seguir. Los
        // reintentos ante un bloqueo los hace el navegador (ver
        // SoloLatinoWeb.html).
        val web = tryBrowser(url, waitSelector)
        if (web != null && web.isSuccess) return Jsoup.parse(web.getOrThrow())
        val http = runCatching { SoloLatinoNet.requests.get(url).text }
        if (http.isSuccess) {
            val body = http.getOrThrow()
            if (isBlocked(body)) {
                throw SoloLatinoBlockedException(
                    "Cloudflare ha bloqueado el acceso a sololatino.net ($url)"
                )
            }
            return Jsoup.parse(body)
        }
        android.util.Log.w(
            SoloLatinoWeb.TAG,
            "No se pudo cargar $url: ${web?.exceptionOrNull()?.message}",
        )
        throw web?.exceptionOrNull()
            ?: http.exceptionOrNull()
            ?: IllegalStateException("No se pudo cargar $url")
    }

    /** Una peticion al navegador, con limite de tiempo. */
    private suspend fun tryBrowser(
        url: String,
        waitSelector: String?,
    ): Result<String>? = withTimeoutOrNull(BROWSER_TIMEOUT_MS) {
        runCatching { SoloLatinoWeb.withBrowser { it.html(url, waitSelector) } }
    }

    /** Detecta la pagina de bloqueo de Cloudflare. */
    private fun isBlocked(body: String): Boolean =
        body.contains("Sorry, you have been blocked") ||
            body.contains("Attention Required! | Cloudflare") ||
            body.contains("cf-browser-verification")

    /** Traduce la etiqueta de la tarjeta al tipo de contenido de CloudStream. */
    private fun cardType(badge: String?, url: String): TvType = when (badge?.trim()?.lowercase()) {
        "pelicula" -> TvType.Movie
        "anime" -> TvType.Anime
        "dorama" -> TvType.AsianDrama
        "dibujos" -> TvType.Cartoon
        "serie" -> TvType.TvSeries
        else -> if (url.contains("/pelicula/")) TvType.Movie else TvType.TvSeries
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val link = this.selectFirst("a[href]")?.attr("href")?.takeIf { it.isNotBlank() } ?: return null
        val title = this.selectFirst("p.card__title")?.text()?.trim()
            ?: this.selectFirst("span.card__title")?.text()?.trim()
            ?: this.selectFirst("img.card__poster")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
            ?: return null
        val poster = this.selectFirst("img.card__poster")?.attr("src")
        val year = this.selectFirst("span.card__year")?.text()?.trim()?.toIntOrNull()
        val type = cardType(this.selectFirst("span.card__badge")?.text(), link)
        return when (type) {
            TvType.TvSeries -> newTvSeriesSearchResponse(title, link, type) {
                this.posterUrl = poster
                this.year = year
            }

            TvType.Anime -> newAnimeSearchResponse(title, link, type) {
                this.posterUrl = poster
                this.year = year
            }

            else -> newMovieSearchResponse(title, link, type) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    private fun cards(document: Element): List<SearchResponse> =
        document.select("div.card").mapNotNull { it.toSearchResult() }

    // ---------- main page ----------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val separator = if (request.data.contains("?")) "&" else "?"
        val document = document("$mainUrl/${request.data}${separator}page=$page")
        // El sitio marca la siguiente pagina con <link rel="next">.
        val hasNext = document.selectFirst("link[rel=next]") != null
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

    override suspend fun search(query: String): List<SearchResponse> = smartSearch(query)

    /**
     * Busqueda paginada: el sitio pagina el buscador con `?page=N`, asi que la
     * vista de busqueda de CloudStream puede ir cargando mas resultados.
     */
    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val list = if (page == 1) smartSearch(query) else searchPage(query, page)
        return newSearchResponseList(list, list.size >= SEARCH_PAGE_SIZE)
    }

    /**
     * Busqueda rapida (la que se hace mientras el usuario escribe): solo la
     * busqueda directa, sin pedir titulos alternativos a TMDB. Cada busqueda
     * abre el navegador, asi que hacerlas de mas ralentiza la escritura.
     */
    override suspend fun quickSearch(query: String): List<SearchResponse> =
        SearchHelper.quickSearch(name, query) { searchPage(it, 1) }

    /**
     * Busqueda "inteligente": primero se hace la busqueda directa (aquí, para
     * poder avisar al usuario si la pagina no se pudo cargar) y despues se
     * prueban variantes y titulos alternativos si el resultado es pobre.
     */
    private suspend fun smartSearch(query: String): List<SearchResponse> {
        val original = query.trim()
        if (original.length < 2) return emptyList()
        val direct = searchPage(original, 1)
        return SearchHelper.smartSearch(name, original) { term ->
            if (term == original) direct
            else runCatching { searchPage(term, 1) }.getOrDefault(emptyList())
        }
    }

    private suspend fun searchPage(query: String, page: Int): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val separator = if (page > 1) "&page=$page" else ""
        // Se espera a que aparezcan las tarjetas: el buscador las pinta con
        // javascript y si se lee el DOM antes de tiempo la busqueda sale
        // vacia.
        val document = document("$mainUrl/buscar?q=$encoded$separator", "div.card")
        val found = cards(document)
        if (found.isEmpty()) {
            android.util.Log.w(
                SoloLatinoWeb.TAG,
                "La busqueda \"$query\" no ha devuelto ninguna tarjeta",
            )
        }
        return found
    }

    // ---------- load ----------

    override suspend fun load(url: String): LoadResponse? {
        val document = document(url)
        val meta = document.schemaData()
        val title = meta?.name ?: document.selectFirst("h1")?.text()?.trim() ?: return null
        val poster = meta?.image ?: document.selectFirst("img.w-44")?.attr("src")
        val background = document.selectFirst(".detail-hero__bg")?.attr("style")
            ?.substringAfter("url('")
            ?.substringBefore("');")
        val description = meta?.description
            ?: document.selectFirst("p.text-sm.leading-relaxed")?.text()?.trim()
        val year = meta?.datePublished?.take(4)?.toIntOrNull()
        val tags = meta?.genre ?: emptyList()
        val recommendations = document.select("div[id*=scroll-related] div.card")
            .mapNotNull { it.toSearchResult() }

        val episodes = document.select("div[data-season-panel]").flatMap { panel ->
            val season = panel.attr("data-season-panel").toIntOrNull() ?: 1
            panel.select("a.ep-item").mapIndexed { index, episode ->
                val episodeUrl = episode.attr("href")
                val name = episode.selectFirst("p.text-sm.font-semibold.text-white.leading-tight")
                    ?.text()?.trim()
                val thumb = episode.selectFirst("img.ep-thumb")?.attr("src")
                // El numero de episodio viene como "E12"; si no se puede leer se usa el orden.
                val number = episode.selectFirst("p.ep-num")?.text()?.trim()
                    ?.removePrefix("E")
                    ?.removePrefix("e")
                    ?.toIntOrNull()
                    ?: (index + 1)
                newEpisode(episodeUrl) {
                    this.name = name
                    this.season = season
                    this.episode = number
                    this.posterUrl = thumb
                }
            }
        }

        return if (url.contains("/pelicula/")) {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.backgroundPosterUrl = background ?: poster
                this.plot = description ?: ""
                this.tags = tags
                this.year = year
                this.recommendations = recommendations
            }
        } else {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = background ?: poster
                this.plot = description ?: ""
                this.tags = tags
                this.year = year
                this.recommendations = recommendations
            }
        }
    }

    // ---------- links ----------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val links = SoloLatinoPlayer.resolve(data)
        // Si el video ya esta resuelto (el plugin abre los reproductores
        // externos en el navegador y saca la playlist), se entrega tal cual:
        // los extractores de CloudStream con estos reproductores fallan y
        // dejan la descarga sin enlaces.
        val direct = links.filter { it.kind != SoloLatinoKind.EMBED }
        if (direct.isNotEmpty()) {
            for (link in direct) {
                callback.invoke(
                    newExtractorLink(
                        link.name,
                        link.name,
                        link.url,
                        if (link.kind == SoloLatinoKind.HLS) {
                            ExtractorLinkType.M3U8
                        } else {
                            ExtractorLinkType.VIDEO
                        },
                    ) {
                        this.referer = link.referer ?: ""
                        this.headers = link.headers
                    }
                )
            }
            android.util.Log.d(
                SoloLatinoWeb.TAG,
                "enlaces entregados: " + direct.joinToString {
                    "${it.name} ${it.kind} ${it.url.take(70)} (${it.headers.keys})"
                },
            )
            // Ademas se ofrecen todos los reproductores externos: el
            // extractor de CloudStream los sabe resolver y sirven de
            // alternativa si algun enlace directo no se reproduce. Se
            // resuelven en paralelo para que uno lento no retrase al resto.
            coroutineScope {
                links.filter { it.kind == SoloLatinoKind.EMBED }.map { embed ->
                    async {
                        val ok = runCatching {
                            loadExtractor(embed.url, embed.referer, subtitleCallback, callback)
                        }.getOrDefault(false)
                        android.util.Log.d(
                            SoloLatinoWeb.TAG,
                            "extractor ${embed.name} (${embed.url.take(60)}) -> $ok",
                        )
                        ok
                    }
                }.awaitAll()
            }
            return true
        }
        // Reproductores externos (Voe, Streamwish, Vidhide...): los resuelve
        // el extractor que CloudStream ya trae.
        val found = coroutineScope {
            links.map { link ->
                async {
                    runCatching {
                        loadExtractor(link.url, link.referer, subtitleCallback, callback)
                    }.getOrDefault(false)
                }
            }.awaitAll()
        }
        return found.any { it }
    }

    // ---------- schema.org ----------

    /**
     * El sitio incrusta los datos de la ficha en JSON-LD (schema.org), que es
     * mas fiable que los selectores CSS porque no cambia con el maquetado.
     */
    private fun Element.schemaData(): SchemaData? {
        for (block in this.select("script[type=application/ld+json]").map { it.data() }) {
            val tree = runCatching { mapper.readTree(block) }.getOrNull() ?: continue
            val graph = tree["@graph"] ?: continue
            val node = graph.find { it["@type"]?.asText() in SCHEMA_TYPES } ?: continue
            return SchemaData(
                name = node["name"]?.asText(),
                description = node["description"]?.asText(),
                image = node["image"]?.asText() ?: node["thumbnailUrl"]?.asText(),
                datePublished = node["datePublished"]?.asText(),
                genre = node["genre"]?.mapNotNull { it.asText() } ?: emptyList(),
            )
        }
        return null
    }

    companion object {
        /** Numero de resultados por pagina del buscador. */
        private const val SEARCH_PAGE_SIZE = 24

        /**
         * Tiempo maximo de cada pagina en el navegador.
         *
         * La portada pide las cuatro categorias en paralelo y el navegador
         * las resuelve de una en una: si una se queda colgada no puede dejar
         * a las demas sin servir (la app solo da 120 segundos para toda la
         * portada).
         */
        private const val BROWSER_TIMEOUT_MS = 30_000L
    }
}

/** Tipos de schema.org que contienen los datos de la ficha. */
private val SCHEMA_TYPES = setOf("Movie", "TVSeries", "TVEpisode", "CreativeWorkSeries")

/** Datos de la ficha extraidos del JSON-LD de schema.org. */
@JsonIgnoreProperties(ignoreUnknown = true)
internal data class SchemaData(
    val name: String? = null,
    val description: String? = null,
    val image: String? = null,
    val datePublished: String? = null,
    val genre: List<String> = emptyList(),
)
