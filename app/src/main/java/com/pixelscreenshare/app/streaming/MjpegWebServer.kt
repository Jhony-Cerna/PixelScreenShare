package com.pixelscreenshare.app.streaming

import android.util.Base64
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
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Servidor HTTP ligero de ultra baja latencia (puerto 8092) compatible con el navegador WebKit
 * del Samsung UN32J4300DG (2015):
 *
 * - GET /            -> Página HTML a pantalla completa con MJPEG (<img src="/stream.mjpg">)
 *                       y enlace/respaldo automático a /fast por si el navegador pausa MJPEG.
 * - GET /fast        -> Visor HTML en ES5 puro usando polling secuencial de /frame.jpg
 *                       (compatible con el 100% de navegadores antiguos).
 * - GET /stream.mjpg -> Stream multipart/x-mixed-replace usando buzón de ÚLTIMO frame
 *                       (nunca encola frames viejos -> el lag no puede acumularse).
 * - GET /frame.jpg   -> Devuelve el último frame JPEG capturado.
 */
class MjpegWebServer(
    private val logger: DiagnosticLogger,
    private val onViewerCountChanged: (Int, String?) -> Unit
) {
    companion object {
        private const val TAG = "WebMirror"
        const val DEFAULT_PORT = 8092
        private const val BOUNDARY = "pixelscreenshareframe"
        private const val WS_MAGIC_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val WAV_STREAM_DATA_SIZE = 0x7FFFFF00L
        private const val WAV_STREAM_TOTAL_SIZE = WAV_STREAM_DATA_SIZE + 44L
    }

    private data class FrameSlot(
        val sequence: Long,
        val jpeg: ByteArray
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var acceptJob: Job? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var boundPort: Int = 0

    private val frameLock = Object()

    @Volatile
    private var latestFrame: FrameSlot? = null
    private var frameSeq = 0L

    private val activeViewers = AtomicInteger(0)
    private val wavSubscribers = CopyOnWriteArrayList<ArrayBlockingQueue<ByteArray>>()
    private val aacSubscribers = CopyOnWriteArrayList<ArrayBlockingQueue<ByteArray>>()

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
                logger.error(TAG, "No se pudo abrir servidor Web MJPEG: ${e.message}")
                return null
            }
        }

        serverSocket = socket
        boundPort = socket.localPort
        logger.success(TAG, "Servidor Web Ultra-Rápido escuchando en 0.0.0.0:$boundPort")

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
                logger.error(TAG, "Error en servidor Web MJPEG: ${e.message}")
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
     * Publica el frame JPEG más reciente en el buzón (sobrescribe el anterior para cero cola).
     */
    fun publishJpegFrame(jpegBytes: ByteArray) {
        synchronized(frameLock) {
            frameSeq++
            latestFrame = FrameSlot(frameSeq, jpegBytes)
            frameLock.notifyAll()
        }
    }

    /**
     * Publica PCM 48 kHz estéreo 16-bit hacia los navegadores conectados a /audio.wav.
     */
    fun publishAudioPcm(pcmBytes: ByteArray) {
        if (wavSubscribers.isEmpty()) return
        for (q in wavSubscribers) {
            if (!q.offer(pcmBytes)) {
                q.poll()
                q.offer(pcmBytes)
            }
        }
    }

    /**
     * Publica frames AAC-LC ADTS hacia los navegadores conectados a /audio.aac.
     */
    fun publishAudioAac(adtsBytes: ByteArray) {
        if (aacSubscribers.isEmpty()) return
        for (q in aacSubscribers) {
            if (!q.offer(adtsBytes)) {
                q.poll()
                q.offer(adtsBytes)
            }
        }
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        closeQuietly(serverSocket)
        serverSocket = null
        boundPort = 0
        wavSubscribers.clear()
        aacSubscribers.clear()
        synchronized(frameLock) {
            frameLock.notifyAll()
        }
        activeViewers.set(0)
    }

    fun release() {
        stop()
        scope.cancel()
    }

    /**
     * Devuelve las URLs locales válidas (Wi-Fi primero, luego Wi-Fi Direct si está activo).
     */
    fun findLocalUrls(port: Int): List<String> {
        val wlan = mutableListOf<String>()
        val other = mutableListOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (interfaces.hasMoreElements()) {
                val netIf = interfaces.nextElement()
                val name = netIf.name.orEmpty()
                if (!netIf.isUp || netIf.isLoopback) continue
                val addrs = netIf.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    val ip = (addr as? Inet4Address)?.hostAddress ?: continue
                    val url = "http://$ip:$port"
                    when {
                        name.startsWith("wlan", ignoreCase = true) -> wlan.add(url)
                        name.startsWith("p2p", ignoreCase = true) ||
                                name.startsWith("eth", ignoreCase = true) -> other.add(url)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return wlan + other
    }

    private fun handleClient(client: Socket) {
        val remote = client.inetAddress?.hostAddress ?: client.remoteSocketAddress?.toString() ?: "desconocido"
        try {
            client.tcpNoDelay = true
            client.soTimeout = 5000

            val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val reqHeaders = LinkedHashMap<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    reqHeaders[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }

            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0)?.uppercase() ?: "GET"
            val rawPath = parts.getOrNull(1) ?: "/"
            val path = rawPath.substringBefore('?')

            when (path) {
                "/", "/index.html" -> {
                    val ua = reqHeaders["user-agent"]?.take(80) ?: "-"
                    logger.success(TAG, "<<< Navegador conectado en $rawPath desde $remote (UA: $ua)")
                    serveHtml(client, method, buildMjpegViewerHtml())
                }

                "/fast" -> {
                    logger.success(TAG, "<<< Navegador conectado en modo /fast desde $remote")
                    serveHtml(client, method, buildPollingViewerHtml())
                }

                "/frame.jpg" -> {
                    serveSingleJpeg(client, method, remote)
                }

                "/stream.mjpg" -> {
                    serveMjpegStream(client, method, remote)
                }

                "/ws/audio" -> {
                    serveWebSocketPcmAudio(client, reqHeaders, remote)
                }

                "/audio.wav" -> {
                    serveWavAudioStream(client, method, reqHeaders, remote)
                }

                "/audio.aac" -> {
                    serveAacAudioStream(client, method, reqHeaders, remote)
                }

                else -> {
                    val body = "404 Not Found".toByteArray(StandardCharsets.UTF_8)
                    val header = "HTTP/1.1 404 Not Found\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                    val out = client.getOutputStream()
                    out.write(header.toByteArray(StandardCharsets.UTF_8))
                    if (method != "HEAD") out.write(body)
                    out.flush()
                }
            }
        } catch (_: SocketException) {
            // Cliente cerró pestaña o desconectó
        } catch (e: Exception) {
            logger.warning(TAG, "Error HTTP con $remote: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try {
                client.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun serveHtml(client: Socket, method: String, html: String) {
        val bytes = html.toByteArray(StandardCharsets.UTF_8)
        val headers = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Cache-Control: no-cache, no-store\r\n" +
                "Connection: close\r\n\r\n"
        val out = client.getOutputStream()
        out.write(headers.toByteArray(StandardCharsets.UTF_8))
        if (method != "HEAD") out.write(bytes)
        out.flush()
    }

    private fun serveSingleJpeg(client: Socket, method: String, remote: String) {
        val frame = waitForNextFrame(0L, timeoutMs = 1500L)
        if (frame == null) {
            val header = "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            client.getOutputStream().write(header.toByteArray(StandardCharsets.UTF_8))
            client.getOutputStream().flush()
            return
        }
        onViewerCountChanged(maxOf(activeViewers.get(), 1), remote)
        val headers = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: image/jpeg\r\n" +
                "Content-Length: ${frame.jpeg.size}\r\n" +
                "Cache-Control: no-cache, no-store\r\n" +
                "Pragma: no-cache\r\n" +
                "Connection: close\r\n\r\n"
        val out = client.getOutputStream()
        out.write(headers.toByteArray(StandardCharsets.UTF_8))
        if (method != "HEAD") out.write(frame.jpeg)
        out.flush()
    }

    private fun serveMjpegStream(client: Socket, method: String, remote: String) {
        val headers = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=$BOUNDARY\r\n" +
                "Cache-Control: no-cache, no-store\r\n" +
                "Pragma: no-cache\r\n" +
                "Connection: close\r\n\r\n"
        val out = client.getOutputStream()
        out.write(headers.toByteArray(StandardCharsets.UTF_8))
        out.flush()
        if (method == "HEAD") return

        client.soTimeout = 0
        val count = activeViewers.incrementAndGet()
        onViewerCountChanged(count, remote)
        logger.success(TAG, "Stream MJPEG en vivo abierto para $remote (visores activos=$count)")

        var lastSentSeq = 0L
        var statStartMs = System.currentTimeMillis()
        var statFrames = 0
        var statBytes = 0L

        try {
            while (serverSocket?.isClosed == false && !client.isClosed) {
                val frame = waitForNextFrame(lastSentSeq, timeoutMs = 1000L) ?: continue
                lastSentSeq = frame.sequence

                val partHeader = "--$BOUNDARY\r\n" +
                        "Content-Type: image/jpeg\r\n" +
                        "Content-Length: ${frame.jpeg.size}\r\n\r\n"
                out.write(partHeader.toByteArray(StandardCharsets.UTF_8))
                out.write(frame.jpeg)
                out.write("\r\n".toByteArray(StandardCharsets.UTF_8))
                out.flush()

                statFrames++
                statBytes += frame.jpeg.size
                val now = System.currentTimeMillis()
                val elapsed = now - statStartMs
                if (elapsed >= 5_000L) {
                    val fps = (statFrames * 1000L) / elapsed
                    val kbps = (statBytes * 8L) / elapsed
                    logger.info(TAG, "Web MJPEG -> $remote: ~${fps} fps · ~${kbps} kbps")
                    statStartMs = now
                    statFrames = 0
                    statBytes = 0L
                }
            }
        } catch (_: SocketException) {
            logger.info(TAG, "Visor $remote cerró el stream MJPEG.")
        } finally {
            val remaining = activeViewers.decrementAndGet().coerceAtLeast(0)
            onViewerCountChanged(remaining, if (remaining > 0) remote else null)
        }
    }

    private fun waitForNextFrame(lastSeenSeq: Long, timeoutMs: Long): FrameSlot? {
        synchronized(frameLock) {
            var current = latestFrame
            if (current != null && current.sequence > lastSeenSeq) {
                return current
            }
            try {
                frameLock.wait(timeoutMs)
            } catch (_: InterruptedException) {
                return null
            }
            current = latestFrame
            return if (current != null && current.sequence > lastSeenSeq) current else null
        }
    }

    /**
     * WebSocket RFC 6455 binario: envía PCM 48 kHz estéreo 16-bit directo a Web Audio API (< 0.3s lag).
     */
    private fun serveWebSocketPcmAudio(
        client: Socket,
        reqHeaders: Map<String, String>,
        remote: String
    ) {
        val wsKey = reqHeaders["sec-websocket-key"]
        if (wsKey.isNullOrBlank()) {
            val bad = "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            client.getOutputStream().write(bad.toByteArray(StandardCharsets.UTF_8))
            client.getOutputStream().flush()
            return
        }

        val sha1 = MessageDigest.getInstance("SHA-1")
            .digest((wsKey + WS_MAGIC_GUID).toByteArray(StandardCharsets.US_ASCII))
        val accept = Base64.encodeToString(sha1, Base64.NO_WRAP)

        val handshake = "HTTP/1.1 101 Switching Protocols\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: $accept\r\n\r\n"
        val out = client.getOutputStream()
        out.write(handshake.toByteArray(StandardCharsets.US_ASCII))
        out.flush()

        client.soTimeout = 0
        // Cola ultra corta (10 chunks ~= 210 ms máx): jamás acumula retardo
        val queue = ArrayBlockingQueue<ByteArray>(10)
        wavSubscribers.add(queue)
        logger.success(TAG, "<<< TV conectó WebAudio WebSocket /ws/audio desde $remote")

        try {
            while (serverSocket?.isClosed == false && !client.isClosed) {
                val pcm = queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                writeWsBinaryFrame(out, pcm)
                out.flush()
            }
        } catch (_: SocketException) {
            logger.info(TAG, "TV ($remote) cerró WebSocket /ws/audio.")
        } finally {
            wavSubscribers.remove(queue)
        }
    }

    private fun writeWsBinaryFrame(out: java.io.OutputStream, payload: ByteArray) {
        val len = payload.size
        val header = when {
            len <= 125 -> byteArrayOf(0x82.toByte(), len.toByte())
            len <= 65535 -> byteArrayOf(
                0x82.toByte(),
                126.toByte(),
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte()
            )
            else -> return
        }
        out.write(header)
        out.write(payload)
    }

    private fun serveWavAudioStream(
        client: Socket,
        method: String,
        reqHeaders: Map<String, String>,
        remote: String
    ) {
        val rangeHeader = reqHeaders["range"]
        val wavHeader = buildStreamingWavHeader(LiveAudioCapturer.SAMPLE_RATE, LiveAudioCapturer.CHANNEL_COUNT)
        val out = client.getOutputStream()

        // WebKit suele sondear primero con Range: bytes=0-1 antes de abrir el stream completo
        if (rangeHeader != null && rangeHeader.startsWith("bytes=", ignoreCase = true)) {
            val spec = rangeHeader.substringAfter("bytes=").trim()
            val start = spec.substringBefore('-').toLongOrNull() ?: 0L
            val endStr = spec.substringAfter('-', "")
            val end = endStr.toLongOrNull()

            if (end != null && end < 1024L && start <= end) {
                val sliceLen = (end - start + 1).toInt()
                val slice = ByteArray(sliceLen)
                for (i in 0 until sliceLen) {
                    val pos = (start + i).toInt()
                    slice[i] = if (pos < wavHeader.size) wavHeader[pos] else 0
                }
                val resp = "HTTP/1.1 206 Partial Content\r\n" +
                        "Content-Type: audio/wav\r\n" +
                        "Accept-Ranges: bytes\r\n" +
                        "Content-Range: bytes $start-$end/$WAV_STREAM_TOTAL_SIZE\r\n" +
                        "Content-Length: $sliceLen\r\n" +
                        "Connection: close\r\n\r\n"
                out.write(resp.toByteArray(StandardCharsets.UTF_8))
                if (method != "HEAD") out.write(slice)
                out.flush()
                return
            }

            val respEnd = WAV_STREAM_TOTAL_SIZE - 1
            val respLen = WAV_STREAM_TOTAL_SIZE - start
            val resp = "HTTP/1.1 206 Partial Content\r\n" +
                    "Content-Type: audio/wav\r\n" +
                    "Accept-Ranges: bytes\r\n" +
                    "Content-Range: bytes $start-$respEnd/$WAV_STREAM_TOTAL_SIZE\r\n" +
                    "Content-Length: $respLen\r\n" +
                    "Cache-Control: no-cache, no-store\r\n" +
                    "Connection: close\r\n\r\n"
            out.write(resp.toByteArray(StandardCharsets.UTF_8))
            out.flush()
            if (method == "HEAD") return
        } else {
            val headers = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: audio/wav\r\n" +
                    "Accept-Ranges: bytes\r\n" +
                    "Content-Length: $WAV_STREAM_TOTAL_SIZE\r\n" +
                    "Cache-Control: no-cache, no-store\r\n" +
                    "Pragma: no-cache\r\n" +
                    "Connection: close\r\n\r\n"
            out.write(headers.toByteArray(StandardCharsets.UTF_8))
            out.flush()
            if (method == "HEAD") return
        }

        client.soTimeout = 0
        val queue = ArrayBlockingQueue<ByteArray>(16)
        wavSubscribers.add(queue)
        logger.success(TAG, "<<< TV abrió audio en vivo /audio.wav desde $remote (Range=${rangeHeader ?: "ninguno"})")

        try {
            out.write(wavHeader)
            out.flush()
            while (serverSocket?.isClosed == false && !client.isClosed) {
                val chunk = queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                out.write(chunk)
                out.flush()
            }
        } catch (_: SocketException) {
            logger.info(TAG, "TV ($remote) cerró /audio.wav.")
        } finally {
            wavSubscribers.remove(queue)
        }
    }

    private fun serveAacAudioStream(
        client: Socket,
        method: String,
        reqHeaders: Map<String, String>,
        remote: String
    ) {
        val headers = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: audio/aac\r\n" +
                "Accept-Ranges: none\r\n" +
                "Cache-Control: no-cache, no-store\r\n" +
                "Pragma: no-cache\r\n" +
                "Connection: close\r\n\r\n"
        val out = client.getOutputStream()
        out.write(headers.toByteArray(StandardCharsets.UTF_8))
        out.flush()
        if (method == "HEAD") return

        client.soTimeout = 0
        val queue = ArrayBlockingQueue<ByteArray>(18)
        aacSubscribers.add(queue)
        logger.success(TAG, "<<< TV abrió audio en vivo /audio.aac (320k) desde $remote (Range=${reqHeaders["range"] ?: "ninguno"})")

        try {
            while (serverSocket?.isClosed == false && !client.isClosed) {
                val chunk = queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                out.write(chunk)
                out.flush()
            }
        } catch (_: SocketException) {
            logger.info(TAG, "TV ($remote) cerró /audio.aac.")
        } finally {
            aacSubscribers.remove(queue)
        }
    }

    /**
     * Cabecera WAV estándar de 44 bytes para streaming PCM continuo 16-bit.
     */
    private fun buildStreamingWavHeader(sampleRate: Int, channels: Int): ByteArray {
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val dataSize = 0x7FFFFF00
        val riffSize = dataSize + 36

        fun putIntLE(buf: ByteArray, offset: Int, v: Int) {
            buf[offset] = (v and 0xFF).toByte()
            buf[offset + 1] = ((v ushr 8) and 0xFF).toByte()
            buf[offset + 2] = ((v ushr 16) and 0xFF).toByte()
            buf[offset + 3] = ((v ushr 24) and 0xFF).toByte()
        }

        fun putShortLE(buf: ByteArray, offset: Int, v: Int) {
            buf[offset] = (v and 0xFF).toByte()
            buf[offset + 1] = ((v ushr 8) and 0xFF).toByte()
        }

        val h = ByteArray(44)
        "RIFF".toByteArray(StandardCharsets.US_ASCII).copyInto(h, 0)
        putIntLE(h, 4, riffSize)
        "WAVEfmt ".toByteArray(StandardCharsets.US_ASCII).copyInto(h, 8)
        putIntLE(h, 16, 16) // PCM chunk size
        putShortLE(h, 20, 1) // AudioFormat = 1 (PCM)
        putShortLE(h, 22, channels)
        putIntLE(h, 24, sampleRate)
        putIntLE(h, 28, byteRate)
        putShortLE(h, 32, blockAlign)
        putShortLE(h, 34, bitsPerSample)
        "data".toByteArray(StandardCharsets.US_ASCII).copyInto(h, 36)
        putIntLE(h, 40, dataSize)
        return h
    }

    /**
     * Página principal compatible con WebKit antiguo (ES5 puro):
     * usa MJPEG nativo + Audio Rápido WebSocket/WebAudio (<0.3s) + respaldo WAV (206 Range) y AAC.
     */
    private fun buildMjpegViewerHtml(): String = """<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Pixel Screen Share</title>
<style>
html,body{margin:0;padding:0;width:100%;height:100%;background:#000;overflow:hidden;}
#screen{position:fixed;top:0;left:0;width:100%;height:100%;object-fit:contain;background:#000;}
#bar{position:fixed;bottom:14px;left:50%;margin-left:-310px;width:620px;text-align:center;background:rgba(15,23,42,0.86);color:#fff;font-family:sans-serif;font-size:14px;padding:8px 10px;border-radius:10px;border:1px solid rgba(255,255,255,0.2);}
#bar button{background:#16a34a;color:#fff;border:0;border-radius:6px;padding:7px 11px;margin:0 3px;font-size:13px;font-weight:bold;cursor:pointer;}
#bar button.wav{background:#0284c7;}
#bar button.aac{background:#4f46e5;}
#bar button.stop{background:#dc2626;}
#bar a{color:#93c5fd;text-decoration:none;margin-left:6px;font-size:12px;}
#astat{display:block;margin-top:5px;font-size:12px;color:#cbd5e1;}
</style>
</head>
<body>
<img id="screen" src="/stream.mjpg" alt="Pixel Screen Share">
<audio id="aud" preload="none"></audio>
<div id="bar">
  <button type="button" onclick="startWebAudio()">Audio Rapido (0.3s)</button>
  <button type="button" class="wav" onclick="startHtmlAudio('/audio.wav','WAV')">Audio WAV</button>
  <button type="button" class="aac" onclick="startHtmlAudio('/audio.aac','AAC')">Audio AAC</button>
  <button type="button" class="stop" onclick="stopAllAudio()">Silenciar</button>
  <a href="/fast">/fast</a>
  <span id="astat">Detectando soporte de audio del TV...</span>
</div>
<script>
var wsAudio = null;
var audioCtx = null;
var nextPlayTime = 0;

function stopAllAudio(){
  var aud = document.getElementById('aud');
  var st = document.getElementById('astat');
  try { aud.pause(); aud.src = ''; } catch (e) {}
  try { if (wsAudio) { wsAudio.close(); wsAudio = null; } } catch (e) {}
  try { if (audioCtx && audioCtx.close) { audioCtx.close(); } } catch (e) {}
  audioCtx = null;
  nextPlayTime = 0;
  st.innerHTML = 'Audio silenciado';
}

function startWebAudio(){
  stopAllAudio();
  var st = document.getElementById('astat');
  var bar = document.getElementById('bar');
  var AC = window.AudioContext || window.webkitAudioContext;
  if (!AC || !window.WebSocket || !window.Int16Array) {
    st.innerHTML = 'Este TV no soporta WebAudio/WebSocket; usa el boton Audio WAV';
    return;
  }
  try {
    audioCtx = new AC();
    if (audioCtx.resume) { audioCtx.resume(); }
    wsAudio = new WebSocket('ws://' + window.location.host + '/ws/audio');
    wsAudio.binaryType = 'arraybuffer';
    st.innerHTML = 'Conectando Audio Rapido (WebAudio)...';
    wsAudio.onopen = function(){
      st.innerHTML = 'Audio Rapido ACTIVO (~0.2s lag)';
      setTimeout(function(){ if (bar) bar.style.opacity = '0.25'; }, 4000);
    };
    wsAudio.onmessage = function(ev){
      if (!audioCtx || !ev.data) return;
      var i16 = new Int16Array(ev.data);
      var frames = Math.floor(i16.length / 2);
      if (frames <= 0) return;
      var buf = audioCtx.createBuffer(2, frames, 48000);
      var ch0 = buf.getChannelData(0);
      var ch1 = buf.getChannelData(1);
      for (var i = 0; i < frames; i++) {
        ch0[i] = i16[i * 2] / 32768.0;
        ch1[i] = i16[i * 2 + 1] / 32768.0;
      }
      var now = audioCtx.currentTime;
      if (nextPlayTime < now + 0.02 || nextPlayTime > now + 0.45) {
        nextPlayTime = now + 0.12;
      }
      var src = audioCtx.createBufferSource();
      src.buffer = buf;
      src.connect(audioCtx.destination);
      if (src.start) src.start(nextPlayTime); else src.noteOn(nextPlayTime);
      nextPlayTime += buf.duration;
    };
    wsAudio.onerror = function(){
      st.innerHTML = 'Error en WebSocket de audio; prueba Audio WAV';
    };
    wsAudio.onclose = function(){
      if (audioCtx) st.innerHTML = 'Audio Rapido desconectado';
    };
  } catch (e) {
    st.innerHTML = 'WebAudio fallo (' + e + '); prueba Audio WAV';
  }
}

function startHtmlAudio(path, label){
  stopAllAudio();
  var aud = document.getElementById('aud');
  var st = document.getElementById('astat');
  var bar = document.getElementById('bar');
  try {
    aud.src = path + '?t=' + (new Date().getTime());
    aud.load();
    var p = aud.play();
    st.innerHTML = 'Audio ' + label + ' activo en el TV';
    if (p && p.catch) {
      p.catch(function(){ st.innerHTML = 'Toca de nuevo para activar ' + label; });
    }
    setTimeout(function(){ if (bar) bar.style.opacity = '0.25'; }, 4000);
  } catch (e) {
    st.innerHTML = 'Error al iniciar audio ' + label;
  }
}

(function(){
  var img = document.getElementById('screen');
  var aud = document.getElementById('aud');
  var st = document.getElementById('astat');
  var hasWA = !!(window.AudioContext || window.webkitAudioContext);
  var hasWS = !!window.WebSocket;
  st.innerHTML = 'WebAudio=' + (hasWA ? 'SI' : 'NO') + ' · WS=' + (hasWS ? 'SI' : 'NO') +
    (hasWA && hasWS ? ' -> Pulsa Audio Rapido (0.3s)' : ' -> Pulsa Audio WAV');
  aud.onerror = function(){
    st.innerHTML = 'Formato rechazado; prueba otro boton de audio';
  };
  img.onerror = function(){
    setTimeout(function(){ window.location.href = '/fast'; }, 1500);
  };
})();
</script>
</body>
</html>"""

    /**
     * Modo de respaldo ES5 puro: pide /frame.jpg uno tras otro + botones de audio.
     */
    private fun buildPollingViewerHtml(): String = """<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8">
<title>Pixel Screen Share (Fast)</title>
<style>
html,body{margin:0;padding:0;width:100%;height:100%;background:#000;overflow:hidden;}
#screen{position:fixed;top:0;left:0;width:100%;height:100%;object-fit:contain;background:#000;}
#bar{position:fixed;bottom:14px;left:50%;margin-left:-260px;width:520px;text-align:center;background:rgba(15,23,42,0.82);color:#fff;font-family:sans-serif;font-size:15px;padding:8px 12px;border-radius:10px;}
#bar button{background:#16a34a;color:#fff;border:0;border-radius:6px;padding:7px 12px;margin:0 4px;font-size:14px;font-weight:bold;}
#bar button.sec{background:#2563eb;}
#bar button.stop{background:#dc2626;}
#bar a{color:#93c5fd;text-decoration:none;margin-left:8px;font-size:13px;}
#astat{display:block;margin-top:4px;font-size:12px;color:#cbd5e1;}
</style>
</head>
<body>
<img id="screen" alt="Pixel Screen Share">
<audio id="aud" preload="none"></audio>
<div id="bar">
  <button type="button" onclick="startAudio('/audio.wav','WAV')">Audio WAV</button>
  <button type="button" class="sec" onclick="startAudio('/audio.aac','AAC')">Audio AAC</button>
  <button type="button" class="stop" onclick="stopAudio()">Silenciar</button>
  <a href="/">Modo MJPEG</a>
  <span id="astat">Pulsa Audio WAV o AAC para escuchar en el TV</span>
</div>
<script>
function startAudio(path, label){
  var aud = document.getElementById('aud');
  var st = document.getElementById('astat');
  try {
    aud.pause();
    aud.src = path + '?t=' + (new Date().getTime());
    aud.load();
    aud.play();
    st.innerHTML = 'Audio ' + label + ' activo en el TV';
  } catch (e) {
    st.innerHTML = 'Error al iniciar audio ' + label;
  }
}
function stopAudio(){
  var aud = document.getElementById('aud');
  try { aud.pause(); aud.src = ''; } catch (e) {}
  document.getElementById('astat').innerHTML = 'Audio silenciado';
}
(function(){
  var img = document.getElementById('screen');
  var seq = 0;
  function next(){
    seq++;
    img.src = '/frame.jpg?t=' + seq + '_' + (new Date().getTime());
  }
  img.onload = function(){ setTimeout(next, 25); };
  img.onerror = function(){ setTimeout(next, 400); };
  next();
})();
</script>
</body>
</html>"""

    private fun closeQuietly(socket: ServerSocket?) {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
    }
}
