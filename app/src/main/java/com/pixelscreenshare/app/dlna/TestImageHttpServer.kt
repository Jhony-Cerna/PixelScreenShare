package com.pixelscreenshare.app.dlna

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import com.pixelscreenshare.app.diagnostic.DiagnosticLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Servidor HTTP mínimo para Etapa 1A:
 * genera una imagen de prueba 1280x720 (JPEG) y la sirve al televisor Samsung
 * respondiendo correctamente a HEAD y GET con cabeceras DLNA.
 */
class TestImageHttpServer(
    private val logger: DiagnosticLogger,
    private val onTvFetchedImage: (String) -> Unit
) {
    companion object {
        private const val TAG = "DLNA-HTTP"
        const val DEFAULT_PORT = 8090
        const val JPEG_DLNA_PROFILE =
            "DLNA.ORG_PN=JPEG_LRG;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=00D00000000000000000000000000000"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverJob: Job? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var boundPort: Int = 0

    @Volatile
    private var currentImageBytes: ByteArray = ByteArray(0)

    /**
     * Garantiza que el servidor HTTP esté activo y genera una imagen de prueba actualizada.
     * Devuelve el puerto en escucha, o null si falló al abrir el socket.
     */
    fun ensureStartedAndRefreshImage(targetHost: String): Int? {
        val localIp = resolveLocalIpForTarget(targetHost) ?: "desconocida"
        currentImageBytes = generateTestCardJpeg(localIp, targetHost)

        val existing = serverSocket
        if (existing != null && !existing.isClosed && boundPort > 0) {
            return boundPort
        }

        stop()

        val socket = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(DEFAULT_PORT))
            }
        } catch (_: Exception) {
            try {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(0))
                }
            } catch (e: Exception) {
                logger.error(TAG, "No se pudo abrir servidor HTTP DLNA: ${e.message}")
                return null
            }
        }

        serverSocket = socket
        boundPort = socket.localPort
        logger.success(TAG, "Servidor HTTP DLNA escuchando en 0.0.0.0:$boundPort (${currentImageBytes.size} bytes JPEG listos).")

        serverJob = scope.launch {
            val localSocket = socket
            try {
                while (isActive && !localSocket.isClosed) {
                    val client = try {
                        localSocket.accept()
                    } catch (e: SocketException) {
                        if (localSocket.isClosed) break
                        throw e
                    }
                    launch { handleClient(client) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error(TAG, "Error en servidor HTTP DLNA: ${e.message}")
            } finally {
                closeQuietly(localSocket)
                if (serverSocket === localSocket) {
                    serverSocket = null
                    boundPort = 0
                }
            }
        }

        return boundPort
    }

    /**
     * Determina qué IP local del Pixel tiene ruta hacia el TV (p2p-wlan0-0 o wlan0).
     */
    fun resolveLocalIpForTarget(targetHost: String): String? {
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

        // Respaldo: buscar interfaz que comparta prefijo /24 con targetHost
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

    fun stop() {
        serverJob?.cancel()
        serverJob = null
        closeQuietly(serverSocket)
        serverSocket = null
        boundPort = 0
    }

    fun release() {
        stop()
        scope.cancel()
    }

    private fun handleClient(client: Socket) {
        val remote = client.remoteSocketAddress?.toString() ?: "desconocido"
        try {
            client.soTimeout = 5000
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            while (true) {
                val header = reader.readLine() ?: break
                if (header.isEmpty()) break
            }

            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0)?.uppercase() ?: "GET"
            val path = parts.getOrNull(1) ?: "/"

            logger.success(TAG, "<<< TV solicitó: $method $path desde $remote")

            val bytes = currentImageBytes
            val headers = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: image/jpeg\r\n")
                append("Content-Length: ${bytes.size}\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("transferMode.dlna.org: Interactive\r\n")
                append("contentFeatures.dlna.org: $JPEG_DLNA_PROFILE\r\n")
                append("Cache-Control: no-cache\r\n")
                append("Connection: close\r\n")
                append("\r\n")
            }

            val output = client.getOutputStream()
            output.write(headers.toByteArray(StandardCharsets.UTF_8))
            if (method != "HEAD") {
                output.write(bytes)
                onTvFetchedImage(remote)
            }
            output.flush()
        } catch (e: Exception) {
            logger.warning(TAG, "Error sirviendo HTTP a $remote: ${e.message}")
        } finally {
            try {
                client.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun generateTestCardJpeg(localIp: String, targetHost: String): ByteArray {
        val width = 1280
        val height = 720
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        // Fondo oscuro elegante
        canvas.drawColor(Color.rgb(18, 24, 38))

        // Barra superior de colores de calibración
        val barColors = intArrayOf(
            Color.rgb(230, 57, 70),
            Color.rgb(244, 162, 97),
            Color.rgb(233, 196, 106),
            Color.rgb(42, 157, 143),
            Color.rgb(69, 123, 157),
            Color.rgb(131, 56, 236)
        )
        val barPaint = Paint()
        val barWidth = width.toFloat() / barColors.size
        barColors.forEachIndexed { idx, color ->
            barPaint.color = color
            canvas.drawRect(idx * barWidth, 0f, (idx + 1) * barWidth, 42f, barPaint)
            canvas.drawRect(idx * barWidth, height - 42f, (idx + 1) * barWidth, height.toFloat(), barPaint)
        }

        // Borde verde de confirmación
        val borderPaint = Paint().apply {
            color = Color.rgb(46, 204, 113)
            style = Paint.Style.STROKE
            strokeWidth = 6f
        }
        canvas.drawRect(36f, 70f, width - 36f, height - 70f, borderPaint)

        // Textos centrados
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 68f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val okPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(46, 204, 113)
            textSize = 46f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val infoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(203, 213, 225)
            textSize = 34f
            textAlign = Paint.Align.CENTER
        }

        val now = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
        canvas.drawText("PIXEL SCREEN SHARE", width / 2f, 230f, titlePaint)
        canvas.drawText("CONEXIÓN DLNA VERIFICADA (ETAPA 1A)", width / 2f, 320f, okPaint)
        canvas.drawText("Emisor: ${Build.MANUFACTURER} ${Build.MODEL} ($localIp)", width / 2f, 430f, infoPaint)
        canvas.drawText("Receptor: Samsung TV ($targetHost:7676)", width / 2f, 490f, infoPaint)
        canvas.drawText("Hora de envío: $now · Resolución 1280×720", width / 2f, 560f, infoPaint)

        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 90, baos)
        bitmap.recycle()
        return baos.toByteArray()
    }

    private fun closeQuietly(socket: ServerSocket?) {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
    }
}
