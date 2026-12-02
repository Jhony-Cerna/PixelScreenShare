package com.pixelscreenshare.app.streaming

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
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Servidor HTTP de streaming continuo MPEG-TS (video/mpeg) para el reproductor DLNA del TV Samsung.
 * - Responde HEAD y GET con cabeceras DLNA de streaming (transferMode=Streaming, AVC_TS_NA_ISO).
 * - Cada cliente conectado espera su primer keyframe (PAT+PMT+SPS/PPS+IDR) para arrancar limpio.
 */
class LiveStreamHttpServer(
    private val container: StreamContainer,
    private val logger: DiagnosticLogger,
    private val provideHeaderBytes: () -> ByteArray,
    private val onClientConnected: (String) -> Unit,
    private val onRequestKeyframe: () -> Unit
) {
    companion object {
        private const val TAG = "DLNA-LIVE"
        const val DEFAULT_PORT = 8091
        private const val GENERIC_LIVE_DLNA_FEATURES =
            "DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=81100000000000000000000000000000"
    }

    private data class TsChunk(
        val data: ByteArray,
        val isKeyFrame: Boolean
    )

    private class ClientSubscriber(val remote: String) {
        val queue = ArrayBlockingQueue<TsChunk>(8)
        @Volatile
        var startedOnKeyFrame = false
        @Volatile
        var closed = false
        @Volatile
        var droppedChunks = 0
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var acceptJob: Job? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var boundPort: Int = 0

    private val subscribers = CopyOnWriteArrayList<ClientSubscriber>()

    fun start(): Int? {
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
                logger.error(TAG, "No se pudo abrir servidor HTTP de video en vivo: ${e.message}")
                return null
            }
        }

        serverSocket = socket
        boundPort = socket.localPort
        logger.success(TAG, "Servidor HTTP MPEG-TS en vivo escuchando en 0.0.0.0:$boundPort")

        acceptJob = scope.launch {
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
                logger.error(TAG, "Error aceptando cliente HTTP MPEG-TS: ${e.message}")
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
     * Publica un paquete de datos MPEG-TS ya multiplexado hacia todos los TVs conectados.
     */
    fun publishTsData(tsBytes: ByteArray, isKeyFrame: Boolean) {
        if (subscribers.isEmpty()) return
        val chunk = TsChunk(tsBytes, isKeyFrame)
        for (sub in subscribers) {
            if (sub.closed) continue
            if (!sub.startedOnKeyFrame) {
                if (!isKeyFrame) continue
                sub.startedOnKeyFrame = true
            }
            if (!sub.queue.offer(chunk)) {
                sub.droppedChunks++
                // Cola llena: descartar paquetes viejos para no acumular latencia
                if (isKeyFrame) {
                    sub.queue.clear()
                    sub.queue.offer(chunk)
                }
            }
        }
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        subscribers.forEach { it.closed = true }
        subscribers.clear()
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
        var subscriber: ClientSubscriber? = null
        try {
            client.tcpNoDelay = true
            client.soTimeout = 5000

            val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }

            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0)?.uppercase() ?: "GET"
            val path = parts.getOrNull(1) ?: "/"

            logger.info(TAG, "<<< TV pidió stream: $method $path desde $remote")

            val contentFeatures = if (container.dlnaProfile == "*") {
                GENERIC_LIVE_DLNA_FEATURES
            } else {
                container.dlnaProfile
            }
            val responseHeaders = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: ${container.mimeType}\r\n")
                append("transferMode.dlna.org: Streaming\r\n")
                append("contentFeatures.dlna.org: $contentFeatures\r\n")
                append("Cache-Control: no-cache, no-store\r\n")
                append("Pragma: no-cache\r\n")
                append("Connection: close\r\n")
                append("\r\n")
            }

            val output = client.getOutputStream()
            output.write(responseHeaders.toByteArray(StandardCharsets.UTF_8))
            output.flush()

            if (method == "HEAD") {
                return
            }

            // GET: enviar cabecera del contenedor (FLV/MKV), registrar suscriptor y pedir keyframe inmediato
            client.soTimeout = 0
            val streamHeader = provideHeaderBytes()
            if (streamHeader.isNotEmpty()) {
                output.write(streamHeader)
                output.flush()
                logger.info(TAG, "Cabecera ${container.shortLabel} enviada (${streamHeader.size} bytes) a $remote")
            }

            val sub = ClientSubscriber(remote)
            subscriber = sub
            subscribers.add(sub)
            onClientConnected(remote)
            onRequestKeyframe()

            logger.success(TAG, "Transmitiendo ${container.shortLabel} (${container.mimeType}) en vivo hacia $remote...")

            var statStartMs = System.currentTimeMillis()
            var statBytes = 0L
            var statChunks = 0

            while (!sub.closed && !client.isClosed && serverSocket?.isClosed == false) {
                val chunk = sub.queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                output.write(chunk.data)
                output.flush()
                statBytes += chunk.data.size
                statChunks++

                val nowMs = System.currentTimeMillis()
                val elapsedMs = nowMs - statStartMs
                if (elapsedMs >= 5_000L) {
                    val kbps = (statBytes * 8L) / elapsedMs
                    val dropped = sub.droppedChunks
                    sub.droppedChunks = 0
                    logger.info(
                        TAG,
                        "TCP->TV ($remote): ~${kbps} kbps (${statBytes / 1024} KB en ${elapsedMs / 1000}s, " +
                                "chunks=$statChunks, descartados=$dropped)"
                    )
                    statStartMs = nowMs
                    statBytes = 0L
                    statChunks = 0
                }
            }
        } catch (e: SocketException) {
            logger.info(TAG, "El TV ($remote) cerró la conexión de stream: ${e.message}")
        } catch (e: Exception) {
            logger.warning(TAG, "Error transmitiendo a $remote: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            subscriber?.let {
                it.closed = true
                subscribers.remove(it)
            }
            try {
                client.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun closeQuietly(socket: ServerSocket?) {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
    }
}
