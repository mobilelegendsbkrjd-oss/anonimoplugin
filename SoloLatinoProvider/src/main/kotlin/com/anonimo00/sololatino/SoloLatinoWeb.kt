package com.anonimo00.sololatino

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.CloudStreamApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import kotlin.coroutines.resume

/** Error thrown when Cloudflare blocks the request (error 1020). */
internal class SoloLatinoBlockedException(message: String) : Exception(message)

/**
 * Error thrown when the site refuses to show its pages to the embedded
 * browser ("Navegador no compatible detectado").
 */
internal class SoloLatinoBrowserRejectedException(message: String) : Exception(message)

/**
 * Cliente HTTP de sololatino.net basado en un WebView real.
 *
 * ## Por que hace falta un WebView
 *
 * Cloudflare protege sololatino.net con una regla de firewall (error 1020,
 * pagina "Sorry, you have been blocked") que no se puede esquivar con
 * cabeceras: se ha comprobado que **toda** combinacion de user-agent, cabeceras
 * de navegacion y la cookie `cf_clearance` sigue devolviendo 403, mientras que
 * la misma url cargada en un navegador (Brave o Chrome) responde 200. El
 * bloqueo decide por la huella TLS/HTTP del cliente, no por las cabeceras, asi
 * que la unica forma de pasar es usar la pila de red de Chromium.
 *
 * Por eso aqui no se usa OkHttp: se carga la pagina en un WebView y se hace la
 * peticion desde dentro de la pagina con `fetch()`, que sale con la huella
 * real del navegador y con las cookies de la sesion.
 *
 * ## Como se usa
 *
 * ```
 * SoloLatinoWeb.withBrowser { browser ->
 *     val html = browser.html("https://sololatino.net/serie/...")
 *     val respuesta = browser.eval("...")
 * }
 * ```
 *
 * El bloque recibe siempre el mismo navegador, de modo que la pagina que se
 * ha cargado define el origen desde el que se hacen las peticiones (mismo
 * origen, sin problemas de CORS).
 */
internal object SoloLatinoWeb {
    /**
     * Portada del sitio. Se carga en lugar de una ficha concreta porque es
     * mucho mas ligera y basta para poder pedir cualquier pagina del mismo
     * origen.
     */
    const val HOME = "https://sololatino.net/"

    /** Characters transferred on each `evaluateJavascript` call. */
    private const val CHUNK = 120_000

    /** Maximum wait time for a page to finish loading. */
    private const val LOAD_TIMEOUT_MS = 30_000L

    /**
     * Maximum wait time for a script running inside the page to answer.
     *
     * It was 90 seconds: with that value a single blocked page kept the
     * browser busy for a minute and a half, and the app (which only gives
     * 120 seconds for the whole home page) gave up before the other
     * categories could be loaded.
     */
    internal const val SCRIPT_TIMEOUT_MS = 25_000L

    /**
     * Maximum wait time for a single `evaluateJavascript` call.
     *
     * When Cloudflare shows its challenge page the renderer of Chromium stays
     * busy and the callback is never called: without this limit the call
     * hung until the app cancelled everything.
     */
    private const val RAW_TIMEOUT_MS = 12_000L

    private val mutex = Mutex()

    /**
     * Cache de las paginas ya descargadas.
     *
     * El sitio bloquea (Cloudflare) cuando se le hacen muchas peticiones
     * seguidas, asi que una pagina que ya se tiene no se vuelve a pedir.
     */
    private val cache = HashMap<String, Pair<Long, String>>()

    /** Tiempo que una pagina guardada sirve de respuesta. */
    private const val CACHE_TTL_MS = 5 * 60 * 1000L

    /** Tiempo que una pagina guardada en disco sirve de respuesta. */
    private const val DISK_CACHE_TTL_MS = 30 * 60 * 1000L

    /**
     * Separacion minima entre dos peticiones al sitio.
     *
     * El sitio bloquea ("App no autorizada") a quien pregunta sin parar:
     * con ocho peticiones seguidas ya lo hacia. Separando las peticiones el
     * ritmo parece el de una persona.
     */
    private const val MIN_GAP_MS = 2_000L

    /** Momento de la ultima peticion hecha al sitio. */
    private var lastRequestAt = 0L

    /** Peticiones hechas dentro de la ventana del cupo. */
    private val requestTimes = ArrayDeque<Long>()

    /** Si el cupo ya se ha leido de disco. */
    @Volatile
    private var quotaLoaded = false

    /**
     * Maximo de peticiones por ventana.
     *
     * El sitio responde "App no autorizada" a quien le hace muchas
     * peticiones seguidas: con ocho ya lo hacia. Se queda en seis para no
     * llegar al limite.
     */
    private const val MAX_REQUESTS = 6

    /** Ventana del cupo, en milisegundos. */
    private const val WINDOW_MS = 90_000L

    /** Espera maxima a que se libere el cupo. */
    private const val QUOTA_WAIT_MS = 45_000L

    /**
     * Espera a que haya hueco en el cupo de peticiones.
     *
     * El sitio bloquea a quien le hacen muchas peticiones seguidas: con
     * unas ocho ya responde "App no autorizada". Aqui se espera a que se
     * libere una en vez de preguntar y que lo tome como un ataque.
     */
    internal suspend fun waitQuota() {
        loadQuota()
        val wait = synchronized(requestTimes) {
            val now = System.currentTimeMillis()
            while (requestTimes.isNotEmpty() && now - requestTimes.first() > WINDOW_MS) {
                requestTimes.removeFirst()
            }
            if (requestTimes.size < MAX_REQUESTS) {
                requestTimes.addLast(now)
                // Se guarda tambien la peticion que acaba de entrar: de lo
                // contrario cerrar la app reiniciaria el cupo y el sitio
                // volveria a rechazar la siguiente tanda.
                saveQuota()
                return
            }
            WINDOW_MS - (now - requestTimes.first())
        }
        if (wait <= 0L) return
        Log.w(
            SoloLatinoWeb.TAG,
            "cupo de peticiones lleno: se esperan ${wait / 1000} s",
        )
        delay(wait + 500L)
        // Tras la espera se vuelve a mirar: si sigue lleno, se pregunta
        // igualmente (mejor un intento que un error).
        loadQuota()
        val now = System.currentTimeMillis()
        synchronized(requestTimes) {
            while (requestTimes.isNotEmpty() && now - requestTimes.first() > WINDOW_MS) {
                requestTimes.removeFirst()
            }
            requestTimes.addLast(now)
        }
        saveQuota()
    }

    /**
     * Lee el cupo guardado en disco.
     *
     * El sitio cuenta las peticiones en el servidor, asi que cerrar la app
     * no tiene que reiniciar la cuenta: si no, al abrirla se piden las
     * cuatro secciones de la portada y se vuelve a topar con el bloqueo.
     */
    private fun loadQuota() {
        if (quotaLoaded) return
        quotaLoaded = true
        val dir = cacheDir ?: return
        val file = File(dir, "quota.txt")
        if (!file.isFile) return
        val now = System.currentTimeMillis()
        val times = runCatching {
            file.readLines()
                .mapNotNull { it.trim().toLongOrNull() }
                .filter { now - it <= WINDOW_MS }
        }.getOrNull().orEmpty()
        synchronized(requestTimes) {
            requestTimes.clear()
            requestTimes.addAll(times.sorted())
        }
    }

    /** Guarda el cupo en disco. */
    private fun saveQuota() {
        val dir = cacheDir ?: return
        runCatching {
            val now = System.currentTimeMillis()
            val times = synchronized(requestTimes) {
                requestTimes.filter { now - it <= WINDOW_MS }
            }
            File(dir, "quota.txt").writeText(times.joinToString("\n"))
        }
    }

    /** Carpeta donde se guarda la cache en disco. */
    @Volatile
    private var cacheDir: File? = null

    @Volatile
    private var context: Context? = null

    @Volatile
    private var activity: Activity? = null

    @Volatile
    private var view: WebView? = null

    /** Origin (`scheme://host`) of the page currently loaded. */
    @Volatile
    internal var origin: String? = null

    /**
     * Ultima url de stream (playlist o video) que ha pedido una pagina.
     *
     * Se guarda al interceptar las peticiones del navegador: es la forma
     * mas fiable de averiguar por que url esta sirviendo el video un
     * reproductor, porque el enlace suele estar escondido en un script
     * empaquetado o cifrado.
     */
    @Volatile
    internal var interceptedStream: String? = null

    /** Cabeceras con las que el navegador pidio ese stream. */
    @Volatile
    internal var interceptedHeaders: Map<String, String> = emptyMap()

    /** Peticiones que son una playlist o un video. */
    private val STREAM_REGEX = Regex(
        """(?i)(\.m3u8|\.mp4|\.mpd)(\?|$)|urlset/master\.txt|/master\.txt|/master\.m3u8""",
    )

    /**
     * Client Hints de Chrome en Android.
     *
     * El sitio comprueba que el User-Agent y los Client Hints pertenezcan al
     * mismo navegador oficial. Antes se declaraba Brave en estas cabeceras
     * mientras el motor era Chromium: esa combinacion se rechazaba con
     * "App no autorizada". Ahora se declara Chrome, que es el navegador
     * instalado y verificado en el dispositivo.
     */
    private val CHROME_CLIENT_HINTS = mapOf(
        "Sec-CH-UA" to "\"Chromium\";v=\"158\", \"Not.A/Brand\";v=\"24\", \"Google Chrome\";v=\"158\"",
        "Sec-CH-UA-Mobile" to "?1",
        "Sec-CH-UA-Platform" to "\"Android\"",
    )

    /** Chrome de escritorio, para cuando el sitio no acepta el del movil. */
    private const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36"

    /**
     * User-agents que se prueban, en orden.
     *
     * El primero es el de Chrome oficial en Android, sin las marcas que
     * delatan un WebView (`; wv` y `Version/4.0`). SoloLatino exige que el
     * User-Agent y los Client Hints coincidan con Chrome; declarar otro
     * navegador (por ejemplo Brave) provoca la pagina "App no autorizada".
     *
     * Los siguientes son la reserva por si el sitio deja de aceptar el
     * primero.
     */
    private val USER_AGENTS = listOf(
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/158.0.0.0 Mobile Safari/537.36",
        "Mozilla/5.0 (Linux; Android 12; moto g52) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/158.0.0.0 Mobile Safari/537.36",
        DESKTOP_USER_AGENT,
    )

    /**
     * User-agent que se usa en el navegador.
     *
     * El del WebView de Android lleva "; wv" (y "Version/4.0"), que es la
     * forma de decir "esto es un WebView, no un navegador": el sitio lo
     * rechaza con "Navegador no compatible detectado". Se quitan esas
     * marcas; si aun asi lo rechaza, [useAlternativeUserAgent] cambia a un
     * Chrome de escritorio y se vuelve a probar.
     */
    @Volatile
    private var userAgent: String? = null

    @Volatile
    private var alternativeUserAgent = false

    /**
     * Marca que la pagina actual hay que volver a cargarla.
     *
     * Se usa cuando cambia el user-agent: la pagina que hay cargada se
     * sirvio con el user-agent viejo, asi que leer su DOM no sirve de nada
     * (es el que rechazaba al navegador).
     */
    @Volatile
    internal var forceReload = false

    /**
     * Normaliza una url para poder compararla con otra.
     *
     * El sitio responde igual a `/buscar?q=x` y a `/buscar/?q=x`, asi que la
     * barra final se quita y los parametros se ordenan.
     */
    internal fun normalizeUrl(url: String): String {
        val noHash = url.substringBefore("#")
        val mark = noHash.indexOf('?')
        val base = (if (mark >= 0) noHash.substring(0, mark) else noHash).trimEnd('/')
        val query = if (mark >= 0) noHash.substring(mark + 1) else ""
        val params = query.split('&').filter { it.isNotBlank() }.sorted().joinToString("&")
        return if (params.isEmpty()) base else "$base?$params"
    }

    /** User-agent con el que se abre el navegador. */
    private fun currentUserAgent(): String {
        userAgent?.let { return it }
        // El de Chrome: es el unico que el sitio acepta de verdad (ver
        // USER_AGENTS).
        userAgent = USER_AGENTS.first()
        return userAgent!!
    }

    /**
     * Cambia al siguiente user-agent de la lista.
     *
     * Se usa cuando el sitio rechaza al navegador embebido ("Abre SoloLatino
     * en tu navegador"): lo que el servidor ve es el user-agent, asi que
     * cambiarlo es lo que hace que la pagina pase.
     *
     * @return true si se ha cambiado a otro user-agent.
     */
    internal suspend fun useNextUserAgent(): Boolean {
        val index = USER_AGENTS.indexOf(userAgent)
        val next = USER_AGENTS.getOrNull(index + 1) ?: return false
        userAgent = next
        alternativeUserAgent = true
        // El WebView solo se puede tocar desde el hilo principal: llamarlo
        // desde el dispatcher de fondo lanza
        // "A WebView method was called on thread 'DefaultDispatcher-worker-N'".
        withContext(Dispatchers.Main) {
            view?.settings?.userAgentString = next
        }
        // La pagina que hay cargada se sirvio con el user-agent viejo: hay que
        // cargarla otra vez, si no se volveria a leer la pagina rechazada.
        forceReload = true
        Log.w(TAG, "Se prueba con otro user-agent: $next")
        return true
    }

    /**
     * Empieza una sesion de navegador nueva.
     *
     * El sitio lleva la cuenta de las peticiones de cada sesion (por las
     * cookies): a partir de cierto numero responde "App no autorizada" a
     * todo lo que venga de esa sesion. Como el navegador del usuario (Brave,
     * Chrome...) tiene su propia sesion, sigue funcionando mientras el
     * WebView ya no pasa.
     *
     * Aqui se borran las cookies y se crea un WebView nuevo, de modo que la
     * pagina vuelva a servirse como si fuera la primera vez.
     */
    internal suspend fun resetSession() {
        Log.w(TAG, "Se reinicia la sesion del navegador (cookies)")
        withContext(Dispatchers.Main) {
            view?.let { old ->
                runCatching { (old.parent as? ViewGroup)?.removeView(old) }
                runCatching { old.stopLoading() }
                runCatching { old.destroy() }
            }
            view = null
            origin = null
            interceptedStream = null
            forceReload = true
        }
        runCatching {
            val cookies = CookieManager.getInstance()
            cookies.removeAllCookies(null)
            cookies.flush()
        }
        // Se espera a que las cookies se borren de verdad: si no, la nueva
        // sesion nace con las mismas y el sitio sigue rechazando.
        delay(500L)
    }

    /**
     * User-agent del navegador.
     *
     * Se manda tambien en los enlaces de video: el reproductor de
     * CloudStream usa el suyo propio y algunos CDN lo rechazan.
     */
    internal fun browserUserAgent(): String = currentUserAgent()

    /**
     * Cambia el user-agent a uno de escritorio y vuelve a cargar la pagina.
     *
     * Se usa cuando el sitio dice que el navegador no es compatible: con el
     * user-agent de escritorio suele dejar pasar la pagina.
     */
    internal suspend fun useAlternativeUserAgent() {
        // El navegador ya se abre con el user-agent de Chrome: si el sitio lo
        // rechaza, se prueban los de la lista (ver [useNextUserAgent]).
        if (!useNextUserAgent()) {
            Log.w(TAG, "Ya se han probado todos los user-agents")
        }
    }

    /** Saves the Android context needed to create the WebView. */
    fun attach(ctx: Context) {
        if (context == null) context = ctx.applicationContext
        // CloudStream passes the activity, and a WebView only works reliably
        // when it is part of a window hierarchy.
        if (activity == null) activity = ctx as? Activity
        if (cacheDir == null) {
            cacheDir = File(ctx.filesDir, "sololatino-cache").apply {
                runCatching { mkdirs() }
            }
        }
    }

    /**
     * Runs [block] with exclusive access to the browser. No other request can
     * change the loaded page while the block runs.
     */
    suspend fun <T> withBrowser(block: suspend (SoloLatinoBrowser) -> T): T =
        mutex.withLock { block(SoloLatinoBrowser()) }

    /**
     * Pagina guardada en la cache, si sigue siendo valida.
     *
     * Primero se mira en memoria y despues en disco: la cache de disco
     * sobrevive a que se cierre la app, que es cuando mas peticiones se
     * hacen (al abrirla se cargan las cuatro secciones de la portada).
     */
    internal fun cached(url: String): String? {
        val entry = cache[url]
        if (entry != null) {
            val (at, html) = entry
            if (System.currentTimeMillis() - at <= CACHE_TTL_MS) return html
            cache.remove(url)
        }
        return cachedOnDisk(url)
    }

    /** Pagina guardada en disco, si sigue siendo valida. */
    private fun cachedOnDisk(url: String): String? {
        val dir = cacheDir ?: return null
        val stamp = File(dir, key(url) + ".ts")
        val body = File(dir, key(url) + ".html")
        if (!stamp.isFile || !body.isFile) return null
        val at = runCatching { stamp.readText().trim().toLong() }.getOrNull() ?: return null
        if (System.currentTimeMillis() - at > DISK_CACHE_TTL_MS) return null
        val html = runCatching { body.readText() }.getOrNull() ?: return null
        if (html.isBlank()) return null
        // Se pasa tambien a la cache de memoria.
        cache[url] = at to html
        return html
    }

    /** Guarda una pagina en la cache (memoria y disco). */
    internal fun remember(url: String, html: String) {
        if (cache.size > 40) cache.clear()
        val now = System.currentTimeMillis()
        cache[url] = now to html
        runCatching {
            val dir = cacheDir ?: return@runCatching
            val stamp = File(dir, key(url) + ".ts")
            val body = File(dir, key(url) + ".html")
            body.writeText(html)
            stamp.writeText(now.toString())
        }
    }

    /** Nombre del archivo de una url en la cache. */
    private fun key(url: String): String =
        Integer.toHexString(url.hashCode()) + "-" + url.length

    /**
     * Espera lo que haga falta para no hacer rafagas de peticiones.
     *
     * El sitio bloquea al que pregunta sin parar: de cuatro peticiones
     * seguidas, la cuarta ya suele venir con un 403.
     */
    internal suspend fun waitTurn() {
        val wait = MIN_GAP_MS - (System.currentTimeMillis() - lastRequestAt)
        if (wait > 0) delay(wait)
        lastRequestAt = System.currentTimeMillis()
    }

    private fun appContext(): Context =
        context ?: CloudStreamApp.context ?: error("No hay contexto de Android para el WebView")

    @SuppressLint("SetJavaScriptEnabled")
    private fun createView(): WebView {
        val web = WebView(appContext())
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        // El WebView de Android se identifica con "; wv" y con
        // "Version/4.0" en el user-agent: el sitio lo reconoce y responde
        // "Navegador no compatible detectado" en lugar de la pagina. Se
        // quitan esas marcas para que se identifique como un Chrome normal.
        web.settings.userAgentString = currentUserAgent()
        // Las imagenes no hacen falta para el HTML y ralentizan la carga.
        web.settings.blockNetworkImage = true
        web.settings.loadsImagesAutomatically = false
        // Sin cache: las paginas llevan tokens con caducidad y una copia
        // cacheada devolveria enlaces ya expirados.
        web.settings.cacheMode = WebSettings.LOAD_NO_CACHE
        web.setBackgroundColor(0)
        runCatching { CookieManager.getInstance().setAcceptCookie(true) }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                origin = originOf(url.orEmpty())
            }

            /**
             * Se guardan las peticiones de video: asi se puede saber que
             * playlist esta usando el reproductor sin tener que descifrar su
             * codigo.
             */
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                if (STREAM_REGEX.containsMatchIn(url)) {
                    interceptedStream = url
                    interceptedHeaders = request.getRequestHeaders()
                        ?.filterKeys { it.equals("Referer", true) || it.equals("Origin", true) || it.equals("Cookie", true) }
                        ?.mapKeys { it.key.lowercase() }
                        ?: emptyMap()
                }
                return null
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                // Los errores de los recursos que no son la pagina principal
                // no interesan: el reproductor puede pedir Advertising y
                // fallar sin que la pagina este mal.
            }
        }
        view = web
        attachToWindow(web)
        return web
    }

    /**
     * Adds the WebView to the current activity. A WebView that is not in a
     * window hierarchy may not load pages on some Android versions, so it is
     * added invisible with a size of 1x1. If there is no activity the WebView
     * is used without attaching it (it still works on most devices).
     */
    private fun attachToWindow(web: WebView) {
        runCatching {
            val activity = activity ?: return@runCatching
            web.visibility = View.INVISIBLE
            activity.addContentView(
                web,
                ViewGroup.LayoutParams(1, 1),
            )
        }
    }

    private suspend fun ensureView(): WebView = withContext(Dispatchers.Main) {
        view ?: createView()
    }

    /** Loads [url] and waits until the page can be used. */
    internal suspend fun load(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = LOAD_TIMEOUT_MS,
    ): Boolean {
        // A second attempt: the first one can fail because the connection was
        // cut or because the page was still warming up.
        repeat(2) { attempt ->
            if (loadOnce(url, headers, timeoutMs)) return true
            if (attempt == 0) delay(800L)
        }
        return false
    }

    /**
     * One attempt to load [url].
     *
     * It does not wait for `onPageFinished`: that event only arrives when
     * every resource of the page (publicidad, scripts de seguimiento...) has
     * finished loading, and with Cloudflare in front of the site it can take
     * more than 20 seconds. What matters is that the document is already
     * parsed, which is seen by looking at `document.readyState`.
     *
     * Waiting for the whole page was the reason the downloads were cancelled:
     * the episode took more than 30 seconds to resolve and the app gave up.
     */
    internal suspend fun loadOnce(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = LOAD_TIMEOUT_MS,
    ): Boolean {
        val web = ensureView()
        val started = System.currentTimeMillis()
        // The page that is loaded right now: if it is still the same one when
        // the new page finishes, the load did not happen.
        val previous = runCatching { decode(evalRaw("location.href")) }.getOrNull().orEmpty()
        // Identificador del documento actual: cambia en cada navegacion, asi
        // que sirve para saber que la pagina se ha vuelto a cargar (por
        // ejemplo, cuando cambia el user-agent).
        val previousDoc = runCatching {
            decode(evalRaw("String(performance.timeOrigin||0)"))
        }.getOrNull().orEmpty()
        withContext(Dispatchers.Main) {
            // `loadUrl` solo permite anadir cabeceras en la primera peticion
            // de una navegacion. Se incluyen los Client Hints de Chrome para
            // que coincidan con el user-agent y el sitio no responda con
            // "App no autorizada".
            val navigationHeaders = headers + CHROME_CLIENT_HINTS
            web.loadUrl(url, navigationHeaders)
        }
        val target = url.substringBefore("#")
        val deadline = started + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            delay(150)
            // Documento actual, url y estado, todo en una sola llamada.
            val state = runCatching {
                decode(
                    evalRaw(
                        "String(performance.timeOrigin||0)+" +
                                "String.fromCharCode(1)+location.href+" +
                                "String.fromCharCode(1)+document.readyState",
                    ),
                )
            }.getOrNull().orEmpty()
            val parts = state.split('\u0001')
            if (parts.size < 3) continue
            val docId = parts[0]
            val href = parts[1]
            val ready = parts[2]
            val parsed = ready == "interactive" || ready == "complete"
            if (!parsed) continue
            if (normalizeUrl(href) == normalizeUrl(target)) {
                // Con una recarga explicita hay que esperar al documento
                // nuevo: si no, se leeria el viejo (el que habia rechazado al
                // navegador).
                val reloaded = docId.isNotBlank() && docId != previousDoc
                if (!forceReload || reloaded || System.currentTimeMillis() - started > 3_000) {
                    origin = originOf(href)
                    Log.d(TAG, "load ok (${System.currentTimeMillis() - started} ms): $url")
                    return true
                }
                continue
            }
            // The page has redirected somewhere else (the player does that):
            // it is valid as long as it is not the page that was loaded before.
            if (
                href.isNotBlank() &&
                normalizeUrl(href) != normalizeUrl(previous) &&
                href != "about:blank"
            ) {
                origin = originOf(href)
                Log.d(TAG, "load ok (${System.currentTimeMillis() - started} ms, redirige a $href): $url")
                return true
            }
        }
        Log.w(TAG, "load timeout (${System.currentTimeMillis() - started} ms): $url")
        return false
    }

    /** Url de la pagina que hay cargada ahora mismo. */
    internal suspend fun pageUrl(): String =
        runCatching { decode(evalRaw("location.href")) }.getOrNull().orEmpty()

    /**
     * HTML de la pagina cargada. Se usa para sacar los enlaces que el
     * reproductor deja en su propio javascript (por ejemplo Vidhide publica
     * hls2, hls3 y hls4 y solo uno de ellos responde).
     */
    internal suspend fun currentDom(): String =
        runCatching { decode(evalRaw("document.documentElement.outerHTML")) }
            .getOrNull().orEmpty()

    /**
     * Navigates to [url] as a real navigation from the page that is loaded
     * right now. Chromium sends the `Referer` of that page by itself, which
     * is what some players ask for.
     *
     * The arrival is confirmed by watching `location.href` instead of waiting
     * for `onPageFinished`: the page that is loaded now can also fire that
     * event after the navigation has started, which would make the caller
     * read the old page.
     */
    internal suspend fun navigateReal(url: String): Boolean {
        val web = ensureView()
        withContext(Dispatchers.Main) {
            // La navegacion conserva las Client Hints de Chrome de la pagina
            // actual y mantiene las cookies de la sesion.
            web.evaluateJavascript("location.href=${JSONObject.quote(url)};1") { }
        }
        val target = url.substringBefore("#")
        val path = target.substringAfter("://").substringAfter('/')
        val deadline = System.currentTimeMillis() + LOAD_TIMEOUT_MS
        var arrived = false
        while (System.currentTimeMillis() < deadline) {
            delay(250)
            val current = runCatching { decode(evalRaw("location.href")) }.getOrNull().orEmpty()
            if (normalizeUrl(current) == normalizeUrl(target) || current.contains(path)) {
                arrived = true
                break
            }
        }
        if (!arrived) {
            Log.w(TAG, "navigateReal: no se ha llegado a $url")
            return false
        }
        // Se espera a que el documento termine de cargarse: hay paginas (la
        // del buscador) que pintan los resultados con javascript y se leen
        // vacias si se miran antes de tiempo.
        val fullDeadline = minOf(deadline, System.currentTimeMillis() + 15_000)
        while (System.currentTimeMillis() < fullDeadline) {
            val ready = runCatching { decode(evalRaw("document.readyState")) }.getOrNull().orEmpty()
            if (ready == "complete") {
                origin = originOf(
                    runCatching { decode(evalRaw("location.href")) }.getOrNull().orEmpty(),
                )
                return true
            }
            delay(200)
        }
        // Con el documento ya parseado se sigue adelante: el contenido se
        // revisa despues hasta que deja de cambiar.
        val ready = runCatching { decode(evalRaw("document.readyState")) }.getOrNull().orEmpty()
        if (ready == "interactive" || ready == "complete") {
            origin = originOf(
                runCatching { decode(evalRaw("location.href")) }.getOrNull().orEmpty(),
            )
            return true
        }
        Log.w(TAG, "navigateReal: la pagina $url no termino de cargar")
        return false
    }

    /**
     * Navigates to [refererUrl] and then to [url], both as real navigations.
     *
     * Chromium sends the page it comes from as the `Referer`, so this is the
     * only way to reproduce exactly what a browser does when the player is
     * opened from the page of the episode.
     */
    internal suspend fun navigateWithReferer(url: String, refererUrl: String): Boolean {
        if (!navigateReal(refererUrl)) return false
        return navigateReal(url)
    }

    /**
     * Loads a small page whose origin is [origin] and that contains an iframe
     * with [url].
     *
     * This is the way the player of the site has to be opened: loaded as a
     * normal page it answers 302 and sends the visitor to google.com, but
     * inside an iframe it serves the real player. Because the iframe has the
     * same origin as the page that contains it, its content can be read from
     * here.
     *
     * With [sandboxed] the iframe gets `sandbox="allow-same-origin"`: the
     * player checks that it is embedded in sololatino.net and, when it is
     * not, it replaces its own page with a "blocked" notice (that is what
     * happened when the iframe was loaded from the player's own origin). The
     * sandbox keeps the origin of the iframe (so it can still be read from
     * here) but does not run its scripts, so the page stays intact.
     */
    internal suspend fun loadIframe(
        origin: String,
        url: String,
        sandboxed: Boolean = false,
    ): Boolean {
        val web = ensureView()
        val sandbox = if (sandboxed) " sandbox=\"allow-same-origin\"" else ""
        val html = "<!doctype html><html><head><meta charset=\"utf-8\"></head>" +
                "<body style=\"margin:0;background:#000\">" +
                "<iframe id=\"player\" src=\"${escapeAttribute(url)}\"$sandbox " +
                "style=\"border:0;width:100%;height:100vh\"></iframe>" +
                "</body></html>"
        withContext(Dispatchers.Main) {
            // La pagina local se carga con la misma huella que las navegaciones
            // reales del sitio, incluidas las Client Hints de Chrome.
            web.loadDataWithBaseURL(origin, html, "text/html", "utf-8", null)
        }
        this.origin = origin
        return true
    }

    /** Escapes a value to be used inside a double quoted HTML attribute. */
    private fun escapeAttribute(value: String): String {
        val amp = 38.toChar()
        val quote = 34.toChar()
        val less = 60.toChar()
        val greater = 62.toChar()
        return value
            .replace(amp.toString(), "$amp" + "amp;")
            .replace(quote.toString(), "$amp" + "quot;")
            .replace(less.toString(), "$amp" + "lt;")
            .replace(greater.toString(), "$amp" + "gt;")
    }

    /**
     * Evaluates [script] and returns the raw JSON result of the WebView.
     *
     * The call has a time limit: if the renderer of Chromium is busy (for
     * example with the challenge page of Cloudflare) the callback is never
     * called and the request stayed hanging until the app gave up.
     */
    private suspend fun evalRaw(script: String): String = withContext(Dispatchers.Main) {
        val web = ensureView()
        withTimeoutOrNull(RAW_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                web.evaluateJavascript(script) { result ->
                    if (cont.isActive) cont.resume(result ?: "null")
                }
            }
        } ?: "null"
    }

    /**
     * Runs an asynchronous script (it must return a promise) and waits for the
     * result, which is left by the script in `window.__slVal`.
     */
    internal suspend fun evalAsync(script: String): String {
        evalRaw(
            "window.__slOk=false;window.__slVal=null;" +
                    "Promise.resolve().then(function(){return (" + script + ");})" +
                    ".then(function(v){window.__slVal=(v===undefined||v===null)?'':String(v);window.__slOk=true;}," +
                    "function(e){window.__slVal='__SL_ERROR__'+(e&&e.message?e.message:String(e));window.__slOk=true;});1;"
        )
        val deadline = System.currentTimeMillis() + SCRIPT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (evalRaw("window.__slOk===true") == "true") {
                val value = readValue()
                if (value.startsWith("__SL_ERROR__")) {
                    throw IllegalStateException(value.removePrefix("__SL_ERROR__"))
                }
                return value
            }
            delay(100)
        }
        throw IllegalStateException("El script de la pagina no respondio a tiempo")
    }

    /**
     * Reads `window.__slVal`. Large strings are transferred in chunks so that
     * the IPC message limit is never reached.
     */
    private suspend fun readValue(): String {
        val length = evalRaw("String(window.__slVal||'').length").trim().toIntOrNull() ?: 0
        if (length <= CHUNK) return decode(evalRaw("window.__slVal||''"))
        val out = StringBuilder(length)
        var index = 0
        while (index < length) {
            val end = minOf(index + CHUNK, length)
            out.append(decode(evalRaw("window.__slVal.slice($index,$end)")))
            index = end
        }
        return out.toString()
    }

    /** Decodes the JSON representation returned by `evaluateJavascript`. */
    private fun decode(raw: String): String {
        val value = runCatching { JSONTokener(raw).nextValue() }.getOrNull()
        return value?.toString().orEmpty()
    }

    /** Origin (`scheme://host`) of [url]. */
    private fun originOf(url: String): String {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return url
        val scheme = uri.scheme ?: return url
        val authority = uri.authority ?: return url
        return "$scheme://$authority"
    }

    /** Etiqueta de los logs. */
    internal const val TAG = "SoloLatino"
}

/** Result of a request made from inside the page. */
internal class SoloLatinoFetch(
    val status: Int,
    val ok: Boolean,
    val body: String,
)

/**
 * Content of a loaded page: the rendered DOM and the HTML served by the
 * server.
 *
 * Both are needed because the two ways of getting them are not equivalent:
 * the DOM is the page as it was loaded (with the headers used to load it) and
 * the HTML is what the server answers to a request made from that page (which
 * may not carry the same headers).
 */
internal class SoloLatinoPage(val dom: String, val html: String)

/**
 * Browser session: a loaded page plus the ability to make requests from
 * inside it (same origin, real browser fingerprint).
 */
internal class SoloLatinoBrowser internal constructor() {

    /**
     * Returns the original HTML of [url], downloaded from inside the browser.
     *
     * If the page has not been loaded yet, or comes from another origin, it is
     * loaded first.
     *
     * ## Como se pide la pagina
     *
     *  1. Si ya esta cargada, se lee su DOM.
     *  2. Si no, se pide con `fetch` desde dentro de la pagina. Cloudflare
     *     responde a veces con un 403 (el bloqueo dura solo unos segundos),
     *     asi que se reintenta un par de veces.
     *  3. Como ultima opcion, la pagina se carga como una navegacion real
     *     del WebView: es el unico camino que Cloudflare no bloquea.
     */
    /**
     * Intentos de cargar una pagina cuando el sitio la rechaza.
     *
     * El bloqueo es por sesion (las cookies), no por la pagina: reiniciar
     * la sesion del navegador es lo que hace que vuelva a entrar.
     */
    private val MAX_ATTEMPTS = 3

    /** Espera antes del segundo intento (el tercero espera el doble). */
    private val RETRY_WAIT_MS = 5_000L

    suspend fun html(url: String, waitSelector: String? = null): String {
        // Una pagina que ya se tiene no se vuelve a pedir: el sitio bloquea
        // las rafagas de peticiones.
        SoloLatinoWeb.cached(url)?.let {
            Log.d(SoloLatinoWeb.TAG, "html de la cache (${it.length} chars): $url")
            return it
        }
        // Cupo de peticiones: si se han hecho muchas seguidas se espera a que
        // se libere una, en vez de preguntar y que el sitio lo tome como un
        // ataque.
        SoloLatinoWeb.waitQuota()
        var lastError: Throwable? = null
        for (attempt in 1..MAX_ATTEMPTS) {
            try {
                return loadPage(url, waitSelector)
            } catch (error: SoloLatinoBrowserRejectedException) {
                lastError = error
                Log.w(
                    SoloLatinoWeb.TAG,
                    "el sitio rechaza el navegador (intento $attempt): $url",
                )
            } catch (error: SoloLatinoBlockedException) {
                lastError = error
                Log.w(
                    SoloLatinoWeb.TAG,
                    "bloqueo de Cloudflare (intento $attempt): $url",
                )
            }
            if (attempt < MAX_ATTEMPTS) {
                // El bloqueo dura unos segundos: se espera a que se relaje.
                delay(RETRY_WAIT_MS * attempt)
                // El sitio lleva la cuenta por sesion (las cookies): con una
                // sesion nueva vuelve a servir las paginas.
                SoloLatinoWeb.resetSession()
            } else {
                // Ya no queda otra espera: se prueba con otro user-agent.
                SoloLatinoWeb.useNextUserAgent()
            }
        }
        throw lastError ?: SoloLatinoBlockedException("No se pudo cargar $url")
    }

    /**
     * Una pasada: pide la pagina y devuelve su HTML.
     *
     * @see html
     */
    private suspend fun loadPage(url: String, waitSelector: String?): String {
        ensureOrigin(url)
        // If the page is already loaded (it had to be loaded as a navigation
        // because the site only answers that route to navigations), its DOM
        // is used directly: asking for it again with `fetch` fails.
        val current = SoloLatinoWeb.pageUrl()
        val target = url.substringBefore("#")
        if (SoloLatinoWeb.normalizeUrl(current) == SoloLatinoWeb.normalizeUrl(target)) {
            val dom = readStableDom(waitSelector)
            if (dom.isNotBlank()) {
                Log.d(SoloLatinoWeb.TAG, "html ya cargado (${dom.length} chars): $url")
                // Si la pagina que hay cargada es la de rechazo, no vale: hay
                // que volver a pedirla de verdad (si no, los reintentos
                // leen siempre el mismo texto y nunca se recuperan).
                if (!isRejected(dom)) {
                    checkBlocked(dom, url)
                    return dom
                }
                Log.w(
                    SoloLatinoWeb.TAG,
                    "la pagina cargada es la de rechazo: se vuelve a pedir: $url",
                )
                SoloLatinoWeb.forceReload = true
                ensureOrigin(url)
            }
        }
        // Peticion desde dentro de la pagina. Cloudflare la bloquea con un
        // 403 de vez en cuando: el bloqueo dura unos segundos, asi que se
        // reintenta una vez antes de recurrir a la navegacion (que es mas
        // lenta).
        var status = 0
        for (attempt in 1..2) {
            if (attempt > 1) delay(2000L)
            SoloLatinoWeb.waitTurn()
            val response = runCatching { fetch(url) }.getOrNull()
            status = response?.status ?: 0
            if (response != null && response.ok) {
                Log.d(
                    SoloLatinoWeb.TAG,
                    "html ${response.status} (${response.body.length} chars): $url",
                )
                checkBlocked(response.body, url)
                SoloLatinoWeb.remember(url, response.body)
                return response.body
            }
            Log.d(
                SoloLatinoWeb.TAG,
                "html $status con fetch (intento $attempt): $url",
            )
        }
        Log.d(
            SoloLatinoWeb.TAG,
            "html $status con fetch, se carga como navegacion: $url",
        )
        val dom = runCatching { navigateAndRead(url, waitSelector) }.getOrNull().orEmpty()
        if (dom.isNotBlank()) {
            Log.d(SoloLatinoWeb.TAG, "html navegacion ok (${dom.length} chars): $url")
            checkBlocked(dom, url)
            SoloLatinoWeb.remember(url, dom)
            return dom
        }
        throw SoloLatinoBlockedException(
            "sololatino.net respondio HTTP $status a $url",
        )
    }

    /**
     * Cloudflare sometimes answers 200 with its block page instead of the
     * real one. It is detected here so that the provider reports a clear
     * error instead of parsing the block page as if it were the catalogue.
     *
     * The site also has its own check: when it does not like the embedded
     * browser it answers with a page that says "Navegador no compatible
     * detectado" instead of the real one.
     */
    private fun checkBlocked(body: String, url: String) {
        if (isChallenge(body)) {
            Log.w(
                SoloLatinoWeb.TAG,
                "reto de Cloudflare en $url: " + body.take(160).replace(Regex("\\s+"), " "),
            )
            throw SoloLatinoBlockedException(
                "Cloudflare sigue comprobando el navegador y no deja pasar $url",
            )
        }
        if (body.contains("Sorry, you have been blocked") ||
            body.contains("Attention Required! | Cloudflare") ||
            body.contains("cf-browser-verification")
        ) {
            Log.w(
                SoloLatinoWeb.TAG,
                "bloqueo de Cloudflare en $url: " +
                        body.take(160).replace(Regex("\\s+"), " "),
            )
            throw SoloLatinoBlockedException(
                "Cloudflare ha bloqueado el acceso a sololatino.net ($url)"
            )
        }
        if (isRejected(body)) {
            Log.w(
                SoloLatinoWeb.TAG,
                "el sitio rechaza el navegador en $url: " +
                        body.take(160).replace(Regex("\\s+"), " "),
            )
            // Se deja la pagina entera en el log: sirve para ver que pide
            // el sitio al navegador que no le gusta.
            body.chunked(1500).take(3).forEachIndexed { index, chunk ->
                Log.w(SoloLatinoWeb.TAG, "pagina rechazada [$index]: $chunk")
            }
            throw SoloLatinoBrowserRejectedException(
                "sololatino.net no acepta el navegador embebido ($url)"
            )
        }
    }

    /**
     * Dice si la pagina es la de rechazo del sitio.
     *
     * El sitio responde con una pagina propia ("Abre SoloLatino en tu
     * navegador", "Navegador no compatible detectado", "App no autorizada")
     * cuando no le gusta el navegador o cuando la sesion ha hecho ya
     * demasiadas peticiones.
     */
    internal fun isRejected(body: String): Boolean =
        body.contains("Navegador no compatible") ||
                body.contains("navegador no compatible") ||
                body.contains("Abre SoloLatino en tu navegador") ||
                body.contains("App no autorizada")

    /**
     * Loads [url] as a real navigation and returns the rendered DOM.
     *
     * The navigation is done with `loadUrl` (a real navigation of the
     * WebView) and **not** by assigning `location.href` from javascript: the
     * latter leaves the renderer of Chromium busy (Cloudflare shows its
     * challenge page) and the script never answers, so the request hung
     * until the app cancelled everything.
     *
     * `loadUrl` is also the only way that Cloudflare does not block: a
     * `fetch` made from inside the page is answered with a 403.
     */
    private suspend fun navigateAndRead(url: String, waitSelector: String? = null): String {
        // Dos intentos: la primera carga puede fallar si la conexion se
        // corto o si Cloudflare estaba comprobando el navegador.
        for (attempt in 1..2) {
            SoloLatinoWeb.waitTurn()
            if (!SoloLatinoWeb.loadOnce(url, timeoutMs = 10_000)) continue
            val dom = readStableDom(waitSelector)
            if (dom.isNotBlank()) return dom
        }
        return ""
    }

    /**
     * Reads the DOM of the loaded page waiting until it stops changing.
     *
     * Some pages (the search engine, for example) paint their results with
     * javascript: reading the DOM as soon as the document is parsed gives an
     * empty page. When [waitSelector] is given, the page is waited for until
     * that element appears.
     */
    private suspend fun readStableDom(waitSelector: String? = null): String {
        var last = ""
        var stable = 0
        var warned = false
        val deadline = System.currentTimeMillis() + 12_000
        while (System.currentTimeMillis() < deadline) {
            val dom = runCatching { eval("document.documentElement.outerHTML") }
                .getOrNull().orEmpty()
            if (dom.isNotBlank()) {
                // Cloudflare puede poner su pagina de comprobacion
                // ("Just a moment..."): en un navegador real se resuelve
                // sola en unos segundos, asi que se sigue esperando en vez
                // de devolver ese texto como si fuera la pagina.
                if (isChallenge(dom)) {
                    if (!warned) {
                        warned = true
                        Log.d(SoloLatinoWeb.TAG, "Cloudflare esta comprobando el navegador...")
                    }
                    delay(500)
                    continue
                }
                if (dom == last) stable++ else stable = 0
                last = dom
                if (waitSelector == null) {
                    if (stable >= 1) return dom
                } else if (hasElement(waitSelector)) {
                    Log.d(SoloLatinoWeb.TAG, "elemento encontrado ($waitSelector)")
                    return dom
                }
            }
            delay(350)
        }
        return last
    }

    /** true si el HTML es la pagina de comprobacion de Cloudflare. */
    private fun isChallenge(body: String): Boolean =
        body.contains("Just a moment") ||
                body.contains("cf-challenge") ||
                body.contains("challenge-platform") ||
                body.contains("Checking your browser") ||
                body.contains("Verificando si eres humano")

    /** Says if the loaded page has an element that matches [selector]. */
    private suspend fun hasElement(selector: String): Boolean {
        val count = runCatching {
            eval("document.querySelectorAll(${JSONObject.quote(selector)}).length")
        }.getOrNull().orEmpty().trim()
        return count.toIntOrNull()?.let { it > 0 } ?: false
    }

    /**
     * Loads [url] (with optional extra headers) and returns both the
     * rendered DOM and the HTML served by the server.
     *
     * The DOM is the important one here: it is the page exactly as it was
     * loaded (with the `Referer` and the rest of the headers used to load
     * it), while a `fetch` made from that page does not repeat them.
     */
    suspend fun navigate(
        url: String,
        headers: Map<String, String> = emptyMap(),
    ): SoloLatinoPage {
        if (!SoloLatinoWeb.load(url, headers)) {
            throw SoloLatinoBlockedException("No se pudo cargar $url en el navegador")
        }
        val dom = runCatching { eval("document.documentElement.outerHTML") }
            .getOrNull().orEmpty()
        val response = runCatching { fetch(url) }.getOrNull()
        val html = response?.body.orEmpty()
        Log.d(
            SoloLatinoWeb.TAG,
            "navigate dom=${dom.length} html=${html.length} status=${response?.status}: $url",
        )
        return SoloLatinoPage(dom, html)
    }

    /**
     * Loads [url] as a real navigation coming from [refererUrl] and returns
     * the rendered DOM.
     *
     * Some players only serve their page when the request comes from the page
     * that embeds them, so the `Referer` has to be the real one.
     */
    suspend fun navigateFrom(url: String, refererUrl: String): SoloLatinoPage {
        if (!SoloLatinoWeb.navigateWithReferer(url, refererUrl)) {
            throw SoloLatinoBlockedException("No se pudo cargar $url en el navegador")
        }
        val dom = runCatching { eval("document.documentElement.outerHTML") }
            .getOrNull().orEmpty()
        Log.d(
            SoloLatinoWeb.TAG,
            "navigateFrom dom=${dom.length} chars: $url (desde $refererUrl)",
        )
        return SoloLatinoPage(dom, "")
    }

    /**
     * Loads [url] inside an iframe of a page whose origin is [origin] and
     * returns the HTML of the iframe.
     *
     * The player of the site only serves its page when it is embedded: opened
     * as a normal page it answers 302 and sends the visitor to google.com.
     * As the iframe has the same origin as the page that contains it, its
     * content can be read from here.
     *
     * The iframe is sandboxed (without scripts) because the player refuses to
     * work when it is not embedded in sololatino.net and replaces its own
     * page with a notice when that happens.
     */
    suspend fun loadPlayerIframe(origin: String, url: String): String {
        if (!SoloLatinoWeb.loadIframe(origin, url, sandboxed = true)) {
            throw SoloLatinoBlockedException("No se pudo cargar el reproductor $url")
        }
        // Se espera a que el iframe termine de cargarse.
        val deadline = System.currentTimeMillis() + SoloLatinoWeb.SCRIPT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val state = runCatching {
                eval(
                    "(()=>{try{const f=document.getElementById('player');" +
                            "if(!f||!f.contentDocument)return 'sin iframe';" +
                            "const d=f.contentDocument;" +
                            "return (d.readyState||'?')+'|'+(d.documentElement?d.documentElement.outerHTML.length:0);" +
                            "}catch(e){return 'error: '+e.message;}})()",
                )
            }.getOrNull().orEmpty()
            if (state.startsWith("complete|")) {
                val html = runCatching {
                    eval(
                        "(()=>{try{const f=document.getElementById('player');" +
                                "return f.contentDocument.documentElement.outerHTML;}" +
                                "catch(e){return '';}})()",
                    )
                }.getOrNull().orEmpty()
                Log.d(
                    SoloLatinoWeb.TAG,
                    "reproductor en iframe: ${html.length} chars ($state)",
                )
                if (html.isNotBlank()) return html
            }
            delay(300)
        }
        Log.w(SoloLatinoWeb.TAG, "El iframe del reproductor no ha cargado: $url")
        return ""
    }

    /**
     * Runs [script] inside the loaded page and returns its result as text.
     * The script may be asynchronous (it can return a promise).
     */
    suspend fun eval(script: String): String = SoloLatinoWeb.evalAsync(script)

    /**
     * Makes a POST request from inside the loaded page and returns the body of
     * the response.
     */
    suspend fun post(
        url: String,
        body: String,
        contentType: String = "application/x-www-form-urlencoded;charset=UTF-8",
        headers: Map<String, String> = emptyMap(),
    ): String {
        val response = fetch(url, "POST", body, headers + ("Content-Type" to contentType))
        if (!response.ok) {
            throw SoloLatinoBlockedException("HTTP ${response.status} al pedir $url")
        }
        return response.body
    }

    /** Makes a request from inside the loaded page. */
    private suspend fun fetch(
        url: String,
        method: String = "GET",
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): SoloLatinoFetch {
        val script = buildString {
            append("(async()=>{try{")
            append("const r=await fetch(").append(JSONObject.quote(url)).append(",{")
            append("method:").append(JSONObject.quote(method))
            append(",credentials:'include',cache:'no-store'")
            if (body != null) {
                append(",body:").append(JSONObject.quote(body))
            }
            if (headers.isNotEmpty()) {
                append(",headers:{")
                headers.entries.forEachIndexed { index, entry ->
                    if (index > 0) append(",")
                    append(JSONObject.quote(entry.key)).append(":")
                        .append(JSONObject.quote(entry.value))
                }
                append("}")
            }
            append("});const t=await r.text();")
            append("return JSON.stringify({status:r.status,ok:r.ok,body:t});")
            append("}catch(e){return JSON.stringify({status:0,ok:false,body:String(e)});}})()")
        }
        val raw = eval(script)
        val json = runCatching { JSONObject(raw) }.getOrNull()
            ?: throw SoloLatinoBlockedException("Respuesta ilegible del navegador: $raw")
        return SoloLatinoFetch(
            status = json.optInt("status"),
            ok = json.optBoolean("ok"),
            body = json.optString("body"),
        )
    }

    /** Makes sure a page of the same origin as [url] is loaded. */
    private suspend fun ensureOrigin(url: String) {
        val target = originOf(url)
        // Con `forceReload` la pagina se carga otra vez aunque el origen sea
        // el mismo: hace falta cuando cambia el user-agent, porque la pagina
        // que hay cargada se sirvio con el antiguo.
        if (SoloLatinoWeb.origin == target && !SoloLatinoWeb.forceReload) return
        // The page that is asked for is loaded directly (and not the
        // homepage): its DOM is what is needed and loading two pages made the
        // resolution of an episode take more than 30 seconds, which is the
        // limit that the app gives to the downloads.
        val page = if (url == SoloLatinoWeb.HOME) SoloLatinoWeb.HOME else url
        if (!SoloLatinoWeb.load(page)) {
            throw SoloLatinoBlockedException("No se pudo cargar $page en el navegador")
        }
        SoloLatinoWeb.forceReload = false
    }

    private fun originOf(url: String): String {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return url
        val scheme = uri.scheme ?: return url
        val authority = uri.authority ?: return url
        return "$scheme://$authority"
    }
}