package com.pixelscreenshare.app.diagnostic

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.WifiP2pWfdInfo
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Información Miracast / Wi-Fi Display (WFD) anunciada por un dispositivo P2P.
 */
data class WfdDetails(
    val isEnabled: Boolean,
    val deviceTypeLabel: String,
    val isSink: Boolean,
    val controlPort: Int,
    val maxThroughputMbps: Int,
    val isSessionAvailable: Boolean,
    val isContentProtectionSupported: Boolean
)

/**
 * Representa un dispositivo encontrado mediante Wi-Fi Direct.
 */
data class DiscoveredPeer(
    val deviceName: String,
    val deviceAddress: String,
    val primaryDeviceType: String,
    val statusCode: Int,
    val statusLabel: String,
    val wfdDetails: WfdDetails?
)

/**
 * Estado actual de la conexión del grupo Wi-Fi Direct.
 */
data class P2pConnectionSnapshot(
    val isConnected: Boolean = false,
    val isGroupOwner: Boolean = false,
    val groupOwnerAddress: String? = null,
    val localP2pAddresses: List<String> = emptyList(),
    val networkName: String? = null,
    val interfaceName: String? = null,
    val clientCount: Int = 0
)

/**
 * Modo de negociación del rol Group Owner en Wi-Fi Direct.
 */
enum class GroupOwnerMode(val label: String, val intentValue: Int) {
    AUTO("Automático (Android decide)", WifiP2pConfig.GROUP_OWNER_INTENT_AUTO),
    PREFER_PHONE("Preferir Pixel como Group Owner (15)", WifiP2pConfig.GROUP_OWNER_INTENT_MAX),
    PREFER_TV("Preferir TV como Group Owner (0)", WifiP2pConfig.GROUP_OWNER_INTENT_MIN)
}

/**
 * Gestor de diagnóstico para Wi-Fi Direct (Wi-Fi P2P) y lectura de metadatos WFD/Miracast.
 */
class WifiDirectDiagnosticManager(
    context: Context,
    private val logger: DiagnosticLogger
) {
    companion object {
        private const val TAG = "WiFi-Direct"
    }

    private val appContext = context.applicationContext
    private val wifiP2pManager: WifiP2pManager? =
        appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null
    private var isReceiverRegistered = false
    private var lastPeersSignature: String = ""

    private val _isSupported = MutableStateFlow(wifiP2pManager != null)
    val isSupported: StateFlow<Boolean> = _isSupported.asStateFlow()

    private val _isP2pEnabled = MutableStateFlow(false)
    val isP2pEnabled: StateFlow<Boolean> = _isP2pEnabled.asStateFlow()

    private val _isDiscovering = MutableStateFlow(false)
    val isDiscovering: StateFlow<Boolean> = _isDiscovering.asStateFlow()

    private val _thisDeviceSummary = MutableStateFlow("Sin inspeccionar")
    val thisDeviceSummary: StateFlow<String> = _thisDeviceSummary.asStateFlow()

    private val _peers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    val peers: StateFlow<List<DiscoveredPeer>> = _peers.asStateFlow()

    private val _connection = MutableStateFlow(P2pConnectionSnapshot())
    val connection: StateFlow<P2pConnectionSnapshot> = _connection.asStateFlow()

    private val p2pReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(
                        WifiP2pManager.EXTRA_WIFI_STATE,
                        WifiP2pManager.WIFI_P2P_STATE_DISABLED
                    )
                    val enabled = state == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                    _isP2pEnabled.value = enabled
                    if (enabled) {
                        logger.success(TAG, "Wi-Fi Direct está ACTIVO en el sistema.")
                        refreshThisDeviceInfo()
                    } else {
                        logger.warning(TAG, "Wi-Fi Direct está DESACTIVADO. Activa el Wi-Fi del Pixel.")
                    }
                }

                WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION -> {
                    val discoveryState = intent.getIntExtra(
                        WifiP2pManager.EXTRA_DISCOVERY_STATE,
                        WifiP2pManager.WIFI_P2P_DISCOVERY_STOPPED
                    )
                    val running = discoveryState == WifiP2pManager.WIFI_P2P_DISCOVERY_STARTED
                    _isDiscovering.value = running
                    logger.info(
                        TAG,
                        if (running) "Búsqueda de dispositivos P2P iniciada." else "Búsqueda de dispositivos P2P detenida."
                    )
                }

                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    requestCurrentPeers()
                }

                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    logger.info(TAG, "Cambio en el estado de conexión Wi-Fi Direct. Consultando detalles...")
                    requestConnectionDetails()
                }

                WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> {
                    refreshThisDeviceInfo()
                }
            }
        }
    }

    /**
     * Inicializa el canal P2P y registra los eventos del sistema.
     */
    fun initialize() {
        val manager = wifiP2pManager
        if (manager == null) {
            _isSupported.value = false
            logger.error(TAG, "Este dispositivo no expone WifiP2pManager.")
            return
        }

        if (channel == null) {
            channel = manager.initialize(appContext, Looper.getMainLooper()) {
                logger.warning(TAG, "El canal Wi-Fi Direct se desconectó inesperadamente.")
            }
            logger.info(TAG, "Canal WifiP2pManager inicializado.")
        }

        if (!isReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION)
            }
            appContext.registerReceiver(p2pReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            isReceiverRegistered = true
            logger.info(TAG, "Receptor de eventos Wi-Fi Direct registrado.")
        }

        refreshThisDeviceInfo()
        requestConnectionDetails()
    }

    fun hasNearbyWifiPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.NEARBY_WIFI_DEVICES
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Inspecciona cómo se identifica el propio Pixel en Wi-Fi Direct (y si anuncia WFD).
     */
    @SuppressLint("MissingPermission")
    fun refreshThisDeviceInfo() {
        val manager = wifiP2pManager ?: return
        val currentChannel = channel ?: return
        if (!hasNearbyWifiPermission()) {
            _thisDeviceSummary.value = "Falta permiso NEARBY_WIFI_DEVICES"
            return
        }

        try {
            manager.requestDeviceInfo(currentChannel) { device ->
                if (device == null) {
                    _thisDeviceSummary.value = "No disponible"
                    return@requestDeviceInfo
                }
                val wfd = device.wfdInfo
                val wfdStatus = when {
                    wfd == null -> "WFD=null (sin Miracast)"
                    !wfd.isEnabled -> "WFD desactivado (enabled=false)"
                    else -> "WFD activo (tipo=${wfd.deviceType}, puerto=${wfd.controlPort})"
                }
                val summary = "${device.deviceName.ifBlank { "(sin nombre)" }} | $wfdStatus"
                _thisDeviceSummary.value = summary
                logger.info(TAG, "Este teléfono (Pixel): $summary")
            }
        } catch (e: SecurityException) {
            logger.error(TAG, "Sin permiso al leer info del dispositivo local: ${e.message}")
        }
    }

    /**
     * Inicia el escaneo de dispositivos Wi-Fi Direct cercanos.
     */
    @SuppressLint("MissingPermission")
    fun startDiscovery() {
        val manager = wifiP2pManager
        val currentChannel = channel
        if (manager == null || currentChannel == null) {
            logger.error(TAG, "WifiP2pManager no está inicializado.")
            return
        }
        if (!hasNearbyWifiPermission()) {
            logger.error(TAG, "No se puede buscar: falta permiso NEARBY_WIFI_DEVICES.")
            return
        }

        lastPeersSignature = ""
        logger.info(TAG, "Solicitando búsqueda de dispositivos Wi-Fi Direct...")
        try {
            manager.discoverPeers(currentChannel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    logger.success(TAG, "Solicitud discoverPeers() aceptada por Android.")
                    requestCurrentPeers()
                }

                override fun onFailure(reason: Int) {
                    logger.error(TAG, "Falló discoverPeers(): ${reasonToString(reason)}")
                }
            })
        } catch (e: SecurityException) {
            logger.error(TAG, "SecurityException en discoverPeers(): ${e.message}")
        }
    }

    /**
     * Detiene el escaneo activo.
     */
    fun stopDiscovery() {
        val manager = wifiP2pManager ?: return
        val currentChannel = channel ?: return
        manager.stopPeerDiscovery(currentChannel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                _isDiscovering.value = false
                logger.info(TAG, "Búsqueda detenida manualmente.")
            }

            override fun onFailure(reason: Int) {
                logger.warning(TAG, "No se pudo detener la búsqueda: ${reasonToString(reason)}")
            }
        })
    }

    /**
     * Solicita la lista actual de dispositivos detectados y extrae sus datos Miracast/WFD.
     */
    @SuppressLint("MissingPermission")
    fun requestCurrentPeers() {
        val manager = wifiP2pManager ?: return
        val currentChannel = channel ?: return
        if (!hasNearbyWifiPermission()) return

        try {
            manager.requestPeers(currentChannel) { peerList ->
                val discovered = peerList.deviceList
                    .map { device -> mapDevice(device) }
                    .sortedWith(
                        compareByDescending<DiscoveredPeer> { it.wfdDetails?.isSink == true }
                            .thenBy { it.deviceName.lowercase() }
                    )

                _peers.value = discovered

                val signature = discovered.joinToString("|") {
                    "${it.deviceAddress}:${it.statusCode}:${it.wfdDetails?.controlPort}:${it.wfdDetails?.isSessionAvailable}"
                }
                if (signature != lastPeersSignature) {
                    lastPeersSignature = signature
                    if (discovered.isEmpty()) {
                        logger.info(TAG, "Lista de dispositivos P2P vacía (0 encontrados).")
                    } else {
                        logger.success(TAG, "Dispositivos P2P detectados: ${discovered.size}")
                        discovered.forEach { peer ->
                            val wfdText = if (peer.wfdDetails != null) {
                                val w = peer.wfdDetails
                                "WFD SÍ -> tipo=${w.deviceTypeLabel}, puertoRTSP=${w.controlPort}, " +
                                        "maxMbps=${w.maxThroughputMbps}, sesionLibre=${w.isSessionAvailable}, " +
                                        "HDCP=${w.isContentProtectionSupported}"
                            } else {
                                "WFD NO anunciado"
                            }
                            logger.info(
                                TAG,
                                "  • ${peer.deviceName} [${peer.deviceAddress}] " +
                                        "estado=${peer.statusLabel} | tipoP2P=${peer.primaryDeviceType} | $wfdText"
                            )
                        }
                    }
                }
            }
        } catch (e: SecurityException) {
            logger.error(TAG, "SecurityException en requestPeers(): ${e.message}")
        }
    }

    /**
     * Intenta conectar por Wi-Fi Direct con el dispositivo seleccionado.
     */
    @SuppressLint("MissingPermission")
    fun connectToPeer(peer: DiscoveredPeer, groupOwnerMode: GroupOwnerMode) {
        val manager = wifiP2pManager
        val currentChannel = channel
        if (manager == null || currentChannel == null) {
            logger.error(TAG, "WifiP2pManager no está inicializado.")
            return
        }
        if (!hasNearbyWifiPermission()) {
            logger.error(TAG, "No se puede conectar: falta permiso NEARBY_WIFI_DEVICES.")
            return
        }

        val config = WifiP2pConfig().apply {
            deviceAddress = peer.deviceAddress
            wps.setup = WpsInfo.PBC
            groupOwnerIntent = groupOwnerMode.intentValue
        }

        logger.info(
            TAG,
            "Intentando conectar a '${peer.deviceName}' (${peer.deviceAddress}) " +
                    "con WPS=PBC y modo='${groupOwnerMode.label}' (intent=${groupOwnerMode.intentValue})..."
        )

        try {
            manager.connect(currentChannel, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    logger.success(
                        TAG,
                        "Invitación Wi-Fi Direct enviada a '${peer.deviceName}'. " +
                                "Revisa la pantalla del TV por si pide aceptar la conexión."
                    )
                }

                override fun onFailure(reason: Int) {
                    logger.error(
                        TAG,
                        "Error al iniciar conexión con '${peer.deviceName}': ${reasonToString(reason)}"
                    )
                }
            })
        } catch (e: SecurityException) {
            logger.error(TAG, "SecurityException en connect(): ${e.message}")
        }
    }

    /**
     * Cancela una invitación pendiente y cierra cualquier grupo Wi-Fi Direct activo.
     */
    fun disconnect() {
        val manager = wifiP2pManager ?: return
        val currentChannel = channel ?: return

        logger.info(TAG, "Solicitando desconexión / cierre de grupo Wi-Fi Direct...")

        manager.cancelConnect(currentChannel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                logger.info(TAG, "Invitación pendiente cancelada.")
            }

            override fun onFailure(reason: Int) {
                // Es normal si no había una invitación en curso.
            }
        })

        manager.removeGroup(currentChannel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                _connection.value = P2pConnectionSnapshot()
                logger.success(TAG, "Grupo Wi-Fi Direct cerrado correctamente.")
            }

            override fun onFailure(reason: Int) {
                _connection.value = P2pConnectionSnapshot()
                logger.info(TAG, "removeGroup(): ${reasonToString(reason)} (normal si no había grupo activo).")
            }
        })
    }

    /**
     * Consulta los detalles actuales de la conexión y del grupo Wi-Fi Direct.
     */
    @SuppressLint("MissingPermission")
    fun requestConnectionDetails() {
        val manager = wifiP2pManager ?: return
        val currentChannel = channel ?: return

        manager.requestConnectionInfo(currentChannel) { info: WifiP2pInfo? ->
            if (info == null || !info.groupFormed) {
                if (_connection.value.isConnected) {
                    logger.warning(TAG, "Grupo Wi-Fi Direct desconectado (groupFormed=false).")
                }
                _connection.value = P2pConnectionSnapshot(isConnected = false)
                return@requestConnectionInfo
            }

            val goIp = info.groupOwnerAddress?.hostAddress
            val localP2pIps = findLocalP2pIpv4Addresses()
            logger.success(
                TAG,
                "¡GRUPO WI-FI DIRECT FORMADO! isGroupOwner=${info.isGroupOwner}, " +
                        "groupOwnerIP=${goIp ?: "desconocida"}, IPs locales P2P=$localP2pIps"
            )

            _connection.value = _connection.value.copy(
                isConnected = true,
                isGroupOwner = info.isGroupOwner,
                groupOwnerAddress = goIp,
                localP2pAddresses = localP2pIps
            )

            if (hasNearbyWifiPermission()) {
                try {
                    manager.requestGroupInfo(currentChannel) { group: WifiP2pGroup? ->
                        if (group == null) return@requestGroupInfo
                        val clients = group.clientList.orEmpty()
                        val iface = group.getInterface()
                        _connection.value = _connection.value.copy(
                            networkName = group.networkName,
                            interfaceName = iface,
                            clientCount = clients.size
                        )
                        logger.info(
                            TAG,
                            "Detalles del grupo: SSID='${group.networkName}', interfaz='$iface', " +
                                    "clientesConectados=${clients.size}"
                        )
                        clients.forEach { client ->
                            logger.info(
                                TAG,
                                "  Cliente en grupo: ${client.deviceName} [${client.deviceAddress}]"
                            )
                        }
                    }
                } catch (e: SecurityException) {
                    logger.warning(TAG, "Sin permiso para requestGroupInfo(): ${e.message}")
                }
            }
        }
    }

    /**
     * Libera el BroadcastReceiver y el canal al cerrar el diagnóstico.
     */
    fun release() {
        if (isReceiverRegistered) {
            try {
                appContext.unregisterReceiver(p2pReceiver)
            } catch (_: IllegalArgumentException) {
                // Ya estaba desregistrado.
            }
            isReceiverRegistered = false
        }
        channel?.close()
        channel = null
    }

    private fun mapDevice(device: WifiP2pDevice): DiscoveredPeer {
        return DiscoveredPeer(
            deviceName = device.deviceName.ifBlank { "(Dispositivo sin nombre)" },
            deviceAddress = device.deviceAddress.orEmpty(),
            primaryDeviceType = device.primaryDeviceType.orEmpty().ifBlank { "desconocido" },
            statusCode = device.status,
            statusLabel = statusToString(device.status),
            wfdDetails = extractWfdDetails(device.wfdInfo)
        )
    }

    private fun extractWfdDetails(wfd: WifiP2pWfdInfo?): WfdDetails? {
        if (wfd == null || !wfd.isEnabled) return null
        val typeLabel = when (wfd.deviceType) {
            WifiP2pWfdInfo.DEVICE_TYPE_WFD_SOURCE -> "WFD Source (Emisor)"
            WifiP2pWfdInfo.DEVICE_TYPE_PRIMARY_SINK -> "Primary Sink (Receptor TV)"
            WifiP2pWfdInfo.DEVICE_TYPE_SECONDARY_SINK -> "Secondary Sink"
            WifiP2pWfdInfo.DEVICE_TYPE_SOURCE_OR_PRIMARY_SINK -> "Source o Primary Sink"
            else -> "Tipo desconocido (${wfd.deviceType})"
        }
        val isSink = wfd.deviceType == WifiP2pWfdInfo.DEVICE_TYPE_PRIMARY_SINK ||
                wfd.deviceType == WifiP2pWfdInfo.DEVICE_TYPE_SECONDARY_SINK ||
                wfd.deviceType == WifiP2pWfdInfo.DEVICE_TYPE_SOURCE_OR_PRIMARY_SINK

        return WfdDetails(
            isEnabled = wfd.isEnabled,
            deviceTypeLabel = typeLabel,
            isSink = isSink,
            controlPort = wfd.controlPort,
            maxThroughputMbps = wfd.maxThroughput,
            isSessionAvailable = wfd.isSessionAvailable,
            isContentProtectionSupported = wfd.isContentProtectionSupported
        )
    }

    private fun findLocalP2pIpv4Addresses(): List<String> {
        val result = mutableListOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (interfaces.hasMoreElements()) {
                val netIf = interfaces.nextElement()
                val name = netIf.name.orEmpty()
                if (!netIf.isUp || netIf.isLoopback) continue
                if (!name.startsWith("p2p", ignoreCase = true)) continue
                val addresses = netIf.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.let { ip ->
                            result.add("$name=$ip")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            logger.warning(TAG, "Error inspeccionando interfaces P2P: ${e.message}")
        }
        return result
    }

    private fun statusToString(status: Int): String = when (status) {
        WifiP2pDevice.CONNECTED -> "Conectado"
        WifiP2pDevice.INVITED -> "Invitado"
        WifiP2pDevice.FAILED -> "Falló"
        WifiP2pDevice.AVAILABLE -> "Disponible"
        WifiP2pDevice.UNAVAILABLE -> "No disponible"
        else -> "Estado($status)"
    }

    private fun reasonToString(reason: Int): String = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "P2P_UNSUPPORTED (Wi-Fi Direct no soportado)"
        WifiP2pManager.BUSY -> "BUSY (sistema ocupado, intenta de nuevo en unos segundos)"
        WifiP2pManager.ERROR -> "ERROR (error interno del servicio Wi-Fi)"
        WifiP2pManager.NO_SERVICE_REQUESTS -> "NO_SERVICE_REQUESTS"
        else -> "Código desconocido ($reason)"
    }
}