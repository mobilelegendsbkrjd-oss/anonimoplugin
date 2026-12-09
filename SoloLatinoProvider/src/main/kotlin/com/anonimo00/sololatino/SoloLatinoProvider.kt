package com.anonimo00.sololatino

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.anonimo00.shared.SearchHelper
import com.lagradost.cloudstream3.DubStatus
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
import com.lagradost.cloudstream3.newAnimeLoadResponse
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
import org.json.JSONArray
import org.json.JSONObject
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
        TvType.AnimeMovie, // [MEJORA] necesario para la deteccion de anime en series
        TvType.Cartoon,
    )

    override val mainPage = mainPageOf(
        "peliculas" to "Películas Recientes",
        "series" to "Series Recientes",
        "red/netflix" to "Netflix",
        "red/disney" to "DisneyPlus",
        "red/hbo-max" to "HBO Max",
        "red/apple-tv" to "Apple TV",
        "animes" to "Animes",
        "doramas" to "Doramas",
    )

    // ---------- sagas [MEJORA] ----------

    /** Pelicula de una saga (datos del JSON remoto). */
    private data class SagaMovie(val name: String? = null, val url: String? = null)

    /** Saga completa (datos del JSON remoto). */
    private data class SagaItem(
        val title: String? = null,
        val poster: String? = null,
        val description: String? = null,
        val movies: List<SagaMovie>? = null,
    )

    /**
     * JSON remoto con las sagas. No pasa por Cloudflare (es raw.githubusercontent.com),
     * asi que se puede pedir con el cliente HTTP normal sin abrir el navegador.
     */
    private val sagasJson =
        "https://raw.githubusercontent.com/mobilelegendsbkrjd-oss/lat_cs_bkrjd/main/sagas.json"

    @Volatile
    private var sagasCache: List<SagaItem>? = null

    /** Numero maximo de peliculas de una saga para las que se abre el navegador. */
    private val SAGA_WEB_LIMIT = 12

    private suspend fun getSagasRaw(): List<SagaItem> {
        sagasCache?.let { return it }
        return try {
            val arr = JSONArray(SoloLatinoNet.requests.get(sagasJson).text)
            val out = mutableListOf<SagaItem>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val movies = mutableListOf<SagaMovie>()
                val mArr = o.optJSONArray("movies")
                if (mArr != null) for (j in 0 until mArr.length()) {
                    val m = mArr.getJSONObject(j)
                    movies.add(SagaMovie(m.optString("name", null), m.optString("url", null)))
                }
                out.add(
                    SagaItem(
                        o.optString("title", null),
                        o.optString("poster", null),
                        o.optString("description", null),
                        movies,
                    ),
                )
            }
            sagasCache = out
            out
        } catch (e: Exception) {
            android.util.Log.e(SoloLatinoWeb.TAG, "sagas: ${e.message}")
            emptyList()
        }
    }

    /** Sagas como tarjetas de busqueda (para la home). */
    private suspend fun getSagas(): List<SearchResponse> =
        getSagasRaw().mapIndexedNotNull { index, saga ->
            val title = saga.title ?: return@mapIndexedNotNull null
            newTvSeriesSearchResponse(title, "$mainUrl/saga/$index", TvType.TvSeries) {
                this.posterUrl = saga.poster
            }
        }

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
        val web = runCatching { SoloLatinoWeb.withBrowser { it.html(url, waitSelector) } }
        if (web.isSuccess) return Jsoup.parse(web.getOrThrow())
        // El sitio puede rechazar el navegador embebido ("Navegador no
        // compatible detectado"): se cambia el user-agent y se prueba otra
        // vez, porque suele ser el User-Agent del WebView (lleva "; wv") el
        // que no le gusta.
        if (web.exceptionOrNull() is SoloLatinoBrowserRejectedException) {
            SoloLatinoWeb.useAlternativeUserAgent()
            val retry = runCatching {
                SoloLatinoWeb.withBrowser { it.html(url, waitSelector) }
            }
            if (retry.isSuccess) return Jsoup.parse(retry.getOrThrow())
        }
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
            "No se pudo cargar $url: ${web.exceptionOrNull()?.message}",
        )
        throw web.exceptionOrNull()
            ?: http.exceptionOrNull()
            ?: IllegalStateException("No se pudo cargar $url")
    }

    /** Detecta la pagina de bloqueo de Cloudflare. */
    private fun isBlocked(body: String): Boolean =
        body.contains("Sorry, you have been blocked") ||
                body.contains("Attention Required! | Cloudflare") ||
                body.contains("cf-browser-verification")

    /** Traduce la etiqueta de la tarjeta al tipo de contenido de CloudStream. */
    private fun cardType(badge: String?, url: String): TvType =
        when (badge?.trim()?.lowercase()) {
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
        // [MEJORA] poster: probar data-src, data-lazy-src y src, y limpiar el
        // sufijo -WxH que mete WordPress en los thumbnails.
        val img = this.selectFirst("img.card__poster") ?: this.selectFirst("img")
        var poster: String? = img?.attr("data-src")?.takeIf { it.isNotBlank() }
            ?: img?.attr("data-lazy-src")?.takeIf { it.isNotBlank() }
            ?: img?.attr("src")?.takeIf { it.isNotBlank() }
        poster = poster?.replace(Regex("-\\d+x\\d+"), "")
        if (poster?.startsWith("/") == true) poster = mainUrl + poster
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

    /**
     * [MEJORA] Extrae tarjetas desde el JSON-LD (`ItemList`) que el sitio
     * incrusta en algunas paginas. Es aditivo: si no hay JSON-LD o viene mal,
     * devuelve lista vacia y no afecta a los selectores CSS.
     */
    private fun parseJsonLdCards(doc: Document): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        doc.select("script[type=application/ld+json]").forEach { script ->
            val json = script.data()
            if (!json.contains("\"ItemList\"")) return@forEach
            try {
                val root = JSONObject(json)
                val graph = root.optJSONArray("@graph") ?: return@forEach
                for (i in 0 until graph.length()) {
                    val node = graph.getJSONObject(i)
                    if (node.optString("@type") != "ItemList") continue
                    val items = node.optJSONArray("itemListElement") ?: continue
                    for (j in 0 until items.length()) {
                        val item = items.getJSONObject(j)
                        val url = item.optString("url")
                        val title = item.optString("name")
                        var image = item.optString("image")
                        if (url.isBlank() || title.isBlank()) continue
                        if (image.startsWith("/")) image = mainUrl + image
                        val finalPoster = image.ifBlank { null }
                        val isMovie = url.contains("/pelicula/")
                        val isAnime = url.contains("/anime/") || url.contains("/animes/")
                        when {
                            isAnime -> results.add(
                                newAnimeSearchResponse(title, url, TvType.Anime) {
                                    this.posterUrl = finalPoster
                                },
                            )

                            isMovie -> results.add(
                                newMovieSearchResponse(title, url, TvType.Movie) {
                                    this.posterUrl = finalPoster
                                },
                            )

                            else -> results.add(
                                newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                                    this.posterUrl = finalPoster
                                },
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e(SoloLatinoWeb.TAG, "JSON-LD: ${e.message}")
            }
        }
        return results
    }

    /**
     * [MEJORA] Combina tarjetas del JSON-LD con las de los selectores CSS y
     * deduplica por URL. Los selectores CSS siguen mandando si no hay JSON-LD.
     */
    private fun cards(document: Element): List<SearchResponse> {
        val doc: Document = when (document) {
            is Document -> document
            else -> document.ownerDocument() ?: Jsoup.parse("")
        }
        val fromJsonLd = parseJsonLdCards(doc)
        val fromCards = document.select("div.card").mapNotNull { it.toSearchResult() }
        return (fromJsonLd + fromCards)
            .filter { it.name.isNotBlank() && it.url.isNotBlank() }
            .distinctBy { it.url }
    }

    // ---------- main page ----------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val separator = if (request.data.contains("?")) "&" else "?"
        val document = document("$mainUrl/${request.data}${separator}page=$page")
        // El sitio marca la siguiente pagina con <link rel="next">.
        val hasNext = document.selectFirst("link[rel=next]") != null
        val list = cards(document)

        // [MEJORA] Sagas: solo en la primera pagina y en la primera categoria,
        // para no repetirlas en cada categoria ni en cada pagina.
        if (page == 1 && request.data == "peliculas") {
            val sagas = runCatching { getSagas() }.getOrDefault(emptyList())
            if (sagas.isNotEmpty()) {
                return newHomePageResponse(
                    listOf(
                        HomePageList("🔥 Sagas", sagas, isHorizontalImages = false),
                        HomePageList(request.name, list, isHorizontalImages = false),
                    ),
                    hasNext = hasNext,
                )
            }
        }

        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = list,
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
     * Busqueda "inteligente": primero se hace la busqueda directa (aqui, para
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
        // [MEJORA] Las sagas no son fichas del sitio: se resuelven desde el
        // JSON remoto.
        if (url.contains("/saga/")) {
            return loadSaga(url)
        }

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

        // [MEJORA] Recomendaciones: combinar el selector propio con el del
        // otro plugin y deduplicar por URL.
        val recommendations = (
                document.select("div[id*=scroll-related] div.card")
                    .mapNotNull { it.toSearchResult() } +
                        (document.selectFirst("h2:matchesOwn((?i)Relacionadas|Recomendadas|Similares)")
                            ?.parent()
                            ?.select(".scroll-row .card")
                            ?.mapNotNull { it.toSearchResult() }
                            ?: emptyList())
                ).distinctBy { it.url }

        // [MEJORA] Deteccion de anime: ademas de la URL, mirar badges, campos
        // de detalle y tags. Algunas series de anime viven bajo /serie/.
        val isAnimeByUrl = url.contains("/anime/") || url.contains("/animes/")
        val isAnimeByPage = document.selectFirst(".badge-anime") != null ||
                document.select(".detail-field span").any { it.text().equals("anime", true) } ||
                document.select(".tags a").any { it.text().contains("anime", true) }
        val isAnime = isAnimeByUrl || isAnimeByPage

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

        // [MEJORA] Anime: si la pagina es de anime, devolver TvType.Anime con la
// lista de episodios. Se usa newTvSeriesLoadResponse (que si existe en tu
// version de CloudStream) en vez de newAnimeLoadResponse, que requiere
// addEpisodes y no esta disponible aqui.
        return when {
            isAnime && episodes.size > 1 ->
                newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
                    this.posterUrl = poster
                    this.backgroundPosterUrl = background ?: poster
                    this.plot = description ?: ""
                    this.tags = tags
                    this.year = year
                    this.recommendations = recommendations
                }

            isAnime && episodes.size <= 1 ->
                newMovieLoadResponse(
                    title,
                    url,
                    TvType.AnimeMovie,
                    episodes.firstOrNull()?.data ?: url,
                ) {
                    this.posterUrl = poster
                    this.backgroundPosterUrl = background ?: poster
                    this.plot = description ?: ""
                    this.tags = tags
                    this.year = year
                    this.recommendations = recommendations
                }

            url.contains("/pelicula/") ->
                newMovieLoadResponse(title, url, TvType.Movie, url) {
                    this.posterUrl = poster
                    this.backgroundPosterUrl = background ?: poster
                    this.plot = description ?: ""
                    this.tags = tags
                    this.year = year
                    this.recommendations = recommendations
                }

            else ->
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

    /**
     * [MEJORA] Carga una saga como serie: cada pelicula es un episodio.
     *
     * Las primeras [SAGA_WEB_LIMIT] peliculas se abren en el navegador para
     * sacar titulo/poster/descripcion reales; el resto se dejan con los datos
     * del JSON para no encadenar decenas de cargas de WebView (el
     * `loadTimeoutMs` de CloudStream se quedaria corto).
     */
    private suspend fun loadSaga(url: String): LoadResponse? {
        val index = url.substringAfter("/saga/").toIntOrNull() ?: return null
        val saga = getSagasRaw().getOrNull(index) ?: return null

        val episodes = saga.movies?.mapIndexedNotNull { i, movie ->
            val movieUrl = movie.url ?: return@mapIndexedNotNull null
            // Las ultimas peliculas no se abren en el navegador.
            if (i >= SAGA_WEB_LIMIT) {
                return@mapIndexedNotNull newEpisode(movieUrl) {
                    this.name = movie.name ?: "Pelicula ${i + 1}"
                    this.posterUrl = saga.poster
                    this.episode = i + 1
                    this.season = 1
                }
            }
            try {
                val doc = document(movieUrl)
                val realTitle = doc.selectFirst("meta[property=og:title]")?.attr("content")
                    ?.substringBefore("|")?.trim()
                    ?.replace(Regex("^Ver\\s+", RegexOption.IGNORE_CASE), "")
                    ?.replace(Regex("\\s+Online.*$", RegexOption.IGNORE_CASE), "")
                    ?: movie.name ?: "Pelicula ${i + 1}"
                val realPoster =
                    doc.selectFirst("meta[property=og:image]")?.attr("content") ?: saga.poster
                val realDesc = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
                newEpisode(movieUrl) {
                    this.name = realTitle
                    this.description = realDesc
                    this.posterUrl = realPoster
                    this.episode = i + 1
                    this.season = 1
                }
            } catch (_: Exception) {
                newEpisode(movieUrl) {
                    this.name = movie.name ?: "Pelicula ${i + 1}"
                    this.posterUrl = saga.poster
                    this.episode = i + 1
                    this.season = 1
                }
            }
        } ?: emptyList()

        return newTvSeriesLoadResponse(saga.title ?: "Saga", url, TvType.TvSeries, episodes) {
            this.posterUrl = saga.poster
            this.plot = saga.description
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
            // Ademas se ofrece el reproductor externo: el extractor de
            // CloudStream lo sabe resolver y sirve de alternativa si el
            // enlace directo no se reproduce.
            val embed = links.firstOrNull { it.kind == SoloLatinoKind.EMBED }
            if (embed != null) {
                runCatching {
                    loadExtractor(embed.url, embed.referer, subtitleCallback, callback)
                }
            }
            return true
        }
        var found = false
        for (link in links) {
            // Reproductores externos (Voe, Streamwish, Vidhide...): los
            // resuelve el extractor que CloudStream ya trae.
            found = loadExtractor(link.url, link.referer, subtitleCallback, callback) || found
        }
        return found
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