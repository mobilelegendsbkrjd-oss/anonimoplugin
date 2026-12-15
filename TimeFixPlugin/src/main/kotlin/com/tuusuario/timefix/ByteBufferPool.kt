package com.tuusuario.timefix

import android.media.MediaCodec
import java.nio.ByteBuffer

/**
 * Pool de buffers para las copias del remux.
 *
 * `MediaMuxer.writeSampleData` no copia el buffer: lo usa en el momento, asi
 * que hace falta uno por pista. En vez de crear uno nuevo cada vez (y dejar
 * que el recolector lo tarde en liberar, con archivos de varios gigabytes),
 * se recuperan de aqui.
 */
object ByteBufferPool {

    private const val TAG = "TimeFix"

    /** Buffers usados (indice del buffer -> si esta en uso). */
    private val pool = HashMap<Int, ByteBuffer>()

    /** Buffers que estan en uso ahora mismo. */
    private val inUse = HashSet<Int>()

    /**
     * Pide un buffer de [size] bytes.
     *
     * Si hay uno del mismo tamano libre, se reutiliza; si no, se crea uno
     * nuevo.
     */
    @Synchronized
    fun acquire(size: Int): ByteBuffer {
        val free = pool.keys.firstOrNull { it == size && !inUse.contains(it) }
        if (free != null) {
            inUse += free
            val buffer = pool.getValue(free)
            buffer.clear()
            return buffer
        }
        val buffer = ByteBuffer.allocateDirect(size)
        pool[size] = buffer
        inUse += size
        return buffer
    }

    /** Devuelve el buffer al pool. */
    @Synchronized
    fun release(buffer: ByteBuffer) {
        val size = buffer.capacity()
        inUse -= size
        buffer.clear()
    }

    /** Libera todos los buffers. */
    @Synchronized
    fun clear() {
        pool.clear()
        inUse.clear()
    }
}
