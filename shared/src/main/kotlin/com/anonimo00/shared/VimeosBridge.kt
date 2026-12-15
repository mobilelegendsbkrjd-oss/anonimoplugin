package com.anonimo00.shared

/**
 * Compatibilidad con el nombre historico del resolutor de vimeos.
 *
 * El token JWT que usa serieslan.live no cambia el protocolo del reproductor:
 * primero devuelve un formulario `playback` y, tras enviarlo, incluye la
 * playlist y la credencial `X-XVS-Playback` en la respuesta.
 */
object VimeosBridge {
    /** Playlist HLS, subtitulos y credencial de reproduccion de vimeos. */
    data class Media(
        val m3u8: String,
        /** Lista de subtitulos: idioma -> url. */
        val subtitles: List<Pair<String, String>>,
        /** Credencial que debe enviarse como `X-XVS-Playback` al pedir el HLS. */
        val playbackCredential: String? = null,
    )

    /**
     * @param embedUrl url del reproductor (con el token `cf` incluido).
     * @param referer pagina desde la que se abre el reproductor.
     */
    suspend fun resolve(embedUrl: String, referer: String?): Media? =
        Vimeos.resolve(embedUrl, referer)?.let {
            Media(it.m3u8, it.subtitles, it.playbackCredential)
        }
}
