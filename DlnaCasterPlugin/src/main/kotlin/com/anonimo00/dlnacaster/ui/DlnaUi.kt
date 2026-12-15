package com.anonimo00.dlnacaster.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.anonimo00.dlnacaster.http.LocalHttpServer
import com.anonimo00.dlnacaster.media.DownloadLibrary
import com.anonimo00.dlnacaster.media.LocalMedia
import com.anonimo00.dlnacaster.media.PlaybackSource
import com.anonimo00.dlnacaster.net.NetworkUtils
import com.anonimo00.dlnacaster.net.SubnetScanner
import com.anonimo00.dlnacaster.player.PlayerBridge
import com.anonimo00.dlnacaster.soap.AvTransportClient
import com.anonimo00.dlnacaster.ssdp.SsdpDiscovery
import com.anonimo00.dlnacaster.upnp.UpnpDescriptor
import com.anonimo00.dlnacaster.upnp.UpnpDevice
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Integracion con el reproductor de CloudStream.
 *
 * El boton se pone **dentro del reproductor**, en la misma fila que los
 * demas botones (Bloquear, Redimensionar, Fuente, Siguiente episodio), para
 * que se vea igual que ellos y se oculte cuando el reproductor esconde los
 * controles (por ejemplo al pausar).
 *
 * Al pulsarlo:
 *  - se buscan los televisores DLNA de la red,
 *  - se elige uno y se le manda lo que se esta reproduciendo ahora mismo.
 *
 * El modo se decide solo: si lo que se reproduce es una **descarga** del
 * movil, se publica en el servidor HTTP del propio telefono y se le pasa al
 * televisor la url HTTP (el televisor no sabe abrir un `content://`); si es un
 * **enlace de internet**, se le pasa la url directamente.
 *
 * Con el boton pulsado (o con pulsacion larga) se puede elegir tambien uno de
 * los videos ya descargados, sin necesidad de permisos de almacenamiento.
 */
object DlnaUi {

    private const val TAG = "DlnaCaster"

    /**
     * Version del plugin, para mostrarla en el dialogo de diagnostico.
     *
     * Hay que subirla a mano junto con la de `build.gradle.kts`: sirve para
     * saber de un vistazo si el movil esta corriendo la ultima version o una
     * anterior (el texto del dialogo cambia entre versiones).
     */
    private const val PLUGIN_VERSION = 13

    /** Contexto de la aplicacion (lo pone el plugin al cargar). */
    var appContext: Context? = null

    /** Marcador del boton ya puesto, para no duplicarlo. */
    private const val BUTTON_TAG = "com.anonimo00.dlnacaster.button"

    /** Servidor HTTP en marcha (se reutiliza entre envios y capitulos). */
    private val server = LocalHttpServer()

    private val handler = Handler(Looper.getMainLooper())

    /** Pantalla que se esta vigilando (referencia debil para no filtrarla). */
    private var watched: WeakReference<Activity>? = null

    /** true si el sondeo esta activo. */
    private var polling = false

    /** Sesion de transmision activa (televisor + ultimo contenido enviado). */
    private var session: Session? = null

    /** Que se quiere hacer cuando se elija un televisor. */
    private enum class Mode {
        /** Mandar lo que se esta reproduciendo. */
        PLAY_CURRENT,

        /** Elegir uno de los videos descargados. */
        PICK_DOWNLOAD,
    }

    /** Modo pendiente (lo elige el boton del reproductor). */
    private var mode: Mode = Mode.PLAY_CURRENT

    /** Datos de la transmision en curso. */
    private data class Session(
        val device: UpnpDevice,
        /** Identidad del contenido enviado (para saber si hay que reenviar). */
        var lastKey: String,
        var lastName: String,
        /** Url que se le paso al televisor por ultima vez. */
        var lastUrl: String,
        /** true si se debe seguir al reproductor cuando cambia de capitulo. */
        val follow: Boolean,
    )

    /** Resultado de enviar algo al televisor. */
    private data class SendResult(
        val ok: Boolean,
        val message: String,
        val url: String?,
    )

    /**
     * Muestra el resultado de enviar algo al televisor.
     *
     * Los aciertos van en un `Toast` (no interrumpen), pero los fallos se
     * muestran en un dialogo: el `Toast` se corta a mitad de frase y no se
     * llega a leer el motivo exacto del rechazo.
     */
    private fun showSendResult(activity: Activity, result: SendResult) {
        if (result.ok) {
            Toast.makeText(activity, result.message, Toast.LENGTH_LONG).show()
            return
        }
        Log.w(TAG, "Fallo al enviar al televisor: ${result.message}")
        runCatching {
            AlertDialog.Builder(activity)
                .setTitle("El televisor no ha aceptado la orden")
                .setMessage(result.message)
                .setPositiveButton("Cerrar", null)
                .show()
        }.onFailure {
            Toast.makeText(activity, result.message, Toast.LENGTH_LONG).show()
        }
    }

    /** Se llama al cargar el plugin: arranca el sondeo. */
    fun onPluginLoaded(app: Context) {
        appContext = app
        startPolling()
    }

    /** Se llama al volver a primer plano. */
    fun onResume(activity: Activity) {
        watched = WeakReference(activity)
        startPolling()
    }

    /** Se llama al pausar la activity. */
    fun onPause(activity: Activity) {
        if (watched?.get() === activity) {
            watched = null
        }
    }

    /**
     * Activity actual.
     *
     * CloudStream guarda la activity activa en `CommonActivity`, asi que se
     * usa esa (el plugin puede cargarse DESPUES de que la app ya esta
     * abierta y entonces no llega ningun `onActivityResumed`).
     */
    private fun currentActivity(): Activity? {
        val common = runCatching {
            val clazz = Class.forName("com.lagradost.cloudstream3.CommonActivity")
            val instance = clazz.getField("INSTANCE").get(null)
            clazz.getMethod("getActivity").invoke(instance) as? Activity
        }.getOrNull()
        if (common != null && !common.isFinishing &&
            (Build.VERSION.SDK_INT < 17 || !common.isDestroyed)
        ) {
            return common
        }
        val watchedActivity = watched?.get()
        if (watchedActivity != null && !watchedActivity.isFinishing &&
            (Build.VERSION.SDK_INT < 17 || !watchedActivity.isDestroyed)
        ) {
            return watchedActivity
        }
        return null
    }

    /** Sondeo: coloca el boton y vigila lo que se reproduce. */
    private fun startPolling() {
        if (polling) return
        polling = true
        handler.post(pollRunnable)
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            val activity = currentActivity()
            if (activity != null) {
                placeButton(activity)
                followEpisode(activity)
            }
            handler.postDelayed(this, 1_500)
        }
    }

    /**
     * Si hay una transmision activa y lo que se reproduce ha cambiado (nuevo
     * capitulo), se manda lo nuevo al televisor.
     *
     * Se compara la **identidad del contenido** y no la url: asi no se
     * reenvia la orden cada 1,5 segundos (que es lo que pasaba antes, porque
     * la url de la descarga y la que se servia no coincidian).
     */
    private fun followEpisode(activity: Activity) {
        val current = session ?: return
        if (!current.follow) return
        val source = runCatching { PlayerBridge.currentSource(activity) }.getOrNull() ?: return
        if (source.key == current.lastKey) return
        Log.d(TAG, "Nuevo contenido en el reproductor: ${source.name} -> ${current.device.friendlyName}")
        val context = appContext ?: activity
        CoroutineScope(Dispatchers.IO).launch {
            val result = send(context, current.device, source)
            withContext(Dispatchers.Main) {
                if (result.ok) {
                    current.lastKey = source.key
                    current.lastName = source.name
                    current.lastUrl = result.url.orEmpty()
                    Toast.makeText(
                        activity,
                        "Enviado al televisor: ${source.name}",
                        Toast.LENGTH_LONG,
                    ).show()
                } else {
                    showSendResult(activity, result)
                }
            }
        }
    }

    /** Busca el reproductor y coloca el boton en la fila de controles. */
    private fun placeButton(activity: Activity) {
        runCatching {
            val root = activity.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)
                ?: return
            if (root.findViewWithTag<View>(BUTTON_TAG) != null) return
            // Solo si hay un reproductor en pantalla.
            val playerView = findPlayerView(root) ?: run {
                Log.d(TAG, "placeButton: sin PlayerView en ${activity.javaClass.simpleName}")
                return
            }
            Log.d(TAG, "placeButton: PlayerView = ${playerView.javaClass.name}")
            val sibling = findControlButton(root, activity)
            val row = sibling?.parent as? ViewGroup
            val button = buildButton(activity, sibling)
            if (row != null) {
                // Se mete al principio de la fila: la fila esta dentro de un
                // HorizontalScrollView y al final queda fuera de la pantalla.
                row.addView(button, 0, buttonParams(sibling, activity))
                Log.d(TAG, "Boton de DLNA anadido a la fila ${row.javaClass.name}")
            } else if (playerView is ViewGroup) {
                // Respaldo: dentro del propio PlayerView, en la esquina
                // superior derecha (no tapa los controles de abajo).
                val params = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END,
                ).apply {
                    topMargin = dp(activity, 12)
                    marginEnd = dp(activity, 12)
                }
                playerView.addView(button, params)
                Log.d(TAG, "Boton de DLNA anadido dentro del PlayerView")
            } else {
                Log.d(TAG, "placeButton: no se ha encontrado donde colocar el boton")
            }
        }.onFailure {
            Log.w(TAG, "No se pudo anadir el boton de DLNA: ${it.message}")
        }
    }

    /** El PlayerView de media3 (o el de CS3) que esta en pantalla. */
    private fun findPlayerView(root: ViewGroup): View? {
        val queue = ArrayDeque<View>()
        queue.add(root)
        var fallback: View? = null
        while (queue.isNotEmpty()) {
            val view = queue.removeFirst()
            val name = view.javaClass.name
            if (name == "androidx.media3.ui.PlayerView") return view
            if (name.endsWith("PlayerView") && fallback == null) fallback = view
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) queue.add(view.getChildAt(index))
            }
        }
        return fallback
    }

    /** Boton de referencia de la fila de controles (Fuente, Bloquear...). */
    private fun findControlButton(root: View, activity: Activity): View? {
        for (name in listOf("playerSourcesBtt", "playerLock", "playerSkipEpisode", "playerSpeedBtt")) {
            val view = findById(root, activity, name)
            if (view != null) return view
        }
        // Respaldo: se busca por el texto de los botones (depende del idioma).
        return findViewWithText(root, listOf("fuente", "source", "bloquear", "lock", "redimensionar"))
    }

    /** Busca un texto exacto en el arbol de vistas. */
    private fun findViewWithText(root: View, texts: List<String>): View? {
        val queue = ArrayDeque<View>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val view = queue.removeFirst()
            if (view is TextView) {
                val text = view.text?.toString()?.trim()?.lowercase().orEmpty()
                if (text.isNotEmpty() && texts.any { it == text }) return view
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) queue.add(view.getChildAt(index))
            }
        }
        return null
    }

    /** Fila horizontal de controles (por id). */
    private fun findScrollRow(root: View, activity: Activity): ViewGroup? {
        val scroll = findById(root, activity, "playerControlsScroll") ?: return null
        if (scroll !is ViewGroup) return null
        if (scroll.childCount > 0) {
            val child = scroll.getChildAt(0)
            if (child is ViewGroup) return child
        }
        return scroll
    }

    /** Parametros del boton, copiando los del boton hermano. */
    private fun buttonParams(sibling: View?, activity: Activity): ViewGroup.LayoutParams {
        val params = sibling?.layoutParams?.let { ViewGroup.LayoutParams(it) }
            ?: ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        val margin = dp(activity, 4)
        (params as? ViewGroup.MarginLayoutParams)?.let {
            it.marginStart = margin
            it.marginEnd = margin
        }
        return params
    }

    /** Crea el boton con el mismo aspecto que sus hermanos. */
    private fun buildButton(activity: Activity, sibling: View?): Button = Button(activity).apply {
        text = "DLNA"
        textSize = 11f
        isAllCaps = false
        setTextColor(0xFFFFFFFF.toInt())
        val padding = dp(activity, 10)
        setPadding(padding, dp(activity, 6), padding, dp(activity, 6))
        // Se copia el fondo del boton hermano (los MaterialButton de CS3).
        val background = sibling?.background?.constantState?.newDrawable()?.mutate()
        if (background != null) {
            this.background = background
        } else {
            this.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(activity, 18).toFloat()
                setColor(0x33FFFFFF)
            }
        }
        tag = BUTTON_TAG
        setOnClickListener {
            mode = Mode.PLAY_CURRENT
            showDevicePicker(activity)
        }
        // Pulsacion larga: elegir uno de los videos descargados.
        setOnLongClickListener {
            mode = Mode.PICK_DOWNLOAD
            showDevicePicker(activity)
            true
        }
    }

    /** Todos los fragments (incluidos los de los NavHostFragment). */
    private fun collectFragments(manager: Any?): List<Any> {
        if (manager == null) return emptyList()
        val direct = runCatching {
            val method = manager.javaClass.methods.firstOrNull {
                it.name == "getFragments" && it.parameterCount == 0
            } ?: return emptyList()
            method.invoke(manager) as? List<*>
        }.getOrNull().orEmpty()
        val result = mutableListOf<Any>()
        for (fragment in direct) {
            if (fragment == null) continue
            result += fragment
            val child = runCatching {
                val method = fragment.javaClass.methods.firstOrNull {
                    it.name == "getChildFragmentManager" && it.parameterCount == 0
                } ?: return@runCatching null
                method.invoke(fragment)
            }.getOrNull()
            result.addAll(collectFragments(child))
        }
        return result
    }

    /** Busca un id de recurso por nombre (sin depender de la clase R). */
    private fun findById(root: View, activity: Activity, name: String): View? {
        val id = activity.resources.getIdentifier(name, "id", activity.packageName)
        if (id == 0) return null
        return runCatching { root.findViewById<View>(id) }.getOrNull()
    }

    private fun dp(context: Context, value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    /**
     * Muestra la lista de televisores encontrados y, al elegir uno, manda
     * lo que se esta reproduciendo (o un video descargado).
     */
    fun showDevicePicker(activity: Activity) {
        val context = appContext ?: activity
        val progress = AlertDialog.Builder(activity)
            .setMessage("Buscando televisores DLNA en la red...")
            .setCancelable(false)
            .create()
        progress.show()

        CoroutineScope(Dispatchers.Main).launch {
            val info = withContext(Dispatchers.IO) { search(context) }
            progress.dismiss()
            if (info.devices.isEmpty()) {
                showNotFound(activity, info)
                return@launch
            }
            showDeviceList(activity, info.devices)
        }
    }

    /**
     * Busca los televisores de la red.
     *
     * Se hacen las dos cosas **a la vez** (SSDP por multicast y barrido de la
     * subred): antes se hacian en serie y se tardaba mas de 20 segundos.
     * Ahora tardan lo que la mas lenta (unos 6 segundos).
     */
    private suspend fun search(context: Context): ScanInfo = coroutineScope {
        val discovery = async(Dispatchers.IO) {
            SsdpDiscovery.discover(context, timeoutMs = 5_000)
        }
        val scanned = async(Dispatchers.IO) {
            SubnetScanner.scan(context, timeoutMs = 6_000)
        }

        val result = discovery.await()
        val rejected = mutableListOf<String>()
        // Si el descriptor de una IP que ha contestado al SSDP no se puede
        // leer, se le vuelve a preguntar por las rutas tipicas (aqui es
        // donde entra un Samsung: su MediaRenderer esta en 9197/dmr).
        val fallback = HashMap<String, UpnpDevice?>()
        val fromSsdp = result.responses.mapNotNull { response ->
            val inspection = UpnpDescriptor.inspect(response.location, response.address, response.server)
            val device = inspection.device ?: run {
                val ip = response.address
                if (ip.isNullOrBlank()) {
                    null
                } else {
                    if (!fallback.containsKey(ip)) {
                        fallback[ip] = UpnpDescriptor.fetchFromIp(ip)
                            ?: UpnpDescriptor.guessDevice(
                                ip,
                                hintFromServer(response.server),
                                response.server,
                            )
                    }
                    fallback[ip]
                }
            }
            if (device == null) {
                rejected +=
                    "${inspection.rejectedName ?: response.address} (${inspection.reason})" +
                        "\n     ${response.location}"
            }
            device
        }.distinctBy { it.udn.ifBlank { it.location } }

        val fromSubnet = scanned.await().distinctBy { it.udn.ifBlank { it.location } }

        val devices = (fromSsdp + fromSubnet).distinctBy { it.udn.ifBlank { it.location } }
        ScanInfo(
            devices = devices,
            packets = result.packets,
            targets = result.targets,
            subnetScanned = fromSubnet.isEmpty(),
            rejected = rejected,
            locations = result.responses.map { "${it.address} -> ${it.location}" }.distinct(),
        )
    }

    /** Nombre que se le puede poner al televisor solo con la cabecera SSDP. */
    private fun hintFromServer(server: String): String? = when {
        server.contains("Samsung", ignoreCase = true) -> "Televisor Samsung"
        server.contains("LG", ignoreCase = true) -> "Televisor LG"
        server.contains("Philips", ignoreCase = true) -> "Televisor Philips"
        server.contains("Sony", ignoreCase = true) -> "Televisor Sony"
        server.contains("Roku", ignoreCase = true) -> "Roku"
        server.contains("Apple", ignoreCase = true) -> "Apple TV"
        else -> null
    }

    /** Datos del escaneo (para el dialogo de diagnostico). */
    private data class ScanInfo(
        val devices: List<UpnpDevice>,
        val packets: Int,
        val targets: List<String>,
        val subnetScanned: Boolean,
        /** Descriptores encontrados pero descartados (no son TVs). */
        val rejected: List<String>,
        /** Cada respuesta SSDP con su url del descriptor. */
        val locations: List<String>,
    )

    /** Dialogo cuando no se ha encontrado ningun televisor. */
    private fun showNotFound(activity: Activity, info: ScanInfo) {
        val wifi = NetworkUtils.isWifiConnected(appContext ?: activity)
        val ip = NetworkUtils.localIpAddress(appContext ?: activity)
        val message = buildString {
            append("No se ha encontrado ningun televisor.\n\n")
            append("Plugin DLNA: v$PLUGIN_VERSION\n")
            append("Paquetes SSDP recibidos: ${info.packets}\n")
            if (!info.targets.isEmpty()) append("Buscado en: ${info.targets.joinToString(", ")}\n")
            if (info.subnetScanned) append("Subred local revisada: sin descriptores\n")
            append("Wi-Fi del movil: ${if (wifi) "conectado" else "NO conectado"}\n")
            if (ip != null) append("IP del movil: $ip\n")
            if (info.locations.isNotEmpty()) {
                append("\nRespuestas SSDP (ip -> url del descriptor):\n")
                info.locations.take(5).forEach { append("- $it\n") }
            }
            if (info.rejected.isNotEmpty()) {
                append("\nDescartados (con el motivo):\n")
                info.rejected.take(5).forEach { append("- $it\n") }
            }
            append("\nEl televisor tiene que estar encendido y en la misma red Wi-Fi.")
            append("\nSi sigue sin aparecer, introduce su IP a mano")
            append(" (en la TV: Ajustes > General > Red > Estado de red).")
        }
        AlertDialog.Builder(activity)
            .setTitle("No se ha encontrado ningun televisor")
            .setMessage(message)
            .setPositiveButton("Buscar otra vez") { _, _ -> showDevicePicker(activity) }
            .setNeutralButton("Introducir IP") { _, _ -> askForIp(activity) }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    /** Pide la IP del televisor y lo busca directamente. */
    private fun askForIp(activity: Activity) {
        val input = EditText(activity).apply {
            hint = "192.168.1.50"
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            setPadding(
                (20 * activity.resources.displayMetrics.density).toInt(),
                (12 * activity.resources.displayMetrics.density).toInt(),
                (20 * activity.resources.displayMetrics.density).toInt(),
                (12 * activity.resources.displayMetrics.density).toInt(),
            )
        }
        AlertDialog.Builder(activity)
            .setTitle("IP del televisor")
            .setMessage("Escribe la IP que aparece en el menu de red del televisor.")
            .setView(input)
            .setPositiveButton("Buscar") { _, _ ->
                val ip = input.text?.toString()?.trim().orEmpty()
                if (ip.isEmpty()) return@setPositiveButton
                searchByIp(activity, ip)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    /** Busca un televisor por IP (SSDP directo y descriptor por HTTP). */
    private fun searchByIp(activity: Activity, ip: String) {
        val context = appContext ?: activity
        val progress = AlertDialog.Builder(activity)
            .setMessage("Buscando en $ip...")
            .setCancelable(false)
            .create()
        progress.show()
        CoroutineScope(Dispatchers.Main).launch {
            val device = withContext(Dispatchers.IO) {
                val response = SsdpDiscovery.queryHost(ip)
                (response?.let { UpnpDescriptor.fetch(it.location, ip, it.server) }
                    ?: UpnpDescriptor.fetchFromIp(ip))
                    // Ni siquiera el descriptor: se prueba con una orden SOAP
                    // directa a las rutas de control habituales.
                    ?: UpnpDescriptor.guessDevice(ip)
            }
            progress.dismiss()
            if (device == null) {
                Toast.makeText(
                    activity,
                    "No se ha podido conectar con el televisor $ip",
                    Toast.LENGTH_LONG,
                ).show()
                return@launch
            }
            showDeviceList(activity, listOf(device))
        }
    }

    /** Lista de televisores. */
    private fun showDeviceList(activity: Activity, devices: List<UpnpDevice>) {
        val labels = devices.map { device ->
            val model = device.modelName?.takeIf { it.isNotBlank() }
            if (model != null) "${device.friendlyName} ($model)" else device.friendlyName
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle("Transmitir a un televisor")
            .setItems(labels) { _, which ->
                val device = devices[which]
                if (mode == Mode.PICK_DOWNLOAD) {
                    pickDownloadedFile(activity, device)
                } else {
                    castCurrent(activity, device)
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    /** Manda al televisor lo que se esta reproduciendo ahora. */
    private fun castCurrent(activity: Activity, device: UpnpDevice) {
        val source = runCatching { PlayerBridge.currentSource(activity) }.getOrNull()
        if (source == null) {
            AlertDialog.Builder(activity)
                .setTitle("No se ha podido leer lo que se reproduce")
                .setMessage(
                    "El reproductor no ha dado ningun enlace. Puedes enviar en su " +
                        "lugar un video que ya tengas descargado.",
                )
                .setPositiveButton("Enviar una descarga") { _, _ ->
                    pickDownloadedFile(activity, device)
                }
                .setNegativeButton("Cerrar", null)
                .show()
            return
        }
        cast(activity, device, source, follow = true)
    }

    /**
     * Envia algo al televisor.
     *
     * Es el unico camino de envio: tanto si es un enlace de internet como si
     * es una descarga, se decide aqui como se le pasa al televisor.
     */
    private fun cast(
        activity: Activity,
        device: UpnpDevice,
        source: PlaybackSource,
        follow: Boolean,
    ) {
        val context = appContext ?: activity
        val progress = AlertDialog.Builder(activity)
            .setMessage("Transmitiendo a ${device.friendlyName}...")
            .setCancelable(false)
            .create()
        progress.show()
        CoroutineScope(Dispatchers.Main).launch {
            val result = withContext(Dispatchers.IO) { send(context, device, source) }
            progress.dismiss()
            showSendResult(activity, result)
            if (result.ok) {
                session = Session(
                    device = device,
                    lastKey = source.key,
                    lastName = source.name,
                    lastUrl = result.url.orEmpty(),
                    follow = follow,
                )
                // Se pausa el movil para no oirlo a la vez que en la TV.
                runCatching { PlayerBridge.pauseLocal(activity) }
            }
        }
    }

    /**
     * Envia el contenido al televisor y devuelve como ha ido.
     *
     *  - Enlace de internet: se le pasa la url directamente (el televisor la
     *    abre por su cuenta).
     *  - Descarga local: se publica en el servidor HTTP del movil y se le
     *    pasa la url HTTP. El televisor no puede abrir un `content://`.
     */
    private fun send(
        context: Context,
        device: UpnpDevice,
        source: PlaybackSource,
    ): SendResult = when (source) {
        is PlaybackSource.Network -> {
            val mime = LocalMedia.mimeTypeOfUrl(source.url)
            val set = AvTransportClient.setUri(device, source.url, source.name, null, mime)
            // Se manda a parar lo anterior: el televisor Samsung bloquea el
            // transporte mientras carga lo que tenia antes.
            if (set.ok) runCatching { AvTransportClient.resetTransport(device) }
            val play = if (set.ok) AvTransportClient.play(device) else set
            val ok = set.ok && play.ok
            SendResult(
                ok = ok,
                message = if (ok) {
                    "Enviado a ${device.friendlyName}: ${source.name}\n" +
                        "Si en la tele aparece un aviso para permitir la conexion, " +
                        "aceptalo."
                } else {
                    "El televisor no acepto la orden (${failReason(set, play)})"
                },
                url = source.url,
            )
        }
        is PlaybackSource.Local -> sendLocal(context, device, source)
    }

    /**
     * Explicacion del fallo.
     *
     * Se mira primero el `Play` y despues el `SetAVTransportURI`: si solo se
     * mirase el primero, cuando el que falla es el segundo se diria "ok" y no
     * se sabria que paso.
     */
    private fun failReason(set: AvTransportClient.Result, play: AvTransportClient.Result): String =
        if (!play.ok) play.explain() else set.explain()
    /** Publica la descarga en el servidor local y la manda al televisor. */
    private fun sendLocal(
        context: Context,
        device: UpnpDevice,
        source: PlaybackSource.Local,
    ): SendResult {
        val ip = NetworkUtils.localIpAddress(context)
            ?: return SendResult(
                false,
                "No se ha podido averiguar la IP local del telefono",
                null,
            )
        if (!server.ensureStarted(context, ip)) {
            return SendResult(false, "No se pudo arrancar el servidor HTTP", null)
        }
        val media = LocalMedia(source.uri, source.displayName ?: source.name, source.length)
        val subtitles = source.subtitles(context)
        val published = server.publish(media, subtitles)
            ?: return SendResult(false, "No se pudo publicar el video en el servidor", null)
        val mediaUrl = server.url(published.mediaPath)
        val subtitleUrl = published.subtitlePath?.let { server.url(it) }
        val set = AvTransportClient.setUri(
            device = device,
            mediaUrl = mediaUrl,
            title = source.name,
            subtitleUrl = subtitleUrl,
            mimeType = media.mimeType,
        )
        val play = if (set.ok) AvTransportClient.play(device) else set
        val ok = set.ok && play.ok
        Log.d(TAG, "Enviado al TV: $mediaUrl (${media.mimeType})")
        return SendResult(
            ok = ok,
            message = if (ok) {
                "Enviado a ${device.friendlyName}: ${source.name}\n" +
                    "Si en la tele aparece un aviso para permitir la conexion, " +
                    "aceptalo."
            } else {
                "El televisor no acepto la orden (${failReason(set, play)})"
            },
            url = mediaUrl,
        )
    }

    /** Opcion secundaria: enviar un video ya descargado. */
    private fun pickDownloadedFile(activity: Activity, device: UpnpDevice) {
        val context = appContext ?: activity
        CoroutineScope(Dispatchers.Main).launch {
            val downloads = withContext(Dispatchers.IO) { DownloadLibrary.list(context) }
            if (downloads.isEmpty()) {
                AlertDialog.Builder(activity)
                    .setTitle("No hay descargas")
                    .setMessage("No se ha encontrado ningun video descargado en el telefono.")
                    .setPositiveButton("Cerrar", null)
                    .show()
                return@launch
            }
            val labels = downloads.map { item ->
                val size = if (item.size > 0) {
                    " (${item.size / 1024 / 1024} MB)"
                } else {
                    ""
                }
                "${item.name}$size"
            }.toTypedArray()
            AlertDialog.Builder(activity)
                .setTitle("Que video se reproduce en ${device.friendlyName}?")
                .setItems(labels) { _, which ->
                    val item = downloads[which]
                    cast(
                        activity = activity,
                        device = device,
                        source = PlaybackSource.Local(
                            name = item.name,
                            uri = item.media.uri,
                            displayName = item.media.displayName,
                            relativePath = item.relativePath,
                            basePath = item.basePath,
                            length = item.size,
                            subtitle = item.subtitles,
                        ),
                        // Aqui el usuario ha elegido el video a mano: no se
                        // sigue al reproductor (que estaria sonando otra cosa).
                        follow = false,
                    )
                }
                .setNegativeButton("Cancelar", null)
                .show()
        }
    }
}
