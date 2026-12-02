package com.pixelscreenshare.app.diagnostic

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.pixelscreenshare.app.dlna.DlnaAvTransportClient
import com.pixelscreenshare.app.dlna.DlnaCastPhase
import com.pixelscreenshare.app.dlna.DlnaDiscoveryManager
import com.pixelscreenshare.app.dlna.DlnaRenderer
import com.pixelscreenshare.app.dlna.DlnaUiState
import com.pixelscreenshare.app.dlna.TestImageHttpServer
import com.pixelscreenshare.app.streaming.MirrorPhase
import com.pixelscreenshare.app.streaming.MirrorUiState
import com.pixelscreenshare.app.streaming.ScreenMirrorForegroundService
import com.pixelscreenshare.app.streaming.ScreenMirrorStateHolder
import com.pixelscreenshare.app.streaming.StreamContainer
import com.pixelscreenshare.app.streaming.WebQualityPreset
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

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
    private val dlnaDiscovery = DlnaDiscoveryManager(application, logger)
    private val dlnaClient = DlnaAvTransportClient(logger)

    private val _dlnaRenderers = MutableStateFlow<List<DlnaRenderer>>(emptyList())
    val dlnaRenderers: StateFlow<List<DlnaRenderer>> = _dlnaRenderers.asStateFlow()

    private val _dlnaState = MutableStateFlow(DlnaUiState())
    val dlnaState: StateFlow<DlnaUiState> = _dlnaState.asStateFlow()

    val mirrorState: StateFlow<MirrorUiState> = ScreenMirrorStateHolder.state
    private val _selectedStreamContainer = MutableStateFlow(StreamContainer.MPEG_TS)
    val selectedStreamContainer: StateFlow<StreamContainer> = _selectedStreamContainer.asStateFlow()
    private val _selectedWebQuality = MutableStateFlow(WebQualityPreset.HD_720P)
    val selectedWebQuality: StateFlow<WebQualityPreset> = _selectedWebQuality.asStateFlow()
    private val _hasAudioPermission = MutableStateFlow(false)
    val hasAudioPermission: StateFlow<Boolean> = _hasAudioPermission.asStateFlow()
    private var pendingMirrorRenderer: DlnaRenderer? = null
    private var pendingWebMirror: Boolean = false

    private val testImageServer = TestImageHttpServer(logger) { remote ->
        _dlnaState.value = _dlnaState.value.copy(
            lastTvRequestFrom = remote,
            detail = "El TV descargó la imagen de prueba desde $remote"
        )
    }

    val isP2pSupported: StateFlow<Boolean> = wifiDirectManager.isSupported
    val isP2pEnabled: StateFlow<Boolean> = wifiDirectManager.isP2pEnabled
    val isDiscovering: StateFlow<Boolean> = wifiDirectManager.isDiscovering
    val thisDeviceSummary: StateFlow<String> = wifiDirectManager.thisDeviceSummary
    val peers: StateFlow<List<DiscoveredPeer>> = wifiDirectManager.peers
    val connection: StateFlow<P2pConnectionSnapshot> = wifiDirectManager.connection
    val connectStatus: StateFlow<P2pConnectStatus> = wifiDirectManager.connectStatus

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
        ScreenMirrorStateHolder.sharedLogger = logger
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

        val audioGranted = ContextCompat.checkSelfPermission(
            app,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        _hasNearbyPermission.value = nearbyGranted
        _hasLocalNetworkPermission.value = localNetGranted
        _hasAudioPermission.value = audioGranted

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
     * El servidor debe estar escuchando ANTES de que se forme el grupo, porque en WFD
     * es el TV (sink) quien abre la conexión TCP hacia el emisor.
     */
    fun connectToPeer(peer: DiscoveredPeer) {
        if (connectStatus.value.phase.isBusy) {
            logger.warning(TAG, "Ya hay una conexión Wi-Fi Direct en curso. Cancélala antes de iniciar otra.")
            return
        }
        if (rtspState.value == RtspProbeState.IDLE || rtspState.value == RtspProbeState.ERROR) {
            logger.info(
                TAG,
                "Iniciando servidor RTSP 7236 automáticamente antes de conectar con '${peer.deviceName}'..."
            )
            rtspProbe.startServer(MiracastRtspProbe.DEFAULT_WFD_PORT)
        }
        wifiDirectManager.connectToPeer(peer, _selectedGroupOwnerMode.value)
    }

    fun cancelPendingConnection() {
        wifiDirectManager.cancelPendingConnection()
    }

    fun disconnectP2p() {
        wifiDirectManager.disconnect()
    }

    fun probeGroupOwnerPort(port: Int = MiracastRtspProbe.DEFAULT_WFD_PORT) {
        val conn = connection.value
        if (conn.isGroupOwner) {
            logger.warning(
                TAG,
                "El Group Owner es el propio Pixel (${conn.groupOwnerAddress ?: "-"}): probarlo no dice nada del TV. " +
                        "Con Pixel como GO, la prueba válida es esperar la conexión entrante del TV al 7236."
            )
            return
        }
        val ip = conn.groupOwnerAddress
        if (ip.isNullOrBlank()) {
            logger.warning(TAG, "No hay IP de Group Owner disponible para probar.")
            return
        }
        rtspProbe.probeRemotePort(ip, port)
    }

    fun clearLogs() {
        logger.clear()
    }

    /**
     * Etapa 1A: busca receptores DLNA (UPnP MediaRenderer) por SSDP y por Wi-Fi Direct.
     */
    fun discoverDlnaRenderers() {
        if (_dlnaState.value.phase == DlnaCastPhase.DISCOVERING) return
        viewModelScope.launch {
            _dlnaState.value = _dlnaState.value.copy(
                phase = DlnaCastPhase.DISCOVERING,
                detail = "Consultando SSDP y puerto 7676 si hay enlace Wi-Fi Direct..."
            )
            val goIp = connection.value.groupOwnerAddress
            val found = dlnaDiscovery.discover(p2pGroupOwnerIp = goIp)
            _dlnaRenderers.value = found
            _dlnaState.value = if (found.isEmpty()) {
                DlnaUiState(
                    phase = DlnaCastPhase.IDLE,
                    detail = "0 receptores DLNA encontrados. Asegúrate de estar en el mismo Wi-Fi o conectado por Wi-Fi Direct."
                )
            } else {
                DlnaUiState(
                    phase = DlnaCastPhase.IDLE,
                    detail = "Encontrados ${found.size} TV(s) DLNA listos para prueba."
                )
            }
        }
    }

    /**
     * Etapa 1A: levanta el servidor HTTP de imagen de prueba y ordena al TV abrirla vía AVTransport.
     */
    fun sendTestImageToTv(renderer: DlnaRenderer) {
        viewModelScope.launch {
            _dlnaState.value = DlnaUiState(
                phase = DlnaCastPhase.SENDING,
                detail = "Preparando imagen de prueba 1280×720 para ${renderer.friendlyName}..."
            )

            val localIp = testImageServer.resolveLocalIpForTarget(renderer.host)
            if (localIp.isNullOrBlank()) {
                val msg = "No se encontró una IP local en el Pixel con ruta hacia ${renderer.host}."
                logger.error("DLNA", msg)
                _dlnaState.value = DlnaUiState(phase = DlnaCastPhase.ERROR, detail = msg)
                return@launch
            }

            val port = testImageServer.ensureStartedAndRefreshImage(renderer.host)
            if (port == null) {
                _dlnaState.value = DlnaUiState(
                    phase = DlnaCastPhase.ERROR,
                    detail = "No se pudo abrir el servidor HTTP local en el Pixel."
                )
                return@launch
            }

            val mediaUrl = "http://$localIp:$port/test_${System.currentTimeMillis()}.jpg"
            _dlnaState.value = _dlnaState.value.copy(
                activeMediaUrl = mediaUrl,
                detail = "Enviando SetAVTransportURI ($mediaUrl)..."
            )

            val setUriResult = dlnaClient.setAvTransportUri(
                renderer = renderer,
                mediaUrl = mediaUrl,
                title = "Pixel Screen Share - Prueba 1A",
                mimeType = "image/jpeg",
                dlnaProfile = TestImageHttpServer.JPEG_DLNA_PROFILE,
                upnpClass = "object.item.imageItem.photo"
            )
            if (!setUriResult.isSuccess) {
                _dlnaState.value = DlnaUiState(
                    phase = DlnaCastPhase.ERROR,
                    activeMediaUrl = mediaUrl,
                    detail = "SetAVTransportURI falló (HTTP ${setUriResult.httpCode}). Revisa el registro."
                )
                return@launch
            }

            val playResult = dlnaClient.play(renderer)
            if (!playResult.isSuccess) {
                _dlnaState.value = DlnaUiState(
                    phase = DlnaCastPhase.ERROR,
                    activeMediaUrl = mediaUrl,
                    detail = "Play falló (HTTP ${playResult.httpCode}). Revisa el registro."
                )
                return@launch
            }

            _dlnaState.value = _dlnaState.value.copy(
                phase = DlnaCastPhase.PLAYING,
                activeMediaUrl = mediaUrl,
                detail = _dlnaState.value.lastTvRequestFrom?.let {
                    "El TV descargó la imagen de prueba desde $it"
                } ?: "Orden Play aceptada por '${renderer.friendlyName}'. Mira la pantalla del TV."
            )
        }
    }

    /**
     * Detiene la reproducción DLNA en el televisor.
     */
    fun stopDlnaPlayback(renderer: DlnaRenderer) {
        if (_dlnaState.value.phase == DlnaCastPhase.SENDING) return
        viewModelScope.launch {
            _dlnaState.value = _dlnaState.value.copy(
                phase = DlnaCastPhase.SENDING,
                detail = "Enviando Stop a '${renderer.friendlyName}'..."
            )
            dlnaClient.stop(renderer)
            _dlnaState.value = DlnaUiState(
                phase = DlnaCastPhase.IDLE,
                detail = "Orden Stop enviada a '${renderer.friendlyName}'."
            )
        }
    }

    fun selectStreamContainer(container: StreamContainer) {
        _selectedStreamContainer.value = container
        logger.info(TAG, "Contenedor de video seleccionado: ${container.shortLabel} (${container.mimeType})")
    }

    /**
     * Etapa 1B: guarda el televisor elegido antes de mostrar el diálogo de permiso MediaProjection.
     */
    fun prepareLiveScreenMirror(renderer: DlnaRenderer) {
        pendingWebMirror = false
        pendingMirrorRenderer = renderer
        logger.info(
            TAG,
            "Solicitando permiso de captura de pantalla para '${renderer.friendlyName}' " +
                    "en formato ${_selectedStreamContainer.value.shortLabel}..."
        )
    }

    fun selectWebQuality(preset: WebQualityPreset) {
        _selectedWebQuality.value = preset
        logger.info(TAG, "Calidad Web seleccionada: ${preset.label} (${preset.width}x${preset.height})")
    }

    /**
     * Modo 2 (Ultra Baja Latencia): prepara la captura Web MJPEG (< 1 s) para el navegador del TV.
     */
    fun prepareWebScreenMirror() {
        pendingMirrorRenderer = null
        pendingWebMirror = true
        logger.info(
            TAG,
            "Solicitando permiso de captura para Modo Web (${_selectedWebQuality.value.label})..."
        )
    }

    /**
     * Procesa el resultado de MediaProjectionManager.createScreenCaptureIntent()
     * e inicia el servicio en primer plano de transmisión en vivo (DLNA o Web).
     */
    fun onScreenCapturePermissionResult(resultCode: Int, data: Intent?) {
        val isWeb = pendingWebMirror
        val renderer = pendingMirrorRenderer
        pendingWebMirror = false
        pendingMirrorRenderer = null

        if (resultCode != Activity.RESULT_OK || data == null) {
            logger.warning(TAG, "Permiso de captura de pantalla cancelado por el usuario.")
            return
        }

        // Detener el servidor de imagen de prueba si estaba corriendo
        testImageServer.stop()

        if (isWeb) {
            ScreenMirrorForegroundService.startWebMirroring(
                context = getApplication(),
                resultCode = resultCode,
                resultData = data,
                qualityPreset = _selectedWebQuality.value
            )
            return
        }

        if (renderer == null) {
            logger.error(TAG, "No había televisor DLNA seleccionado para iniciar la transmisión.")
            return
        }

        ScreenMirrorForegroundService.startMirroring(
            context = getApplication(),
            resultCode = resultCode,
            resultData = data,
            renderer = renderer,
            container = _selectedStreamContainer.value
        )
    }

    /**
     * Detiene el servicio de transmisión en vivo y envía Stop al TV.
     */
    fun stopLiveScreenMirror() {
        val phase = mirrorState.value.phase
        if (phase == MirrorPhase.IDLE) return
        ScreenMirrorForegroundService.stopMirroring(getApplication())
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
            val cs = connectStatus.value
            appendLine(
                "Estado conexión P2P: ${cs.phase.name} (${cs.phase.label}) | destino=${cs.targetName ?: "-"} " +
                        "[${cs.targetAddress ?: "-"}] | intento=${cs.attempt}/${cs.maxAttempts} | detalle=${cs.detail ?: "-"}"
            )
            appendLine(
                "Conexión P2P: conectada=${conn.isConnected}, isGO=${conn.isGroupOwner}, " +
                        "goIP=${conn.groupOwnerAddress ?: "-"}, localP2P=${conn.localP2pAddresses}"
            )
            appendLine("Estado RTSP 7236: ${rtspState.value.label} | Remoto: ${rtspRemote.value ?: "-"}")
            val dlna = dlnaState.value
            appendLine(
                "Estado DLNA 1A: ${dlna.phase.name} | TVs=${dlnaRenderers.value.size} | " +
                        "mediaUrl=${dlna.activeMediaUrl ?: "-"} | tvFetch=${dlna.lastTvRequestFrom ?: "-"}"
            )
            val mirror = mirrorState.value
            appendLine(
                "Estado Mirror 1B: ${mirror.phase.name} | TV=${mirror.targetTvName ?: "-"} | " +
                        "streamUrl=${mirror.streamUrl ?: "-"} | remote=${mirror.connectedTvRemote ?: "-"}"
            )
            m3Capabilities.value?.let { caps ->
                appendLine("Capacidades M3 del TV:\n$caps")
            }
        }
        return logger.exportAsText(header)
    }

    override fun onCleared() {
        super.onCleared()
        testImageServer.release()
        rtspProbe.release()
        wifiDirectManager.release()
    }
}