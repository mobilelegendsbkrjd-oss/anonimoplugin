package com.tuusuario.timefix

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File

/**
 * Remux de un archivo de video: se reconstruye su indice de tiempos **sin
 * recodificar**.
 *
 * ## Como funciona
 *
 *  - [MediaExtractor] lee las pistas originales del archivo roto.
 *  - [MediaMuxer] escribe un archivo nuevo copiando los mismos datos de
 *    muestra (bytes y tiempos), sin tocar el video ni el audio: la calidad es
 *    identica, solo cambia la tabla de tiempos.
 *
 * Al terminar, el temporal (`fixed_nombre.mp4`) sustituye al original.
 */
object Remuxer {

    private const val TAG = "TimeFix"

    /** Tamanio del buffer de copia (1 MB). */
    private const val BUFFER_SIZE = 1024 * 1024

    /**
     * Remuxea [source] y deja el resultado en `fixed_<nombre>.mp4`.
     *
     * @return el archivo reparado, o null si no se ha podido.
     */
    fun remux(source: File): File? {
        val parent = source.parentFile ?: return null
        val target = File(parent, "fixed_${source.nameWithoutExtension}.mp4")
        // Se borra el temporal anterior si quedo de un intento fallido.
        runCatching { if (target.exists()) target.delete() }

        var extractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            extractor = MediaExtractor()
            extractor.setDataSource(source.absolutePath)

            // Pistas que se copian: video y audio (se omiten subtitulos y
            // metadatos, que MediaMuxer no acepta tal cual).
            val tracks = mutableListOf<Track>()
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                val isVideo = mime.startsWith("video/")
                val isAudio = mime.startsWith("audio/")
                if (!isVideo && !isAudio) continue
                tracks += Track(index, format, mime)
            }
            if (tracks.isEmpty()) {
                Log.w(TAG, "${source.name} no tiene pistas de video ni de audio")
                return null
            }

            muxer = MediaMuxer(target.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            // El mux index lo lleva la pista original.
            val map = tracks.associate { it.index to muxer.addTrack(it.format) }
            muxer.start()
            muxerStarted = true

            val buffer = ByteBufferPool.acquire(BUFFER_SIZE)
            try {
                for (track in tracks) {
                    extractor.selectTrack(track.index)
                    val outTrack = map[track.index] ?: continue
                    val info = MediaCodec.BufferInfo()
                    var samples = 0
                    while (true) {
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) break
                        info.offset = 0
                        info.size = size
                        info.presentationTimeUs = extractor.sampleTime
                        info.flags = extractor.sampleFlags
                        muxer.writeSampleData(outTrack, buffer, info)
                        samples++
                        if (!extractor.advance()) break
                    }
                    Log.d(TAG, "${source.name}: ${samples} muestras de ${track.mime}")
                    extractor.unselectTrack(track.index)
                }
            } finally {
                ByteBufferPool.release(buffer)
            }

            if (muxerStarted) {
                muxer.stop()
                muxerStarted = false
            }
            muxer.release()
            muxer = null

            if (!target.isFile || target.length() <= 0L) {
                Log.w(TAG, "El remux de ${source.name} no ha producido ningun archivo")
                runCatching { target.delete() }
                return null
            }
            Log.i(
                TAG,
                "remux correcto: ${source.name} (${source.length()} bytes) -> " +
                    "${target.name} (${target.length()} bytes)",
            )
            return target
        } catch (error: Throwable) {
            Log.w(TAG, "Fallo el remux de ${source.name}: ${error.message}")
            runCatching { if (muxerStarted) muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { target.delete() }
            return null
        } finally {
            runCatching { extractor?.release() }
        }
    }

    /**
     * Sustituye el original por el reparado.
     *
     * Se conserva el nombre original (es el que el usuario ve) y se borra el
     * temporal.
     */
    fun replace(original: File, fixed: File): Boolean {
        return try {
            // Se comprueba primero que el reparado es valido: si el remux ha
            // salido mal, no se pisa el original.
            when (val verdict = VideoHealth.check(fixed)) {
                is VideoHealth.Verdict.Healthy -> Unit
                else -> {
                    Log.w(TAG, "El archivo reparado no es valido; se descarta")
                    runCatching { fixed.delete() }
                    return false
                }
            }
            val backup = File(original.parentFile, original.name + ".timefix.bak")
            runCatching { if (backup.exists()) backup.delete() }
            // Se aparta el original por si algo falla: asi nunca se queda el
            // video sin archivo.
            val moved = original.renameTo(backup)
            val copied = try {
                fixed.copyTo(original, overwrite = true)
                true
            } catch (error: Throwable) {
                Log.w(TAG, "No se pudo copiar el archivo reparado: ${error.message}")
                false
            }
            runCatching { fixed.delete() }
            if (moved) {
                if (copied) {
                    runCatching { backup.delete() }
                } else {
                    // Se devuelve el original a su sitio.
                    runCatching { backup.renameTo(original) }
                }
            }
            copied
        } catch (error: Throwable) {
            Log.w(TAG, "No se pudo sustituir ${original.name}: ${error.message}")
            false
        }
    }

    /** Una pista del archivo original. */
    private data class Track(
        val index: Int,
        val format: MediaFormat,
        val mime: String,
    )
}
