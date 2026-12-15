package com.anonimo00.flixcorn

import android.util.Log
import com.anonimo00.shared.SearchHelper
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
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
import com.lagradost.nicehttp.JsonAsString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Proveedor de flixcorn.net (series y animes en espanol latino).
 *
 * Solo tiene series. Las temporadas son paginas aparte
 * (`/serie/<slug>/temporada-N.html`) y cada episodio tiene su propia pagina
 * (`/ver/<slug>/temporada-N/capitulo-M.html`).
 *
 * En la pagina del episodio cada servidor tiene un boton "LINK DIRECTO" que
 * apunta a `/external/<id>`; ese endpoint, llamado como AJAX, devuelve la url
 * real del reproductor. Para el servidor "Vidara" hay que pedir ademas el
 * `streaming_url` a su API, que devuelve el m3u8 en claro.
 */
class FlixCornProvider : MainAPI() {
    override var mainUrl = "https://www.flixcorn.net"
    override var name = "FlixCorn"
    override var lang = "es"
    override val hasMainPage = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    /** La busqueda es una sola peticion: sirve para la busqueda rapida de la app. */
    override val hasQuickSearch = true

    /** La busqueda rapida reutiliza la busqueda normal. */
    override suspend fun quickSearch(query: String): List<SearchResponse> =
        SearchHelper.quickSearch(name, query) { siteSearch(it) }
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Anime)

    /** Margen para la carga de enlaces: cada servidor se pide por separado. */
    override val loadLinksTimeoutMs: Long = 180_000

    override val mainPage = mainPageOf(
        "tendencias" to "Tendencias",
        "nueva-series-agregada" to "Novedades",
    )

    // ---------- helpers ----------

    private fun Element.toSearchResponse(): SearchResponse? {
        val link = this.selectFirst("a[href^=/serie/]")?.attr("href")?.takeIf { it.isNotBlank() } ?: return null
        val title = this.selectFirst("p.media-title")?.text()?.trim()
            ?: this.selectFirst("img[alt]")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
            ?: return null
        val poster = this.selectFirst("div.media-cover img[src]")?.attr("src")
        val meta = this.selectFirst("div.media-meta span")?.text()?.trim()
        return newTvSeriesSearchResponse(title, link, TvType.TvSeries) {
            this.posterUrl = fixUrlNull(poster)
            this.year = meta?.toIntOrNull()
        }
    }

    private fun cards(document: Element): List<SearchResponse> =
        document.select("a.media-card").mapNotNull { it.toSearchResponse() }

    // ---------- main page ----------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val document = app.get("$mainUrl/${request.data}").document
        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = cards(document),
                isHorizontalImages = false,
            ),
            hasNext = false,
        )
    }

    // ---------- search ----------

    override suspend fun search(query: String): List<SearchResponse> =
        SearchHelper.smartSearch(name, query) { siteSearch(it) }

    /** Busqueda en el sitio (la usa [search] con consultas alternativas). */
    private suspend fun siteSearch(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val document = app.get("$mainUrl/search?q=$encoded").document
        return cards(document)
    }

    // ---------- load ----------

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url).document
        val title = document.selectFirst("h1.fw-bold.lh-sm.mb-0")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.trim()
            ?: return null
        val poster = document.selectFirst("img.serie-poster[src]")?.attr("src")
        val description = document.selectFirst("p.glass.rounded-3.p-4.mb-0.lh-lg")?.text()?.trim()
        val tags = document.select("a.genre-link[href^=/genero/]").map { it.text().trim() }.distinct()

        var year: Int? = null
        var score: Score? = null
        for (item in document.select("div.serie-meta span.serie-meta-item")) {
            val text = item.text().trim()
            year = Regex("""\b(19|20)\d{2}\b""").find(text)?.groupValues?.get(0)?.toIntOrNull() ?: year
            score = Regex("""\d[.,]\d""").find(text)?.groupValues?.get(0)
                ?.replace(",", ".")?.toDoubleOrNull()?.let { Score.from(it, 10) } ?: score
        }

        val episodes = episodesOf(document, url)

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = fixUrlNull(poster)
            this.plot = description ?: ""
            this.tags = tags
            this.year = year
            this.score = score
        }
    }

    /** Episodios de todas las temporadas de la serie. */
    private suspend fun episodesOf(document: Element, url: String): List<com.lagradost.cloudstream3.Episode> {
        val episodes = mutableListOf<com.lagradost.cloudstream3.Episode>()
        val seasons = document.select("a.ep-pill[href*=/temporada-]").map { it.attr("href") }.distinct()
        val pages = if (seasons.isEmpty()) listOf(url) else seasons
        for (page in pages) {
            val list = if (page == url) document else app.get("$mainUrl$page").document
            for (row in list.select("div.ep-list a.ep-row[href*=/ver/]")) {
                val href = row.attr("href")
                val episode = row.attr("data-cap").toIntOrNull()
                val badge = row.selectFirst("div.ep-row-badge")?.text()?.trim()
                val title = row.selectFirst("div.ep-row-title")?.text()?.trim()
                val season = Regex("""-(\d+)/""").find(href)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                episodes += newEpisode(href) {
                    this.name = title ?: badge
                    this.season = season
                    this.episode = episode
                }
            }
        }
        return episodes
    }

    // ---------- links ----------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val document = app.get(data).document
        val rows = document.select("div.cap-server-row")
        if (rows.isEmpty()) {
            Log.w(name, "La pagina del episodio $data no tiene ningun servidor")
            return false
        }

        var emitted = 0
        // Se cuenta lo que se le pasa a la app: un extractor puede casar con
        // la url y no entregar ningun enlace.
        val linkCallback: (ExtractorLink) -> Unit = { link ->
            emitted++
            callback(link)
        }

        for (row in rows) {
            val name = row.selectFirst("span.cap-server-name")?.text()?.trim().orEmpty()
            val path = row.selectFirst("a.cap-btn--direct[href^=/external/]")?.attr("href")?.takeIf { it.isNotBlank() }
                ?: row.selectFirst("a.cap-btn--online[href^=/player/]")?.attr("href")?.takeIf { it.isNotBlank() }
                ?: continue

            // El endpoint /external/ solo responde JSON si se pide como AJAX.
            val response = try {
                app.get(
                    "$mainUrl$path",
                    headers = mapOf(
                        "X-Requested-With" to "XMLHttpRequest",
                        "Referer" to data,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(name, "No se pudo pedir el servidor $name ($path): ${e.message}")
                null
            } ?: continue
            val embed = response.text.trim().let { text ->
                if (text.startsWith("{")) {
                    runCatching { org.json.JSONObject(text).optString("url") }.getOrElse {
                        Log.w(name, "El servidor $name devolvio un JSON no valido: ${it.message}")
                        null
                    }
                } else {
                    Log.w(name, "El servidor $name no devolvio JSON (codigo ${response.code})")
                    null
                }
            } ?: continue
            if (!embed.startsWith("http")) {
                Log.w(name, "El servidor $name devolvio una url no valida: $embed")
                continue
            }

            if (embed.contains("vidara")) {
                val fileCode = embed.substringAfterLast("/e/").substringBefore("?")
                val playlist = vidaraStream(fileCode, embed)
                if (playlist == null) {
                    Log.w(name, "No se pudo resolver el servidor de vidara: $embed")
                    continue
                }
                linkCallback.invoke(
                    newExtractorLink(name, name, playlist, ExtractorLinkType.M3U8) {
                        this.referer = embed
                    }
                )
            } else {
                // loadExtractor devuelve false cuando ningun extractor sabe
                // resolver esa url.
                val loaded = try {
                    loadExtractor(embed, data, subtitleCallback, linkCallback)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(name, "Fallo al resolver el reproductor $embed: ${e.message}")
                    false
                }
                if (!loaded) {
                    Log.w(name, "Ningun extractor pudo resolver el reproductor $embed ($name)")
                }
            }
        }
        if (emitted == 0) {
            Log.w(name, "No se obtuvo ningun enlace para $data")
        }
        return emitted > 0
    }

    /** El servidor Vidara pide el m3u8 a su API, que lo devuelve en claro. */
    private suspend fun vidaraStream(fileCode: String, embedUrl: String): String? {
        val body = """{"filecode":"$fileCode","device":"web","codecs":[]}"""

        // Vidara publica un espejo (`MIRROR`) en la pagina del reproductor. La
        // API se llama en ese espejo: el dominio principal empieza a
        // responder 429 cuando se hacen varias consultas seguidas.
        val page = runCatching {
            app.get(embedUrl, headers = mapOf("Referer" to embedUrl)).text
        }.getOrNull().orEmpty()
        val mirror = VIDARA_MIRROR_REGEX.find(page)?.groupValues?.get(1)
        val apiOrigins = buildList {
            mirror?.let { add(it.substringBefore("/e/").trimEnd('/')) }
            add(embedUrl.substringBefore("/e/").trimEnd('/'))
            add("https://vidaraa.cc")
        }.filter { it.startsWith("http") }.distinct()

        for (apiOrigin in apiOrigins) {
            // La api limita las peticiones y responde 429 cuando hay demasiado
            // trafico: se espera y se reintenta antes de probar otro espejo.
            for (attempt in 1..3) {
                try {
                    val response = app.post(
                        "$apiOrigin/api/stream",
                        headers = mapOf(
                            "Content-Type" to "application/json",
                            "Referer" to embedUrl,
                            "Origin" to apiOrigin,
                        ),
                        data = null,
                        json = JsonAsString(body),
                    )
                    if (response.code == 429 && attempt < 3) {
                        Log.w(name, "La api de vidara ($apiOrigin) limita las peticiones; se reintenta")
                        delay(3000L * attempt)
                        continue
                    }
                    val json = runCatching { org.json.JSONObject(response.text) }.getOrNull()
                    val streaming = json?.optString("streaming_url")?.takeIf { it.isNotBlank() }
                    if (streaming != null) return streaming
                    Log.w(
                        name,
                        "La api de vidara ($apiOrigin) no devolvio streaming_url (HTTP ${response.code})",
                    )
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(name, "No se pudo pedir la api de vidara ($apiOrigin): ${e.message}")
                    break
                }
            }
        }
        Log.w(name, "No se pudo resolver el servidor de vidara: $embedUrl")
        return null
    }

    companion object {
        private val VIDARA_MIRROR_REGEX = Regex("""var\s+MIRROR\s*=\s*['"]([^'"]+)['"]""")
    }
}

