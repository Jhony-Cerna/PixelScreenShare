package com.pixelscreenshare.app.dlna

import com.pixelscreenshare.app.diagnostic.DiagnosticLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * Cliente SOAP para el servicio UPnP AVTransport:1 del televisor Samsung.
 * Permite cargar una URI HTTP servida por el Pixel (SetAVTransportURI) e iniciar/detener reproducción.
 */
class DlnaAvTransportClient(
    private val logger: DiagnosticLogger
) {
    companion object {
        private const val TAG = "DLNA-SOAP"
        private const val SERVICE_TYPE = "urn:schemas-upnp-org:service:AVTransport:1"
        private const val TIMEOUT_MS = 4000
    }

    data class SoapResult(
        val isSuccess: Boolean,
        val httpCode: Int,
        val responseBody: String
    )

    suspend fun setAvTransportUri(
        renderer: DlnaRenderer,
        mediaUrl: String,
        title: String,
        mimeType: String,
        dlnaProfile: String,
        upnpClass: String
    ): SoapResult = withContext(Dispatchers.IO) {
        val protocolInfo = "http-get:*:$mimeType:$dlnaProfile"
        val didl = """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"><item id="0" parentID="-1" restricted="1"><dc:title>${escapeXml(title)}</dc:title><upnp:class>$upnpClass</upnp:class><res protocolInfo="${escapeXml(protocolInfo)}">${escapeXml(mediaUrl)}</res></item></DIDL-Lite>"""

        val actionBody = """<u:SetAVTransportURI xmlns:u="$SERVICE_TYPE"><InstanceID>0</InstanceID><CurrentURI>${escapeXml(mediaUrl)}</CurrentURI><CurrentURIMetaData>${escapeXml(didl)}</CurrentURIMetaData></u:SetAVTransportURI>"""

        logger.info(TAG, "Enviando SetAVTransportURI -> ${renderer.avTransportControlUrl} (media=$mediaUrl)")
        sendSoapAction(renderer.avTransportControlUrl, "SetAVTransportURI", actionBody)
    }

    suspend fun play(renderer: DlnaRenderer): SoapResult = withContext(Dispatchers.IO) {
        val actionBody = """<u:Play xmlns:u="$SERVICE_TYPE"><InstanceID>0</InstanceID><Speed>1</Speed></u:Play>"""
        logger.info(TAG, "Enviando Play -> ${renderer.avTransportControlUrl}")
        sendSoapAction(renderer.avTransportControlUrl, "Play", actionBody)
    }

    suspend fun stop(renderer: DlnaRenderer): SoapResult = withContext(Dispatchers.IO) {
        val actionBody = """<u:Stop xmlns:u="$SERVICE_TYPE"><InstanceID>0</InstanceID></u:Stop>"""
        logger.info(TAG, "Enviando Stop -> ${renderer.avTransportControlUrl}")
        sendSoapAction(renderer.avTransportControlUrl, "Stop", actionBody)
    }

    suspend fun getTransportInfo(renderer: DlnaRenderer): SoapResult = withContext(Dispatchers.IO) {
        val actionBody = """<u:GetTransportInfo xmlns:u="$SERVICE_TYPE"><InstanceID>0</InstanceID></u:GetTransportInfo>"""
        sendSoapAction(renderer.avTransportControlUrl, "GetTransportInfo", actionBody)
    }

    private fun sendSoapAction(
        controlUrl: String,
        action: String,
        innerActionXml: String
    ): SoapResult {
        val envelope = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>$innerActionXml</s:Body></s:Envelope>"""
        val payload = envelope.toByteArray(StandardCharsets.UTF_8)

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(controlUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setFixedLengthStreamingMode(payload.size)
                setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                setRequestProperty("SOAPACTION", "\"$SERVICE_TYPE#$action\"")
                setRequestProperty("Connection", "close")
            }

            conn.outputStream.use { it.write(payload) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()

            if (code in 200..299) {
                logger.success(TAG, "$action -> HTTP $code OK")
            } else {
                logger.error(TAG, "$action -> HTTP $code | respuesta: ${body.take(300)}")
            }

            SoapResult(isSuccess = code in 200..299, httpCode = code, responseBody = body)
        } catch (e: Exception) {
            logger.error(TAG, "Error SOAP $action: ${e.javaClass.simpleName}: ${e.message}")
            SoapResult(isSuccess = false, httpCode = -1, responseBody = e.message.orEmpty())
        } finally {
            conn?.disconnect()
        }
    }

    private fun escapeXml(input: String): String {
        return input
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }
}
