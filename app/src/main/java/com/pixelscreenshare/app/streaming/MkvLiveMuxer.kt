package com.pixelscreenshare.app.streaming

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Multiplexor Matroska (video/x-mkv) en Kotlin puro para streaming en vivo
 * con tamaño desconocido (EBML live segment) hacia televisores Samsung DLNA.
 * Incluye Track 1 Video (V_MPEG4/ISO/AVC 1280x720) + Track 2 Audio (A_AAC 48 kHz estéreo).
 */
class MkvLiveMuxer(
    private val width: Int = ScreenCaptureEncoder.VIDEO_WIDTH,
    private val height: Int = ScreenCaptureEncoder.VIDEO_HEIGHT
) : LiveStreamMuxer {
    companion object {
        private const val AAC_FRAME_MS = 21.333333
        private val FALLBACK_SILENT_AAC_RAW = byteArrayOf(0x21, 0x00, 0x00, 0x00, 0x00, 0x1C)
        private val UNKNOWN_SIZE_8 = byteArrayOf(
            0x01, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()
        )
    }

    private var avcConfigRecord: ByteArray? = null
    private var silentAacRaw: ByteArray = FALLBACK_SILENT_AAC_RAW
    private var basePtsUs: Long = -1L
    private var clusterStartMs: Long = -1L
    private var nextAudioMs: Double = 0.0

    @Synchronized
    override fun setCodecConfig(spsPpsAnnexB: ByteArray) {
        avcConfigRecord = AvcUtils.buildAvcDecoderConfigRecord(spsPpsAnnexB)
    }

    @Synchronized
    override fun setSilentAacRawFrame(rawAacBytes: ByteArray) {
        if (rawAacBytes.isNotEmpty()) {
            silentAacRaw = rawAacBytes.copyOf()
        }
    }

    @Synchronized
    override fun reset() {
        basePtsUs = -1L
        clusterStartMs = -1L
        nextAudioMs = 0.0
    }

    @Synchronized
    override fun buildStreamHeader(): ByteArray {
        val out = ByteArrayOutputStream(512)

        // 1) EBML Header (0x1A45DFA3)
        val ebmlBody = ByteArrayOutputStream().apply {
            writeUIntElement(this, 0x4286, 1) // EBMLVersion
            writeUIntElement(this, 0x42F7, 1) // EBMLReadVersion
            writeUIntElement(this, 0x42F2, 4) // EBMLMaxIDLength
            writeUIntElement(this, 0x42F3, 8) // EBMLMaxSizeLength
            writeStringElement(this, 0x4282, "matroska") // DocType
            writeUIntElement(this, 0x4287, 2) // DocTypeVersion
            writeUIntElement(this, 0x4285, 2) // DocTypeReadVersion
        }.toByteArray()
        writeElement(out, 0x1A45DFA3, ebmlBody)

        // 2) Segment (0x18538067) con tamaño desconocido (streaming continuo)
        writeId(out, 0x18538067)
        out.write(UNKNOWN_SIZE_8)

        // 3) Segment Info (0x1549A966): TimecodeScale = 1,000,000 ns (1 ms)
        val infoBody = ByteArrayOutputStream().apply {
            writeUIntElement(this, 0x2AD7B1, 1_000_000L)
            writeStringElement(this, 0x4D80, "PixelScreenShare")
            writeStringElement(this, 0x5741, "PixelScreenShare")
        }.toByteArray()
        writeElement(out, 0x1549A966, infoBody)

        // 4) Tracks (0x1654AE6B): Track 1 Video H.264 + Track 2 Audio AAC
        val videoSettings = ByteArrayOutputStream().apply {
            writeUIntElement(this, 0xB0, width.toLong()) // PixelWidth
            writeUIntElement(this, 0xBA, height.toLong()) // PixelHeight
        }.toByteArray()

        val videoTrack = ByteArrayOutputStream().apply {
            writeUIntElement(this, 0xD7, 1) // TrackNumber
            writeUIntElement(this, 0x73C5, 1) // TrackUID
            writeUIntElement(this, 0x83, 1) // TrackType = video
            writeUIntElement(this, 0x9C, 0) // FlagLacing = 0
            writeStringElement(this, 0x86, "V_MPEG4/ISO/AVC") // CodecID
            avcConfigRecord?.let { avcC ->
                writeElement(this, 0x63A2, avcC) // CodecPrivate
            }
            writeElement(this, 0xE0, videoSettings) // Video
        }.toByteArray()

        val audioSettings = ByteArrayOutputStream().apply {
            writeFloat64Element(this, 0xB5, 48000.0) // SamplingFrequency
            writeUIntElement(this, 0x9F, 2) // Channels
        }.toByteArray()

        val audioTrack = ByteArrayOutputStream().apply {
            writeUIntElement(this, 0xD7, 2) // TrackNumber
            writeUIntElement(this, 0x73C5, 2) // TrackUID
            writeUIntElement(this, 0x83, 2) // TrackType = audio
            writeUIntElement(this, 0x9C, 0) // FlagLacing = 0
            writeStringElement(this, 0x86, "A_AAC") // CodecID
            writeElement(this, 0x63A2, AvcUtils.AAC_LC_48K_STEREO_CONFIG) // CodecPrivate
            writeElement(this, 0xE1, audioSettings) // Audio
        }.toByteArray()

        val tracksBody = ByteArrayOutputStream().apply {
            writeElement(this, 0xAE, videoTrack)
            writeElement(this, 0xAE, audioTrack)
        }.toByteArray()
        writeElement(out, 0x1654AE6B, tracksBody)

        return out.toByteArray()
    }

    @Synchronized
    override fun muxVideoFrame(
        h264AnnexB: ByteArray,
        presentationTimeUs: Long,
        isKeyFrame: Boolean
    ): ByteArray {
        if (basePtsUs < 0L) {
            basePtsUs = presentationTimeUs
            clusterStartMs = -1L
            nextAudioMs = 0.0
        }
        val tsMs = ((presentationTimeUs - basePtsUs) / 1_000L).coerceAtLeast(0L)
        val avcc = AvcUtils.annexBToAvcc(h264AnnexB)
        if (avcc.isEmpty()) return ByteArray(0)

        val out = ByteArrayOutputStream(avcc.size + 512)

        // Abrir nuevo Cluster en cada keyframe o si el offset supera 30 s
        if (isKeyFrame || clusterStartMs < 0L || (tsMs - clusterStartMs) > 30_000L) {
            clusterStartMs = tsMs
            writeId(out, 0x1F43B675) // Cluster
            out.write(UNKNOWN_SIZE_8)
            writeUIntElement(out, 0xE7, clusterStartMs) // Timecode
        }

        // Video SimpleBlock (Track 1)
        val relVideoMs = (tsMs - clusterStartMs).coerceIn(0L, 32767L).toInt()
        writeSimpleBlock(out, trackNumber = 1, relTimecodeMs = relVideoMs, keyFrame = isKeyFrame, data = avcc)

        // Audio SimpleBlocks (Track 2)
        var emitted = 0
        while (nextAudioMs <= tsMs.toDouble() && emitted < 10) {
            val relAudioMs = (nextAudioMs.toLong() - clusterStartMs).coerceIn(-32768L, 32767L).toInt()
            writeSimpleBlock(out, trackNumber = 2, relTimecodeMs = relAudioMs, keyFrame = true, data = silentAacRaw)
            nextAudioMs += AAC_FRAME_MS
            emitted++
        }

        return out.toByteArray()
    }

    private fun writeSimpleBlock(
        out: ByteArrayOutputStream,
        trackNumber: Int,
        relTimecodeMs: Int,
        keyFrame: Boolean,
        data: ByteArray
    ) {
        val blockSize = 4 + data.size
        writeId(out, 0xA3) // SimpleBlock
        writeVintSize(out, blockSize.toLong())
        out.write(0x80 or (trackNumber and 0x7F)) // Track number VINT (1 byte)
        out.write((relTimecodeMs ushr 8) and 0xFF)
        out.write(relTimecodeMs and 0xFF)
        out.write(if (keyFrame) 0x80 else 0x00) // Flags: keyframe bit
        out.write(data)
    }

    private fun writeElement(out: ByteArrayOutputStream, id: Int, payload: ByteArray) {
        writeId(out, id)
        writeVintSize(out, payload.size.toLong())
        out.write(payload)
    }

    private fun writeUIntElement(out: ByteArrayOutputStream, id: Int, value: Long) {
        val bytes = when {
            value <= 0xFFL -> byteArrayOf(value.toByte())
            value <= 0xFFFFL -> byteArrayOf((value ushr 8).toByte(), value.toByte())
            value <= 0xFFFFFFL -> byteArrayOf((value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())
            else -> byteArrayOf(
                (value ushr 24).toByte(),
                (value ushr 16).toByte(),
                (value ushr 8).toByte(),
                value.toByte()
            )
        }
        writeElement(out, id, bytes)
    }

    private fun writeFloat64Element(out: ByteArrayOutputStream, id: Int, value: Double) {
        val bits = java.lang.Double.doubleToRawLongBits(value)
        val bytes = ByteArray(8) { i -> ((bits ushr (56 - i * 8)) and 0xFF).toByte() }
        writeElement(out, id, bytes)
    }

    private fun writeStringElement(out: ByteArrayOutputStream, id: Int, text: String) {
        writeElement(out, id, text.toByteArray(StandardCharsets.UTF_8))
    }

    private fun writeId(out: ByteArrayOutputStream, id: Int) {
        when {
            id <= 0xFF -> out.write(id)
            id <= 0xFFFF -> {
                out.write((id ushr 8) and 0xFF)
                out.write(id and 0xFF)
            }
            id <= 0xFFFFFF -> {
                out.write((id ushr 16) and 0xFF)
                out.write((id ushr 8) and 0xFF)
                out.write(id and 0xFF)
            }
            else -> {
                out.write((id ushr 24) and 0xFF)
                out.write((id ushr 16) and 0xFF)
                out.write((id ushr 8) and 0xFF)
                out.write(id and 0xFF)
            }
        }
    }

    private fun writeVintSize(out: ByteArrayOutputStream, size: Long) {
        when {
            size < 0x7FL -> out.write((0x80L or size).toInt())
            size < 0x3FFFL -> {
                out.write((0x40L or (size ushr 8)).toInt())
                out.write((size and 0xFFL).toInt())
            }
            size < 0x1FFFFFL -> {
                out.write((0x20L or (size ushr 16)).toInt())
                out.write(((size ushr 8) and 0xFFL).toInt())
                out.write((size and 0xFFL).toInt())
            }
            else -> {
                out.write((0x10L or (size ushr 24)).toInt())
                out.write(((size ushr 16) and 0xFFL).toInt())
                out.write(((size ushr 8) and 0xFFL).toInt())
                out.write((size and 0xFFL).toInt())
            }
        }
    }
}
