package com.pixelscreenshare.app.streaming

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.pixelscreenshare.app.MainActivity
import com.pixelscreenshare.app.R
import com.pixelscreenshare.app.diagnostic.DiagnosticLogger
import com.pixelscreenshare.app.dlna.DlnaAvTransportClient
import com.pixelscreenshare.app.dlna.DlnaRenderer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Servicio en primer plano (foregroundServiceType="mediaProjection", obligatorio en Android 14–17)
 * que coordina:
 * 1) Captura de pantalla (MediaProjection -> MediaCodec H.264 -> MPEG-TS).
 * 2) Servidor HTTP local de streaming continuo (/live.ts).
 * 3) Envío de órdenes UPnP AVTransport (SetAVTransportURI + Play / Stop) al televisor Samsung.
 */
class ScreenMirrorForegroundService : Service() {

    companion object {
        private const val TAG = "MirrorService"
        private const val CHANNEL_ID = "pixel_screen_share_mirror"
        private const val NOTIFICATION_ID = 7236

        private const val ACTION_START = "com.pixelscreenshare.app.action.START_MIRROR"
        private const val ACTION_START_WEB = "com.pixelscreenshare.app.action.START_WEB_MIRROR"
        private const val ACTION_STOP = "com.pixelscreenshare.app.action.STOP_MIRROR"

        private const val EXTRA_RESULT_CODE = "extra_result_code"
        private const val EXTRA_RESULT_DATA = "extra_result_data"
        private const val EXTRA_TV_NAME = "extra_tv_name"
        private const val EXTRA_TV_MODEL = "extra_tv_model"
        private const val EXTRA_TV_HOST = "extra_tv_host"
        private const val EXTRA_TV_PORT = "extra_tv_port"
        private const val EXTRA_TV_LOCATION = "extra_tv_location"
        private const val EXTRA_TV_CONTROL_URL = "extra_tv_control_url"
        private const val EXTRA_TV_UDN = "extra_tv_udn"
        private const val EXTRA_CONTAINER = "extra_container"
        private const val EXTRA_WEB_QUALITY = "extra_web_quality"

        fun startMirroring(
            context: Context,
            resultCode: Int,
            resultData: Intent,
            renderer: DlnaRenderer,
            container: StreamContainer
        ) {
            val intent = Intent(context, ScreenMirrorForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
                putExtra(EXTRA_TV_NAME, renderer.friendlyName)
                putExtra(EXTRA_TV_MODEL, renderer.modelName)
                putExtra(EXTRA_TV_HOST, renderer.host)
                putExtra(EXTRA_TV_PORT, renderer.port)
                putExtra(EXTRA_TV_LOCATION, renderer.locationUrl)
                putExtra(EXTRA_TV_CONTROL_URL, renderer.avTransportControlUrl)
                putExtra(EXTRA_TV_UDN, renderer.udn)
                putExtra(EXTRA_CONTAINER, container.name)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun startWebMirroring(
            context: Context,
            resultCode: Int,
            resultData: Intent,
            qualityPreset: WebQualityPreset = WebQualityPreset.HD_720P
        ) {
            val intent = Intent(context, ScreenMirrorForegroundService::class.java).apply {
                action = ACTION_START_WEB
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
                putExtra(EXTRA_WEB_QUALITY, qualityPreset.name)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopMirroring(context: Context) {
            val intent = Intent(context, ScreenMirrorForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var encoder: ScreenCaptureEncoder? = null
    private var dlnaAudioCapturer: LiveAudioCapturer? = null
    private var httpServer: LiveStreamHttpServer? = null
    private var webCapturer: MjpegScreenCapturer? = null
    private var webAudioCapturer: LiveAudioCapturer? = null
    private var webServer: MjpegWebServer? = null
    private var activeRenderer: DlnaRenderer? = null

    private fun logger(): DiagnosticLogger =
        ScreenMirrorStateHolder.sharedLogger ?: DiagnosticLogger()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                logger().info(TAG, "Deteniendo transmisión en vivo por solicitud del usuario...")
                stopSession(notifyTvStop = true, finalDetail = "Transmisión detenida por el usuario")
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, -1)
                val resultData = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
                val renderer = extractRenderer(intent)
                val container = intent.getStringExtra(EXTRA_CONTAINER)?.let { name ->
                    StreamContainer.entries.firstOrNull { it.name == name }
                } ?: StreamContainer.MPEG_TS

                if (resultData == null || renderer == null) {
                    logger().error(TAG, "Faltan datos de MediaProjection o del televisor DLNA.")
                    ScreenMirrorStateHolder.updateState(
                        MirrorUiState(
                            phase = MirrorPhase.ERROR,
                            detail = "Faltan datos para iniciar la captura de pantalla."
                        )
                    )
                    stopSelf()
                    return START_NOT_STICKY
                }

                // 1) Promover a Foreground Service ANTES de invocar getMediaProjection() (Android 14–17)
                createNotificationChannel()
                val notification = buildNotification(renderer.friendlyName)
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )

                startMirrorSession(resultCode, resultData, renderer, container)
            }

            ACTION_START_WEB -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, -1)
                val resultData = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
                val qualityPreset = intent.getStringExtra(EXTRA_WEB_QUALITY)?.let { name ->
                    WebQualityPreset.entries.firstOrNull { it.name == name }
                } ?: WebQualityPreset.HD_720P
                if (resultData == null) {
                    logger().error(TAG, "Faltan datos de MediaProjection para Modo Web.")
                    ScreenMirrorStateHolder.updateState(
                        MirrorUiState(
                            phase = MirrorPhase.ERROR,
                            isWebMode = true,
                            detail = "Faltan datos para iniciar la captura Web."
                        )
                    )
                    stopSelf()
                    return START_NOT_STICKY
                }

                createNotificationChannel()
                val notification = buildNotification("Navegador del TV (${qualityPreset.label})")
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )

                startWebMirrorSession(resultCode, resultData, qualityPreset)
            }
        }
        return START_NOT_STICKY
    }

    private fun startMirrorSession(
        resultCode: Int,
        resultData: Intent,
        renderer: DlnaRenderer,
        container: StreamContainer
    ) {
        stopInternalResourcesOnly()
        activeRenderer = renderer
        val log = logger()

        ScreenMirrorStateHolder.updateState(
            MirrorUiState(
                phase = MirrorPhase.STARTING,
                targetTvName = renderer.friendlyName,
                detail = "Preparando codificador H.264 y servidor ${container.shortLabel}..."
            )
        )

        try {
            val localIp = resolveLocalIpForTarget(renderer.host)
            if (localIp.isNullOrBlank()) {
                failSession("No se encontró una IP local en el Pixel con ruta hacia ${renderer.host}.")
                return
            }

            val server = LiveStreamHttpServer(
                container = container,
                logger = log,
                provideHeaderBytes = { encoder?.buildStreamHeader() ?: ByteArray(0) },
                onClientConnected = { remote ->
                    ScreenMirrorStateHolder.updateDetail(
                        detail = "TV recibiendo ${container.shortLabel} en vivo ($remote)",
                        connectedTvRemote = remote
                    )
                },
                onRequestKeyframe = {
                    encoder?.requestKeyFrame()
                }
            )
            val port = server.start()
            if (port == null) {
                server.release()
                failSession("No se pudo abrir el servidor HTTP de video en vivo.")
                return
            }
            httpServer = server

            val projectionManager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mediaProjection = projectionManager.getMediaProjection(resultCode, resultData)
            if (mediaProjection == null) {
                failSession("Android devolvió MediaProjection=null.")
                return
            }

            val densityDpi = resources.displayMetrics.densityDpi
            val captureEncoder = ScreenCaptureEncoder(
                mediaProjection = mediaProjection,
                densityDpi = densityDpi,
                container = container,
                logger = log,
                onTsChunk = { tsBytes, isKeyFrame ->
                    httpServer?.publishTsData(tsBytes, isKeyFrame)
                },
                onStoppedUnexpectedly = { reason ->
                    stopSession(notifyTvStop = true, finalDetail = reason)
                }
            )
            captureEncoder.start()
            encoder = captureEncoder

            val audioCapturer = LiveAudioCapturer(
                context = applicationContext,
                mediaProjection = mediaProjection,
                logger = log,
                onPcmChunk = { /* En DLNA usamos el stream AAC ADTS multiplexado */ },
                onAacAdtsFrame = { adts -> encoder?.enqueueAudioAacAdts(adts) }
            )
            val audioStarted = audioCapturer.start()
            if (audioStarted) {
                dlnaAudioCapturer = audioCapturer
            }
            val audioLabel = if (audioStarted) " + Audio real sincronizado" else " (sin permiso de audio)"

            val streamUrl = "http://$localIp:$port/live_${System.currentTimeMillis()}.${container.extension}"
            ScreenMirrorStateHolder.updateState(
                MirrorUiState(
                    phase = MirrorPhase.STARTING,
                    targetTvName = renderer.friendlyName,
                    streamUrl = streamUrl,
                    detail = "Enviando ${container.shortLabel}$audioLabel a '${renderer.friendlyName}'..."
                )
            )

            // Enviar SetAVTransportURI + Play al Samsung TV en segundo plano
            serviceScope.launch {
                // Breve pausa para que MediaCodec emita SPS/PPS y el primer keyframe
                delay(250)
                val client = DlnaAvTransportClient(log)
                val setUri = client.setAvTransportUri(
                    renderer = renderer,
                    mediaUrl = streamUrl,
                    title = "Pixel Screen Share (${container.shortLabel})",
                    mimeType = container.mimeType,
                    dlnaProfile = container.dlnaProfile,
                    upnpClass = "object.item.videoItem.videoBroadcast"
                )
                if (!setUri.isSuccess) {
                    failSession("SetAVTransportURI de video falló (HTTP ${setUri.httpCode}).")
                    return@launch
                }

                val play = client.play(renderer)
                if (!play.isSuccess) {
                    failSession("Play de video falló (HTTP ${play.httpCode}).")
                    return@launch
                }

                ScreenMirrorStateHolder.updateState(
                    MirrorUiState(
                        phase = MirrorPhase.STREAMING,
                        targetTvName = renderer.friendlyName,
                        streamUrl = streamUrl,
                        connectedTvRemote = ScreenMirrorStateHolder.state.value.connectedTvRemote,
                        detail = ScreenMirrorStateHolder.state.value.connectedTvRemote?.let {
                            "TV recibiendo video MPEG-TS en vivo ($it)"
                        } ?: "Orden Play aceptada. Esperando que el TV abra el stream MPEG-TS..."
                    )
                )
            }
        } catch (e: Exception) {
            failSession("Error iniciando transmisión: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun failSession(message: String) {
        logger().error(TAG, message)
        stopInternalResourcesOnly()
        ScreenMirrorStateHolder.updateState(
            MirrorUiState(
                phase = MirrorPhase.ERROR,
                targetTvName = activeRenderer?.friendlyName,
                detail = message
            )
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopSession(notifyTvStop: Boolean, finalDetail: String) {
        val rendererToStop = activeRenderer
        activeRenderer = null
        stopInternalResourcesOnly()
        ScreenMirrorStateHolder.resetToIdle(finalDetail)

        if (notifyTvStop && rendererToStop != null) {
            val log = logger()
            serviceScope.launch {
                try {
                    DlnaAvTransportClient(log).stop(rendererToStop)
                } finally {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun startWebMirrorSession(
        resultCode: Int,
        resultData: Intent,
        qualityPreset: WebQualityPreset
    ) {
        stopInternalResourcesOnly()
        activeRenderer = null
        val log = logger()

        ScreenMirrorStateHolder.updateState(
            MirrorUiState(
                phase = MirrorPhase.STARTING,
                isWebMode = true,
                targetTvName = "Navegador del TV",
                detail = "Iniciando servidor Web ${qualityPreset.label} + audio interno..."
            )
        )

        try {
            val server = MjpegWebServer(
                logger = log,
                onViewerCountChanged = { count, remote ->
                    val statusText = if (count > 0) {
                        "Navegador conectado (${remote ?: "TV"}) · visores activos: $count"
                    } else {
                        "Esperando que abras la dirección en el navegador de tu TV..."
                    }
                    ScreenMirrorStateHolder.updateDetail(
                        detail = statusText,
                        connectedTvRemote = remote
                    )
                }
            )
            val port = server.start()
            if (port == null) {
                server.release()
                failSession("No se pudo abrir el servidor Web MJPEG en el Pixel.")
                return
            }
            webServer = server

            val projectionManager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mediaProjection = projectionManager.getMediaProjection(resultCode, resultData)
            if (mediaProjection == null) {
                failSession("Android devolvió MediaProjection=null en Modo Web.")
                return
            }

            val capturer = MjpegScreenCapturer(
                mediaProjection = mediaProjection,
                densityDpi = resources.displayMetrics.densityDpi,
                qualityPreset = qualityPreset,
                logger = log,
                onJpegFrame = { jpegBytes ->
                    webServer?.publishJpegFrame(jpegBytes)
                },
                onStoppedUnexpectedly = { reason ->
                    stopSession(notifyTvStop = false, finalDetail = reason)
                }
            )
            capturer.start()
            webCapturer = capturer

            val audioCapturer = LiveAudioCapturer(
                context = applicationContext,
                mediaProjection = mediaProjection,
                logger = log,
                onPcmChunk = { pcm -> webServer?.publishAudioPcm(pcm) },
                onAacAdtsFrame = { adts -> webServer?.publishAudioAac(adts) }
            )
            val audioStarted = audioCapturer.start()
            if (audioStarted) {
                webAudioCapturer = audioCapturer
            }

            val urls = server.findLocalUrls(port)
            val primaryUrl = urls.firstOrNull() ?: "http://<IP-del-Pixel>:$port"
            val audioSuffix = if (audioStarted) " · Audio interno ACTIVO" else " · Sin permiso de audio"
            log.success(TAG, "Modo Web ${qualityPreset.label} listo$audioSuffix. Abre en el TV: $primaryUrl")

            ScreenMirrorStateHolder.updateState(
                MirrorUiState(
                    phase = MirrorPhase.STREAMING,
                    isWebMode = true,
                    targetTvName = "Navegador del TV",
                    streamUrl = primaryUrl,
                    webUrls = urls,
                    detail = "Abre $primaryUrl en tu Samsung UN32J4300DG$audioSuffix"
                )
            )
        } catch (e: Exception) {
            failSession("Error iniciando Modo Web: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun stopInternalResourcesOnly() {
        dlnaAudioCapturer?.stop()
        dlnaAudioCapturer = null
        encoder?.stop()
        encoder = null
        httpServer?.release()
        httpServer = null
        webAudioCapturer?.stop()
        webAudioCapturer = null
        webCapturer?.stop()
        webCapturer = null
        webServer?.release()
        webServer = null
    }

    private fun extractRenderer(intent: Intent): DlnaRenderer? {
        val host = intent.getStringExtra(EXTRA_TV_HOST) ?: return null
        val controlUrl = intent.getStringExtra(EXTRA_TV_CONTROL_URL) ?: return null
        return DlnaRenderer(
            friendlyName = intent.getStringExtra(EXTRA_TV_NAME).orEmpty().ifBlank { host },
            modelName = intent.getStringExtra(EXTRA_TV_MODEL).orEmpty().ifBlank { "DLNA TV" },
            host = host,
            port = intent.getIntExtra(EXTRA_TV_PORT, 7676),
            locationUrl = intent.getStringExtra(EXTRA_TV_LOCATION).orEmpty(),
            avTransportControlUrl = controlUrl,
            udn = intent.getStringExtra(EXTRA_TV_UDN).orEmpty(),
            discoverySource = "DLNA"
        )
    }

    private fun resolveLocalIpForTarget(targetHost: String): String? {
        try {
            DatagramSocket().use { probe ->
                probe.connect(InetAddress.getByName(targetHost), 7676)
                val local = probe.localAddress
                if (local is Inet4Address && !local.isLoopbackAddress && !local.isAnyLocalAddress) {
                    return local.hostAddress
                }
            }
        } catch (_: Exception) {
        }

        val targetPrefix = targetHost.substringBeforeLast('.', "")
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (interfaces.hasMoreElements()) {
                val netIf = interfaces.nextElement()
                if (!netIf.isUp || netIf.isLoopback) continue
                val addrs = netIf.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    val ip = (addr as? Inet4Address)?.hostAddress ?: continue
                    if (targetPrefix.isNotBlank() && ip.startsWith("$targetPrefix.")) {
                        return ip
                    }
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Transmisión de pantalla",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Notificación activa mientras se transmite la pantalla del Pixel al televisor."
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(tvName: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, ScreenMirrorForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Transmitiendo pantalla a $tvName")
            .setContentText("H.264 720p en vivo vía DLNA (MPEG-TS)")
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(0, "Detener", stopPending)
            .build()
    }

    override fun onDestroy() {
        stopInternalResourcesOnly()
        serviceScope.cancel()
        super.onDestroy()
    }
}
