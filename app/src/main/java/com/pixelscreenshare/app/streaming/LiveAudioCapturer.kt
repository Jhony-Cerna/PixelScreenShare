package com.pixelscreenshare.app.streaming

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import androidx.core.content.ContextCompat
import com.pixelscreenshare.app.diagnostic.DiagnosticLogger
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captura el audio interno de reproducción del Pixel (YouTube, Chrome, música, juegos, etc.)
 * mediante AudioPlaybackCapture (Android 10–17, sin root) y entrega simultáneamente:
 *  - PCM 48 kHz estéreo 16-bit -> para /audio.wav (0 ms de latencia de codificación)
 *  - AAC-LC ADTS 48 kHz estéreo 128 kbps -> para /audio.aac (compatible con navegadores que no soporten WAV live)
 */
class LiveAudioCapturer(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val logger: DiagnosticLogger,
    private val onPcmChunk: (ByteArray) -> Unit,
    private val onAacAdtsFrame: (ByteArray) -> Unit
) {
    companion object {
        private const val TAG = "AudioCapture"
        const val SAMPLE_RATE = 48_000
        const val CHANNEL_COUNT = 2
        private const val AAC_BITRATE = 192_000
        // 1024 muestras estéreo 16-bit = 4096 bytes (~21.3 ms exactos por frame AAC)
        private const val CHUNK_BYTES = 1024 * CHANNEL_COUNT * 2
    }

    private val running = AtomicBoolean(false)
    private var audioRecord: AudioRecord? = null
    private var aacCodec: MediaCodec? = null
    private var captureThread: Thread? = null

    fun hasAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (!hasAudioPermission()) {
            logger.warning(TAG, "Sin permiso RECORD_AUDIO: Modo Web continuará solo con video.")
            return false
        }
        if (!running.compareAndSet(false, true)) return true

        try {
            val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(CHUNK_BYTES * 2)

            val record = AudioRecord.Builder()
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(config)
                .build()

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                running.set(false)
                logger.error(TAG, "No se pudo inicializar AudioRecord para AudioPlaybackCapture.")
                return false
            }

            audioRecord = record
            aacCodec = createAacEncoder()

            record.startRecording()
            logger.success(TAG, "Captura de audio interno iniciada: 48 kHz estéreo (WAV + AAC ADTS).")

            captureThread = Thread({ captureLoop(record) }, "PixelScreenShare-Audio").apply {
                priority = Thread.MAX_PRIORITY - 2
                start()
            }
            return true
        } catch (e: Exception) {
            running.set(false)
            logger.error(TAG, "Error iniciando captura de audio: ${e.javaClass.simpleName}: ${e.message}")
            cleanup()
            return false
        }
    }

    fun stop() {
        running.set(false)
        try {
            captureThread?.join(1000)
        } catch (_: InterruptedException) {
        }
        captureThread = null
        cleanup()
        logger.info(TAG, "Captura de audio interno detenida.")
    }

    private fun createAacEncoder(): MediaCodec? {
        return try {
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                SAMPLE_RATE,
                CHANNEL_COUNT
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AAC_BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK_BYTES * 2)
            }
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
        } catch (e: Exception) {
            logger.warning(TAG, "Codificador AAC no disponible (${e.message}); solo /audio.wav activo.")
            null
        }
    }

    private fun captureLoop(record: AudioRecord) {
        val pcmBuffer = ByteArray(CHUNK_BYTES)
        val bufferInfo = MediaCodec.BufferInfo()
        var ptsUs = 0L

        while (running.get()) {
            val read = try {
                record.read(pcmBuffer, 0, pcmBuffer.size, AudioRecord.READ_BLOCKING)
            } catch (_: Exception) {
                break
            }
            if (read <= 0) continue

            val chunk = if (read == pcmBuffer.size) pcmBuffer.copyOf() else pcmBuffer.copyOf(read)
            onPcmChunk(chunk)

            // Alimentar el codificador AAC-LC para /audio.aac
            val codec = aacCodec
            if (codec != null) {
                try {
                    val inIdx = codec.dequeueInputBuffer(5_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        inBuf?.clear()
                        inBuf?.put(chunk)
                        codec.queueInputBuffer(inIdx, 0, chunk.size, ptsUs, 0)
                        ptsUs += (chunk.size.toLong() * 1_000_000L) / (SAMPLE_RATE * CHANNEL_COUNT * 2L)
                    }

                    while (running.get()) {
                        val outIdx = codec.dequeueOutputBuffer(bufferInfo, 0L)
                        if (outIdx < 0) break
                        try {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (!isConfig && outBuf != null && bufferInfo.size > 0) {
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                val rawAac = ByteArray(bufferInfo.size)
                                outBuf.get(rawAac)
                                onAacAdtsFrame(wrapAdtsHeader(rawAac))
                            }
                        } finally {
                            codec.releaseOutputBuffer(outIdx, false)
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun wrapAdtsHeader(rawAac: ByteArray): ByteArray {
        val frameLength = 7 + rawAac.size
        // AAC-LC (profile=1), 48 kHz (freqIdx=3), Stereo (chanCfg=2)
        val out = ByteArray(frameLength)
        out[0] = 0xFF.toByte()
        out[1] = 0xF1.toByte()
        out[2] = 0x4C.toByte()
        out[3] = (0x80 or ((frameLength ushr 11) and 0x03)).toByte()
        out[4] = ((frameLength ushr 3) and 0xFF).toByte()
        out[5] = (((frameLength and 0x07) shl 5) or 0x1F).toByte()
        out[6] = 0xFC.toByte()
        System.arraycopy(rawAac, 0, out, 7, rawAac.size)
        return out
    }

    private fun cleanup() {
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null

        try {
            aacCodec?.stop()
        } catch (_: Exception) {
        }
        try {
            aacCodec?.release()
        } catch (_: Exception) {
        }
        aacCodec = null
    }
}
