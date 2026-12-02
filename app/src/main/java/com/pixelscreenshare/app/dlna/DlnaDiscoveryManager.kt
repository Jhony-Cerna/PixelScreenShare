package com.pixelscreenshare.app.dlna

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Xml
import com.pixelscreenshare.app.diagnostic.DiagnosticLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * Descubre receptores DLNA (UPnP MediaRenderer:1) mediante:
 * 1) SSDP M-SEARCH (239.255.255.250:1900) sobre Wi-Fi y Wi-Fi Direct.
 * 2) Sondeo directo de fallback a la IP del Group Owner P2P (ej. 192.168.12.1:7676 en Samsung Serie J)
 *    por si el multicast SSDP no atraviesa la interfaz p2p*.
 */
class DlnaDiscoveryManager(
    context: Context,
    private val logger: DiagnosticLogger
) {
    companion object {
        private const val TAG = "DLNA"
        private const val SSDP_ADDRESS = "239.255.255.250"
        private const val SSDP_PORT = 1900
        private const val SEARCH_TIMEOUT_MS = 2500
        private const val HTTP_TIMEOUT_MS = 2500

        private val SAMSUNG_DMR_CANDIDATE_PATHS = listOf(
            "/smp_61_",
            "/smp_15_",
            "/smp_16_",
            "/smp_17_",
            "/smp_18_",
            "/dmr/SamsungMRDesc.xml",
            "/dmr"
        )
    }

    private val appContext = context.applicationContext

    /**
     * Ejecuta el descubrimiento completo y devuelve los MediaRenderer encontrados.
     */
    suspend fun discover(p2pGroupOwnerIp: String?): List<DlnaRenderer> = withContext(Dispatchers.IO) {
        val foundLocations = LinkedHashMap<String, String>() // locationUrl -> sourceLabel

        // 1. SSDP multicast en las interfaces locales IPv4 activas (wlan*, p2p*)
        val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val multicastLock = try {
            wifiManager?.createMulticastLock("PixelScreenShareSSDP")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            logger.warning(TAG, "No se pudo adquirir MulticastLock: ${e.message}")
            null
        }

        try {
            val ssdpLocations = runSsdpSearch()
            ssdpLocations.forEach { url ->
                foundLocations.putIfAbsent(url, "SSDP")
            }
        } finally {
            try {
                if (multicastLock?.isHeld == true) multicastLock.release()
            } catch (_: Exception) {
            }
        }

        // 2. Fallback directo sobre el enlace Wi-Fi Direct (Samsung Serie J en puerto 7676)
        if (!p2pGroupOwnerIp.isNullOrBlank()) {
            val alreadyHasGo = foundLocations.keys.any { it.contains(p2pGroupOwnerIp) }
            if (!alreadyHasGo) {
                logger.info(
                    TAG,
                    "SSDP no listó $p2pGroupOwnerIp; probando endpoints Samsung DMR en $p2pGroupOwnerIp:7676..."
                )
                for (path in SAMSUNG_DMR_CANDIDATE_PATHS) {
                    val candidateUrl = "http://$p2pGroupOwnerIp:7676$path"
                    val xml = fetchXmlQuietly(candidateUrl)
                    if (xml != null && xml.contains("MediaRenderer", ignoreCase = true)) {
                        foundLocations[candidateUrl] = "Wi-Fi Direct (7676)"
                        logger.success(TAG, "MediaRenderer encontrado por sondeo directo: $candidateUrl")
                        break
                    }
                }
            }
        }

        if (foundLocations.isEmpty()) {
            logger.warning(
                TAG,
                "No se encontraron receptores DLNA (MediaRenderer). Verifica que el TV esté en el mismo Wi-Fi o conectado por Wi-Fi Direct."
            )
            return@withContext emptyList()
        }

        // 3. Descargar y parsear cada XML de descripción UPnP
        val renderers = mutableListOf<DlnaRenderer>()
        val seenKeys = mutableSetOf<String>()

        for ((locationUrl, source) in foundLocations) {
            val xml = fetchXmlQuietly(locationUrl) ?: continue
            val renderer = parseRendererXml(locationUrl, xml, source) ?: continue
            val dedupeKey = renderer.udn.ifBlank { "${renderer.host}:${renderer.port}${renderer.avTransportControlUrl}" }
            if (seenKeys.add(dedupeKey)) {
                renderers.add(renderer)
                logger.success(
                    TAG,
                    "TV DLNA listo: '${renderer.friendlyName}' (${renderer.modelName}) " +
                            "en ${renderer.host}:${renderer.port} | AVTransport=${renderer.avTransportControlUrl} [$source]"
                )
            }
        }

        renderers
    }

    private fun runSsdpSearch(): Set<String> {
        val locations = LinkedHashSet<String>()
        val bindAddresses = findLocalIpv4BindAddresses()
        if (bindAddresses.isEmpty()) {
            logger.warning(TAG, "Sin interfaces IPv4 activas para SSDP.")
            return locations
        }

        val searchTargets = listOf(
            "urn:schemas-upnp-org:device:MediaRenderer:1",
            "urn:schemas-upnp-org:service:AVTransport:1"
        )

        logger.info(
            TAG,
            "Enviando SSDP M-SEARCH por interfaces: ${bindAddresses.joinToString { "${it.first}=${it.second.hostAddress}" }}"
        )

        val multicastAddr = InetAddress.getByName(SSDP_ADDRESS)

        for ((ifName, localAddr) in bindAddresses) {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket(InetSocketAddress(localAddr, 0)).apply {
                    soTimeout = 500
                    reuseAddress = true
                }

                for (st in searchTargets) {
                    val query = "M-SEARCH * HTTP/1.1\r\n" +
                            "HOST: $SSDP_ADDRESS:$SSDP_PORT\r\n" +
                            "MAN: \"ssdp:discover\"\r\n" +
                            "MX: 2\r\n" +
                            "ST: $st\r\n" +
                            "\r\n"
                    val bytes = query.toByteArray(StandardCharsets.UTF_8)
                    val packet = DatagramPacket(bytes, bytes.size, multicastAddr, SSDP_PORT)
                    socket.send(packet)
                }

                val deadline = System.currentTimeMillis() + SEARCH_TIMEOUT_MS
                val buffer = ByteArray(4096)
                while (System.currentTimeMillis() < deadline) {
                    val responsePacket = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(responsePacket)
                        val text = String(
                            responsePacket.data,
                            0,
                            responsePacket.length,
                            StandardCharsets.UTF_8
                        )
                        extractHeader(text, "LOCATION")?.let { loc ->
                            if (locations.add(loc)) {
                                logger.info(TAG, "SSDP ($ifName) -> LOCATION: $loc")
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                        // Seguir esperando hasta deadline
                    }
                }
            } catch (e: Exception) {
                logger.warning(TAG, "Error SSDP en $ifName: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
            }
        }

        return locations
    }

    private fun findLocalIpv4BindAddresses(): List<Pair<String, Inet4Address>> {
        val result = mutableListOf<Pair<String, Inet4Address>>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
            while (interfaces.hasMoreElements()) {
                val netIf = interfaces.nextElement()
                val name = netIf.name.orEmpty()
                if (!netIf.isUp || netIf.isLoopback) continue
                val relevant = name.startsWith("wlan", ignoreCase = true) ||
                        name.startsWith("p2p", ignoreCase = true) ||
                        name.startsWith("eth", ignoreCase = true)
                if (!relevant) continue
                val addrs = netIf.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        result.add(name to addr)
                    }
                }
            }
        } catch (e: Exception) {
            logger.warning(TAG, "Error listando interfaces IPv4: ${e.message}")
        }
        return result
    }

    private fun extractHeader(rawResponse: String, headerName: String): String? {
        val prefix = "$headerName:"
        rawResponse.lineSequence().forEach { line ->
            if (line.startsWith(prefix, ignoreCase = true)) {
                return line.substring(prefix.length).trim()
            }
        }
        return null
    }

    private fun fetchXmlQuietly(urlString: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = HTTP_TIMEOUT_MS
                readTimeout = HTTP_TIMEOUT_MS
                setRequestProperty("Connection", "close")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                return null
            }
            conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun parseRendererXml(
        locationUrl: String,
        xml: String,
        sourceLabel: String
    ): DlnaRenderer? {
        return try {
            val parser = Xml.newPullParser().apply {
                setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                setInput(StringReader(xml))
            }

            var deviceType = ""
            var friendlyName = ""
            var modelName = ""
            var udn = ""

            var inService = false
            var currentServiceType = ""
            var currentControlUrl = ""
            var avTransportControlUrl: String? = null

            var currentTag = ""
            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        currentTag = parser.name.orEmpty().lowercase()
                        if (currentTag == "service") {
                            inService = true
                            currentServiceType = ""
                            currentControlUrl = ""
                        }
                    }

                    XmlPullParser.TEXT -> {
                        val text = parser.text?.trim().orEmpty()
                        if (text.isNotEmpty()) {
                            if (inService) {
                                when (currentTag) {
                                    "servicetype" -> currentServiceType = text
                                    "controlurl" -> currentControlUrl = text
                                }
                            } else {
                                when (currentTag) {
                                    "devicetype" -> if (deviceType.isBlank()) deviceType = text
                                    "friendlyname" -> if (friendlyName.isBlank()) friendlyName = text
                                    "modelname" -> if (modelName.isBlank()) modelName = text
                                    "udn" -> if (udn.isBlank()) udn = text
                                }
                            }
                        }
                    }

                    XmlPullParser.END_TAG -> {
                        val endTag = parser.name.orEmpty().lowercase()
                        if (endTag == "service") {
                            if (currentServiceType.contains("AVTransport", ignoreCase = true) &&
                                currentControlUrl.isNotBlank()
                            ) {
                                avTransportControlUrl = currentControlUrl
                            }
                            inService = false
                        }
                        currentTag = ""
                    }
                }
                eventType = parser.next()
            }

            val controlUrl = avTransportControlUrl ?: return null
            val base = URL(locationUrl)
            val resolvedControlUrl = URL(base, controlUrl).toString()

            DlnaRenderer(
                friendlyName = friendlyName.ifBlank { base.host },
                modelName = modelName.ifBlank { "DLNA TV" },
                host = base.host,
                port = if (base.port > 0) base.port else 80,
                locationUrl = locationUrl,
                avTransportControlUrl = resolvedControlUrl,
                udn = udn,
                discoverySource = sourceLabel
            )
        } catch (e: Exception) {
            logger.warning(TAG, "Error parseando XML de $locationUrl: ${e.message}")
            null
        }
    }
}
