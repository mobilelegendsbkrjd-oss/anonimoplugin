package com.anonimo00.latanime

import android.util.Base64
import android.util.Log
import com.anonimo00.shared.PackedPlayer
import com.anonimo00.shared.SearchHelper
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Proveedor de latanime.org (animes en espanol latino).
 *
 * Laravel con Bootstrap. Solo tiene animes y cada temporada es un anime
 * distinto (`/anime/<slug>`), por lo que no hay concepto de temporada: la
 * ficha trae la lista de episodios (`/ver/<slug>-episodio-N`).
 *
 * Los reproductores estan en `a.play-video[data-player]`, que es la URL del
 * reproductor en base64 (sin cifrar). El sitio los mete en un iframe a traves
 * de su propio proxy (`/reproductor?url=<base64>`), que solo redirige.
 */
class LatanimeProvider : MainAPI() {
    override var mainUrl = "https://latanime.org"
    override var name = "Latanime"
    override var lang = "es"
    override val hasMainPage = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    /** La busqueda es una sola peticion: sirve para la busqueda rapida de la app. */
    override val hasQuickSearch = true

    /** La busqueda rapida reutiliza la busqueda normal. */
    override suspend fun quickSearch(query: String): List<SearchResponse> =
        SearchHelper.quickSearch(name, query) { siteSearch(it) }
    override val supportedTypes = setOf(TvType.Anime)

    override val mainPage = mainPageOf(
        "animes" to "Animes",
        "emision" to "En emision",
    )

    // ---------- helpers ----------

    private fun Element.toSearchResponse(): SearchResponse? {
        val link = this.selectFirst("a[href*=/anime/]")?.attr("href")?.takeIf { it.isNotBlank() } ?: return null
        val title = this.selectFirst("div.seriedetails h3.my-1")?.text()?.trim()
            ?: this.selectFirst("div.serieimg img")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
            ?: return null
        val poster = this.selectFirst("div.serieimg img")?.attr("data-src")?.takeIf { it.isNotBlank() }
            ?: this.selectFirst("div.serieimg img")?.attr("src")
        val year = this.select("div.seriedetails span").lastOrNull()?.text()?.trim()?.toIntOrNull()
        return newTvSeriesSearchResponse(title, link, TvType.Anime) {
            this.posterUrl = fixUrlNull(poster)
            this.year = year
        }
    }

    private fun cards(document: Element): List<SearchResponse> =
        document.select("a[href*=/anime/]").mapNotNull { it.toSearchResponse() }

    // ---------- main page ----------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val document = app.get("$mainUrl/${request.data}").document
        val hasNext = document.selectFirst(".page-item a.page-link[href*=\"page=$((page + 1))\"]") != null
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
        SearchHelper.smartSearch(name, query) { siteSearch(it) }

    /** Busqueda en el sitio (la usa [search] con consultas alternativas). */
    private suspend fun siteSearch(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val document = app.get("$mainUrl/buscar?q=$encoded").document
        return cards(document)
    }

    // ---------- load ----------

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url).document
        val title = document.selectFirst("h2.mojon3, .col-lg-9 h2")?.text()?.trim()
            ?: document.selectFirst("h2")?.text()?.trim()
            ?: return null
        val poster = document.selectFirst("img.img-fluid2")?.attr("src")?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")
        val description = document.selectFirst("p.my-2.opacity-75")?.text()?.trim()
        val tags = document.select("a[href*=/genero/] div.btn").map { it.text().trim() }.distinct()

        var year: Int? = null
        var episodes = 0
        for (paragraph in document.select("p")) {
            val text = paragraph.text()
            year = Regex("""\b(19|20)\d{2}\b""").find(text)?.groupValues?.get(0)?.toIntOrNull() ?: year
            episodes = Regex("""Episodios:\s*(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()
                ?: episodes
        }

        val episodeList = document.select("a[href*=/ver/]").mapIndexed { index, link ->
            val href = link.attr("href")
            val number = Regex("""-episodio-(\d+)""").find(href)?.groupValues?.get(1)?.toIntOrNull()
                ?: (index + 1)
            newEpisode(href) {
                this.name = link.text().trim().substringAfterLast("-episodio-").let { "Episodio $it" }
                this.season = 1
                this.episode = number
            }
        }

        return newTvSeriesLoadResponse(title, url, TvType.Anime, episodeList) {
            this.posterUrl = fixUrlNull(poster)
            this.plot = description ?: ""
            this.tags = tags
            this.year = year
        }
    }

    // ---------- links ----------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val document = app.get(data).document
        val players = document.select("a.play-video[data-player]")
        if (players.isEmpty()) {
            Log.w(name, "La pagina del episodio $data no tiene ningun reproductor")
            return false
        }

        var emitted = 0
        // Se cuenta lo que se le pasa a la app: un extractor puede casar con
        // la url y no entregar ningun enlace.
        val linkCallback: (ExtractorLink) -> Unit = { link ->
            emitted++
            callback(link)
        }

        for (player in players) {
            val encoded = player.attr("data-player")
            if (encoded.isBlank()) continue
            // El atributo es la url del reproductor en base64, sin cifrar.
            val url = runCatching {
                String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
            }.getOrElse {
                Log.w(name, "No se pudo decodificar el reproductor en base64: ${it.message}")
                null
            } ?: continue
            if (!url.startsWith("http")) {
                Log.w(name, "Reproductor con url no valida en $data: $url")
                continue
            }

            val name = player.text().trim().ifEmpty { "Server" }
            // loadExtractor devuelve false cuando ningun extractor sabe
            // resolver esa url: antes se devolvia true sin comprobar nada y
            // la app se quedaba con una lista de enlaces vacia.
            val loaded = try {
                loadExtractor(url, data, subtitleCallback, linkCallback)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(name, "Fallo al resolver el reproductor $url: ${e.message}")
                false
            }
            if (!loaded) {
                Log.w(name, "Ningun extractor pudo resolver el reproductor $url ($name)")
                // Los mirrors rotados no estan en la lista de extractores de
                // CloudStream, pero publican su playlist empaquetada.
                packedLinks(name, url, data, linkCallback)
            }
        }
        if (emitted == 0) {
            Log.w(name, "No se obtuvo ningun enlace para $data")
        }
        return emitted > 0
    }

    /**
     * Resuelve un reproductor que publica su playlist empaquetada.
     *
     * Los mirrors de StreamWish y de la familia VidHide no estan en la lista
     * de extractores de CloudStream, pero su JavaScript publica la playlist.
     */
    private suspend fun packedLinks(
        serverName: String,
        url: String,
        source: String,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val sources = try {
            PackedPlayer.resolve(url, source)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(name, "No se pudo leer el reproductor empaquetado $url: ${e.message}")
            return false
        }
        var delivered = false
        for (packed in sources) {
            val clean = packed.url.substringBefore('?').lowercase()
            if (!clean.endsWith(".m3u8") && !clean.contains("/m3u8/")) continue
            callback(
                newExtractorLink(serverName, serverName, packed.url, ExtractorLinkType.M3U8) {
                    this.referer = packed.referer
                    this.headers = mapOf("User-Agent" to PackedPlayer.DESKTOP_USER_AGENT)
                },
            )
            delivered = true
        }
        if (!delivered) Log.w(name, "El reproductor $url no publico ninguna playlist HLS")
        return delivered
    }
}

