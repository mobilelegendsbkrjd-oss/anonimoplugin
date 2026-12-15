package com.anonimo00.shared

import com.lagradost.cloudstream3.app
import java.net.URI

/**
 * Resolutor de reproductores que publican sus fuentes en JavaScript empaquetado.
 *
 * Los reproductores de la familia VidHide (los dominios rotados que entrega
 * EMBED69, como `morencius.com`) y los mirrors de StreamWish (vibuxer,
 * hglink...) no son conocidos por los extractores de CloudStream. Su pagina
 * si contiene la playlist, pero dentro de un bloque JavaScript comprimido con
 * el packer de Dean Edwards.
 *
 * Este objeto lee ese bloque, lo desempaqueta y devuelve las fuentes HLS. No
 * sustituye al reproductor: el enlace lleva el `Referer` del propio player,
 * que es lo que algunos CDN exigen.
 */
object PackedPlayer {
    /** User-agent de escritorio: los CDN de estos reproductores lo aceptan de forma estable. */
    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36"

    /** Fuente de video encontrada en el JavaScript del reproductor. */
    data class Source(
        /** Nombre de la clave original (`hls2`, `file`...). */
        val key: String,
        /** URL absoluta de la playlist o del video. */
        val url: String,
        /** Pagina que debe enviarse como `Referer`. */
        val referer: String,
    ) {
        /**
         * true si la fuente es una playlist HLS.
         *
         * En la misma pagina suele haber tambien ficheros `.txt` (informes)
         * o imagenes: no se pueden reproducir y no deben ofrecerse.
         */
        val isPlaylist: Boolean
            get() {
                val clean = url.substringBefore('?').lowercase()
                return clean.endsWith(".m3u8") || clean.contains("/m3u8/")
            }
    }

    /** Bloque `eval(function(p,a,c,k,e,d){...})` del packer de Dean Edwards. */
    private val PACKED_MARKER = Regex(
        """eval\s*\(\s*function\s*\(\s*p\s*,\s*a\s*,\s*c\s*,\s*k\s*,\s*e\s*,\s*[rd]""",
        RegexOption.IGNORE_CASE,
    )

    /** Payload del packer: tabla de simbolos, radix y numero de entradas. */
    private val PACKED_PAYLOAD = Regex(
        """\}\s*\(\s*'(.*)',\s*(.*?),\s*(\d+),\s*'(.*?)'\.split\(\s*'\s*\|\s*'\s*\)""",
        RegexOption.DOT_MATCHES_ALL,
    )

    /** Palabra del payload susceptible de ser un indice de la tabla. */
    private val WORD_REGEX = Regex("""\b[a-zA-Z0-9_]+\b""")

    private val KEY_SOURCE_REGEX = Regex(
        """["'](hls\d*|file|source|src|sources)["']\s*:\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val FILE_SOURCE_REGEX = Regex(
        """file\s*:\s*["'](https?://[^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val PLAYER_SRC_REGEX = Regex(
        """player\.src\(\s*["']([^"']+)["']\s*\)""",
        RegexOption.IGNORE_CASE,
    )
    private val WURL_REGEX = Regex(
        """wurl\s*[:=]\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val STREAM_URL_REGEX = Regex(
        """https?://[^"'\\\s]+(?:\.m3u8|\.mp4|\.txt)(?:\?[^"'\\\s]*)?""",
        RegexOption.IGNORE_CASE,
    )
    private val BASE36 = "0123456789abcdefghijklmnopqrstuvwxyz"
    private const val ALPHABET_62 =
        "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private const val ALPHABET_95 =
        " !\"#$%&\\'()*+,-./0123456789:;<=>?@ABCDEFGHIJKLMNOPQRSTUVWXYZ[\\]^_`abcdefghijklmnopqrstuvwxyz{|}~"

    /**
     * Descarga el reproductor y devuelve todas las fuentes que publica.
     *
     * @param playerUrl pagina del reproductor.
     * @param referer pagina desde la que se abre el reproductor.
     */
    suspend fun resolve(playerUrl: String, referer: String? = null): List<Source> {
        val response = app.get(
            playerUrl,
            headers = buildMap {
                referer?.let { put("Referer", it) }
                put("User-Agent", DESKTOP_USER_AGENT)
                put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            },
        )
        val html = response.text
        val texts = linkedSetOf<String>()
        unpack(html)?.let { texts.add(it) }
        // Algunos reproductores ya entregan el JavaScript sin empaquetar.
        texts.add(html)

        val found = LinkedHashMap<String, Source>()
        for (text in texts) {
            for (match in KEY_SOURCE_REGEX.findAll(text)) {
                addSource(found, match.groupValues[1], match.groupValues[2], playerUrl)
            }
            for (match in FILE_SOURCE_REGEX.findAll(text)) {
                addSource(found, "file", match.groupValues[1], playerUrl)
            }
            for (match in PLAYER_SRC_REGEX.findAll(text)) {
                addSource(found, "file", match.groupValues[1], playerUrl)
            }
            for (match in WURL_REGEX.findAll(text)) {
                addSource(found, "file", match.groupValues[1], playerUrl)
            }
            for (match in STREAM_URL_REGEX.findAll(text)) {
                addSource(found, "url", match.groupValues[1], playerUrl)
            }
        }
        return found.values.sortedWith(compareBy { priority(it.key) }).toList()
    }

    /** Anade una fuente si parece una playlist o un video. */
    private fun addSource(
        target: MutableMap<String, Source>,
        key: String,
        rawUrl: String,
        playerUrl: String,
    ) {
        val url = absolute(rawUrl.replace("\\/", "/"), playerUrl) ?: return
        val clean = url.substringBefore('?').lowercase()
        val looksLikeStream = clean.endsWith(".m3u8") ||
            clean.endsWith(".mp4") ||
            clean.endsWith(".txt") ||
            clean.contains("/m3u8/")
        if (!looksLikeStream) return
        target.putIfAbsent(url, Source(key.lowercase(), url, playerUrl))
    }

    /**
     * Prioridad de las claves.
     *
     * El reproductor usa `links.hls4 || links.hls3 || links.hls2`: por eso
     * `hls4` (que suele servir el propio mirror del player) va primero. El
     * `hls2` apunta a un CDN externo que se cae con frecuencia, asi que se
     * ofrece despues.
     */
    private fun priority(key: String): Int = when (key) {
        "hls4" -> 0
        "hls3" -> 1
        "hls2" -> 2
        "file", "source", "src" -> 3
        else -> 4
    }

    /** Convierte una URL relativa del JavaScript en absoluta. */
    private fun absolute(url: String, pageUrl: String): String? {
        if (url.isBlank()) return null
        if (url.startsWith("http://") || url.startsWith("https://")) return url
        if (url.startsWith("//")) return "https:$url"
        return runCatching { URI(pageUrl).resolve(url).toString() }.getOrNull()
    }

    /**
     * Desempaqueta el packer de Dean Edwards.
     *
     * Es el mismo algoritmo que usa el `JsUnpacker` de CloudStream: cada
     * palabra del payload se sustituye por el simbolo de la tabla, sin volver
     * a interpretar lo ya sustituido.
     */
    private fun unpack(html: String): String? {
        if (!PACKED_MARKER.containsMatchIn(html)) return null
        val match = PACKED_PAYLOAD.find(html) ?: return null
        val payload = match.groupValues[1].replace("\\'", "'")
        val radix = match.groupValues[2].toIntOrNull() ?: 36
        val count = match.groupValues[3].toIntOrNull() ?: 0
        val symbols = match.groupValues[4].split("|")
        if (symbols.size != count) return null

        val output = StringBuilder()
        var last = 0
        for (word in WORD_REGEX.findAll(payload)) {
            output.append(payload, last, word.range.first)
            val index = unbase(word.value, radix)
            val value = if (index in symbols.indices) symbols[index] else ""
            output.append(if (value.isNotEmpty()) value else word.value)
            last = word.range.last + 1
        }
        output.append(payload, last, payload.length)
        return output.toString()
    }

    /** Convierte un token del packer a su indice en la tabla de simbolos. */
    private fun unbase(word: String, radix: Int): Int {
        if (radix <= 36) return word.toIntOrNull(radix) ?: -1
        val alphabet = when {
            radix < 62 -> ALPHABET_62.substring(0, radix)
            radix == 62 -> ALPHABET_62
            radix < 95 -> ALPHABET_95.substring(0, radix)
            radix == 95 -> ALPHABET_95
            else -> return -1
        }
        var value = 0
        var power = 1
        for (char in word.reversed()) {
            val digit = alphabet.indexOf(char)
            if (digit < 0) return -1
            value += digit * power
            power *= radix
        }
        return value
    }
}
