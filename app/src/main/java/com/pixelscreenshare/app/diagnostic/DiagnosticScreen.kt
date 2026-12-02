package com.pixelscreenshare.app.diagnostic

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.media.projection.MediaProjectionManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pixelscreenshare.app.dlna.DlnaCastPhase
import com.pixelscreenshare.app.dlna.DlnaRenderer
import com.pixelscreenshare.app.dlna.DlnaUiState
import com.pixelscreenshare.app.streaming.MirrorPhase
import com.pixelscreenshare.app.streaming.MirrorUiState
import com.pixelscreenshare.app.streaming.StreamContainer
import com.pixelscreenshare.app.streaming.WebQualityPreset

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticScreen(
    viewModel: DiagnosticViewModel
) {
    val context = LocalContext.current

    val isP2pSupported by viewModel.isP2pSupported.collectAsState()
    val isP2pEnabled by viewModel.isP2pEnabled.collectAsState()
    val isDiscovering by viewModel.isDiscovering.collectAsState()
    val thisDeviceSummary by viewModel.thisDeviceSummary.collectAsState()
    val peers by viewModel.peers.collectAsState()
    val connection by viewModel.connection.collectAsState()
    val connectStatus by viewModel.connectStatus.collectAsState()
    val rtspState by viewModel.rtspState.collectAsState()
    val rtspRemote by viewModel.rtspRemote.collectAsState()
    val m3Capabilities by viewModel.m3Capabilities.collectAsState()
    val logs by viewModel.logs.collectAsState()
    val hasNearbyPermission by viewModel.hasNearbyPermission.collectAsState()
    val hasLocalNetworkPermission by viewModel.hasLocalNetworkPermission.collectAsState()
    val selectedGroupOwnerMode by viewModel.selectedGroupOwnerMode.collectAsState()
    val dlnaRenderers by viewModel.dlnaRenderers.collectAsState()
    val dlnaState by viewModel.dlnaState.collectAsState()
    val mirrorState by viewModel.mirrorState.collectAsState()
    val selectedStreamContainer by viewModel.selectedStreamContainer.collectAsState()
    val selectedWebQuality by viewModel.selectedWebQuality.collectAsState()
    val hasAudioPermission by viewModel.hasAudioPermission.collectAsState()

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        viewModel.onPermissionsResult(results)
    }

    val screenCaptureLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        viewModel.onScreenCapturePermissionResult(result.resultCode, result.data)
    }

    val allPermissionsGranted = hasNearbyPermission && hasLocalNetworkPermission
    val isRtspRunning = rtspState != RtspProbeState.IDLE && rtspState != RtspProbeState.ERROR

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "Pixel Screen Share",
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Etapa 1B — Transmisión DLNA + Diagnóstico P2P",
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. Estado del sistema y permisos
            item {
                SystemStatusCard(
                    deviceBanner = viewModel.deviceBanner,
                    isP2pSupported = isP2pSupported,
                    isP2pEnabled = isP2pEnabled,
                    thisDeviceSummary = thisDeviceSummary,
                    hasNearbyPermission = hasNearbyPermission,
                    requiresLocalNetworkPermission = viewModel.requiresLocalNetworkPermission,
                    hasLocalNetworkPermission = hasLocalNetworkPermission,
                    rtspState = rtspState,
                    rtspRemote = rtspRemote,
                    onRequestPermissions = {
                        permissionLauncher.launch(viewModel.requiredRuntimePermissions())
                    }
                )
            }

            // 1a. Modo Web Ultra-Rápido (< 1 s en el navegador del Samsung UN32J4300DG)
            item {
                WebMirrorCard(
                    mirrorState = mirrorState,
                    selectedQuality = selectedWebQuality,
                    hasAudioPermission = hasAudioPermission,
                    hasLocalNetworkPermission = hasLocalNetworkPermission,
                    onSelectQuality = { viewModel.selectWebQuality(it) },
                    onRequestAudioPermission = {
                        permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                    },
                    onStartWebMirror = {
                        viewModel.prepareWebScreenMirror()
                        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                        screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
                    },
                    onStopWebMirror = { viewModel.stopLiveScreenMirror() },
                    onCopyUrl = { url ->
                        copyToClipboard(context, url)
                        Toast.makeText(context, "URL copiada: $url", Toast.LENGTH_SHORT).show()
                    }
                )
            }

            // 1b. Etapa 1 — Transmisión DLNA en vivo (Samsung MediaRenderer sin root)
            item {
                DlnaTestCard(
                    dlnaState = dlnaState,
                    mirrorState = mirrorState,
                    selectedContainer = selectedStreamContainer,
                    renderers = dlnaRenderers,
                    hasLocalNetworkPermission = hasLocalNetworkPermission,
                    onSelectContainer = { viewModel.selectStreamContainer(it) },
                    onDiscover = { viewModel.discoverDlnaRenderers() },
                    onStartLiveMirror = { renderer ->
                        viewModel.prepareLiveScreenMirror(renderer)
                        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                        screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
                    },
                    onStopLiveMirror = { viewModel.stopLiveScreenMirror() },
                    onSendTestImage = { viewModel.sendTestImageToTv(it) },
                    onStopPlayback = { viewModel.stopDlnaPlayback(it) }
                )
            }

            // 2. Controles de prueba
            item {
                ControlsCard(
                    allPermissionsGranted = allPermissionsGranted,
                    isRtspRunning = isRtspRunning,
                    isDiscovering = isDiscovering,
                    selectedMode = selectedGroupOwnerMode,
                    onSelectMode = { viewModel.selectGroupOwnerMode(it) },
                    onToggleRtsp = { viewModel.toggleRtspServer() },
                    onStartDiscovery = { viewModel.startDiscovery() },
                    onStopDiscovery = { viewModel.stopDiscovery() }
                )
            }

            // 2b. Estado de la conexión Wi-Fi Direct solicitada
            item {
                ConnectionStatusCard(
                    status = connectStatus,
                    onCancel = { viewModel.cancelPendingConnection() }
                )
            }

            // 3. Conexión Wi-Fi Direct activa (si existe)
            if (connection.isConnected) {
                item {
                    ActiveConnectionCard(
                        connection = connection,
                        onProbeGroupOwner = { viewModel.probeGroupOwnerPort() },
                        onDisconnect = { viewModel.disconnectP2p() }
                    )
                }
            }

            // 4. Resultado M3 Miracast (si el Samsung respondió)
            if (m3Capabilities != null) {
                item {
                    M3CapabilitiesCard(capabilities = m3Capabilities!!)
                }
            }

            // 5. Dispositivos Wi-Fi Direct encontrados
            item {
                Text(
                    text = "Dispositivos Wi-Fi Direct detectados (${peers.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }

            if (peers.isEmpty()) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant
                        )
                    ) {
                        Text(
                            text = "Todavía no hay dispositivos detectados.\n" +
                                    "1) En tu Samsung J4300 abre: Menú → Red → Screen Mirroring.\n" +
                                    "2) Pulsa \"Buscar televisores\" arriba.",
                            modifier = Modifier.padding(14.dp),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            } else {
                items(peers, key = { it.deviceAddress }) { peer ->
                    PeerCard(
                        peer = peer,
                        connectEnabled = allPermissionsGranted &&
                                !connectStatus.phase.isBusy && !connection.isConnected,
                        onConnect = { viewModel.connectToPeer(peer) }
                    )
                }
            }

            // 6. Encabezado del registro en vivo
            item {
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Registro en vivo (${logs.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(
                            onClick = {
                                val report = viewModel.buildExportReport()
                                copyToClipboard(context, report)
                                Toast.makeText(
                                    context,
                                    "Reporte copiado al portapapeles",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        ) {
                            Text("Copiar reporte")
                        }
                        TextButton(onClick = { viewModel.clearLogs() }) {
                            Text("Limpiar")
                        }
                    }
                }
            }

            // 7. Entradas de log (más recientes primero)
            if (logs.isEmpty()) {
                item {
                    Text(
                        text = "(Sin registros todavía)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                items(logs.asReversed(), key = { it.id }) { entry ->
                    LogEntryRow(entry = entry)
                }
            }
        }
    }
}

@Composable
private fun SystemStatusCard(
    deviceBanner: String,
    isP2pSupported: Boolean,
    isP2pEnabled: Boolean,
    thisDeviceSummary: String,
    hasNearbyPermission: Boolean,
    requiresLocalNetworkPermission: Boolean,
    hasLocalNetworkPermission: Boolean,
    rtspState: RtspProbeState,
    rtspRemote: String?,
    onRequestPermissions: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "Estado del diagnóstico",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            Text(text = deviceBanner, style = MaterialTheme.typography.bodySmall)
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            StatusLine(
                label = "Wi-Fi Direct:",
                value = when {
                    !isP2pSupported -> "No soportado"
                    isP2pEnabled -> "Activo"
                    else -> "Desactivado (activa Wi-Fi)"
                },
                isPositive = isP2pSupported && isP2pEnabled
            )
            StatusLine(
                label = "Permiso Wi-Fi cercano:",
                value = if (hasNearbyPermission) "Concedido" else "Pendiente",
                isPositive = hasNearbyPermission
            )
            if (requiresLocalNetworkPermission) {
                StatusLine(
                    label = "Permiso red local (API 37):",
                    value = if (hasLocalNetworkPermission) "Concedido" else "Pendiente",
                    isPositive = hasLocalNetworkPermission
                )
            }
            StatusLine(
                label = "Servidor RTSP (TCP 7236):",
                value = if (rtspRemote != null) "${rtspState.label} ($rtspRemote)" else rtspState.label,
                isPositive = rtspState == RtspProbeState.LISTENING ||
                        rtspState == RtspProbeState.CLIENT_CONNECTED ||
                        rtspState == RtspProbeState.M1_M2_OK ||
                        rtspState == RtspProbeState.M3_SUCCESS
            )

            Text(
                text = "Este Pixel P2P: $thisDeviceSummary",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (!hasNearbyPermission || !hasLocalNetworkPermission) {
                Spacer(modifier = Modifier.height(4.dp))
                Button(
                    onClick = onRequestPermissions,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Conceder permisos necesarios")
                }
            }
        }
    }
}

@Composable
private fun ControlsCard(
    allPermissionsGranted: Boolean,
    isRtspRunning: Boolean,
    isDiscovering: Boolean,
    selectedMode: GroupOwnerMode,
    onSelectMode: (GroupOwnerMode) -> Unit,
    onToggleRtsp: () -> Unit,
    onStartDiscovery: () -> Unit,
    onStopDiscovery: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Controles de prueba Go/No-Go",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )

            Text(
                text = "Negociación de Group Owner (rol en Wi-Fi Direct):",
                style = MaterialTheme.typography.bodySmall
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                GroupOwnerMode.entries.forEach { mode ->
                    val shortTitle = when (mode) {
                        GroupOwnerMode.AUTO -> "Automático"
                        GroupOwnerMode.PREFER_PHONE -> "Pixel GO (15)"
                        GroupOwnerMode.PREFER_TV -> "TV GO (0)"
                    }
                    FilterChip(
                        selected = selectedMode == mode,
                        onClick = { onSelectMode(mode) },
                        label = { Text(shortTitle) }
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = onToggleRtsp,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (isRtspRunning) "Detener TCP 7236" else "1. Abrir TCP 7236")
                }

                Button(
                    onClick = { if (isDiscovering) onStopDiscovery() else onStartDiscovery() },
                    enabled = allPermissionsGranted,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (isDiscovering) "Detener búsqueda" else "2. Buscar TVs")
                }
            }
        }
    }
}

@Composable
private fun WebMirrorCard(
    mirrorState: MirrorUiState,
    selectedQuality: WebQualityPreset,
    hasAudioPermission: Boolean,
    hasLocalNetworkPermission: Boolean,
    onSelectQuality: (WebQualityPreset) -> Unit,
    onRequestAudioPermission: () -> Unit,
    onStartWebMirror: () -> Unit,
    onStopWebMirror: () -> Unit,
    onCopyUrl: (String) -> Unit
) {
    val isAnyMirrorActive = mirrorState.phase == MirrorPhase.STARTING || mirrorState.phase == MirrorPhase.STREAMING
    val isWebActive = isAnyMirrorActive && mirrorState.isWebMode

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (isWebActive) Color(0xFF1B5E20) else MaterialTheme.colorScheme.tertiaryContainer
        )
    ) {
        val textColor = if (isWebActive) Color.White else MaterialTheme.colorScheme.onTertiaryContainer
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Modo Web Ultra-Rápido (< 1 s · HD + Audio TV)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = textColor
            )
            Text(
                text = if (isWebActive) {
                    mirrorState.detail ?: "Servidor Web HD + Audio activo."
                } else {
                    "Abre la URL en el Navegador Web de tu Samsung UN32J4300DG y pulsa Audio WAV o AAC en el TV."
                },
                style = MaterialTheme.typography.bodySmall,
                color = textColor
            )

            if (!isWebActive) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    WebQualityPreset.entries.forEach { preset ->
                        FilterChip(
                            selected = selectedQuality == preset,
                            onClick = { onSelectQuality(preset) },
                            enabled = !isAnyMirrorActive,
                            label = { Text(preset.label) }
                        )
                    }
                }

                if (!hasAudioPermission) {
                    FilledTonalButton(
                        onClick = onRequestAudioPermission,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("1. Permitir audio interno hacia el TV")
                    }
                } else {
                    Text(
                        text = "Audio interno hacia el TV: CONCEDIDO",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF2E7D32)
                    )
                }
            }

            if (isWebActive && !mirrorState.streamUrl.isNullOrBlank()) {
                val url = mirrorState.streamUrl
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Color.Black.copy(alpha = 0.35f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = url,
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold
                            ),
                            color = Color(0xFF86EFAC)
                        )
                        Text(
                            text = "Si el navegador del TV no actualiza la imagen, abre: $url/fast",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.85f)
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { onCopyUrl(url) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Copiar URL", color = Color.White)
                    }
                    OutlinedButton(
                        onClick = onStopWebMirror,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Detener Web", color = Color.White)
                    }
                }
            } else {
                Button(
                    onClick = onStartWebMirror,
                    enabled = hasLocalNetworkPermission && !isAnyMirrorActive,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Iniciar Modo Web (< 0.5 s)")
                }
            }
        }
    }
}

@Composable
private fun DlnaTestCard(
    dlnaState: DlnaUiState,
    mirrorState: MirrorUiState,
    selectedContainer: StreamContainer,
    renderers: List<DlnaRenderer>,
    hasLocalNetworkPermission: Boolean,
    onSelectContainer: (StreamContainer) -> Unit,
    onDiscover: () -> Unit,
    onStartLiveMirror: (DlnaRenderer) -> Unit,
    onStopLiveMirror: () -> Unit,
    onSendTestImage: (DlnaRenderer) -> Unit,
    onStopPlayback: (DlnaRenderer) -> Unit
) {
    val isBusy = dlnaState.phase == DlnaCastPhase.DISCOVERING || dlnaState.phase == DlnaCastPhase.SENDING
    val isMirrorActive = mirrorState.phase == MirrorPhase.STARTING || mirrorState.phase == MirrorPhase.STREAMING

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
        )
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Etapa 1 — Transmisión DLNA (Samsung MediaRenderer)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )

            Text(
                text = "Contenedor de video en vivo (prueba FLV o MKV para menor lag):",
                style = MaterialTheme.typography.bodySmall
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                StreamContainer.entries.forEach { container ->
                    FilterChip(
                        selected = selectedContainer == container,
                        onClick = { onSelectContainer(container) },
                        enabled = !isMirrorActive,
                        label = { Text(container.shortLabel) }
                    )
                }
            }

            // Estado de transmisión en vivo (1B)
            if (mirrorState.phase != MirrorPhase.IDLE || mirrorState.detail != null) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = when (mirrorState.phase) {
                        MirrorPhase.STREAMING -> Color(0xFF1B5E20)
                        MirrorPhase.ERROR -> MaterialTheme.colorScheme.errorContainer
                        else -> MaterialTheme.colorScheme.secondaryContainer
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    val textColor = when (mirrorState.phase) {
                        MirrorPhase.STREAMING -> Color.White
                        MirrorPhase.ERROR -> MaterialTheme.colorScheme.onErrorContainer
                        else -> MaterialTheme.colorScheme.onSecondaryContainer
                    }
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "${mirrorState.phase.label}${mirrorState.targetTvName?.let { " -> $it" } ?: ""}",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Bold,
                            color = textColor
                        )
                        mirrorState.detail?.let { detail ->
                            Text(
                                text = detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = textColor
                            )
                        }
                        if (isMirrorActive) {
                            OutlinedButton(
                                onClick = onStopLiveMirror,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Detener transmisión en vivo", color = textColor)
                            }
                        }
                    }
                }
            }

            Text(
                text = dlnaState.phase.label,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = when (dlnaState.phase) {
                    DlnaCastPhase.PLAYING -> Color(0xFF2E7D32)
                    DlnaCastPhase.ERROR -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurface
                }
            )
            dlnaState.detail?.let { detail ->
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Button(
                onClick = onDiscover,
                enabled = hasLocalNetworkPermission && !isBusy,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    if (dlnaState.phase == DlnaCastPhase.DISCOVERING) {
                        "Buscando TVs DLNA..."
                    } else {
                        "Buscar TVs DLNA (Wi-Fi / Wi-Fi Direct)"
                    }
                )
            }

            if (renderers.isNotEmpty()) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))
                renderers.forEach { renderer ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "${renderer.friendlyName} (${renderer.modelName})",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "${renderer.host}:${renderer.port} · ${renderer.discoverySource}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(
                                onClick = { onStartLiveMirror(renderer) },
                                enabled = !isBusy && !isMirrorActive,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Transmitir pantalla EN VIVO (720p)")
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                FilledTonalButton(
                                    onClick = { onSendTestImage(renderer) },
                                    enabled = !isBusy && !isMirrorActive,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Enviar imagen")
                                }
                                OutlinedButton(
                                    onClick = { onStopPlayback(renderer) },
                                    enabled = !isBusy,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Detener TV")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectionStatusCard(
    status: P2pConnectStatus,
    onCancel: () -> Unit
) {
    val (containerColor, contentColor) = when (status.phase) {
        P2pConnectPhase.CONNECTED -> Color(0xFF1B5E20) to Color.White
        P2pConnectPhase.FAILED -> MaterialTheme.colorScheme.errorContainer to
                MaterialTheme.colorScheme.onErrorContainer
        P2pConnectPhase.IDLE -> MaterialTheme.colorScheme.surfaceVariant to
                MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.tertiaryContainer to
                MaterialTheme.colorScheme.onTertiaryContainer
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = containerColor)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "Conexión Wi-Fi Direct: ${status.phase.name}",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = contentColor
            )
            Text(
                text = status.phase.label,
                style = MaterialTheme.typography.bodySmall,
                color = contentColor
            )
            if (status.targetName != null) {
                Text(
                    text = "Destino: ${status.targetName} [${status.targetAddress ?: "-"}]" +
                            if (status.maxAttempts > 0) " · Intento ${status.attempt}/${status.maxAttempts}" else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor
                )
            }
            status.detail?.let { detail ->
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor
                )
            }
            if (status.phase.isBusy && status.phase != P2pConnectPhase.CANCELLING) {
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Cancelar conexión pendiente", color = contentColor)
                }
            }
        }
    }
}

@Composable
private fun ActiveConnectionCard(
    connection: P2pConnectionSnapshot,
    onProbeGroupOwner: () -> Unit,
    onDisconnect: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer
        )
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "Grupo Wi-Fi Direct ACTIVO",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "Rol del Pixel: ${if (connection.isGroupOwner) "Group Owner (Servidor)" else "Cliente"}",
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = "IP Group Owner: ${connection.groupOwnerAddress ?: "desconocida"}",
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = "IPs locales P2P: ${connection.localP2pAddresses.ifEmpty { listOf("ninguna") }.joinToString(", ")}",
                style = MaterialTheme.typography.bodySmall
            )
            connection.networkName?.let { ssid ->
                Text(
                    text = "Red P2P: $ssid | Interfaz: ${connection.interfaceName ?: "-"} | Clientes: ${connection.clientCount}",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onProbeGroupOwner,
                    enabled = !connection.groupOwnerAddress.isNullOrBlank(),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Probar TCP a GO")
                }
                OutlinedButton(
                    onClick = onDisconnect,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Desconectar P2P")
                }
            }
        }
    }
}

@Composable
private fun M3CapabilitiesCard(capabilities: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = Color(0xFF1B5E20)
        )
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "Capacidades WFD (respuesta M3) recibidas del TV — aún sin video:",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = Color.White
            )
            Text(
                text = capabilities,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    color = Color.White
                )
            )
        }
    }
}

@Composable
private fun PeerCard(
    peer: DiscoveredPeer,
    connectEnabled: Boolean,
    onConnect: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = peer.deviceName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "${peer.deviceAddress} · ${peer.statusLabel}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Button(onClick = onConnect, enabled = connectEnabled) {
                    Text("Conectar")
                }
            }

            if (peer.wfdDetails != null) {
                val wfd = peer.wfdDetails
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer
                ) {
                    Text(
                        text = "MIRACAST / WFD DETECTADO: ${wfd.deviceTypeLabel}\n" +
                                "Puerto RTSP: ${wfd.controlPort} · Max: ${wfd.maxThroughputMbps} Mbps · " +
                                "Sesión libre: ${if (wfd.isSessionAvailable) "Sí" else "No"} · " +
                                "HDCP: ${if (wfd.isContentProtectionSupported) "Soportado" else "No"}",
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(8.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer
                    )
                }
            } else {
                Text(
                    text = "Sin información WFD/Miracast anunciada (tipo P2P: ${peer.primaryDeviceType})",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun StatusLine(
    label: String,
    value: String,
    isPositive: Boolean
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Bold,
            color = if (isPositive) Color(0xFF2E7D32) else MaterialTheme.colorScheme.error
        )
    }
}

@Composable
private fun LogEntryRow(entry: DiagnosticLogEntry) {
    val accentColor = when (entry.level) {
        LogLevel.SUCCESS -> Color(0xFF2E7D32)
        LogLevel.WARNING -> Color(0xFFEF6C00)
        LogLevel.ERROR -> Color(0xFFC62828)
        LogLevel.INFO -> MaterialTheme.colorScheme.onSurface
    }
    Text(
        text = entry.toFormattedLine(),
        modifier = Modifier
            .fillMaxWidth()
            .background(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                shape = RoundedCornerShape(6.dp)
            )
            .padding(horizontal = 8.dp, vertical = 6.dp),
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        color = accentColor
    )
}

private fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    clipboard?.setPrimaryClip(ClipData.newPlainText("Reporte Pixel Screen Share", text))
}