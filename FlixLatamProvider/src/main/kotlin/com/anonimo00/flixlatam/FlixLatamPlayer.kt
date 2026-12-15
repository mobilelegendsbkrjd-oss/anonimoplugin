package com.anonimo00.flixlatam

import android.util.Log
import com.anonimo00.shared.Embed69
import com.anonimo00.shared.PackedPlayer
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** Enlace de reproduccion de un servidor (ya descifrado). */
internal data class FlixLatamLink(
    val name: String,
    val url: String,
    /** Pagina que reproduce el enlace (los extractores de CloudStream la usan como referer). */
    val referer: String,
    /** true si la URL ya es una playlist HLS resuelta. */
    val direct: Boolean = false,
    /** Cabeceras necesarias para pedir la playlist. */
    val headers: Map<String, String> = emptyMap(),
)

/**
 * Resolutor de enlaces de flixlatam.com.
 *
 * El sitio usa el tema Dooplay, cuyo reproductor (`/vidurl/<id>/`) es una
 * pagina de EMBED69 con la lista de servidores embebida en el HTML: los
 * enlaces van cifrados con AES-256-CBC y la clave se deriva de
 * `LINK_CHALLENGE` + `LINK_SALT`. Todo eso lo resuelve [Embed69], que ademas
 * sabe pasar el reto de Anubis por si el sitio lo activa.
 *
 * Los enlaces resultantes apuntan a reproductores externos (Voe, Streamwish,
 * Vidhide...) que CloudStream ya sabe resolver, asi que se les pasa al
 * extractor que corresponda.
 */
internal object FlixLatamPlayer {
    private const val BASE = "https://flixlatam.com"

    /** Id del contenido en el formato antiguo (`embed.php?customid=<id>`). */
    private val CUSTOM_ID_REGEX = Regex("""customid=([^&"']+)""")

    /**
     * XuPalace cambio de `/embed.php?customid=<id>` a `/video/<id>/`.
     * El dominio ahora redirige a EMBED69, donde el identificador valido se
     * sirve en `/f/<id>`.
     */
    private val XUPALACE_VIDEO_REGEX = Regex(
        """xupalace\.org/video/((?:tt\d+)(?:-[^/?#]+)?)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Resuelve los servidores de una pelicula o de un episodio.
     *
     * @param pageUrl url de la ficha (`/pelicula/...`, `/serie/...` o
     *                `/anime/...`), incluida la de un episodio.
     */
    suspend fun resolve(pageUrl: String): List<FlixLatamLink> {
        val page = try {
            app.get(pageUrl).document
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IllegalStateException(
                "No se pudo leer la pagina $pageUrl: ${e.message}",
            )
        }
        // El sitio ha usado varias formas de reproductor: `/vidurl/<id>/`,
        // `embed69.org/f/<id>/`, `xupalace.org/embed.php?customid=<id>` y
        // `xupalace.org/video/<id>/`. XuPalace redirige ahora a EMBED69, por
        // lo que todas se normalizan al formato vigente `/f/<id>`.
        val playerPath = page
            .selectFirst(
                "iframe[src*=/vidurl/], iframe[src*='embed69.org/f/'], " +
                    "iframe[src*='embed.php?customid='], iframe[src*='xupalace.org']",
            )
            ?.attr("src")
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("No se ha encontrado el reproductor en $pageUrl")
        val playerUrl = normalizePlayer(playerPath)
        val servers = resolveServers(playerUrl, pageUrl)
        if (servers.isEmpty()) {
            throw IllegalStateException(
                "El reproductor $playerUrl no ha devuelto ningun servidor",
            )
        }

        val links = LinkedHashMap<String, FlixLatamLink>()
        for (server in servers) {
            // Los dominios rotados de VidHide no los reconoce ningun
            // extractor de CloudStream, pero su propio JavaScript publica el
            // HLS. Se resuelve aqui para entregar una playlist reproducible.
            //
            // Un mirror caido no puede tirar el resto: cada servidor se
            // resuelve por separado y, si falla, se sigue con el siguiente.
            var resolved = false
            if (isPackedHost(server.url)) {
                val sources = try {
                    PackedPlayer.resolve(server.url, server.referer)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(
                        "FlixLatam",
                        "No se pudo leer el reproductor ${server.url}: ${e.message}",
                    )
                    emptyList()
                }
                for (source in sources) {
                    if (!source.isPlaylist) continue
                    resolved = true
                    links.putIfAbsent(
                        source.url,
                        FlixLatamLink(
                            name = "${server.name} [${source.key.uppercase()}]",
                            url = source.url,
                            referer = source.referer,
                            direct = true,
                            headers = mapOf("User-Agent" to PackedPlayer.DESKTOP_USER_AGENT),
                        ),
                    )
                }
            }

            // Si el JavaScript no se pudo leer, se entrega el enlace original:
            // lo pueden resolver los extractores de CloudStream.
            if (!resolved) {
                links.putIfAbsent(
                    server.url,
                    FlixLatamLink(
                        name = server.name,
                        url = Embed69.fixHost(server.url),
                        referer = server.referer,
                    ),
                )
            }
        }
        return links.values.toList()
    }

    /**
     * Lee los servidores del reproductor EMBED69.
     *
     * Si el reproductor falla (reto de Anubis, caida puntual) se reintenta una
     * vez: sin esta reserva el proveedor se queda sin enlaces.
     */
    private suspend fun resolveServers(
        playerUrl: String,
        referer: String,
    ): List<com.anonimo00.shared.EmbedLink> {
        var last: Exception? = null
        for (attempt in 1..2) {
            try {
                return Embed69.resolve(playerUrl, referer, fixHosts = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
                Log.w("FlixLatam", "Fallo al leer el reproductor (intento $attempt): ${e.message}")
                delay(1200L * attempt)
            }
        }
        throw last ?: IllegalStateException("No se pudo leer el reproductor $playerUrl")
    }

    /**
     * Convierte la url del reproductor al formato de embed69 (`/f/<id>`), que
     * es el que sabe resolver [Embed69].
     */
    private fun normalizePlayer(url: String): String {
        val absolute = if (url.startsWith("http")) url else "$BASE$url"
        val videoId = XUPALACE_VIDEO_REGEX.find(absolute)?.groupValues?.get(1)
        if (!videoId.isNullOrBlank()) return "https://embed69.org/f/$videoId"
        val customId = CUSTOM_ID_REGEX.find(absolute)?.groupValues?.get(1)
        if (!customId.isNullOrBlank()) return "https://embed69.org/f/$customId"
        return absolute
    }

    /** Hosts de la familia VidHide que publican el HLS en JavaScript empaquetado. */
    private fun isPackedHost(url: String): Boolean =
        PACKED_HOSTS.any { url.contains(it, ignoreCase = true) }

    private val PACKED_HOSTS = listOf(
        "morencius.com",
        "minochinos.com",
        "mivalyo.com",
        "dinisglows.com",
        "dhtpre.com",
        "vidhide.com",
        "vidhidepro.com",
    )
}
