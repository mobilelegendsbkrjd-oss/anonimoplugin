package com.anonimo00.dlnacaster.soap

import android.util.Log
import com.anonimo00.dlnacaster.upnp.UpnpDevice
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Cliente SOAP del servicio AVTransport: es lo que permite mandar al
 * televisor "reproduce esto", "pausa", "para" o "ve a este punto".
 */
object AvTransportClient {

    private const val TAG = "DlnaCaster"

    /** Tipo de servicio SOAP. */
    private const val SERVICE = "urn:schemas-upnp-org:service:AVTransport:1"

    /**
     * Resultado de una orden SOAP.
     *
     * Se guarda el codigo HTTP y un trozo de la respuesta, porque muchos
     * televisores contestan con un error que explica el problema (por ejemplo
     * `401 Unauthorized` si hay que autorizar el dispositivo) y asi se puede
     * decir al usuario que ha pasado en lugar de un "no acepto la orden".
     */
    data class Result(
        val ok: Boolean,
        val code: Int,
        /** Primeros caracteres de la respuesta (para diagnostico). */
        val detail: String,
    ) {
        /** Descripcion corta del fallo, para mostrar al usuario. */
        fun explain(): String {
            if (ok) return "ok"
            // El televisor suele decir el motivo dentro del sobre SOAP con un
            // codigo UPnP (`<errorCode>501</errorCode>`): se muestra ese en
            // lugar de un generico "ha rechazado la orden".
            val upnp = upnpError()
            if (upnp != null) return upnp
            return when (code) {
                401, 403 -> "el televisor pide autorizacion (HTTP $code)"
                404 -> "el televisor no encuentra el servicio (HTTP 404)"
                500 -> "el televisor ha rechazado la orden (HTTP 500)"
                0 -> "no se ha podido contactar con el televisor"
                else -> "HTTP $code"
            }
        }

        /** Codigo y motivo UPnP si el televisor lo ha mandado. */
        private fun upnpError(): String? {
            val codeValue = Regex("<errorCode>\\s*(\\d+)\\s*</errorCode>")
                .find(detail)?.groupValues?.get(1) ?: return null
            val description = Regex("<errorDescription>\\s*([^<]+?)\\s*</errorDescription>")
                .find(detail)?.groupValues?.get(1).orEmpty()
            return if (description.isEmpty()) {
                "error UPnP $codeValue"
            } else {
                "$description (error UPnP $codeValue)"
            }
        }

        /** true si el fallo es el transporte bloqueado del televisor. */
        internal fun isTransportLocked(): Boolean =
            detail.contains("705") || detail.contains("Transport is locked", ignoreCase = true)
    }

    /**
     * Errores de UPnP traducidos al castellano.
     *
     * El 716 ("Resource not found") es el mas habitual cuando el
     * televisor no consigue abrir el video, y el 701 ("Transition not
     * available") cuando se le pide reproducir antes de tiempo.
     */
    private val UPnP_ERRORS = mapOf(
        401 to "el televisor no reconoce la accion",
        402 to "el televisor no ha entendido la orden",
        501 to "el televisor no admite esa accion",
        600 to "el contenido no es valido para el televisor",
        701 to "el televisor todavia no puede reproducir",
        702 to "el canal de reproducecion esta ocupado",
        703 to "el contenido no se puede reproducir",
        704 to "el contenido no se puede reproducir en este formato",
        705 to "la direccion del contenido no es valida",
        716 to "el televisor no encuentra el video",
        718 to "la instancia de reproduccion no existe",
    )

    /**
     * Pone en cola un video (SetAVTransportURI).
     *
     * @param device televisor destino.
     * @param mediaUrl url http del video (la del servidor local).
     * @param title nombre del video.
     * @param subtitleUrl url del subtitulo (opcional).
     * @param mimeType tipo real del contenido (el televisor lo usa para saber
     *        que formato es: si no coincide, se niega a reproducirlo).
     */
    fun setUri(
        device: UpnpDevice,
        mediaUrl: String,
        title: String,
        subtitleUrl: String? = null,
        mimeType: String = "video/mp4",
    ): Result {
        val didl = didlLite(mediaUrl, title, subtitleUrl, mimeType)
        val body = envelope(
            "SetAVTransportURI",
            "<InstanceID>0</InstanceID>" +
                "<CurrentURI>${escape(mediaUrl)}</CurrentURI>" +
                "<CurrentURIMetaData>${escape(didl)}</CurrentURIMetaData>",
        )
        return send(device, "SetAVTransportURI", body)
    }

    /**
     * Libera el transporte del televisor.
     *
     * Los televisores Samsung (Tizen) **bloquean el transporte** despues de
     * reproducir: el siguiente `Play` responde `705 Transport is locked` y no
     * se desbloquea hasta que pasa un tiempo (unos 30 s) o hasta que se le
     * vacia la URI.
     *
     * La forma de desbloquearlo es mandarle un `SetAVTransportURI` con la URI
     * **vacia**: el televisor pasa a `NO_MEDIA_PRESENT` y acepta el siguiente
     * `Play`. Se hace un `Stop` antes, para que suene a limpo.
     *
     * @return true si el transporte ha quedado libre.
     */
    fun resetTransport(device: UpnpDevice): Boolean {
        // Para primero: si no, el televisor ignora el vaciado.
        runCatching { send(device, "Stop", "<InstanceID>0</InstanceID>") }
        val empty = envelope(
            "SetAVTransportURI",
            "<InstanceID>0</InstanceID>" +
                "<CurrentURI></CurrentURI>" +
                "<CurrentURIMetaData></CurrentURIMetaData>",
        )
        val result = send(device, "SetAVTransportURI", empty)
        if (!result.ok) Log.w(TAG, "No se pudo liberar el transporte: ${result.explain()}")
        // El televisor tarda un instante en aplicar el vaciado.
        runCatching { Thread.sleep(600) }
        return result.ok
    }

    /**
     * Empieza la reproduccion.
     *
     * Se reintenta: algunos televisores (el Samsung Tizen entre ellos)
     * responden "701 Transition not available" si se les pide reproducir nada
     * mas que han recibido la URL, y al segundo intento ya estan listos.
     *
     * Tambien se libera el transporte antes de intentarlo, porque el
     * televisor lo bloquea mientras esta cargando lo anterior (error 705).
     */
    fun play(device: UpnpDevice): Result {
        val first = send(device, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")
        if (first.ok) return first
        // Solo tiene sentido reintentar si el problema es de estado (701) o
        // si el Content-Type de la respuesta no ha podido leerse.
        if (first.code == 500 && first.detail.contains("701")) {
            runCatching { Thread.sleep(700) }
            val second = send(device, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")
            if (second.ok) return second
            return second
        }
        // "Transport is locked" (705): el televisor sigue con lo anterior.
        // Se libera el transporte y se prueba otra vez.
        if (first.isTransportLocked()) {
            Log.w(TAG, "El transporte estaba bloqueado; se libera y se reintenta")
            if (resetTransport(device)) {
                runCatching { Thread.sleep(500) }
                val retry = send(device, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")
                if (retry.ok) return retry
                return retry
            }
        }
        return first
    }

    /** Pausa la reproduccion. */
    fun pause(device: UpnpDevice): Result =
        send(device, "Pause", "<InstanceID>0</InstanceID>")

    /** Para la reproduccion. */
    fun stop(device: UpnpDevice): Result =
        send(device, "Stop", "<InstanceID>0</InstanceID>")

    /**
     * Salta a un punto de la reproduccion.
     *
     * @param target tiempo en formato `h:mm:ss` (o `mm:ss`).
     */
    fun seek(device: UpnpDevice, target: String): Result =
        send(
            device,
            "Seek",
            "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>${escape(target)}</Target>",
        )

    /** Metadatos DIDL-Lite que entiende el televisor. */
    private fun didlLite(
        mediaUrl: String,
        title: String,
        subtitleUrl: String?,
        mimeType: String,
    ): String {
        val subtitles = subtitleUrl?.let {
            "<sec:captionInfoEx sec:type=\"srt\">${escape(it)}</sec:captionInfoEx>"
        }.orEmpty()
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
            "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" " +
            "xmlns:sec=\"http://www.sec.co.kr/\">" +
            "<item id=\"0\" parentID=\"0\" restricted=\"1\">" +
            "<dc:title>${escape(title)}</dc:title>" +
            "<upnp:class>object.item.videoItem</upnp:class>" +
            "<res protocolInfo=\"http-get:*:${escape(mimeType)}:*\">${escape(mediaUrl)}</res>" +
            subtitles +
            "</item>" +
            "</DIDL-Lite>"
    }

    /** Envoltura SOAP de una accion. */
    private fun envelope(action: String, body: String): String =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body>" +
            "<u:$action xmlns:u=\"$SERVICE\">$body</u:$action>" +
            "</s:Body>" +
            "</s:Envelope>"

    /** Envia la peticion SOAP al controlURL del televisor. */
    private fun send(device: UpnpDevice, action: String, body: String): Result = runCatching {
        // Sin proxy: el televisor esta en la red local y un proxy configurado
        // en la app no sabria llegar hasta el.
        val connection = (URL(device.controlUrl).openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8_000
            readTimeout = 8_000
            doOutput = true
            setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            // La cabecera SOAPACTION tiene que ir entre comillas dobles
            // (SOAP 1.1, seccion 6.1): sin ellas el SDK de Samsung responde
            // HTTP 500 sin llegar siquiera a leer la orden, y por eso no
            // aparece en la tele el aviso de "permitir o negar" la conexion.
            setRequestProperty("SOAPACTION", "\"$SERVICE#$action\"")
            setRequestProperty("User-Agent", userAgentOf(device))
            setRequestProperty("Connection", "close")
        }
        try {
            val bytes = body.toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { output: OutputStream -> output.write(bytes) }
            val code = connection.responseCode
            val response = runCatching {
                (if (code in 200..299) connection.inputStream else connection.errorStream)
                    ?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
            }.getOrDefault("")
            val ok = code in 200..299
            Log.d(TAG, "SOAP $action -> $code ${if (!ok) response.take(200) else ""}")
            Result(ok, code, response.take(400))
        } finally {
            connection.disconnect()
        }
    }.onFailure {
        Log.w(TAG, "Fallo la orden SOAP $action: ${it.message}")
    }.getOrElse { Result(false, 0, it.message.orEmpty()) }

    /**
     * User-Agent que se manda al televisor.
     *
     * Los televisores Samsung (AllShare Server) ignoran las peticiones cuyo
     * User-Agent no sea uno de los suyos: contestan HTTP 500 a cualquier
     * orden y el aviso de "aceptar conexion" no aparece nunca en la pantalla.
     */
    private fun userAgentOf(device: UpnpDevice): String {
        val isSamsung = device.manufacturer?.contains("Samsung", ignoreCase = true) == true ||
            device.modelName?.contains("Samsung", ignoreCase = true) == true ||
            device.friendlyName.contains("Samsung", ignoreCase = true) ||
            device.server?.contains("Samsung", ignoreCase = true) == true
        return if (isSamsung) "Samsung UPnP Agent/1.0" else "Android/UPnP/1.0 CloudStream/1.0"
    }

    /** Escapa los caracteres especiales de XML. */
    private fun escape(value: String): String {
        val amp = 38.toChar()
        val quote = 34.toChar()
        val less = 60.toChar()
        val greater = 62.toChar()
        return value
            .replace(amp.toString(), "$amp" + "amp;")
            .replace(less.toString(), "$amp" + "lt;")
            .replace(greater.toString(), "$amp" + "gt;")
            .replace(quote.toString(), "$amp" + "quot;")
            .replace("'", "$amp" + "apos;")
    }
}
