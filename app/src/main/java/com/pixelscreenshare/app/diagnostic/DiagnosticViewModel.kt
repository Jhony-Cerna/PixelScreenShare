package com.pixelscreenshare.app.diagnostic

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * ViewModel MVVM que coordina el diagnóstico Go/No-Go:
 * permisos, Wi-Fi Direct (WFD) y servidor de prueba RTSP (puerto 7236).
 */
class DiagnosticViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "Sistema"
        private const val PERMISSION_ACCESS_LOCAL_NETWORK =
            "android.permission.ACCESS_LOCAL_NETWORK"
    }

    val logger = DiagnosticLogger()
    private val wifiDirectManager = WifiDirectDiagnosticManager(application, logger)
    private val rtspProbe = MiracastRtspProbe(logger)

    val isP2pSupported: StateFlow<Boolean> = wifiDirectManager.isSupported
    val isP2pEnabled: StateFlow<Boolean> = wifiDirectManager.isP2pEnabled
    val isDiscovering: StateFlow<Boolean> = wifiDirectManager.isDiscovering
    val thisDeviceSummary: StateFlow<String> = wifiDirectManager.thisDeviceSummary
    val peers: StateFlow<List<DiscoveredPeer>> = wifiDirectManager.peers
    val connection: StateFlow<P2pConnectionSnapshot> = wifiDirectManager.connection

    val rtspState: StateFlow<RtspProbeState> = rtspProbe.state
    val rtspRemote: StateFlow<String?> = rtspProbe.connectedRemote
    val m3Capabilities: StateFlow<String?> = rtspProbe.m3Capabilities
    val logs: StateFlow<List<DiagnosticLogEntry>> = logger.entries

    private val _hasNearbyPermission = MutableStateFlow(false)
    val hasNearbyPermission: StateFlow<Boolean> = _hasNearbyPermission.asStateFlow()

    private val _hasLocalNetworkPermission = MutableStateFlow(true)
    val hasLocalNetworkPermission: StateFlow<Boolean> = _hasLocalNetworkPermission.asStateFlow()

    private val _selectedGroupOwnerMode = MutableStateFlow(GroupOwnerMode.AUTO)
    val selectedGroupOwnerMode: StateFlow<GroupOwnerMode> = _selectedGroupOwnerMode.asStateFlow()

    val requiresLocalNetworkPermission: Boolean
        get() = Build.VERSION.SDK_INT >= 37

    val deviceBanner: String =
        "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"

    init {
        logger.info(TAG, "Diagnóstico iniciado en: $deviceBanner")
        refreshPermissions(logDetails = true)
        wifiDirectManager.initialize()
    }

    /**
     * Lista exacta de permisos de tiempo de ejecución requeridos según la versión de Android.
     */
    fun requiredRuntimePermissions(): Array<String> {
        val list = mutableListOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        if (requiresLocalNetworkPermission) {
            list.add(PERMISSION_ACCESS_LOCAL_NETWORK)
        }
        return list.toTypedArray()
    }

    /**
     * Comprueba el estado actual de los permisos concedidos.
     */
    fun refreshPermissions(logDetails: Boolean = false) {
        val app = getApplication<Application>()
        val nearbyGranted = ContextCompat.checkSelfPermission(
            app,
            Manifest.permission.NEARBY_WIFI_DEVICES
        ) == PackageManager.PERMISSION_GRANTED

        val localNetGranted = if (requiresLocalNetworkPermission) {
            ContextCompat.checkSelfPermission(
                app,
                PERMISSION_ACCESS_LOCAL_NETWORK
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        _hasNearbyPermission.value = nearbyGranted
        _hasLocalNetworkPermission.value = localNetGranted

        if (logDetails) {
            logger.info(
                TAG,
                "Permisos -> NEARBY_WIFI_DEVICES=${if (nearbyGranted) "CONCEDIDO" else "PENDIENTE"}" +
                        if (requiresLocalNetworkPermission) {
                            ", ACCESS_LOCAL_NETWORK=${if (localNetGranted) "CONCEDIDO" else "PENDIENTE"}"
                        } else {
                            ""
                        }
            )
        }

        if (nearbyGranted) {
            wifiDirectManager.refreshThisDeviceInfo()
        }
    }

    /**
     * Procesa la respuesta del usuario al diálogo de permisos de Android.
     */
    fun onPermissionsResult(results: Map<String, Boolean>) {
        results.forEach { (permission, granted) ->
            val shortName = permission.substringAfterLast('.')
            if (granted) {
                logger.success(TAG, "Permiso $shortName CONCEDIDO.")
            } else {
                logger.error(TAG, "Permiso $shortName DENEGADO por el usuario.")
            }
        }
        refreshPermissions(logDetails = false)
    }

    fun selectGroupOwnerMode(mode: GroupOwnerMode) {
        _selectedGroupOwnerMode.value = mode
        logger.info(TAG, "Modo Group Owner seleccionado: ${mode.label}")
    }

    fun toggleRtspServer() {
        when (rtspState.value) {
            RtspProbeState.IDLE, RtspProbeState.ERROR -> {
                rtspProbe.startServer(MiracastRtspProbe.DEFAULT_WFD_PORT)
            }
            else -> {
                rtspProbe.stopServer()
            }
        }
    }

    fun startDiscovery() {
        refreshPermissions()
        wifiDirectManager.startDiscovery()
    }

    fun stopDiscovery() {
        wifiDirectManager.stopDiscovery()
    }

    /**
     * Enciende el servidor RTSP 7236 si estaba apagado y envía la conexión Wi-Fi Direct.
     */
    fun connectToPeer(peer: DiscoveredPeer) {
        if (rtspState.value == RtspProbeState.IDLE || rtspState.value == RtspProbeState.ERROR) {
            logger.info(
                TAG,
                "Iniciando servidor RTSP 7236 automáticamente antes de conectar con '${peer.deviceName}'..."
            )
            rtspProbe.startServer(MiracastRtspProbe.DEFAULT_WFD_PORT)
        }
        wifiDirectManager.connectToPeer(peer, _selectedGroupOwnerMode.value)
    }

    fun disconnectP2p() {
        wifiDirectManager.disconnect()
    }

    fun probeGroupOwnerPort(port: Int = MiracastRtspProbe.DEFAULT_WFD_PORT) {
        val ip = connection.value.groupOwnerAddress
        if (ip.isNullOrBlank()) {
            logger.warning(TAG, "No hay IP de Group Owner disponible para probar.")
            return
        }
        rtspProbe.probeRemotePort(ip, port)
    }

    fun clearLogs() {
        logger.clear()
    }

    fun buildExportReport(): String {
        val conn = connection.value
        val header = buildString {
            appendLine("Dispositivo: $deviceBanner")
            appendLine("Wi-Fi Direct soportado: ${isP2pSupported.value} | Activo: ${isP2pEnabled.value}")
            appendLine("Este Pixel P2P: ${thisDeviceSummary.value}")
            appendLine(
                "Permisos: NEARBY=${hasNearbyPermission.value}, " +
                        "LOCAL_NET=${hasLocalNetworkPermission.value}"
            )
            appendLine("Modo Group Owner: ${selectedGroupOwnerMode.value.label}")
            appendLine(
                "Conexión P2P: conectada=${conn.isConnected}, isGO=${conn.isGroupOwner}, " +
                        "goIP=${conn.groupOwnerAddress ?: "-"}, localP2P=${conn.localP2pAddresses}"
            )
            appendLine("Estado RTSP 7236: ${rtspState.value.label} | Remoto: ${rtspRemote.value ?: "-"}")
            m3Capabilities.value?.let { caps ->
                appendLine("Capacidades M3 del TV:\n$caps")
            }
        }
        return logger.exportAsText(header)
    }

    override fun onCleared() {
        super.onCleared()
        rtspProbe.release()
        wifiDirectManager.release()
    }
}