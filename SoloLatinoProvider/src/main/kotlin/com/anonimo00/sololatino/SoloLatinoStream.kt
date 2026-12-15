package com.anonimo00.sololatino

import android.webkit.CookieManager
import com.lagradost.cloudstream3.utils.getAndUnpack
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI

/**
 * Resolutor de los reproductores externos que entrega el servidor EMBED69
 * (Voe, Streamwish, Vidhide...).
 *
 * Los reproductores publican varias calidades y dominios en su propio
 * javascript. Vidhide, por ejemplo, deja `hls2`, `hls3` y `hls4`: los dos
 * primeros son las fuentes directas del CDN, mientras que `hls4` es el proxy
 * `/stream/` del propio reproductor, que se queda colgado. Antes se devolvia
 * la primera peticion interceptada, asi que el reproductor se quedaba
 * cargando para siempre. Ahora se leen todas las fuentes de la pagina, se
 * descarta el proxy muerto y se comprueba en paralelo cuales responden.
 */
internal object SoloLatinoStream {

    /** Tiempo que se espera a cada reproductor antes de pasar al siguiente. */
    private const val TIMEOUT_MS = 8_000L

    /** Tiempo que se espera a que cargue la pagina del reproductor. */
    private const val LOAD_TIMEOUT_MS = 8_000L

    /** Tiempo maximo para comprobar que una fuente responde. */
    private const val VERIFY_TIMEOUT_MS = 3_000L

    /** Fuentes que el reproductor deja en su javascript. */
    private val SOURCE_REGEX = Regex("\"(hls\\d*|file)\"\\s*:\\s*\"([^\"]+)\"")

    /** Fuentes sueltas que no estan en el objeto `links`. */
    private val URL_REGEX = Regex("""https?://[^"'\s\\]+\.(?:m3u8|txt)(?:\?[^"'\s\\]*)?""")

    /**
     * Resuelve el reproductor [playerUrl] y devuelve todos los streams que
     * sirve. Se devuelven varias calidades/dominios porque no todos
     * responden y el reproductor de CloudStream puede elegir otro.
     *
     * @param name nombre del servidor (para el log y para el enlace).
     * @param playerUrl pagina del reproductor.
     * @param referer pagina desde la que se abre (algunos lo piden).
     */
    suspend fun resolve(name: String, playerUrl: String, referer: String?): List<SoloLatinoLink> {
        SoloLatinoWeb.interceptedStream = null
        SoloLatinoWeb.interceptedHeaders = emptyMap()
        val headers = referer?.let { mapOf("Referer" to it) } ?: emptyMap()
        if (!SoloLatinoWeb.loadOnce(playerUrl, headers, LOAD_TIMEOUT_MS)) {
            android.util.Log.w(
                SoloLatinoWeb.TAG,
                "No se pudo cargar el reproductor $playerUrl",
            )
            return emptyList()
        }

        // Primero se leen las fuentes del javascript de la pagina: es
        // inmediato y no hay que esperar a que el reproductor falle.
        val extracted = extractSources(SoloLatinoWeb.currentDom(), playerUrl)
        if (extracted.isNotEmpty()) {
            android.util.Log.d(
                SoloLatinoWeb.TAG,
                "streams de $name: " + extracted.joinToString { it.take(90) },
            )
            val links = extracted.map { url -> streamLink(name, url, playerUrl) }
            // El CDN rota los dominios: se entregan solo las fuentes que
            // contestan ahora mismo, para no ofrecer un enlace muerto.
            return keepWorking(links)
        }

        // Si la pagina no publica las fuentes, se espera a que el navegador
        // pida la playlist.
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val stream = SoloLatinoWeb.interceptedStream
            if (!stream.isNullOrBlank()) {
                val requestHeaders = SoloLatinoWeb.interceptedHeaders
                // El Referer bueno es la pagina del propio reproductor: el
                // `referer` que llega aqui es la pagina de EMBED69, no la del
                // CDN.
                val page = requestHeaders["referer"] ?: playerUrl
                android.util.Log.d(SoloLatinoWeb.TAG, "stream de $name: $stream")
                return listOf(
                    streamLink(
                        name,
                        stream,
                        page,
                        requestHeaders["origin"],
                        requestHeaders["cookie"],
                    ),
                )
            }
            delay(250)
        }
        android.util.Log.w(
            SoloLatinoWeb.TAG,
            "El reproductor $playerUrl no ha pedido ninguna playlist",
        )
        return emptyList()
    }

    /** Construye un enlace con las cabeceras que necesita el CDN. */
    private fun streamLink(
        name: String,
        url: String,
        referer: String,
        origin: String? = null,
        cookie: String? = null,
    ): SoloLatinoLink {
        val streamHeaders = buildMap {
            put("Referer", referer)
            // El reproductor de CloudStream usa su propio user-agent (y a
            // veces no manda cookies): muchos CDN los rechazan, asi que se
            // repite el del navegador.
            put("User-Agent", SoloLatinoWeb.browserUserAgent())
            origin?.let { put("Origin", it) }
            cookie?.let { put("Cookie", it) }
            // Cookies que tiene el navegador para ese dominio.
            runCatching { CookieManager.getInstance().getCookie(url) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { put("Cookie", it) }
        }
        // Un `.mp4` no puede entregarse como si fuera una playlist HLS.
        val kind = if (url.substringBefore('?').endsWith(".mp4", true)) {
            SoloLatinoKind.MP4
        } else {
            SoloLatinoKind.HLS
        }
        return SoloLatinoLink(
            name = name,
            url = url,
            kind = kind,
            referer = referer,
            headers = streamHeaders,
        )
    }

    /**
     * Saca las fuentes de la pagina. El javascript suele venir empaquetado
     * con el packer de Dean Edwards, asi que se desempaqueta antes.
     */
    private fun extractSources(html: String, pageUrl: String): List<String> {
        if (html.isBlank()) return emptyList()
        val unpacked = runCatching { getAndUnpack(html) }.getOrNull().orEmpty()
        val text = if (unpacked.isNotBlank()) unpacked else html
        val found = LinkedHashMap<String, String>()

        for (match in SOURCE_REGEX.findAll(text)) {
            val raw = match.groupValues[2].replace("\\/", "/")
            val source = absolute(raw, pageUrl) ?: continue
            if (!isStream(source)) continue
            found[source] = match.groupValues[1].lowercase()
        }
        for (match in URL_REGEX.findAll(text)) {
            val source = absolute(match.value.replace("\\/", "/"), pageUrl) ?: continue
            if (!isStream(source)) continue
            found.putIfAbsent(source, "url")
        }

        // `hls4` es el proxy `/stream/` del propio sitio: se queda colgado y
        // no se entrega nunca. Las demas son las fuentes directas del CDN.
        return found.entries
            .filterNot { isSiteProxy(it.key) }
            .sortedWith(compareBy { priority(it.value) })
            .map { it.key }
    }

    /**
     * El reproductor tambien publica el proxy del sitio (`<host>/stream/...`),
     * que nunca responde. Se descarta para no ofrecer un enlace muerto.
     */
    private fun isSiteProxy(url: String): Boolean {
        val path = runCatching { URI(url).path }.getOrNull() ?: return false
        return path.startsWith("/stream/")
    }

    /** Prioridad de cada fuente dentro del javascript del reproductor. */
    private fun priority(key: String): Int = when (key) {
        "hls2", "hls3", "file", "hls" -> 0
        "hls4" -> 3
        else -> 1
    }

    /**
     * Comprueba en paralelo que las fuentes responden.
     *
     * El CDN cambia de dominio y a veces deja una fuente muerta en la lista;
     * entregar solo las que contestan evita que el usuario elija un enlace
     * que no carga. Si no contesta ninguna (fallo puntual) se devuelven todas
     * para no perder la opcion.
     */
    private suspend fun keepWorking(links: List<SoloLatinoLink>): List<SoloLatinoLink> {
        if (links.size <= 1) return links
        val results = coroutineScope {
            links.map { link ->
                async {
                    val ok = withTimeoutOrNull(VERIFY_TIMEOUT_MS) {
                        runCatching {
                            SoloLatinoNet.requests.get(
                                link.url,
                                headers = link.headers,
                            ).code in 200..399
                        }.getOrDefault(false)
                    } ?: false
                    link to ok
                }
            }.awaitAll()
        }
        val working = results.filter { it.second }.map { it.first }
        if (working.size != links.size) {
            android.util.Log.d(
                SoloLatinoWeb.TAG,
                "fuentes que responden: " + working.joinToString { it.url.take(70) },
            )
        }
        return working.ifEmpty { links }
    }

    /** true si la url parece una playlist o un video. */
    private fun isStream(url: String): Boolean {
        val clean = url.substringBefore('?').lowercase()
        return clean.endsWith(".m3u8") ||
                clean.endsWith(".txt") ||
                clean.endsWith(".mp4") ||
                clean.contains("/stream/")
    }

    /** Convierte una url relativa del reproductor en absoluta. */
    private fun absolute(url: String, pageUrl: String): String? {
        if (url.isBlank()) return null
        if (url.startsWith("http://") || url.startsWith("https://")) return url
        if (url.startsWith("//")) return "https:$url"
        if (!url.startsWith("/")) return null
        val uri = runCatching { URI(pageUrl) }.getOrNull() ?: return null
        val scheme = uri.scheme ?: "https"
        val authority = uri.authority ?: return null
        return "$scheme://$authority$url"
    }
}