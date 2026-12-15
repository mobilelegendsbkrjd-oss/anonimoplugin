package com.anonimo00.shared

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.getAndUnpack
import okhttp3.FormBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI

/**
 * Reproductor vimeos.net (`https://vimeos.net/embed-<id>.html`).
 *
 * Historically the page included the JavaScript packed with P.A.C.K.E.R and
 * the sources could be read after unpacking it. Current pages use a small
 * anti-bot form: the first GET returns a `playback` form containing signed
 * fields (`pg_challenge`, `pg_credential`, etc.). Submitting that form with
 * the same cookies and Referer returns the player page with
 * `window.VIDAPI_CF_STREAM_RESPONSE`, whose JSON contains the HLS URL.
 *
 * Both formats are supported so cached embeds and old episodes keep working.
 */
object Vimeos {
    private val FILE_REGEX = Regex("""file\s*:\s*"(https?://[^"]+)"""")
    private val TRACK_REGEX = Regex(
        """\{\s*file\s*:\s*"(https?://[^"]+\.(?:vtt|srt))"\s*,\s*label\s*:\s*"([^"]+)""""
    )
    private val SUBTITLE_LANG_REGEX = Regex(
        """(?:label|language|lang)\s*["']?\s*[:=]\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val STREAM_RESPONSE_ASSIGNMENT = Regex(
        """window\.VIDAPI_CF_STREAM_RESPONSE\s*=\s*"""
    )
    private val CONFIG_ASSIGNMENT = Regex(
        """(?:const|let|var)\s+CONFIG\s*=\s*"""
    )
    private val PLAYBACK_GUARD_ASSIGNMENT = Regex(
        """XVSPlaybackGuard\.create\s*\("""
    )

    /**
     * User-agent de escritorio.
     *
     * El CDN de vimeos rechaza las playlists con el user-agent movil de
     * Android (HTTP 403), aunque la credencial sea correcta. El servidor web
     * si entrega la credencial y el HLS con este user-agent.
     */
    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36"

    /** Playlist HLS, subtitulos y credencial de un reproductor vimeos. */
    data class Media(
        val m3u8: String,
        /** Lista de subtitulos: idioma -> url. */
        val subtitles: List<Pair<String, String>>,
        /**
         * Credencial que el guard de vimeos exige en `X-XVS-Playback` al
         * descargar la playlist. Es `null` en el formato P.A.C.K.E.R antiguo.
         */
        val playbackCredential: String? = null,
    )

    /**
     * Resuelve un reproductor vimeos.
     *
     * @param embedUrl url del reproductor (`https://vimeos.net/embed-<id>.html`).
     * @param referer pagina desde la que se abre el reproductor.
     */
    suspend fun resolve(embedUrl: String, referer: String?): Media? {
        val headers = buildMap {
            referer?.let { put("Referer", it) }
            put("User-Agent", DESKTOP_USER_AGENT)
            put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        }

        // Formato antiguo: la pagina venia empaquetada con P.A.C.K.E.R.
        val initialResponse = runCatching {
            app.get(embedUrl, headers = headers)
        }.getOrNull()
        val initial = initialResponse?.text
        if (initial != null) {
            packedMedia(initial)?.let { return it }
            challengeMedia(initial, embedUrl, initialResponse.cookies)?.let { return it }
        }
        return null
    }

    /** Extrae la playlist del formato P.A.C.K.E.R antiguo. */
    private fun packedMedia(html: String): Media? {
        val unpacked = runCatching { getAndUnpack(html) }.getOrNull() ?: return null
        val files = FILE_REGEX.findAll(unpacked).map { it.groupValues[1] }.toList()
        val m3u8 = files.firstOrNull { it.contains(".m3u8") } ?: return null
        val subtitles = TRACK_REGEX.findAll(unpacked)
            .map { it.groupValues[2] to it.groupValues[1] }
            .filter { (_, url) -> !url.contains("empty") }
            .toList()
        return Media(m3u8, subtitles)
    }

    /** Envía el formulario anti-bot y extrae las fuentes de la respuesta. */
    private suspend fun challengeMedia(
        html: String,
        embedUrl: String,
        cookies: Map<String, String>,
    ): Media? {
        val document = runCatching { Jsoup.parse(html) }.getOrNull() ?: return null
        val form = document.selectFirst("form#playback") ?: return null
        val action = form.attr("action").takeIf { it.isNotBlank() } ?: return null
        val actionUrl = runCatching { URI(embedUrl).resolve(action).toString() }.getOrNull()
            ?: return null

        // `FormBody.add` codifica correctamente `pg_context`, que es un valor
        // base64. El mapa `data` de NiceHttp usa codificacion prematizada y
        // alteraria ese campo.
        val body = FormBody.Builder().apply {
            for (input in form.select("input[name]")) {
                val name = input.attr("name")
                if (name.isBlank() || input.hasAttr("disabled")) continue
                val type = input.attr("type").lowercase()
                if ((type == "checkbox" || type == "radio") && !input.hasAttr("checked")) {
                    continue
                }
                add(name, input.attr("value"))
            }
        }.build()
        if (body.size == 0) return null

        val origin = runCatching { URI(actionUrl).let { "${it.scheme}://${it.authority}" } }
            .getOrNull()
        val response = runCatching {
            app.post(
                url = actionUrl,
                headers = buildMap {
                    // En este paso el navegador presenta el embed completo como
                    // Referer, no la pagina que contiene el iframe.
                    put("Referer", embedUrl)
                    put("User-Agent", DESKTOP_USER_AGENT)
                    put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    origin?.let { put("Origin", it) }
                    if (cookies.isNotEmpty()) {
                        put(
                            "Cookie",
                            cookies.entries.joinToString("; ") { "${it.key}=${it.value}" },
                        )
                    }
                },
                requestBody = body,
                cacheTime = 0,
            )
        }.getOrNull() ?: return null

        // Formato actual: el reproductor entrega una credencial y la URL de la
        // playlist a `XVSPlaybackGuard.create(...)`. El HLS solo se puede
        // pedir con la cabecera `X-XVS-Playback` que contiene esa credencial.
        val grant = extractJsonObject(response.text, PLAYBACK_GUARD_ASSIGNMENT)
        if (grant != null) {
            val url = grant.optString("url").takeIf { it.startsWith("https://") }
            val credential = grant.optString("credential").takeIf { it.isNotBlank() }
            if (url != null) {
                // El servidor entrega subtitulos como pistas HLS separadas.
                val subtitles = subtitleTracks(response.text)
                return Media(url, subtitles.distinct(), credential)
            }
        }

        return streamResponseMedia(response.text)
    }

    /** Subtitulos publicados junto a la fuente en el HTML del reproductor. */
    private fun subtitleTracks(html: String): List<Pair<String, String>> {
        val tracks = TRACK_REGEX.findAll(html)
            .map { it.groupValues[2] to it.groupValues[1] }
            .filter { (_, url) -> !url.contains("empty") }
            .distinct()
            .toList()
        if (tracks.isNotEmpty()) return tracks

        // El formato actual puede publicar las pistas en una estructura de
        // subtitulos independiente, sin el objeto `file`/`label` del P.A.C.K.E.R.
        val subtitles = mutableListOf<Pair<String, String>>()
        for (match in Regex(
            """["'](https?://[^"']+\.(?:vtt|srt))["']""",
            RegexOption.IGNORE_CASE,
        ).findAll(html)) {
            val url = match.groupValues[1]
            if (url.contains("empty")) continue
            val nearby = html.substring(
                maxOf(0, match.range.first - 220),
                minOf(html.length, match.range.last + 220),
            )
            val language = SUBTITLE_LANG_REGEX.find(nearby)?.groupValues?.get(1)
                ?.takeIf { it.isNotBlank() } ?: "Español"
            subtitles += language to url
        }
        return subtitles.distinct()
    }

    /** Extrae el HLS, los subtítulos y la credencial de la respuesta. */
    private fun streamResponseMedia(html: String): Media? {
        val root = extractJsonObject(html, STREAM_RESPONSE_ASSIGNMENT) ?: return null
        val payload = root.optJSONObject("data") ?: root
        val streams = payload.optJSONArray("stream_urls") ?: return null
        val m3u8 = (0 until streams.length())
            .mapNotNull { streams.optString(it).takeIf(String::isNotBlank) }
            .firstOrNull { it.contains(".m3u8") }
            ?: return null

        val subtitles = mutableListOf<Pair<String, String>>()
        for (key in listOf("default_subs", "subtitles", "subs", "tracks")) {
            val array = payload.optJSONArray(key) ?: continue
            for (index in 0 until array.length()) {
                val item = array.opt(index)
                when (item) {
                    is JSONObject -> {
                        val url = item.optString("file").takeIf { it.isNotBlank() }
                            ?: item.optString("url").takeIf { it.isNotBlank() }
                        if (url != null) {
                            val language = item.optString("label").takeIf { it.isNotBlank() }
                                ?: item.optString("language").takeIf { it.isNotBlank() }
                                ?: "Español"
                            subtitles += language to url
                        }
                    }

                    is JSONArray -> {
                        val url = item.optString(0).takeIf { it.isNotBlank() }
                        if (url != null) {
                            val language = item.optString(1).takeIf { it.isNotBlank() }
                                ?: "Español"
                            subtitles += language to url
                        }
                    }

                    is String -> if (item.isNotBlank()) subtitles += "Español" to item
                }
            }
            if (subtitles.isNotEmpty()) break
        }

        val credential = extractJsonObject(html, CONFIG_ASSIGNMENT)
            ?.optJSONObject("pgRuntimeGrant")
            ?.optString("credential")
            ?.takeIf { it.isNotBlank() }
        return Media(m3u8, (subtitles + subtitleTracks(html)).distinct(), credential)
    }

    /**
     * Extrae de forma balanceada el objeto JSON que sigue a una asignacion.
     * Asi se respetan llaves dentro de cadenas y escapes JSON.
     */
    private fun extractJsonObject(source: String, assignment: Regex): JSONObject? {
        val match = assignment.find(source) ?: return null
        val start = source.indexOf('{', match.range.last + 1)
        if (start < 0) return null

        var depth = 0
        var inString = false
        var escaped = false
        for (index in start until source.length) {
            val char = source[index]
            if (inString) {
                when {
                    escaped -> escaped = false
                    char == '\\' -> escaped = true
                    char == '"' -> inString = false
                }
            } else {
                when (char) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return runCatching {
                                JSONObject(source.substring(start, index + 1))
                            }.getOrNull()
                        }
                    }
                }
            }
        }
        return null
    }
}
