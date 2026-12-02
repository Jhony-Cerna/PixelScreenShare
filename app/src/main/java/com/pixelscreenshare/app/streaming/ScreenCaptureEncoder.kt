package com.pixelscreenshare.app.streaming

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Surface
import com.pixelscreenshare.app.diagnostic.DiagnosticLogger
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captura la pantalla del Pixel mediante MediaProjection + VirtualDisplay (1280x720)
 * y la codifica en tiempo real con MediaCodec H.264 (hardware) hacia paquetes MPEG-TS.
 */
class ScreenCaptureEncoder(
    private val mediaProjection: MediaProjection,
    private val densityDpi: Int,
    private val container: StreamContainer,
    private val logger: DiagnosticLogger,
    private val onTsChunk: (ByteArray, Boolean) -> Unit,
    private val onStoppedUnexpectedly: (String) -> Unit
) {
    companion object {
        private const val TAG = "Encoder-H264"
        const val VIDEO_WIDTH = 1280
        const val VIDEO_HEIGHT = 720
        const val VIDEO_FPS = 30
        const val VIDEO_BITRATE = 2_500_000 // 2.5 Mbps H.264 720p
        const val I_FRAME_INTERVAL_SEC = 1
        private const val REPEAT_PREVIOUS_FRAME_US = 33_333L // 30 fps continuos incluso en pantalla estática
    }

    private val muxer: LiveStreamMuxer = when (container) {
        StreamContainer.FLV -> FlvLiveMuxer()
        StreamContainer.MPEG_TS -> MpegTsMuxer(targetVideoEsBitrateBps = 6_000_000L)
    }
    private val running = AtomicBoolean(false)

    @Volatile
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var drainThread: Thread? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (running.getAndSet(false)) {
                logger.warning(TAG, "Android detuvo MediaProjection (permiso revocado o finalizado por el usuario).")
                cleanupResources()
                onStoppedUnexpectedly("Captura detenida por el sistema")
            }
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return

        try {
            // Requisito obligatorio en Android 14+ (API 34–37): registrar callback antes de createVirtualDisplay.
            mediaProjection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

            // Generar un frame AAC-LC (48 kHz estéreo) válido con MediaCodec para evitar aviso de audio en Samsung
            generateSilentAacRawFrame()?.let { aacRaw ->
                muxer.setSilentAacRawFrame(aacRaw)
                logger.info(TAG, "Frame AAC-LC silencioso generado por MediaCodec (${aacRaw.size} bytes raw).")
            }

            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            configureH264Encoder(encoder)
            val surface = encoder.createInputSurface()
            encoder.start()

            codec = encoder
            inputSurface = surface
            muxer.reset()

            virtualDisplay = mediaProjection.createVirtualDisplay(
                "PixelScreenShareDisplay",
                VIDEO_WIDTH,
                VIDEO_HEIGHT,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null
            )

            logger.success(
                TAG,
                "Captura iniciada: ${VIDEO_WIDTH}x${VIDEO_HEIGHT} @ ${VIDEO_FPS}fps, " +
                        "${VIDEO_BITRATE / 1_000_000} Mbps (H.264 -> ${container.shortLabel})."
            )

            drainThread = Thread({ drainLoop(encoder) }, "PixelScreenShare-H264").apply {
                priority = Thread.MAX_PRIORITY - 1
                start()
            }
        } catch (e: Exception) {
            running.set(false)
            logger.error(TAG, "Error iniciando captura/codificador H.264: ${e.javaClass.simpleName}: ${e.message}")
            cleanupResources()
            throw e
        }
    }

    /**
     * Inyecta un frame AAC-LC ADTS real capturado por AudioPlaybackCapture en el muxer activo.
     */
    fun enqueueAudioAacAdts(adtsFrame: ByteArray) {
        muxer.enqueueRealAacAdtsFrame(adtsFrame)
    }

    /**
     * Devuelve la cabecera del contenedor (FLV/MKV) lista para enviar al cliente HTTP al conectar.
     */
    fun buildStreamHeader(): ByteArray = muxer.buildStreamHeader()

    /**
     * Reinicia la base de tiempos del muxer y solicita un keyframe (IDR) inmediato
     * para que el TV reciba el primer frame en timestamp 0 ms.
     */
    fun requestKeyFrame() {
        muxer.reset()
        val current = codec ?: return
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            current.setParameters(params)
        } catch (_: Exception) {
        }
    }

    fun stop() {
        running.set(false)
        try {
            drainThread?.join(1500)
        } catch (_: InterruptedException) {
        }
        drainThread = null
        cleanupResources()
        logger.info(TAG, "Captura y codificador H.264 detenidos.")
    }

    private fun drainLoop(encoder: MediaCodec) {
        val bufferInfo = MediaCodec.BufferInfo()
        var frameCount = 0L
        var windowStartMs = System.currentTimeMillis()
        var windowBytes = 0L
        var windowFrames = 0

        while (running.get()) {
            val outputIndex = try {
                encoder.dequeueOutputBuffer(bufferInfo, 20_000L)
            } catch (e: IllegalStateException) {
                if (running.get()) {
                    logger.warning(TAG, "MediaCodec detenido: ${e.message}")
                }
                break
            }

            when {
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val outFormat = encoder.outputFormat
                    extractAndCacheCsd(outFormat)
                    logger.info(TAG, "Formato de salida H.264 confirmado: $outFormat")
                }

                outputIndex >= 0 -> {
                    try {
                        val outputBuffer = encoder.getOutputBuffer(outputIndex)
                        if (outputBuffer != null && bufferInfo.size > 0) {
                            outputBuffer.position(bufferInfo.offset)
                            outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                            val bytes = ByteArray(bufferInfo.size)
                            outputBuffer.get(bytes)

                            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (isConfig) {
                                muxer.setCodecConfig(bytes)
                                logger.info(TAG, "SPS/PPS capturados (${bytes.size} bytes).")
                            } else {
                                val isKeyFrame = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                // Usar reloj real monotónico para PCR/PTS: evita deriva cuando VirtualDisplay repite frames
                                val wallClockUs = System.nanoTime() / 1_000L
                                val tsChunk = muxer.muxVideoFrame(
                                    h264AnnexB = bytes,
                                    presentationTimeUs = wallClockUs,
                                    isKeyFrame = isKeyFrame
                                )
                                if (tsChunk.isEmpty()) continue
                                onTsChunk(tsChunk, isKeyFrame)
                                frameCount++
                                windowFrames++
                                windowBytes += tsChunk.size
                                if (frameCount == 1L) {
                                    logger.success(TAG, "Primer frame H.264+AAC/MPEG-TS generado (${tsChunk.size} bytes).")
                                }
                                val nowMs = System.currentTimeMillis()
                                val elapsedMs = nowMs - windowStartMs
                                if (elapsedMs >= 5_000L) {
                                    val kbps = (windowBytes * 8L) / elapsedMs
                                    val fps = (windowFrames * 1000L) / elapsedMs
                                    logger.info(TAG, "Flujo MPEG-TS: ~${fps} fps · ~${kbps} kbps (${windowBytes / 1024} KB en ${elapsedMs / 1000}s)")
                                    windowStartMs = nowMs
                                    windowBytes = 0L
                                    windowFrames = 0
                                }
                            }
                        }
                    } finally {
                        try {
                            encoder.releaseOutputBuffer(outputIndex, false)
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }
    }

    private fun configureH264Encoder(encoder: MediaCodec) {
        fun buildBaseFormat(withMainProfileAndCbr: Boolean): MediaFormat {
            return MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                VIDEO_WIDTH,
                VIDEO_HEIGHT
            ).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BITRATE)
                setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SEC)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, REPEAT_PREVIOUS_FRAME_US)
                setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                setInteger(MediaFormat.KEY_LATENCY, 0)
                if (withMainProfileAndCbr) {
                    setInteger(
                        MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                    )
                    setInteger(
                        MediaFormat.KEY_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AVCProfileMain
                    )
                    setInteger(
                        MediaFormat.KEY_LEVEL,
                        MediaCodecInfo.CodecProfileLevel.AVCLevel31
                    )
                }
            }
        }

        try {
            encoder.configure(buildBaseFormat(true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            logger.warning(TAG, "Perfil Main+CBR no aceptado directamente (${e.message}); usando formato compatible...")
            encoder.configure(buildBaseFormat(false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
    }

    /**
     * Codifica un bloque PCM silencioso (1024 muestras, 48 kHz, estéreo) con el codificador AAC-LC
     * del sistema para obtener un frame AAC 100% válido para el televisor Samsung.
     */
    private fun generateSilentAacRawFrame(): ByteArray? {
        var aacCodec: MediaCodec? = null
        return try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48_000, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192)
            }
            aacCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            aacCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aacCodec.start()

            val silentPcm = ByteArray(1024 * 2 * 2) // 1024 muestras * 2 canales * 16 bits
            val info = MediaCodec.BufferInfo()
            var result: ByteArray? = null

            for (attempt in 0 until 6) {
                val inIdx = aacCodec.dequeueInputBuffer(20_000L)
                if (inIdx >= 0) {
                    val inBuf = aacCodec.getInputBuffer(inIdx)
                    inBuf?.clear()
                    inBuf?.put(silentPcm)
                    aacCodec.queueInputBuffer(inIdx, 0, silentPcm.size, attempt * 21_333L, 0)
                }
                val outIdx = aacCodec.dequeueOutputBuffer(info, 20_000L)
                if (outIdx >= 0) {
                    val outBuf = aacCodec.getOutputBuffer(outIdx)
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (!isConfig && outBuf != null && info.size > 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        result = ByteArray(info.size).also { outBuf.get(it) }
                    }
                    aacCodec.releaseOutputBuffer(outIdx, false)
                    if (result != null) break
                }
            }
            result
        } catch (e: Exception) {
            logger.warning(TAG, "No se pudo generar AAC con MediaCodec (${e.message}); usando frame silencioso de respaldo.")
            null
        } finally {
            try {
                aacCodec?.stop()
            } catch (_: Exception) {
            }
            try {
                aacCodec?.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun extractAndCacheCsd(format: MediaFormat) {
        val csd0 = format.getByteBuffer("csd-0")
        val csd1 = format.getByteBuffer("csd-1")
        if (csd0 == null && csd1 == null) return

        val spsBytes = csd0?.let { buf ->
            val dup = buf.duplicate()
            ByteArray(dup.remaining()).also { dup.get(it) }
        } ?: ByteArray(0)

        val ppsBytes = csd1?.let { buf ->
            val dup = buf.duplicate()
            ByteArray(dup.remaining()).also { dup.get(it) }
        } ?: ByteArray(0)

        val combined = ByteArray(spsBytes.size + ppsBytes.size)
        System.arraycopy(spsBytes, 0, combined, 0, spsBytes.size)
        System.arraycopy(ppsBytes, 0, combined, spsBytes.size, ppsBytes.size)
        if (combined.isNotEmpty()) {
            muxer.setCodecConfig(combined)
        }
    }

    private fun cleanupResources() {
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        codec = null

        try {
            inputSurface?.release()
        } catch (_: Exception) {
        }
        inputSurface = null

        try {
            mediaProjection.unregisterCallback(projectionCallback)
        } catch (_: Exception) {
        }
        try {
            mediaProjection.stop()
        } catch (_: Exception) {
        }
    }
}
