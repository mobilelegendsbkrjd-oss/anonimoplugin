package com.anonimo00.gnulaone

import android.util.Log
import com.anonimo00.shared.PackedPlayer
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
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.JsonAsString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.jsoup.nodes.Element

/**
 * Proveedor de ver.gnula.one (peliculas en espanol latino).
 *
 * WordPress con tema propio. En este host solo hay peliculas (no series).
 *
 * Ojo: la busqueda `/?s=` esta bloqueada por Cloudflare, asi que se usa el
 * endpoint de sugerencias del propio tema
 * (`wp-json/gnula/v1/suggest?q=`), que devuelve JSON.
 *
 * El reproductor son dos pasos: cada servidor lleva a una pagina intermedia
 * (`?trembed=N&trid=<id>&trtype=1`) que a su vez trae el iframe con el
 * reproductor real (Voe, Streamwish, Vidhide...).
 */
class VerGnulaProvider : MainAPI() {
    override var mainUrl = "https://ver.gnula.one"
    override var name = "Gnula (.one)"
    override var lang = "es"
    override val hasMainPage = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    /** La busqueda es una sola peticion: sirve para la busqueda rapida de la app. */
    override val hasQuickSearch = true

    /** La busqueda rapida reutiliza la busqueda normal. */
    override suspend fun quickSearch(query: String): List<SearchResponse> =
        SearchHelper.quickSearch(name, query) { siteSearch(it) }
    override val supportedTypes = setOf(TvType.Movie)

    /** Margen para la carga de enlaces: cada servidor tiene una pagina intermedia. */
    override val loadLinksTimeoutMs: Long = 180_000

    override val mainPage = mainPageOf(
        "peliculas/" to "Peliculas",
        "peliculas/latino/" to "Latino",
        "peliculas/castellano/" to "Castellano",
    )

    // ---------- helpers ----------

    private fun Element.toSearchResult(): SearchResponse? {
        val link = this.selectFirst("a.gn-card.gn-card--grid")?.attr("href")?.takeIf { it.isNotBlank() } ?: return null
        val title = this.selectFirst(".gn-card__cap .gn-card__t")?.text()?.trim()
            ?: this.selectFirst(".gn-card__poster img")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
            ?: return null
        val poster = this.selectFirst(".gn-card__poster img")?.attr("src")
        val year = this.selectFirst(".gn-card__cap .gn-card__y")?.text()?.trim()?.toIntOrNull()
        val score = this.selectFirst(".gn-card__over .gn-card__rating")?.text()?.trim()
            ?.replace(",", ".")?.toDoubleOrNull()?.let { Score.from(it, 10) }
        return newMovieSearchResponse(title, link, TvType.Movie) {
            this.posterUrl = fixUrlNull(poster)
            this.year = year
            this.score = score
        }
    }

    private fun cards(document: Element): List<SearchResponse> =
        document.select("a.gn-card.gn-card--grid").mapNotNull { it.toSearchResult() }

    // ---------- main page ----------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val document = app.get("$mainUrl/${request.data}page/$page/").document
        val hasNext = document.selectFirst(".gn-pagination a[href*=\"page=$((page + 1))\"]") != null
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

    /**
     * La busqueda normal (`/?s=`) la bloquea Cloudflare, asi que se usa el
     * endpoint de sugerencias del tema, que ya devuelve los resultados en JSON.
     */
    override suspend fun search(query: String): List<SearchResponse> =
        SearchHelper.smartSearch(name, query) { siteSearch(it) }

    /** Busqueda en el sitio (la usa [search] con consultas alternativas). */
    private suspend fun siteSearch(query: String): List<SearchResponse> {
        val encoded = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        val response = app.get("$mainUrl/wp-json/gnula/v1/suggest?q=$encoded")
        val array = runCatching { JSONArray(response.text) }.getOrElse {
            Log.w(name, "La busqueda \"$query\" no devolvio un JSON valido: ${it.message}")
            null
        } ?: return emptyList()
        val results = mutableListOf<SearchResponse>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val url = item.optString("url")
            val title = item.optString("title")
            if (url.isBlank() || title.isBlank()) continue
            results += newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = fixUrlNull(item.optString("thumb"))
                this.year = item.optString("year").toIntOrNull()
            }
        }
        return results
    }

    // ---------- load ----------

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url).document
        val title = document.selectFirst(".gn-movie__title h1 a")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.trim()
            ?: return null
        val poster = document.selectFirst(".gn-info__poster img")?.attr("src")
        val description = document.selectFirst(".gn-synopsis__text p")?.text()?.trim()
        val score = document.selectFirst(".gn-facts__rating strong")?.text()?.trim()
            ?.replace(",", ".")?.toDoubleOrNull()?.let { Score.from(it, 10) }
        val tags = document.select(".gn-genres a").map { it.text().trim() }.distinct()

        var year: Int? = null
        val facts = document.select(".gn-info__facts li")
        year = facts.firstOrNull { it.text().contains("/release/") }
            ?.selectFirst("a")?.text()?.trim()?.toIntOrNull()

        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = fixUrlNull(poster)
            this.plot = description ?: ""
            this.tags = tags
            this.year = year
            this.score = score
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
        val servers = document.select("a.gn-srv[href]")
        if (servers.isEmpty()) {
            Log.w(name, "La pagina $data no tiene ningun servidor")
            return false
        }

        var emitted = 0
        // Se cuenta lo que se le pasa a la app: un extractor puede casar con
        // la url y no entregar ningun enlace.
        val linkCallback: (ExtractorLink) -> Unit = { link ->
            emitted++
            callback(link)
        }

        for (server in servers) {
            val path = server.attr("href")
            if (path.isBlank()) continue
            val name = server.text().replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
                .ifEmpty { "Server" }

            // Pagina intermedia: devuelve el iframe con el reproductor real.
            val response = try {
                app.get(
                    if (path.startsWith("http")) path else "$mainUrl$path",
                    headers = mapOf("Referer" to data),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(name, "No se pudo leer la pagina intermedia del servidor $name: ${e.message}")
                null
            } ?: continue
            // El fragmento (#lang=SUB) solo lo usa el reproductor web: el
            // extractor de CloudStream lo tomaria como parte del codigo.
            val embed = response.document.selectFirst("div.Video iframe[src]")?.attr("src")
                ?.takeIf { it.isNotBlank() }
                ?.substringBefore("#")
            if (embed == null) {
                Log.w(name, "El servidor $name no devolvio ningun iframe")
                continue
            }
            if (!embed.startsWith("http")) {
                Log.w(name, "El servidor $name devolvio un iframe no valido: $embed")
                continue
            }

            // El servidor de vidara lo resuelve el propio proveedor: su API
            // publica el m3u8 en claro, pero el dominio principal responde 429
            // cuando se hacen varias consultas seguidas.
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
                continue
            }

            // loadExtractor devuelve false cuando ningun extractor sabe
            // resolver esa url. Tambien se cuenta lo entregado: un extractor
            // puede casar con la url y no pasar ningun enlace a la app.
            var delivered = 0
            val serverCallback: (ExtractorLink) -> Unit = { link ->
                delivered++
                linkCallback(link)
            }
            val loaded = try {
                loadExtractor(embed, data, subtitleCallback, serverCallback)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(name, "Fallo al resolver el reproductor $embed: ${e.message}")
                false
            }
            if (!loaded || delivered == 0) {
                Log.w(name, "Ningun extractor pudo resolver el reproductor $embed ($name)")
                // Los mirrors rotados no estan en la lista de extractores de
                // CloudStream, pero publican su playlist empaquetada.
                packedLinks(name, embed, data, serverCallback)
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

    companion object {
        private val VIDARA_MIRROR_REGEX = Regex("""var\s+MIRROR\s*=\s*['"]([^'"]+)['"]""")
    }
}

