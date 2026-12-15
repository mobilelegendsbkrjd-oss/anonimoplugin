package com.anonimo00.shared

import android.util.Log
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.core.type.TypeReference
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mapper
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
import java.net.URLEncoder

// ------------------------------------------------------------------- modelos

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class ApiImages(
    val poster: String? = null,
    val backdrop: String? = null,
    val logo: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class ApiPost(
    @JsonProperty("_id") val id: Int? = null,
    val title: String? = null,
    val overview: String? = null,
    val slug: String? = null,
    val images: ApiImages? = null,
    val rating: String? = null,
    val genres: List<Int> = emptyList(),
    val type: String? = null,
    val release_date: String? = null,
    val runtime: String? = null,
    val original_title: String? = null,
    val season_number: Int? = null,
    val episode_number: Int? = null,
    val show_id: String? = null,
    val vote_average: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class ApiPagination(
    val current_page: Int? = null,
    val last_page: Int? = null,
    val total: Int? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class ApiPostsData(
    val posts: List<ApiPost> = emptyList(),
    val pagination: ApiPagination? = null,
    val seasons: List<String> = emptyList(),
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class ApiPostsResponse(val data: ApiPostsData? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class ApiSingleResponse(val data: ApiPost? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class ApiEpisodeData(
    val episode: ApiPost? = null,
    val serie: ApiPost? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class ApiEpisodeResponse(val data: ApiEpisodeData? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class ApiEmbed(
    val url: String? = null,
    val server: String? = null,
    val lang: String? = null,
    val quality: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class ApiPlayerData(
    val embeds: List<ApiEmbed> = emptyList(),
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class ApiPlayerResponse(val data: ApiPlayerData? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class ApiTaxonomy(
    val name: String? = null,
    val slug: String? = null,
)

// ------------------------------------------------------------------ base

/**
 * Base para los sitios que usan la API FastAPI de WordPress (la misma en
 * gnula.la y cinecalidad.org):
 *
 *  - `GET {api}/listing/{postType}?page=N&postType={postType}&postsPerPage=24`
 *  - `GET {api}/search?q=...&postType=any&postsPerPage=24`
 *  - `GET {api}/single/{postType}?slug=...&postType={postType}`
 *  - `GET {api}/single/episodes/list?_id={showId}&season=N&page=1&postsPerPage=8`
 *  - `GET {api}/single/episodes?slug=...&postType=episodes`
 *  - `GET {api}/player?postId={id}&demo=0`
 *
 * Ojo: el tramo `/listing/{x}` no filtra nada, el filtro real es el parametro
 * `postType`, asi que hay que enviar los dos.
 */
abstract class FastApiProvider : MainAPI() {
    /** La API responde rapido: se puede usar en la busqueda rapida de la app. */
    override val hasQuickSearch = true
    /**
     * Margen para la carga de enlaces: la entrada puede traer varios
     * reproductores y cada uno se resuelve por separado (el de vimeos, que
     * hay que desempaquetar, suele ser el mas lento).
     */
    override val loadLinksTimeoutMs: Long = 180_000
    /** Url del sitio (sin barra final). */
    protected abstract val siteUrl: String

    /** Base de la API, por ejemplo `https://gnula.la/wp-api/v1`. */
    protected abstract val apiBase: String

    /** Base de las imagenes (el sitio las da relativas a esta). */
    protected abstract val imageBase: String

    /** Tipo de contenido de CloudStream al que corresponde cada `postType`. */
    protected abstract fun typeOf(postType: String): TvType

    /** Url publica de una entrada. */
    protected abstract fun urlOf(postType: String, slug: String): String

    /** `postType` a partir de la url publica. */
    protected abstract fun postTypeOf(url: String): String

    // ---------- helpers ----------

    private fun posterOf(post: ApiPost): String? {
        val path = post.images?.poster ?: return null
        if (path.startsWith("http")) return path
        return imageBase + path
    }

    private fun yearOf(post: ApiPost): Int? =
        post.release_date?.take(4)?.toIntOrNull()
            ?: Regex("""\((\d{4})\)$""").find(post.title ?: "")?.groupValues?.get(1)?.toIntOrNull()

    private fun scoreOf(post: ApiPost): Score? {
        val rating = post.rating?.toDoubleOrNull() ?: return null
        return Score.from(rating, 10)
    }

    /** Nombres de los generos, que la API devuelve como identificadores. */
    private suspend fun genreNames(): Map<Int, String> {
        val html = runCatching { app.get(siteUrl).text }.getOrElse {
            Log.w(name, "No se pudo leer la pagina del sitio para los generos: ${it.message}")
            return emptyMap()
        }
        val json = GENRES_REGEX.find(html)?.groupValues?.get(1) ?: return emptyMap()
        return runCatching {
            mapper.readValue(json, object : TypeReference<Map<Int, ApiTaxonomy>>() {})
        }.getOrElse {
            Log.w(name, "El mapa de generos del sitio no es un JSON valido: ${it.message}")
            emptyMap()
        }.mapNotNull { (id, tax) ->
            tax.name?.let { id to it }
        }.toMap()
    }

    // ---------- busqueda ----------

    override suspend fun search(query: String): List<SearchResponse> =
        SearchHelper.smartSearch(name, query) { searchPage(it, 1) }

    /** Busqueda rapida: sin peticiones extra a TMDB mientras se escribe. */
    override suspend fun quickSearch(query: String): List<SearchResponse> =
        SearchHelper.quickSearch(name, query) { searchPage(it, 1) }

    /**
     * Busqueda paginada: la app la usa para poder "expandir" los resultados de
     * un proveedor en la vista de busqueda.
     */
    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val list = searchPage(query, page)
        // La API no devuelve la paginacion en las busquedas, asi que se deduce
        // de si la pagina viene llena.
        return newSearchResponseList(list, list.size >= POSTS_PER_PAGE)
    }

    private suspend fun searchPage(query: String, page: Int): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val response = app.get(
            "$apiBase/search?q=$encoded&postType=any&postsPerPage=$POSTS_PER_PAGE&page=$page"
        )
        val posts = response.parsedSafe<ApiPostsResponse>()?.data?.posts
        if (posts == null) {
            Log.w(name, "La busqueda \"$query\" no devolvio datos utilizables (codigo ${response.code})")
            return emptyList()
        }
        return posts.mapNotNull { it.toSearchResponse() }
    }

    // ---------- portada ----------

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest,
    ): com.lagradost.cloudstream3.HomePageResponse {
        val postType = request.data
        val response = app.get(
            "$apiBase/listing/$postType?page=$page&orderBy=date&order=desc" +
                "&postType=$postType&postsPerPage=24"
        )
        val data = response.parsedSafe<ApiPostsResponse>()?.data
        if (data == null) {
            Log.w(name, "El listado ${request.data} (pagina $page) no devolvio datos utilizables (codigo ${response.code})")
        }
        val list = data?.posts?.mapNotNull { it.toSearchResponse() } ?: emptyList()
        val current = data?.pagination?.current_page ?: 1
        val last = data?.pagination?.last_page ?: 1
        return newHomePageResponse(
            request.name,
            list,
            current < last,
        )
    }

    // ---------- ficha ----------

    override suspend fun load(url: String): LoadResponse? {
        val postType = postTypeOf(url)
        val slug = url.trimEnd('/').substringAfterLast('/')
        val post = fetchSingle(postType, slug) ?: return null
        val title = post.title?.trim()?.takeIf { it.isNotEmpty() } ?: return null

        return if (postType == "episodes") {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodesOf(post)) {
                this.posterUrl = posterOf(post)
                this.plot = post.overview ?: ""
                this.year = yearOf(post)
                this.score = scoreOf(post)
            }
        } else if (postType == "movies") {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = posterOf(post)
                this.plot = post.overview ?: ""
                this.year = yearOf(post)
                this.score = scoreOf(post)
            }
        } else {
            newTvSeriesLoadResponse(title, url, typeOf(postType), episodesOf(post)) {
                this.posterUrl = posterOf(post)
                this.plot = post.overview ?: ""
                this.year = yearOf(post)
                this.score = scoreOf(post)
            }
        }
    }

    /** Episodios de una serie (o de un anime). */
    private suspend fun episodesOf(show: ApiPost): List<com.lagradost.cloudstream3.Episode> {
        val showId = show.id ?: run {
            Log.w(name, "La entrada \"${show.title}\" no tiene id, no se pueden pedir sus episodios")
            return emptyList()
        }
        val seasons = fetchSeasons(showId)
        val episodes = mutableListOf<com.lagradost.cloudstream3.Episode>()
        for (season in seasons) {
            val response = app.get(
                "$apiBase/single/episodes/list?_id=$showId&season=$season&page=1&postsPerPage=100"
            )
            val posts = response.parsedSafe<ApiPostsResponse>()?.data?.posts
            if (posts == null) {
                Log.w(name, "No se pudieron leer los episodios de la temporada $season (codigo ${response.code})")
                continue
            }
            for (post in posts) {
                val slug = post.slug ?: continue
                episodes += newEpisode(urlOf("episodes", slug)) {
                    this.name = post.title
                    this.season = post.season_number ?: season
                    this.episode = post.episode_number
                    this.posterUrl = post.images?.poster?.let {
                        if (it.startsWith("http")) it else imageBase + it
                    }
                }
            }
        }
        if (episodes.isEmpty()) {
            Log.w(name, "La entrada \"${show.title}\" no devolvio ningun episodio")
        }
        return episodes
    }

    private suspend fun fetchSeasons(showId: Int): List<Int> {
        val response = app.get(
            "$apiBase/single/episodes/list?_id=$showId&season=1&page=1&postsPerPage=100"
        )
        val data = response.parsedSafe<ApiPostsResponse>()?.data
        if (data == null) {
            Log.w(name, "No se pudieron leer las temporadas de la entrada $showId (codigo ${response.code})")
            return listOf(1)
        }
        val seasons = data.seasons.mapNotNull { it.toIntOrNull() }.distinct().sorted()
        return seasons.ifEmpty { listOf(1) }
    }

    private suspend fun fetchSingle(postType: String, slug: String): ApiPost? {
        val response = app.get("$apiBase/single/$postType?slug=$slug&postType=$postType")
        val post = response.parsedSafe<ApiSingleResponse>()?.data
        if (post == null) {
            Log.w(name, "No se pudo leer la ficha $postType/$slug (codigo ${response.code})")
        }
        return post
    }

    // ---------- enlaces ----------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val postType = postTypeOf(data)
        val slug = data.trimEnd('/').substringAfterLast('/')

        val postId = if (postType == "episodes") {
            app.get("$apiBase/single/episodes?slug=$slug&postType=episodes")
                .parsedSafe<ApiEpisodeResponse>()?.data?.episode?.id
        } else {
            fetchSingle(postType, slug)?.id
        }
        if (postId == null) {
            Log.w(name, "No se encontro el id de la entrada $data, no hay reproductores que pedir")
            return false
        }

        val response = app.get("$apiBase/player?postId=$postId&demo=0")
        val player = response.parsedSafe<ApiPlayerResponse>()?.data
        if (player == null) {
            Log.w(name, "La API no devolvio los reproductores de $data (codigo ${response.code})")
            return false
        }
        if (player.embeds.isEmpty()) {
            Log.w(name, "La entrada $data no tiene ningun reproductor")
            return false
        }

        var emitted = 0
        // Se cuenta lo que se le pasa a la app: un extractor puede casar con
        // la url y no entregar ningun enlace.
        val linkCallback: (ExtractorLink) -> Unit = { link ->
            emitted++
            callback(link)
        }

        for (embed in player.embeds) {
            val raw = embed.url?.takeIf { it.isNotBlank() } ?: continue
            // La API devuelve algunos reproductores como ruta relativa (por
            // ejemplo "/embed.html?v=1"): hay que resolverlas contra el sitio,
            // si no se descartan y la entrada se queda sin enlaces.
            val url = if (raw.startsWith("http")) {
                raw
            } else {
                siteUrl.trimEnd('/') + "/" + raw.trimStart('/')
            }

            val name = listOfNotNull(
                embed.lang?.takeIf { it.isNotBlank() },
                embed.quality?.takeIf { it.isNotBlank() },
            ).joinToString(" ").ifEmpty { embed.server ?: "Server" }

            if (url.contains("vimeos.net") || url.contains("videoapp.zip")) {
                // vimeos entrega la playlist con un reto anti-bot y una
                // credencial que debe viajar en `X-XVS-Playback`. Algunos
                // reproductores de la API son ademas una pagina-envoltorio
                // (`videoapp.zip`) que contiene el iframe real de vimeos.
                val resolved = try {
                    resolveVimeosEmbed(url, data, subtitleCallback, linkCallback)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(name, "Fallo al resolver el reproductor de vimeos $url: ${e.message}")
                    false
                }
                if (!resolved) {
                    Log.w(name, "El reproductor de vimeos $url no devolvio ninguna fuente")
                }
            } else {
                // loadExtractor devuelve false cuando ningun extractor sabe
                // resolver esa url: hay que echarle el fallo al log para no
                // dejar la lista de enlaces vacia sin explicacion.
                val loaded = try {
                    loadExtractor(url, data, subtitleCallback, linkCallback)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(name, "Fallo al resolver el reproductor $url: ${e.message}")
                    false
                }
                if (!loaded) {
                    Log.w(name, "Ningun extractor pudo resolver el reproductor $url")
                }
            }
        }
        if (emitted == 0) {
            Log.w(name, "No se obtuvo ningun enlace para $data")
        }
        return emitted > 0
    }

    /**
     * Resuelve un reproductor de vimeos, directamente o envuelto en
     * `videoapp.zip`.
     *
     * El CDN exige dos cosas: un user-agent de escritorio y la credencial
     * `X-XVS-Playback` que entrega el reto `pg_challenge`. Sin las dos, la
     * playlist responde 403 aunque la URL sea correcta.
     */
    private suspend fun resolveVimeosEmbed(
        url: String,
        source: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        var embedUrl = url
        if (url.contains("videoapp.zip")) {
            val wrapper = app.get(
                url,
                headers = mapOf(
                    "Referer" to source,
                    "User-Agent" to Vimeos.DESKTOP_USER_AGENT,
                ),
            )
            val frame = wrapper.document.selectFirst("iframe[src]")
                ?.attr("src")
                ?.trim()
                ?.takeIf { it.startsWith("http") }
            if (frame == null) {
                Log.w(name, "El envoltorio $url no contiene un iframe de vimeos")
                return false
            }
            embedUrl = frame
        }

        val media = Vimeos.resolve(embedUrl, source) ?: return false
        val headers = buildMap {
            put("User-Agent", Vimeos.DESKTOP_USER_AGENT)
            media.playbackCredential?.let { put("X-XVS-Playback", it) }
        }
        callback(
            newExtractorLink(name, name, media.m3u8, ExtractorLinkType.M3U8) {
                this.referer = embedUrl
                this.headers = headers
            },
        )
        for ((language, subtitle) in media.subtitles) {
            subtitleCallback(SubtitleFile(language, subtitle))
        }
        return true
    }

    // ---------- conversores ----------

    private fun ApiPost.toSearchResponse(): SearchResponse? {
        val slug = this.slug ?: return null
        val postType = this.type ?: "movies"
        val url = urlOf(postType, slug)
        val title = this.title?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val tvType = typeOf(postType)
        val response = if (tvType == TvType.TvSeries) {
            newTvSeriesSearchResponse(title, url, tvType) {
                this.posterUrl = posterOf(this@toSearchResponse)
                this.year = yearOf(this@toSearchResponse)
                this.score = scoreOf(this@toSearchResponse)
            }
        } else {
            newMovieSearchResponse(title, url, tvType) {
                this.posterUrl = posterOf(this@toSearchResponse)
                this.year = yearOf(this@toSearchResponse)
                this.score = scoreOf(this@toSearchResponse)
            }
        }
        // La API no busca por este campo, asi que lo guardamos como alias para
        // que buscar "Finding Nemo" encuentre "Buscando a Nemo".
        SearchHelper.rememberAliases(
            name,
            response,
            original_title,
            title,
        )
        return response
    }

    companion object {
        /** Numero de resultados por pagina en el listado y la busqueda. */
        const val POSTS_PER_PAGE = 24

        /** El mapa de generos va dentro del `window.siteConfig` de la home. */
        private val GENRES_REGEX = Regex(
            """genres\s*:\s*(\{.*?\})\s*,\s*years\s*:""",
            RegexOption.DOT_MATCHES_ALL,
        )
    }
}
