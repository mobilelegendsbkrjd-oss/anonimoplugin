package com.tuusuario.timefix

import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import java.io.File

/**
 * Comprobacion de la salud de un archivo de video.
 *
 * Un video descargado puede estar roto aunque el navegador lo reproduzca:
 * lo que falla muchas veces es el **indice de tiempos** (la tabla de
 * timestamps). Si esa tabla esta mal, el reproductor no puede saltar de sitio
 * y acaba leyendo el archivo entero de principio a fin.
 *
 * La comprobacion se hace con [MediaExtractor], que lee el indice real del
 * archivo:
 *
 *  - [MediaFormat.KEY_DURATION] tiene que ser mayor que cero: si no, el
 *    archivo no tiene duracion y no se puede saltar.
 *  - `seekTo` a la mitad del video tiene que dejar la posicion en un punto
 *    coherente (posterior al inicio y anterior a la duracion).
 */
object VideoHealth {

    private const val TAG = "TimeFix"

    /** Resultado de la comprobacion. */
    sealed class Verdict {
        /** El archivo esta bien: no se toca. */
        object Healthy : Verdict()

        /** El archivo esta roto: hay que remuxearlo. */
        data class Broken(val reason: String) : Verdict()

        /** No se puede saber (no es video, error de lectura...). */
        data class Unknown(val reason: String) : Verdict()
    }

    /**
     * Comprueba el archivo.
     *
     * @param file archivo a comprobar.
     */
    fun check(file: File): Verdict {
        if (!file.isFile || file.length() <= 0L) {
            return Verdict.Unknown("el archivo no existe o esta vacio")
        }

        var extractor: MediaExtractor? = null
        try {
            extractor = MediaExtractor()
            extractor.setDataSource(file.absolutePath)

            val tracks = buildList {
                for (index in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(index)
                    val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                    add(Triple(index, format, mime))
                }
            }
            if (tracks.isEmpty()) {
                return Verdict.Unknown("el archivo no tiene pistas")
            }

            val videoTrack = tracks.firstOrNull { it.third.startsWith("video/") }
            val audioTrack = tracks.firstOrNull { it.third.startsWith("audio/") }
            if (videoTrack == null) {
                return Verdict.Unknown("el archivo no tiene pista de video")
            }

            // 1) Duracion: tiene que ser mayor que cero.
            val duration = videoTrack.second.getLongOrNull(MediaFormat.KEY_DURATION)
                ?: audioTrack?.second?.getLongOrNull(MediaFormat.KEY_DURATION)
                ?: 0L
            if (duration <= 0L) {
                return Verdict.Broken("el video no tiene duracion (KEY_DURATION = 0)")
            }

            // 2) Salto a la mitad: si el indice de tiempos esta roto, el
            //    extractor se queda en el principio o lanza una excepcion.
            val half = duration / 2
            extractor.selectTrack(videoTrack.first)
            extractor.seekTo(half, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            val sampleTime = extractor.sampleTime
            if (sampleTime < 0L) {
                return Verdict.Broken(
                    "no se puede saltar a la mitad del video (sampleTime = -1)",
                )
            }
            if (sampleTime == 0L && half > 1_000_000L) {
                return Verdict.Broken(
                    "el salto a la mitad no se mueve (sigue en 0 con duracion " +
                        "${duration / 1_000_000}s)",
                )
            }
            if (sampleTime > duration) {
                return Verdict.Broken(
                    "la posicion tras el salto ($sampleTime) es mayor que la " +
                        "duracion ($duration)",
                )
            }

            Log.d(
                TAG,
                "sano: ${file.name} duracion=${duration / 1000}ms " +
                    "salto=${sampleTime / 1000}ms",
            )
            return Verdict.Healthy
        } catch (error: Throwable) {
            Log.w(TAG, "no se ha podido comprobar ${file.name}: ${error.message}")
            return Verdict.Unknown(error.message ?: "error al leer el archivo")
        } finally {
            runCatching { extractor?.release() }
        }
    }

    /** Lee un valor largo del formato, o null si no esta. */
    private fun MediaFormat.getLongOrNull(key: String): Long? =
        if (containsKey(key)) runCatching { getLong(key) }.getOrNull() else null
}
