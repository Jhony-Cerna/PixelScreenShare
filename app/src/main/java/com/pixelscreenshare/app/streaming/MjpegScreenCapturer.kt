package com.pixelscreenshare.app.streaming

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import com.pixelscreenshare.app.diagnostic.DiagnosticLogger
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Preajustes de resolución/calidad para el Modo Web Ultra-Rápido.
 */
enum class WebQualityPreset(
    val label: String,
    val width: Int,
    val height: Int,
    val jpegQuality: Int,
    val minFrameIntervalMs: Long
) {
    HD_720P(
        label = "HD 720p (Alta)",
        width = 1280,
        height = 720,
        jpegQuality = 82,
        minFrameIntervalMs = 62L // ~16 fps
    ),
    BALANCED_540P(
        label = "540p (Fluido)",
        width = 960,
        height = 540,
        jpegQuality = 74,
        minFrameIntervalMs = 50L // ~20 fps
    )
}

/**
 * Captura la pantalla del Pixel mediante MediaProjection + VirtualDisplay + ImageReader
 * y comprime frames JPEG para streaming web de ultra baja latencia (< 1 s).
 */
class MjpegScreenCapturer(
    private val mediaProjection: MediaProjection,
    private val densityDpi: Int,
    private val qualityPreset: WebQualityPreset = WebQualityPreset.HD_720P,
    private val logger: DiagnosticLogger,
    private val onJpegFrame: (ByteArray) -> Unit,
    private val onStoppedUnexpectedly: (String) -> Unit
) {
    companion object {
        private const val TAG = "WebCapture"
    }

    private val width = qualityPreset.width
    private val height = qualityPreset.height
    private val jpegQuality = qualityPreset.jpegQuality
    private val minFrameIntervalMs = qualityPreset.minFrameIntervalMs

    private val running = AtomicBoolean(false)
    private var handlerThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null

    private var reusablePaddedBitmap: Bitmap? = null
    private val jpegBuffer = ByteArrayOutputStream(128 * 1024)
    private var lastFrameEncodedMs = 0L
    private var firstFrameLogged = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (running.getAndSet(false)) {
                logger.warning(TAG, "Android detuvo MediaProjection (modo Web).")
                cleanupResources()
                onStoppedUnexpectedly("Captura Web detenida por el sistema")
            }
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return

        try {
            // Obligatorio en Android 14–17: registrar callback antes de createVirtualDisplay
            mediaProjection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

            val thread = HandlerThread("PixelScreenShare-WebCapture").apply { start() }
            val handler = Handler(thread.looper)
            handlerThread = thread
            captureHandler = handler

            val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            reader.setOnImageAvailableListener({ r -> processAvailableImage(r) }, handler)
            imageReader = reader

            virtualDisplay = mediaProjection.createVirtualDisplay(
                "PixelScreenShareWeb",
                width,
                height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler
            )

            logger.success(
                TAG,
                "Captura Web iniciada: ${width}x${height} JPEG (${qualityPreset.label}, calidad $jpegQuality)."
            )
        } catch (e: Exception) {
            running.set(false)
            logger.error(TAG, "Error iniciando captura Web: ${e.javaClass.simpleName}: ${e.message}")
            cleanupResources()
            throw e
        }
    }

    fun stop() {
        running.set(false)
        cleanupResources()
        logger.info(TAG, "Captura Web detenida.")
    }

    private fun processAvailableImage(reader: ImageReader) {
        if (!running.get()) return
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return

        try {
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastFrameEncodedMs < minFrameIntervalMs) {
                return
            }
            lastFrameEncodedMs = nowMs

            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * width
            val paddedWidth = width + rowPadding / pixelStride

            var padded = reusablePaddedBitmap
            if (padded == null || padded.width != paddedWidth || padded.height != height) {
                padded?.recycle()
                padded = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
                reusablePaddedBitmap = padded
            }

            buffer.rewind()
            padded.copyPixelsFromBuffer(buffer)

            jpegBuffer.reset()
            if (paddedWidth == width) {
                padded.compress(Bitmap.CompressFormat.JPEG, jpegQuality, jpegBuffer)
            } else {
                val cropped = Bitmap.createBitmap(padded, 0, 0, width, height)
                try {
                    cropped.compress(Bitmap.CompressFormat.JPEG, jpegQuality, jpegBuffer)
                } finally {
                    cropped.recycle()
                }
            }

            val bytes = jpegBuffer.toByteArray()
            if (!firstFrameLogged) {
                firstFrameLogged = true
                logger.success(TAG, "Primer frame JPEG Web listo (${bytes.size / 1024} KB).")
            }
            onJpegFrame(bytes)
        } catch (e: Exception) {
            if (running.get()) {
                logger.warning(TAG, "Error comprimiendo frame Web: ${e.message}")
            }
        } finally {
            try {
                image.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun cleanupResources() {
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        try {
            handlerThread?.quitSafely()
        } catch (_: Exception) {
        }
        handlerThread = null
        captureHandler = null

        reusablePaddedBitmap?.recycle()
        reusablePaddedBitmap = null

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
