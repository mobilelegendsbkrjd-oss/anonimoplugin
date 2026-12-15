package com.tuusuario.timefix

import android.content.Context
import android.os.Build
import android.os.Environment
import android.util.Log
import java.io.File

/**
 * Localiza la carpeta de descargas de CloudStream.
 *
 * CloudStream guarda las descargas en `Downloads/CloudStream` (el arbol SAF
 * que elige el usuario). Aqui se busca esa carpeta en el almacenamiento
 * externo publico y, si no esta (o el sistema no la deja leer), en las
 * variantes habituales de la carpeta de descargas.
 *
 * La busqueda es unicamente de lectura: el plugin no pide permisos de
 * almacenamiento porque el `.cs3` no incluye su `AndroidManifest.xml`.
 */
object DownloadFolder {

    /** Nombre de la carpeta que usa CloudStream dentro de Descargas. */
    private const val CLOUDSTREAM = "CloudStream"

    /** Carpetas donde puede estar, en orden de preferencia. */
    private fun candidates(): List<File> {
        val out = mutableListOf<File>()
        // Descargas publicas (Android 11+): /storage/emulated/0/Download
        runCatching {
            val external = Environment.getExternalStorageDirectory()
            if (external != null) {
                // Solo se vigilan carpetas que pertenecen a CloudStream. No se
                // anaden `Download`, `Downloads` o `Movies` genericos: el
                // plugin podria remuxear y sustituir peliculas ajenas.
                out += File(external, "Download/$CLOUDSTREAM")
                out += File(external, "Downloads/$CLOUDSTREAM")
                out += File(external, "Movies/$CLOUDSTREAM")
                out += File(external, CLOUDSTREAM)
            }
        }
        // Carpeta especifica de la app, por si el usuario la eligio ahi.
        runCatching {
            contextFilesDir?.let { out += File(it, CLOUDSTREAM) }
            contextFilesDir?.let { out += it }
        }
        // Rutas alternativas de almacenamiento, siempre con la subcarpeta de
        // CloudStream para no tocar descargas ajenas.
        runCatching {
            out += File("/sdcard/Download/$CLOUDSTREAM")
            out += File("/sdcard/Downloads/$CLOUDSTREAM")
            out += File("/sdcard/$CLOUDSTREAM")
        }
        return out.distinctBy { it.absolutePath }
    }

    /** Carpeta donde el contexto guarda sus archivos (se rellena al iniciar). */
    @Volatile
    private var contextFilesDir: File? = null

    /** Guarda el contexto para poder buscar la carpeta de la app. */
    fun attach(context: Context) {
        runCatching { contextFilesDir = context.filesDir }
    }

    /**
     * Devuelve la carpeta de descargas de CloudStream si existe y se puede
     * leer, o null si no se encuentra.
     */
    fun resolve(): File? = candidates().firstOrNull { dir ->
        dir.isDirectory && dir.canRead() && runCatching { dir.listFiles() != null }.getOrDefault(false)
    }

    /** Carpeta de descargas que se puede usar, se cree si hace falta. */
    fun resolveOrCreate(): File? {
        resolve()?.let { return it }
        // Se prueban las candidatas creando la que este mas cerca.
        for (dir in candidates()) {
            val created = runCatching { dir.mkdirs() }.getOrDefault(false)
            if (created && dir.canRead()) return dir
        }
        return null
    }

    /** true si esta version de Android puede tener la carpeta publica. */
    val supportsPublicDownloads: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
}
