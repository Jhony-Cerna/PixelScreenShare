package com.pixelscreenshare.app.streaming

import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Multiplexor FLV (video/x-flv) en Kotlin puro para transmisión de baja latencia
 * hacia televisores Samsung Serie J (UN32J4300DG).
 * Incluye video H.264 (AVCC) + audio AAC-LC 48 kHz estéreo.
 */
class FlvLiveMuxer : LiveStreamMuxer {
    companion object {
        private const val TAG_AUDIO = 8
        private const val TAG_VIDEO = 9
        private const val AAC_FRAME_MS = 21.333333
        private val FALLBACK_SILENT_AAC_RAW = byteArrayOf(0x21, 0x00, 0x00, 0x00, 0x00, 0x1C)
    }

    private var avcConfigRecord: ByteArray? = null
    private var silentAacRaw: ByteArray = FALLBACK_SILENT_AAC_RAW
    private val pendingRealAudioRaw = ConcurrentLinkedQueue<ByteArray>()
    private var basePtsUs: Long = -1L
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

    override fun enqueueRealAacAdtsFrame(adtsFrame: ByteArray) {
        if (adtsFrame.size <= 7) return
        val raw = adtsFrame.copyOfRange(7, adtsFrame.size)
        while (pendingRealAudioRaw.size >= 12) {
            pendingRealAudioRaw.poll()
        }
        pendingRealAudioRaw.offer(raw)
    }

    @Synchronized
    override fun reset() {
        basePtsUs = -1L
        nextAudioMs = 0.0
        pendingRealAudioRaw.clear()
    }

    @Synchronized
    override fun buildStreamHeader(): ByteArray {
        val out = ByteArrayOutputStream(256)
        // Cabecera FLV v1: flags=0x05 (audio + video), dataOffset=9
        out.write(byteArrayOf('F'.code.toByte(), 'L'.code.toByte(), 'V'.code.toByte(), 0x01, 0x05, 0x00, 0x00, 0x00, 0x09))
        writeUInt32(out, 0) // PreviousTagSize0 = 0

        // 1) AVC Sequence Header (timestamp = 0)
        avcConfigRecord?.let { avcC ->
            val videoSeq = ByteArrayOutputStream(5 + avcC.size)
            videoSeq.write(0x17) // keyframe (1) + AVC (7)
            videoSeq.write(0x00) // AVCPacketType = sequence header
            videoSeq.write(byteArrayOf(0x00, 0x00, 0x00)) // compositionTime = 0
            videoSeq.write(avcC)
            writeFlvTag(out, TAG_VIDEO, 0, videoSeq.toByteArray())
        }

        // 2) AAC Sequence Header (timestamp = 0)
        val audioSeq = byteArrayOf(
            0xAF.toByte(), // AAC(10), 44/48kHz(3), 16-bit(1), Stereo(1)
            0x00, // AACPacketType = sequence header
            AvcUtils.AAC_LC_48K_STEREO_CONFIG[0],
            AvcUtils.AAC_LC_48K_STEREO_CONFIG[1]
        )
        writeFlvTag(out, TAG_AUDIO, 0, audioSeq)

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
            nextAudioMs = 0.0
        }
        val tsMs = ((presentationTimeUs - basePtsUs) / 1_000L).coerceAtLeast(0L).toInt()
        val avcc = AvcUtils.annexBToAvcc(h264AnnexB)
        if (avcc.isEmpty()) return ByteArray(0)

        val out = ByteArrayOutputStream(avcc.size + 512)

        // Video tag
        val videoBody = ByteArray(5 + avcc.size)
        videoBody[0] = (if (isKeyFrame) 0x17 else 0x27).toByte()
        videoBody[1] = 0x01 // AVC NALU
        videoBody[2] = 0x00
        videoBody[3] = 0x00
        videoBody[4] = 0x00
        System.arraycopy(avcc, 0, videoBody, 5, avcc.size)
        writeFlvTag(out, TAG_VIDEO, tsMs, videoBody)

        // Audio AAC tags sincronizados al reloj de video
        var emitted = 0
        while (nextAudioMs <= tsMs.toDouble() && emitted < 10) {
            val rawAac = pendingRealAudioRaw.poll() ?: silentAacRaw
            val audioBody = ByteArray(2 + rawAac.size)
            audioBody[0] = 0xAF.toByte()
            audioBody[1] = 0x01 // AAC raw
            System.arraycopy(rawAac, 0, audioBody, 2, rawAac.size)
            writeFlvTag(out, TAG_AUDIO, nextAudioMs.toInt(), audioBody)
            nextAudioMs += AAC_FRAME_MS
            emitted++
        }

        return out.toByteArray()
    }

    private fun writeFlvTag(out: ByteArrayOutputStream, tagType: Int, timestampMs: Int, body: ByteArray) {
        val dataSize = body.size
        out.write(tagType and 0xFF)
        out.write((dataSize ushr 16) and 0xFF)
        out.write((dataSize ushr 8) and 0xFF)
        out.write(dataSize and 0xFF)
        out.write((timestampMs ushr 16) and 0xFF)
        out.write((timestampMs ushr 8) and 0xFF)
        out.write(timestampMs and 0xFF)
        out.write((timestampMs ushr 24) and 0xFF) // TimestampExtended
        out.write(0x00)
        out.write(0x00)
        out.write(0x00) // StreamID = 0
        out.write(body)
        writeUInt32(out, 11 + dataSize) // PreviousTagSize
    }

    private fun writeUInt32(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }
}
