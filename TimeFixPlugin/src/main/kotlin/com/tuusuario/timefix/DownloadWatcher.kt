package com.tuusuario.timefix

import android.content.Context
import android.os.FileObserver
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Vigilante de la carpeta de descargas.
 *
 * Usa [FileObserver] para enterarse en cuanto se toca un archivo de la
 * carpeta `Downloads/CloudStream`. Cuando un video parece terminado
 * (deja de cambiar de tamano durante un rato) se comprueba con
 * [VideoHealth] y, si esta roto, se remuxea con [Remuxer].
 *
 * Todo el trabajo pesado va en [Dispatchers.IO]; los avisos al usuario se
 * muestran en [Dispatchers.Main].
 */
class DownloadWatcher(private val context: Context) {

    private companion object {
        private const val TAG = "TimeFix"

        /** Extensiones que se comprueban. */
        val EXTENSIONS = setOf("mp4", "ts", "m2ts", "mkv")

        /** Tiempo que un archivo tiene que estar quieto para darla por terminada. */
        const val QUIET_MS = 6_000L

        /** Cada cuanto se revisa el estado de los archivos pendientes. */
        const val CHECK_INTERVAL_MS = 3_000L

        /** Cuanto se espera antes de dar por terminado un archivo nuevo. */
        const val MIN_AGE_MS = 8_000L
    }

    /** Archivos que se han visto y estan esperando a que terminen. */
    private val pending = ConcurrentHashMap<String, PendingFile>()

    /** Un archivo que todavia se esta escribiendo. */
    private data class PendingFile(
        val file: File,
        var lastSize: Long,
        var lastChangeAt: Long,
        var checked: Boolean = false,
    )

    /**true si ya se ha avisado al usuario al iniciar. */
    private var greeted = false

    /** El observador del sistema de archivos (null si no se pudo crear). */
    private var observer: FileObserver? = null

    /** Carpeta vigilada actualmente por [observer]. */
    private var observedFolder: File? = null

    /**
     * Arranca el vigilante.
     *
     * Se queda en el bucle hasta que se cancele la corrutina.
     */
    suspend fun start() {
        DownloadFolder.attach(context)
        var folder = DownloadFolder.resolve()
        if (folder == null) {
            Log.w(TAG, "No se encuentra la carpeta de descargas de CloudStream")
            // Se reintenta cada minuto: el usuario puede dar los permisos o
            // mover los archivos despues.
            while (folder == null) {
                kotlinx.coroutines.delay(60_000)
                folder = DownloadFolder.resolve()
            }
            Log.i(TAG, "Carpeta de descargas localizada: ${folder.absolutePath}")
        }
        Log.i(TAG, "Vigilando ${folder.absolutePath}")
        greet()

        startObserver(folder)

        // Bucle de comprobacion: comprueba los archivos que llevan un rato
        // sin cambiar.
        while (true) {
            kotlinx.coroutines.delay(CHECK_INTERVAL_MS)
            checkPending(folder)
        }
    }

    /** Muestra el aviso de inicio (una sola vez). */
    private suspend fun greet() {
        if (greeted) return
        greeted = true
        withContext(Dispatchers.Main) {
            runCatching {
                Toast.makeText(
                    context,
                    "TimeFix: revisando las descargas para arreglar la linea de tiempo",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /** Crea el [FileObserver] que avisa de los cambios en la carpeta. */
    private fun startObserver(folder: File) {
        if (observedFolder?.absolutePath == folder.absolutePath && observer != null) return
        observer?.stopWatching()
        observer = null
        observedFolder = folder
        runCatching {
            val mask = FileObserver.CREATE or FileObserver.MODIFY or FileObserver.MOVED_TO
            val obs = object : FileObserver(folder.absolutePath, mask) {
                override fun onEvent(event: Int, path: String?) {
                    if (path == null) return
                    val file = File(folder, path)
                    if (file.isDirectory) return
                    if (file.extension.lowercase() !in EXTENSIONS) return
                    // Se anota el archivo como pendiente: la comprobacion real
                    // se hace en el bucle, cuando el archivo deja de crecer.
                    val now = System.currentTimeMillis()
                    val existing = pending[file.absolutePath]
                    if (existing == null) {
                        pending[file.absolutePath] = PendingFile(
                            file = file,
                            lastSize = file.length(),
                            lastChangeAt = now,
                        )
                    } else {
                        existing.lastSize = file.length()
                        existing.lastChangeAt = now
                    }
                }
            }
            obs.startWatching()
            observer = obs
            Log.d(TAG, "FileObserver activo en ${folder.absolutePath}")
        }.onFailure {
            Log.w(TAG, "No se pudo crear el FileObserver: ${it.message}")
        }
    }

    /** Revisa los archivos pendientes y arregla los que esten rotos. */
    private suspend fun checkPending(initialFolder: File) {
        // Re-resuelve la carpeta en cada ciclo: el usuario puede cambiar el
        // directorio de descargas desde la configuracion de CloudStream.
        var folder = DownloadFolder.resolve() ?: initialFolder
        val now = System.currentTimeMillis()
        // Si CloudStream cambio la carpeta de destino, mueve tambien el
        // observador; si no, seguiría vigilando el directorio anterior.
        if (observedFolder?.absolutePath != folder.absolutePath) {
            startObserver(folder)
        }
        // Tambien se revisan los archivos que ya estaban al empezar: el
        // FileObserver solo ve los cambios que ocurran a partir de ahora.
        folder.listFiles()?.forEach { file ->
            if (file.isFile && file.extension.lowercase() in EXTENSIONS) {
                pending.putIfAbsent(
                    file.absolutePath,
                    PendingFile(
                        file = file,
                        lastSize = file.length(),
                        lastChangeAt = now,
                    ),
                )
            }
        }

        val iterator = pending.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val item = entry.value
            val file = item.file
            if (!file.exists()) {
                iterator.remove()
                continue
            }
            val size = file.length()
            val age = now - file.lastModified()
            if (size != item.lastSize) {
                // Todavia esta creciendo: se anota el nuevo tamano.
                item.lastSize = size
                item.lastChangeAt = now
                continue
            }
            val quiet = now - item.lastChangeAt
            if (quiet < QUIET_MS || age < MIN_AGE_MS) continue
            if (item.checked) {
                iterator.remove()
                continue
            }
            item.checked = true
            iterator.remove()

            // El archivo lleva un rato quieto: se comprueba.
            when (val verdict = VideoHealth.check(file)) {
                is VideoHealth.Verdict.Healthy ->
                    Log.d(TAG, "${file.name} esta sano, no se toca")

                is VideoHealth.Verdict.Broken -> {
                    Log.w(TAG, "${file.name} esta roto (${verdict.reason}): se arregla")
                    fix(file)
                }

                is VideoHealth.Verdict.Unknown ->
                    Log.d(TAG, "${file.name}: ${verdict.reason}")
            }
        }
    }

    /** Remuxea el archivo roto y lo sustituye por el reparado. */
    private suspend fun fix(file: File) {
        val fixed = Remuxer.remux(file)
        if (fixed == null) {
            withContext(Dispatchers.Main) {
                runCatching {
                    Toast.makeText(
                        context,
                        "TimeFix: no se ha podido arreglar ${file.name}",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
            return
        }
        val ok = Remuxer.replace(file, fixed)
        withContext(Dispatchers.Main) {
            runCatching {
                Toast.makeText(
                    context,
                    if (ok) {
                        "TimeFix: ${file.name} arreglado (sin recodificar)"
                    } else {
                        "TimeFix: no se ha podido sustituir ${file.name}"
                    },
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
}
