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
import android.os.Handler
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
 * Fases de una solicitud de conexión Wi-Fi Direct iniciada por la app.
 * Separa claramente: solicitud aceptada por Android != grupo formado != sesión Miracast.
 */
enum class P2pConnectPhase(val label: String, val isBusy: Boolean) {
    IDLE("Sin conexión en curso", false),
    REQUESTING("Enviando solicitud connect() a Android...", true),
    NEGOTIATING("Android aceptó la solicitud. Negociando con el TV (acepta en el TV si lo pide)...", true),
    RETRY_WAIT("Wi-Fi Direct ocupado (BUSY). Esperando para reintentar...", true),
    CANCELLING("Cancelando solicitud pendiente...", true),
    CONNECTED("Grupo Wi-Fi Direct formado (capa 2 + IP). Miracast aún NO iniciado.", false),
    FAILED("La conexión falló", false)
}

/**
 * Estado visible de la conexión Wi-Fi Direct solicitada.
 */
data class P2pConnectStatus(
    val phase: P2pConnectPhase = P2pConnectPhase.IDLE,
    val targetName: String? = null,
    val targetAddress: String? = null,
    val attempt: Int = 0,
    val maxAttempts: Int = 0,
    val detail: String? = null
)

/**
 * Gestor de diagnóstico para Wi-Fi Direct (Wi-Fi P2P) y lectura de metadatos WFD/Miracast.
 */
class WifiDirectDiagnosticManager(
    context: Context,
    private val logger: DiagnosticLogger
) {
    companion object {
        private const val TAG = "WiFi-Direct"

        /** Intentos totales de connect() cuando Android responde BUSY. */
        private const val MAX_CONNECT_ATTEMPTS = 3

        /** Espera base antes de reintentar tras BUSY (se duplica en cada intento). */
        private const val RETRY_BASE_DELAY_MS = 3_000L

        /** Tiempo máximo esperando a que se forme el grupo tras un connect() aceptado. */
        private const val NEGOTIATION_TIMEOUT_MS = 60_000L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingPeer: DiscoveredPeer? = null
    private var pendingMode: GroupOwnerMode = GroupOwnerMode.AUTO
    private var lastTargetStatus: Int? = null

    private val _connectStatus = MutableStateFlow(P2pConnectStatus())
    val connectStatus: StateFlow<P2pConnectStatus> = _connectStatus.asStateFlow()

    private val retryRunnable = Runnable { attemptConnect() }

    private val negotiationTimeoutRunnable = Runnable {
        if (_connectStatus.value.phase == P2pConnectPhase.NEGOTIATING) {
            logger.error(
                TAG,
                "Timeout: no se formó el grupo en ${NEGOTIATION_TIMEOUT_MS / 1000}s. " +
                        "El TV no respondió o rechazó. Cancelando la solicitud pendiente..."
            )
            cancelConnectInternal(
                finalPhase = P2pConnectPhase.FAILED,
                finalDetail = "Timeout de negociación (${NEGOTIATION_TIMEOUT_MS / 1000}s sin grupo)"
            )
        }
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
                trackPendingTargetStatus(discovered)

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
     * Inicia una conexión Wi-Fi Direct con el dispositivo seleccionado.
     * - Bloquea solicitudes simultáneas (causa típica de BUSY).
     * - Si Android responde BUSY, libera la negociación pendiente y reintenta con espera creciente.
     */
    fun connectToPeer(peer: DiscoveredPeer, groupOwnerMode: GroupOwnerMode) {
        val current = _connectStatus.value
        if (current.phase.isBusy) {
            logger.warning(
                TAG,
                "Ignorado: ya hay una conexión en curso con '${current.targetName}' " +
                        "(fase=${current.phase.name}). Cancélala antes de iniciar otra."
            )
            return
        }
        if (_connection.value.isConnected) {
            logger.warning(
                TAG,
                "Ignorado: ya existe un grupo Wi-Fi Direct activo. " +
                        "Pulsa 'Desconectar P2P' antes de conectar con otro dispositivo."
            )
            return
        }
        if (peer.deviceAddress.isBlank()) {
            logger.error(TAG, "El dispositivo '${peer.deviceName}' no tiene dirección P2P válida.")
            return
        }

        pendingPeer = peer
        pendingMode = groupOwnerMode
        lastTargetStatus = peer.statusCode
        _connectStatus.value = P2pConnectStatus(
            phase = P2pConnectPhase.REQUESTING,
            targetName = peer.deviceName,
            targetAddress = peer.deviceAddress,
            attempt = 0,
            maxAttempts = MAX_CONNECT_ATTEMPTS
        )
        attemptConnect()
    }

    /**
     * Ejecuta un intento individual de connect() para el dispositivo pendiente.
     */
    @SuppressLint("MissingPermission")
    private fun attemptConnect() {
        val peer = pendingPeer ?: return
        val manager = wifiP2pManager
        val currentChannel = channel
        if (manager == null || currentChannel == null) {
            finishWithFailure("WifiP2pManager no está inicializado.")
            return
        }
        if (!hasNearbyWifiPermission()) {
            finishWithFailure("Falta permiso NEARBY_WIFI_DEVICES.")
            return
        }

        val attempt = _connectStatus.value.attempt + 1
        _connectStatus.value = _connectStatus.value.copy(
            phase = P2pConnectPhase.REQUESTING,
            attempt = attempt,
            detail = null
        )

        val config = WifiP2pConfig().apply {
            deviceAddress = peer.deviceAddress
            wps.setup = WpsInfo.PBC
            groupOwnerIntent = pendingMode.intentValue
        }

        logger.info(
            TAG,
            "Intento $attempt/$MAX_CONNECT_ATTEMPTS: connect() a '${peer.deviceName}' (${peer.deviceAddress}) " +
                    "con WPS=PBC y modo='${pendingMode.label}' (intent=${pendingMode.intentValue})..."
        )

        try {
            manager.connect(currentChannel, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (pendingPeer !== peer) return // Se canceló mientras tanto.
                    _connectStatus.value = _connectStatus.value.copy(
                        phase = P2pConnectPhase.NEGOTIATING,
                        detail = "connect() aceptado por Android en el intento $attempt"
                    )
                    logger.success(
                        TAG,
                        "Android ACEPTÓ la solicitud connect() (intento $attempt). " +
                                "Esto NO significa que el TV la haya aceptado: esperando formación del grupo " +
                                "(máx. ${NEGOTIATION_TIMEOUT_MS / 1000}s). Revisa si el TV muestra un aviso para permitir."
                    )
                    mainHandler.removeCallbacks(negotiationTimeoutRunnable)
                    mainHandler.postDelayed(negotiationTimeoutRunnable, NEGOTIATION_TIMEOUT_MS)
                }

                override fun onFailure(reason: Int) {
                    if (pendingPeer !== peer) return
                    handleConnectFailure(peer, attempt, reason)
                }
            })
        } catch (e: SecurityException) {
            finishWithFailure("SecurityException en connect(): ${e.message}")
        }
    }

    /**
     * Decide qué hacer cuando Android rechaza connect().
     */
    @SuppressLint("MissingPermission")
    private fun handleConnectFailure(peer: DiscoveredPeer, attempt: Int, reason: Int) {
        logger.error(
            TAG,
            "Android rechazó connect() (intento $attempt/$MAX_CONNECT_ATTEMPTS) para " +
                    "'${peer.deviceName}': ${reasonToString(reason)}"
        )

        if (reason != WifiP2pManager.BUSY) {
            finishWithFailure("connect() falló: ${reasonToString(reason)}")
            return
        }
        if (attempt >= MAX_CONNECT_ATTEMPTS) {
            finishWithFailure(
                "BUSY persistente tras $attempt intentos. Otro proceso mantiene ocupado Wi-Fi Direct " +
                        "(negociación previa, aviso del sistema sin responder, Quick Share o hotspot). " +
                        "Ejecuta 'adb shell dumpsys wifip2p' para ver el estado exacto."
            )
            return
        }

        val manager = wifiP2pManager
        val currentChannel = channel
        if (manager == null || currentChannel == null) {
            finishWithFailure("WifiP2pManager no está inicializado.")
            return
        }

        // 1) ¿BUSY porque ya existe un grupo formado? Entonces no tiene sentido reintentar.
        manager.requestConnectionInfo(currentChannel) { info: WifiP2pInfo? ->
            if (pendingPeer !== peer) return@requestConnectionInfo
            if (info != null && info.groupFormed) {
                logger.warning(
                    TAG,
                    "BUSY porque YA existe un grupo Wi-Fi Direct formado. No se reintenta: " +
                            "usa ese grupo o pulsa 'Desconectar P2P'."
                )
                requestConnectionDetails()
                return@requestConnectionInfo
            }

            // 2) Liberar cualquier negociación pendiente y reintentar con espera creciente.
            val delayMs = RETRY_BASE_DELAY_MS shl (attempt - 1)
            _connectStatus.value = _connectStatus.value.copy(
                phase = P2pConnectPhase.RETRY_WAIT,
                detail = "Reintento ${attempt + 1}/$MAX_CONNECT_ATTEMPTS en ${delayMs / 1000}s"
            )
            logger.warning(
                TAG,
                "Liberando negociación pendiente con cancelConnect() y reintentando en ${delayMs / 1000}s..."
            )
            manager.cancelConnect(currentChannel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    logger.info(TAG, "cancelConnect() OK: había una negociación pendiente y se liberó.")
                }

                override fun onFailure(reason: Int) {
                    logger.info(
                        TAG,
                        "cancelConnect(): ${reasonToString(reason)} (no había negociación pendiente que liberar)."
                    )
                }
            })
            mainHandler.removeCallbacks(retryRunnable)
            mainHandler.postDelayed(retryRunnable, delayMs)
        }
    }

    /**
     * Cancela, a petición del usuario, una conexión pendiente (solicitud, negociación o reintento).
     */
    fun cancelPendingConnection() {
        val phase = _connectStatus.value.phase
        if (!phase.isBusy || phase == P2pConnectPhase.CANCELLING) {
            logger.info(TAG, "No hay ninguna conexión pendiente que cancelar.")
            return
        }
        logger.info(TAG, "Cancelación solicitada por el usuario (fase=${phase.name}).")
        cancelConnectInternal(
            finalPhase = P2pConnectPhase.IDLE,
            finalDetail = "Cancelado por el usuario"
        )
    }

    private fun cancelConnectInternal(finalPhase: P2pConnectPhase, finalDetail: String) {
        mainHandler.removeCallbacks(retryRunnable)
        mainHandler.removeCallbacks(negotiationTimeoutRunnable)
        pendingPeer = null

        val manager = wifiP2pManager
        val currentChannel = channel
        if (manager == null || currentChannel == null) {
            _connectStatus.value = _connectStatus.value.copy(phase = finalPhase, detail = finalDetail)
            return
        }

        _connectStatus.value = _connectStatus.value.copy(phase = P2pConnectPhase.CANCELLING, detail = null)
        manager.cancelConnect(currentChannel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                logger.success(TAG, "cancelConnect() OK: solicitud pendiente cancelada.")
                applyCancelResult(finalPhase, finalDetail)
            }

            override fun onFailure(reason: Int) {
                logger.warning(
                    TAG,
                    "cancelConnect(): ${reasonToString(reason)} (puede que no hubiera negociación activa)."
                )
                applyCancelResult(finalPhase, finalDetail)
            }
        })
    }

    private fun applyCancelResult(finalPhase: P2pConnectPhase, finalDetail: String) {
        // Si mientras tanto se formó el grupo, no pisar el estado CONNECTED.
        if (_connectStatus.value.phase == P2pConnectPhase.CANCELLING) {
            _connectStatus.value = _connectStatus.value.copy(phase = finalPhase, detail = finalDetail)
            if (finalPhase == P2pConnectPhase.FAILED) {
                logger.error(TAG, "Conexión Wi-Fi Direct FALLIDA: $finalDetail")
            }
        }
    }

    private fun finishWithFailure(detail: String) {
        mainHandler.removeCallbacks(retryRunnable)
        mainHandler.removeCallbacks(negotiationTimeoutRunnable)
        pendingPeer = null
        _connectStatus.value = _connectStatus.value.copy(phase = P2pConnectPhase.FAILED, detail = detail)
        logger.error(TAG, "Conexión Wi-Fi Direct FALLIDA: $detail")
    }

    /**
     * Cancela cualquier invitación pendiente y, después, cierra el grupo Wi-Fi Direct activo.
     * Las dos operaciones se ejecutan en secuencia para no provocar BUSY entre ellas.
     */
    fun disconnect() {
        val manager = wifiP2pManager ?: return
        val currentChannel = channel ?: return

        mainHandler.removeCallbacks(retryRunnable)
        mainHandler.removeCallbacks(negotiationTimeoutRunnable)
        pendingPeer = null

        logger.info(TAG, "Solicitando desconexión: cancelConnect() y luego removeGroup()...")

        manager.cancelConnect(currentChannel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                logger.info(TAG, "Invitación pendiente cancelada.")
                removeGroupInternal(manager, currentChannel)
            }

            override fun onFailure(reason: Int) {
                // Normal si no había una invitación en curso.
                removeGroupInternal(manager, currentChannel)
            }
        })
    }

    private fun removeGroupInternal(manager: WifiP2pManager, currentChannel: WifiP2pManager.Channel) {
        manager.removeGroup(currentChannel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                _connection.value = P2pConnectionSnapshot()
                _connectStatus.value = P2pConnectStatus(
                    phase = P2pConnectPhase.IDLE,
                    detail = "Grupo cerrado por el usuario"
                )
                logger.success(TAG, "Grupo Wi-Fi Direct cerrado correctamente.")
            }

            override fun onFailure(reason: Int) {
                logger.info(
                    TAG,
                    "removeGroup(): ${reasonToString(reason)} (normal si no había grupo activo)."
                )
                _connectStatus.value = P2pConnectStatus(phase = P2pConnectPhase.IDLE)
                // Consultar el estado real en vez de suponerlo.
                requestConnectionDetails()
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
                if (_connectStatus.value.phase == P2pConnectPhase.CONNECTED) {
                    _connectStatus.value = _connectStatus.value.copy(
                        phase = P2pConnectPhase.IDLE,
                        detail = "Grupo cerrado (por el TV, por el sistema o por pérdida de señal)"
                    )
                    logger.warning(TAG, "DESCONEXIÓN detectada: el grupo Wi-Fi Direct ya no existe.")
                }
                return@requestConnectionInfo
            }

            val goIp = info.groupOwnerAddress?.hostAddress
            val localP2pIps = findLocalP2pIpv4Addresses()
            logger.success(
                TAG,
                "¡GRUPO WI-FI DIRECT FORMADO! isGroupOwner=${info.isGroupOwner}, " +
                        "groupOwnerIP=${goIp ?: "desconocida"}, IPs locales P2P=$localP2pIps"
            )

            // Grupo formado: termina cualquier negociación/reintento pendiente.
            mainHandler.removeCallbacks(negotiationTimeoutRunnable)
            mainHandler.removeCallbacks(retryRunnable)
            val initiatedByUs = pendingPeer != null
            pendingPeer = null
            if (_connectStatus.value.phase != P2pConnectPhase.CONNECTED) {
                val role = if (info.isGroupOwner) "Pixel=Group Owner" else "Pixel=Cliente, TV=Group Owner"
                _connectStatus.value = _connectStatus.value.copy(
                    phase = P2pConnectPhase.CONNECTED,
                    targetName = if (initiatedByUs) _connectStatus.value.targetName
                    else (_connectStatus.value.targetName ?: "(grupo existente)"),
                    detail = "$role | IP GO=${goIp ?: "?"} | Sesión Miracast: NO iniciada"
                )
            }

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
     * Si quedó una negociación pendiente, la cancela para no dejar Wi-Fi Direct en BUSY
     * para la próxima sesión de la app.
     */
    fun release() {
        mainHandler.removeCallbacksAndMessages(null)
        val manager = wifiP2pManager
        val currentChannel = channel
        if (pendingPeer != null && manager != null && currentChannel != null) {
            pendingPeer = null
            manager.cancelConnect(currentChannel, null)
        }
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

    /**
     * Registra los cambios de estado del dispositivo al que estamos conectando
     * y detecta un fallo de negociación (estado FAILED) reportado por el sistema.
     */
    private fun trackPendingTargetStatus(discovered: List<DiscoveredPeer>) {
        val target = pendingPeer ?: return
        val now = discovered.firstOrNull { it.deviceAddress == target.deviceAddress } ?: return
        if (now.statusCode == lastTargetStatus) return

        val previous = lastTargetStatus?.let { statusToString(it) } ?: "?"
        lastTargetStatus = now.statusCode
        logger.info(TAG, "Estado P2P de '${target.deviceName}': $previous -> ${now.statusLabel}")

        if (now.statusCode == WifiP2pDevice.FAILED &&
            _connectStatus.value.phase == P2pConnectPhase.NEGOTIATING
        ) {
            cancelConnectInternal(
                finalPhase = P2pConnectPhase.FAILED,
                finalDetail = "El sistema marcó el TV como FAILED durante la negociación " +
                        "(rechazado en el TV, PBC no aceptado o conflicto de Group Owner)"
            )
        }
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