package com.pixelscreenshare.app.diagnostic

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets

/**
 * Estados posibles del servidor de prueba RTSP/Miracast.
 */
enum class RtspProbeState(val label: String) {
    IDLE("Detenido"),
    LISTENING("Escuchando en TCP 7236 (esperando TV)..."),
    CLIENT_CONNECTED("¡TV conectada! Negociando M1–M3..."),
    M1_M2_OK("M1/M2 OK, consultando capacidades M3..."),
    M3_SUCCESS("¡ÉXITO! TV respondió M1–M3 Miracast"),
    ERROR("Error al abrir servidor RTSP")
}

/**
 * Mensaje RTSP leído del stream TCP.
 */
private data class RtspMessage(
    val startLine: String,
    val headers: Map<String, String>,
    val body: String
)

/**
 * Servidor de diagnóstico Miracast (WFD RTSP) en el puerto TCP 7236.
 * Comprueba si el televisor Samsung inicia la sesión RTSP aunque el Pixel
 * no pueda anunciar el WFD IE en la capa Wi-Fi Direct.
 */
class MiracastRtspProbe(
    private val logger: DiagnosticLogger
) {
    companion object {
        private const val TAG = "RTSP-WFD"
        const val DEFAULT_WFD_PORT = 7236
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverJob: Job? = null
    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var activeClientSocket: Socket? = null

    private val _state = MutableStateFlow(RtspProbeState.IDLE)
    val state: StateFlow<RtspProbeState> = _state.asStateFlow()

    private val _connectedRemote = MutableStateFlow<String?>(null)
    val connectedRemote: StateFlow<String?> = _connectedRemote.asStateFlow()

    private val _m3Capabilities = MutableStateFlow<String?>(null)
    val m3Capabilities: StateFlow<String?> = _m3Capabilities.asStateFlow()

    /**
     * Inicia la escucha en el puerto TCP indicado (por defecto 7236).
     */
    fun startServer(port: Int = DEFAULT_WFD_PORT) {
        stopServer()
        _connectedRemote.value = null
        _m3Capabilities.value = null

        serverJob = scope.launch {
            try {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
                serverSocket = ss
                _state.value = RtspProbeState.LISTENING
                logger.success(
                    TAG,
                    "Servidor RTSP escuchando en 0.0.0.0:$port. Esperando conexión entrante del TV..."
                )

                while (isActive && !ss.isClosed) {
                    val client = try {
                        ss.accept()
                    } catch (e: SocketException) {
                        if (ss.isClosed) break
                        throw e
                    }
                    activeClientSocket = client
                    handleClientConnection(client)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SecurityException) {
                _state.value = RtspProbeState.ERROR
                logger.error(
                    TAG,
                    "SecurityException al abrir TCP $port: ${e.message}. " +
                            "Revisa permisos INTERNET / ACCESS_LOCAL_NETWORK."
                )
            } catch (e: Exception) {
                _state.value = RtspProbeState.ERROR
                logger.error(TAG, "Error en servidor TCP $port: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                closeQuietly(serverSocket)
                serverSocket = null
                if (_state.value == RtspProbeState.LISTENING) {
                    _state.value = RtspProbeState.IDLE
                }
            }
        }
    }

    /**
     * Detiene el servidor RTSP y cierra cualquier conexión abierta.
     */
    fun stopServer() {
        serverJob?.cancel()
        serverJob = null
        closeQuietly(activeClientSocket)
        activeClientSocket = null
        closeQuietly(serverSocket)
        serverSocket = null
        if (_state.value != RtspProbeState.M3_SUCCESS) {
            _state.value = RtspProbeState.IDLE
        } else {
            _state.value = RtspProbeState.IDLE
        }
        logger.info(TAG, "Servidor RTSP detenido.")
    }

    /**
     * Prueba activa: intenta abrir una conexión TCP corta hacia una IP y puerto del TV
     * para comprobar si existe conectividad IP real en el enlace Wi-Fi Direct.
     */
    fun probeRemotePort(host: String, port: Int, timeoutMs: Int = 3000) {
        scope.launch {
            logger.info(TAG, "Probando conectividad TCP hacia $host:$port (timeout ${timeoutMs}ms)...")
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                logger.success(
                    TAG,
                    "Conexión TCP saliente EXITOSA hacia $host:$port (puerto abierto en el TV)."
                )
            } catch (e: SecurityException) {
                logger.error(
                    TAG,
                    "BLOQUEADO por permiso del sistema hacia $host:$port: ${e.message}. " +
                            "Verifica el permiso de red local (Android 17)."
                )
            } catch (e: SocketTimeoutException) {
                logger.warning(
                    TAG,
                    "Timeout hacia $host:$port: sin respuesta en ${timeoutMs}ms (puerto filtrado o IP inalcanzable)."
                )
            } catch (e: Exception) {
                logger.info(
                    TAG,
                    "Respuesta TCP desde $host:$port -> ${e.javaClass.simpleName}: ${e.message}. " +
                            "(Si dice 'Connection refused', SÍ hay conectividad IP con el TV, pero ese puerto está cerrado)."
                )
            } finally {
                closeQuietly(socket)
            }
        }
    }

    /**
     * Libera todos los recursos y cancela las corrutinas del módulo.
     */
    fun release() {
        stopServer()
        scope.cancel()
    }

    private fun handleClientConnection(socket: Socket) {
        val remote = socket.remoteSocketAddress?.toString() ?: "desconocido"
        _connectedRemote.value = remote
        _state.value = RtspProbeState.CLIENT_CONNECTED
        logger.success(TAG, "¡CONEXIÓN ENTRANTE DETECTADA en puerto 7236 desde $remote!")

        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 6000

            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            // Paso 1: Enviar M1 (Source -> Sink)
            sendM1Options(output)

            var m1Confirmed = false
            var m2Handled = false
            var m3Sent = false
            var m3Completed = false

            // Bucle de intercambio M1 -> M2 -> M3
            for (step in 1..8) {
                val msg = try {
                    readRtspMessage(input)
                } catch (_: SocketTimeoutException) {
                    if (m1Confirmed && !m3Sent) {
                        logger.warning(
                            TAG,
                            "No llegó M2 tras M1; enviando M3 directamente para consultar capacidades..."
                        )
                        sendM3GetParameter(output)
                        m3Sent = true
                        continue
                    } else {
                        logger.warning(TAG, "Timeout esperando respuesta RTSP del TV en paso $step.")
                        break
                    }
                }

                if (msg == null) {
                    logger.warning(TAG, "El TV cerró la conexión TCP en paso $step.")
                    break
                }

                val cseq = msg.headers["cseq"]?.trim() ?: "?"
                logger.info(TAG, "<<< TV envió: ${msg.startLine} (CSeq=$cseq)")
                msg.headers.forEach { (k, v) ->
                    logger.info(TAG, "    $k: $v")
                }
                if (msg.body.isNotBlank()) {
                    logger.info(TAG, "    Cuerpo:\n${msg.body.trim()}")
                }

                when {
                    // Respuesta del TV (RTSP/1.0 200 OK...)
                    msg.startLine.startsWith("RTSP/", ignoreCase = true) -> {
                        if (cseq == "1" && !m1Confirmed) {
                            m1Confirmed = true
                            logger.success(TAG, "M1 aceptado por el TV: ${msg.startLine}")
                            if (m2Handled && !m3Sent) {
                                sendM3GetParameter(output)
                                m3Sent = true
                            }
                        } else if (cseq == "2" && m3Sent) {
                            m3Completed = true
                            _m3Capabilities.value = msg.body.trim().ifBlank { "(sin cuerpo)" }
                            _state.value = RtspProbeState.M3_SUCCESS
                            logger.success(
                                TAG,
                                "¡PRUEBA SUPERADA! El Samsung respondió M3 con sus capacidades Miracast."
                            )
                            break
                        }
                    }

                    // Petición M2 del TV (OPTIONS * RTSP/1.0)
                    msg.startLine.startsWith("OPTIONS", ignoreCase = true) -> {
                        m2Handled = true
                        sendM2Response(output, cseq)
                        _state.value = RtspProbeState.M1_M2_OK
                        if (!m3Sent) {
                            sendM3GetParameter(output)
                            m3Sent = true
                        }
                    }

                    else -> {
                        logger.warning(TAG, "Mensaje RTSP no esperado durante M1–M3: ${msg.startLine}")
                    }
                }
            }

            if (!m3Completed) {
                logger.warning(
                    TAG,
                    "La conexión desde $remote terminó antes de completar M3 " +
                            "(m1=$m1Confirmed, m2=$m2Handled, m3Enviado=$m3Sent)."
                )
            }
        } catch (e: Exception) {
            logger.error(TAG, "Error durante negociación RTSP con $remote: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            closeQuietly(socket)
            if (activeClientSocket === socket) {
                activeClientSocket = null
            }
            if (_state.value != RtspProbeState.M3_SUCCESS && serverSocket?.isClosed == false) {
                _state.value = RtspProbeState.LISTENING
            }
        }
    }

    private fun sendM1Options(output: OutputStream) {
        val m1 = "OPTIONS * RTSP/1.0\r\n" +
                "CSeq: 1\r\n" +
                "Require: org.wfa.wfd1.0\r\n" +
                "\r\n"
        logger.info(TAG, ">>> Enviando M1 (OPTIONS * RTSP/1.0, CSeq=1)...")
        output.write(m1.toByteArray(StandardCharsets.UTF_8))
        output.flush()
    }

    private fun sendM2Response(output: OutputStream, sinkCseq: String) {
        val response = "RTSP/1.0 200 OK\r\n" +
                "CSeq: $sinkCseq\r\n" +
                "Public: org.wfa.wfd1.0, SETUP, TEARDOWN, PLAY, PAUSE, GET_PARAMETER, SET_PARAMETER\r\n" +
                "\r\n"
        logger.info(TAG, ">>> Respondiendo M2 (200 OK, CSeq=$sinkCseq)...")
        output.write(response.toByteArray(StandardCharsets.UTF_8))
        output.flush()
    }

    private fun sendM3GetParameter(output: OutputStream) {
        val body = "wfd_video_formats\r\n" +
                "wfd_audio_codecs\r\n" +
                "wfd_client_rtp_ports\r\n" +
                "wfd_content_protection\r\n"
        val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
        val m3 = "GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\n" +
                "CSeq: 2\r\n" +
                "Content-Type: text/parameters\r\n" +
                "Content-Length: ${bodyBytes.size}\r\n" +
                "\r\n" +
                body
        logger.info(TAG, ">>> Enviando M3 (GET_PARAMETER capacidades del TV, CSeq=2)...")
        output.write(m3.toByteArray(StandardCharsets.UTF_8))
        output.flush()
    }

    private fun readRtspMessage(input: InputStream): RtspMessage? {
        var startLine = readLineCrLf(input) ?: return null
        while (startLine.isBlank()) {
            startLine = readLineCrLf(input) ?: return null
        }

        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readLineCrLf(input) ?: break
            if (line.isEmpty()) break
            val colonIndex = line.indexOf(':')
            if (colonIndex > 0) {
                val key = line.substring(0, colonIndex).trim().lowercase()
                val value = line.substring(colonIndex + 1).trim()
                headers[key] = value
            }
        }

        val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 65536) ?: 0
        val body = if (contentLength > 0) {
            val bytes = ByteArray(contentLength)
            var offset = 0
            while (offset < contentLength) {
                val read = input.read(bytes, offset, contentLength - offset)
                if (read == -1) break
                offset += read
            }
            String(bytes, 0, offset, StandardCharsets.UTF_8)
        } else {
            ""
        }

        return RtspMessage(startLine = startLine, headers = headers, body = body)
    }

    private fun readLineCrLf(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (buffer.size() == 0) {
                    null
                } else {
                    buffer.toString(StandardCharsets.UTF_8.name())
                }
            }
            if (b == '\n'.code) {
                break
            }
            if (b != '\r'.code) {
                buffer.write(b)
            }
        }
        return buffer.toString(StandardCharsets.UTF_8.name())
    }

    private fun closeQuietly(socket: Socket?) {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
    }

    private fun closeQuietly(serverSocket: ServerSocket?) {
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
    }
}