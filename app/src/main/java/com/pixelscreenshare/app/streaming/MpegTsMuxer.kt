package com.pixelscreenshare.app.streaming

import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Multiplexor ligero ISO/IEC 13818-1 (MPEG-TS, paquetes de 188 bytes) en Kotlin puro
 * para empaquetar video H.264 (AVC) + audio AAC-LC (ADTS) en tiempo real hacia
 * televisores Samsung DLNA (perfil AVC_TS_MP_HD_AAC_ISO).
 *
 * - PAT en PID 0x0000
 * - PMT en PID 0x1000:
 *     • Video H.264 (stream_type 0x1B) en PID 0x0100
 *     • Audio AAC ADTS (stream_type 0x0F) en PID 0x0101
 * - Relleno CBR con paquetes nulos (PID 0x1FFF) para llenar rápido el buffer HTTP del TV
 *   y evitar los ~30s de retardo que provoca VBR en reproductores DLNA Samsung.
 */
class MpegTsMuxer(
    private val targetVideoEsBitrateBps: Long = 6_000_000L // 6 Mbps reales dentro de PID 0x0100 (H.264 Filler NAL 0x0C)
) : LiveStreamMuxer {
    companion object {
        const val TS_PACKET_SIZE = 188
        private const val SYNC_BYTE = 0x47

        private const val PAT_PID = 0x0000
        private const val PMT_PID = 0x1000
        private const val VIDEO_PID = 0x0100
        private const val AUDIO_PID = 0x0101

        private const val STREAM_TYPE_H264 = 0x1B
        private const val STREAM_TYPE_AAC_ADTS = 0x0F

        private const val PES_VIDEO_STREAM_ID = 0xE0
        private const val PES_AUDIO_STREAM_ID = 0xC0

        // 1024 muestras @ 48 kHz = 21.333... ms = exactamente 1920 ticks en reloj de 90 kHz
        private const val AAC_FRAME_DURATION_90K = 1920L

        private val H264_AUD_NAL = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x09, 0xF0.toByte())

        // Paquete nulo estándar MPEG-TS (PID 0x1FFF): el demux hardware del TV lo descarta al vuelo
        private val NULL_TS_PACKET = ByteArray(TS_PACKET_SIZE) { 0xFF.toByte() }.apply {
            this[0] = SYNC_BYTE.toByte()
            this[1] = 0x1F
            this[2] = 0xFF.toByte()
            this[3] = 0x10
        }

        // Frame AAC-LC raw silencioso de respaldo (48 kHz estéreo, CPE max_sfb=0 + ID_END)
        private val FALLBACK_SILENT_AAC_RAW = byteArrayOf(0x21, 0x00, 0x00, 0x00, 0x00, 0x1C)

        private val CRC32_TABLE = IntArray(256).apply {
            for (i in 0 until 256) {
                var crc = i shl 24
                for (bit in 0 until 8) {
                    crc = if ((crc and 0x80000000.toInt()) != 0) {
                        (crc shl 1) xor 0x04C11DB7
                    } else {
                        crc shl 1
                    }
                }
                this[i] = crc
            }
        }
    }

    private var patContinuity = 0
    private var pmtContinuity = 0
    private var videoContinuity = 0
    private var audioContinuity = 0

    private var cachedSpsPps: ByteArray? = null
    private var silentAdtsFrame: ByteArray = wrapAdtsHeader(FALLBACK_SILENT_AAC_RAW)
    private val pendingRealAudioFrames = ConcurrentLinkedQueue<ByteArray>()

    private var basePtsUs: Long = -1L
    private var lastFramePtsUs: Long = -1L
    private var nextAudioPts90k: Long = -1L
    private var videoEsBytesBudget: Long = 0L

    /**
     * Guarda SPS/PPS (Annex-B) para inyectarlos antes de cada keyframe IDR.
     */
    @Synchronized
    override fun setCodecConfig(spsPpsAnnexB: ByteArray) {
        cachedSpsPps = spsPpsAnnexB.copyOf()
    }

    /**
     * Configura un frame AAC-LC raw (48 kHz estéreo) generado por MediaCodec de Android
     * para envolverlo con cabecera ADTS y emitir pista de audio válida.
     */
    @Synchronized
    override fun setSilentAacRawFrame(rawAacBytes: ByteArray) {
        if (rawAacBytes.isNotEmpty()) {
            silentAdtsFrame = wrapAdtsHeader(rawAacBytes)
        }
    }

    /**
     * Encola un frame AAC-LC ADTS real capturado por AudioPlaybackCapture.
     * Mantiene un máximo de ~12 frames (~250 ms) para que el audio nunca se atrase respecto al video.
     */
    override fun enqueueRealAacAdtsFrame(adtsFrame: ByteArray) {
        if (adtsFrame.size < 8) return
        while (pendingRealAudioFrames.size >= 12) {
            pendingRealAudioFrames.poll()
        }
        pendingRealAudioFrames.offer(adtsFrame)
    }

    @Synchronized
    override fun reset() {
        patContinuity = 0
        pmtContinuity = 0
        videoContinuity = 0
        audioContinuity = 0
        basePtsUs = -1L
        lastFramePtsUs = -1L
        nextAudioPts90k = -1L
        videoEsBytesBudget = 0L
        pendingRealAudioFrames.clear()
    }

    override fun buildStreamHeader(): ByteArray = ByteArray(0)

    /**
     * Empaqueta un Access Unit H.264 + los frames de audio AAC sincronizados +
     * relleno CBR con paquetes nulos (PID 0x1FFF) en paquetes MPEG-TS de 188 bytes.
     */
    @Synchronized
    override fun muxVideoFrame(
        h264AnnexB: ByteArray,
        presentationTimeUs: Long,
        isKeyFrame: Boolean
    ): ByteArray {
        val h264Data = h264AnnexB
        if (basePtsUs < 0L) {
            basePtsUs = presentationTimeUs
        }
        val deltaUs = if (lastFramePtsUs >= 0L) {
            (presentationTimeUs - lastFramePtsUs).coerceIn(10_000L, 250_000L)
        } else {
            33_333L
        }
        lastFramePtsUs = presentationTimeUs

        val relPtsUs = (presentationTimeUs - basePtsUs).coerceAtLeast(0L)
        // Reloj MPEG-TS a 90 kHz (+ 100 ms de margen entre PCR y PTS)
        val pcr90k = ((relPtsUs * 90L) / 1000L) and 0x1_FFFF_FFFFL
        val pts90k = (pcr90k + 9_000L) and 0x1_FFFF_FFFFL

        if (nextAudioPts90k < 0L) {
            nextAudioPts90k = pts90k
        }

        val out = ByteArrayOutputStream(maxOf(h264Data.size + 4096, 36_000))

        if (isKeyFrame) {
            out.write(buildPatPacket())
            out.write(buildPmtPacket())
        }

        // 1) Paquetes de video H.264 (PID 0x0100) con PCR + relleno H.264 Filler NAL (0x0C) si falta bitrate ES
        val fillerBytes = computeVideoEsFillerBytes(deltaUs, h264Data.size)
        val accessUnit = buildAccessUnitPayload(h264Data, isKeyFrame, fillerBytes)
        val videoPes = buildVideoPesPacket(accessUnit, pts90k)
        writePesAsTsPackets(
            out = out,
            pid = VIDEO_PID,
            pesData = videoPes,
            includePcr = true,
            pcrBase90k = pcr90k,
            randomAccess = isKeyFrame,
            nextContinuity = { nextVideoContinuity() }
        )

        // 2) Paquetes de audio AAC-LC ADTS (PID 0x0101) sincronizados al reloj del video:
        //    usa audio real de AudioPlaybackCapture cuando está disponible, o silencio válido como respaldo.
        var audioFramesEmitted = 0
        while (nextAudioPts90k <= pts90k && audioFramesEmitted < 10) {
            val adtsFrame = pendingRealAudioFrames.poll() ?: silentAdtsFrame
            val audioPes = buildAudioPesPacket(adtsFrame, nextAudioPts90k)
            writePesAsTsPackets(
                out = out,
                pid = AUDIO_PID,
                pesData = audioPes,
                includePcr = false,
                pcrBase90k = 0L,
                randomAccess = true,
                nextContinuity = { nextAudioContinuity() }
            )
            nextAudioPts90k = (nextAudioPts90k + AAC_FRAME_DURATION_90K) and 0x1_FFFF_FFFFL
            audioFramesEmitted++
        }
        // Si hubo una pausa larga de video (> 250 ms), resincronizar el reloj de audio al video
        if (pts90k > nextAudioPts90k + 22_500L) {
            nextAudioPts90k = pts90k
        }

        return out.toByteArray()
    }

    /**
     * Calcula cuántos bytes de H.264 Filler Data NAL (0x0C) agregar al Access Unit actual
     * usando un token-bucket exacto para sostener [targetVideoEsBitrateBps] dentro del PID de video.
     */
    private fun computeVideoEsFillerBytes(deltaUs: Long, actualVideoBytes: Int): Int {
        if (targetVideoEsBitrateBps <= 0L) return 0
        val earned = (deltaUs * targetVideoEsBitrateBps) / 8_000_000L
        videoEsBytesBudget = (videoEsBytesBudget + earned - actualVideoBytes)
            .coerceIn(-150_000L, 180_000L)
        if (videoEsBytesBudget < 64L) return 0
        val toPad = videoEsBytesBudget.coerceAtMost(120_000L).toInt()
        videoEsBytesBudget -= toPad
        return toPad
    }

    private fun wrapAdtsHeader(rawAac: ByteArray): ByteArray {
        val frameLength = 7 + rawAac.size
        // AAC-LC (profile=1), 48 kHz (freqIdx=3), 2 canales estéreo (chanCfg=2)
        val header = ByteArray(7)
        header[0] = 0xFF.toByte()
        header[1] = 0xF1.toByte()
        header[2] = 0x4C.toByte() // (1 << 6) | (3 << 2) | (2 >> 2)
        header[3] = (0x80 or ((frameLength ushr 11) and 0x03)).toByte()
        header[4] = ((frameLength ushr 3) and 0xFF).toByte()
        header[5] = (((frameLength and 0x07) shl 5) or 0x1F).toByte()
        header[6] = 0xFC.toByte()

        val result = ByteArray(frameLength)
        System.arraycopy(header, 0, result, 0, 7)
        System.arraycopy(rawAac, 0, result, 7, rawAac.size)
        return result
    }

    private fun buildAccessUnitPayload(
        h264Data: ByteArray,
        isKeyFrame: Boolean,
        fillerPayloadBytes: Int
    ): ByteArray {
        val needsAud = !startsWithAudNal(h264Data)
        val spsPps = if (isKeyFrame && !containsSpsNal(h264Data)) cachedSpsPps else null
        // H.264 Filler Data NAL estándar (ISO/IEC 14496-10): 00 00 00 01 0C [FF * N] 80
        val fillerNalSize = if (fillerPayloadBytes > 0) 6 + fillerPayloadBytes else 0

        if (!needsAud && spsPps == null && fillerNalSize == 0) {
            return h264Data
        }

        val totalSize = (if (needsAud) H264_AUD_NAL.size else 0) +
                (spsPps?.size ?: 0) +
                h264Data.size +
                fillerNalSize
        val result = ByteArray(totalSize)
        var offset = 0
        if (needsAud) {
            System.arraycopy(H264_AUD_NAL, 0, result, offset, H264_AUD_NAL.size)
            offset += H264_AUD_NAL.size
        }
        if (spsPps != null) {
            System.arraycopy(spsPps, 0, result, offset, spsPps.size)
            offset += spsPps.size
        }
        System.arraycopy(h264Data, 0, result, offset, h264Data.size)
        offset += h264Data.size

        if (fillerNalSize > 0) {
            result[offset] = 0x00
            result[offset + 1] = 0x00
            result[offset + 2] = 0x00
            result[offset + 3] = 0x01
            result[offset + 4] = 0x0C // NAL_UNIT_FILLER_DATA (type 12)
            result.fill(0xFF.toByte(), offset + 5, offset + 5 + fillerPayloadBytes)
            result[offset + 5 + fillerPayloadBytes] = 0x80.toByte() // rbsp_trailing_bits
        }
        return result
    }

    private fun startsWithAudNal(data: ByteArray): Boolean {
        if (data.size >= 5 && data[0] == 0.toByte() && data[1] == 0.toByte() &&
            data[2] == 0.toByte() && data[3] == 1.toByte() && (data[4].toInt() and 0x1F) == 9
        ) {
            return true
        }
        if (data.size >= 4 && data[0] == 0.toByte() && data[1] == 0.toByte() &&
            data[2] == 1.toByte() && (data[3].toInt() and 0x1F) == 9
        ) {
            return true
        }
        return false
    }

    private fun containsSpsNal(data: ByteArray): Boolean {
        val limit = minOf(data.size - 4, 64)
        var i = 0
        while (i < limit) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                if (data[i + 2] == 1.toByte() && (data[i + 3].toInt() and 0x1F) == 7) {
                    return true
                }
                if (i + 4 < data.size && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() &&
                    (data[i + 4].toInt() and 0x1F) == 7
                ) {
                    return true
                }
            }
            i++
        }
        return false
    }

    private fun buildVideoPesPacket(payload: ByteArray, pts90k: Long): ByteArray {
        val headerSize = 14
        val pes = ByteArray(headerSize + payload.size)

        pes[0] = 0x00
        pes[1] = 0x00
        pes[2] = 0x01
        pes[3] = PES_VIDEO_STREAM_ID.toByte()

        // PES_packet_length = 0 (estándar para video sin límite en TS)
        pes[4] = 0x00
        pes[5] = 0x00

        pes[6] = 0x84.toByte()
        pes[7] = 0x80.toByte() // solo PTS
        pes[8] = 0x05

        writePts(pes, 9, pts90k)
        System.arraycopy(payload, 0, pes, headerSize, payload.size)
        return pes
    }

    private fun buildAudioPesPacket(adtsPayload: ByteArray, pts90k: Long): ByteArray {
        val headerSize = 14
        val pes = ByteArray(headerSize + adtsPayload.size)

        pes[0] = 0x00
        pes[1] = 0x00
        pes[2] = 0x01
        pes[3] = PES_AUDIO_STREAM_ID.toByte()

        // Para audio en MPEG-TS el PES_packet_length DEBE ser exacto (3 + 5 + payload)
        val pesLen = 8 + adtsPayload.size
        pes[4] = ((pesLen ushr 8) and 0xFF).toByte()
        pes[5] = (pesLen and 0xFF).toByte()

        pes[6] = 0x80.toByte()
        pes[7] = 0x80.toByte() // solo PTS
        pes[8] = 0x05

        writePts(pes, 9, pts90k)
        System.arraycopy(adtsPayload, 0, pes, headerSize, adtsPayload.size)
        return pes
    }

    private fun writePts(pes: ByteArray, offset: Int, pts90k: Long) {
        pes[offset] = (0x21 or (((pts90k ushr 30) and 0x07).toInt() shl 1)).toByte()
        pes[offset + 1] = ((pts90k ushr 22) and 0xFF).toByte()
        pes[offset + 2] = (0x01 or (((pts90k ushr 15) and 0x7F).toInt() shl 1)).toByte()
        pes[offset + 3] = ((pts90k ushr 7) and 0xFF).toByte()
        pes[offset + 4] = (0x01 or ((pts90k and 0x7F).toInt() shl 1)).toByte()
    }

    private fun writePesAsTsPackets(
        out: ByteArrayOutputStream,
        pid: Int,
        pesData: ByteArray,
        includePcr: Boolean,
        pcrBase90k: Long,
        randomAccess: Boolean,
        nextContinuity: () -> Int
    ) {
        var offset = 0
        var firstPacket = true

        while (offset < pesData.size) {
            val packet = ByteArray(TS_PACKET_SIZE)
            packet[0] = SYNC_BYTE.toByte()

            val pusi = if (firstPacket) 0x40 else 0x00
            packet[1] = (pusi or ((pid ushr 8) and 0x1F)).toByte()
            packet[2] = (pid and 0xFF).toByte()

            val remaining = pesData.size - offset
            val cc = nextContinuity()

            val needPcr = firstPacket && includePcr
            val minAdaptationBytes = if (needPcr) 8 else 0
            val maxPayloadWithMinAdapt = TS_PACKET_SIZE - 4 - minAdaptationBytes

            if (needPcr || remaining < TS_PACKET_SIZE - 4) {
                packet[3] = (0x30 or (cc and 0x0F)).toByte()

                val payloadBytes = minOf(remaining, maxPayloadWithMinAdapt)
                val adaptationTotal = TS_PACKET_SIZE - 4 - payloadBytes
                val adaptationLength = adaptationTotal - 1
                packet[4] = adaptationLength.toByte()

                if (adaptationLength > 0) {
                    var flags = 0x00
                    if (firstPacket && randomAccess) flags = flags or 0x40
                    if (needPcr) flags = flags or 0x10
                    packet[5] = flags.toByte()

                    var fillStart = 6
                    if (needPcr) {
                        writePcr(packet, 6, pcrBase90k)
                        fillStart = 12
                    }
                    for (i in fillStart until (4 + adaptationTotal)) {
                        packet[i] = 0xFF.toByte()
                    }
                }

                System.arraycopy(pesData, offset, packet, 4 + adaptationTotal, payloadBytes)
                offset += payloadBytes
            } else {
                packet[3] = (0x10 or (cc and 0x0F)).toByte()
                System.arraycopy(pesData, offset, packet, 4, TS_PACKET_SIZE - 4)
                offset += TS_PACKET_SIZE - 4
            }

            out.write(packet)
            firstPacket = false
        }
    }

    private fun writePcr(packet: ByteArray, offset: Int, pcrBase90k: Long) {
        packet[offset] = ((pcrBase90k ushr 25) and 0xFF).toByte()
        packet[offset + 1] = ((pcrBase90k ushr 17) and 0xFF).toByte()
        packet[offset + 2] = ((pcrBase90k ushr 9) and 0xFF).toByte()
        packet[offset + 3] = ((pcrBase90k ushr 1) and 0xFF).toByte()
        packet[offset + 4] = ((((pcrBase90k and 0x01).toInt()) shl 7) or 0x7E).toByte()
        packet[offset + 5] = 0x00
    }

    private fun buildPatPacket(): ByteArray {
        val section = ByteArray(16)
        section[0] = 0x00
        section[1] = 0xB0.toByte()
        section[2] = 0x0D
        section[3] = 0x00
        section[4] = 0x01
        section[5] = 0xC1.toByte()
        section[6] = 0x00
        section[7] = 0x00
        section[8] = 0x00
        section[9] = 0x01
        section[10] = (0xE0 or ((PMT_PID ushr 8) and 0x1F)).toByte()
        section[11] = (PMT_PID and 0xFF).toByte()

        val crc = crc32Mpeg2(section, 0, 12)
        section[12] = ((crc ushr 24) and 0xFF).toByte()
        section[13] = ((crc ushr 16) and 0xFF).toByte()
        section[14] = ((crc ushr 8) and 0xFF).toByte()
        section[15] = (crc and 0xFF).toByte()

        return wrapPsiInTsPacket(PAT_PID, nextPatContinuity(), section)
    }

    private fun buildPmtPacket(): ByteArray {
        // 22 bytes de datos + 4 bytes CRC32 = 26 bytes totales (section_length = 23 = 0x17)
        val section = ByteArray(26)
        section[0] = 0x02 // table_id = PMT
        section[1] = 0xB0.toByte()
        section[2] = 0x17 // section_length = 9 + 5(video) + 5(audio) + 4(CRC) = 23
        section[3] = 0x00
        section[4] = 0x01 // program_number = 1
        section[5] = 0xC1.toByte()
        section[6] = 0x00
        section[7] = 0x00
        // PCR_PID = VIDEO_PID (0x0100)
        section[8] = (0xE0 or ((VIDEO_PID ushr 8) and 0x1F)).toByte()
        section[9] = (VIDEO_PID and 0xFF).toByte()
        // program_info_length = 0
        section[10] = 0xF0.toByte()
        section[11] = 0x00

        // Stream 1: Video H.264 / AVC (0x1B) en PID 0x0100
        section[12] = STREAM_TYPE_H264.toByte()
        section[13] = (0xE0 or ((VIDEO_PID ushr 8) and 0x1F)).toByte()
        section[14] = (VIDEO_PID and 0xFF).toByte()
        section[15] = 0xF0.toByte()
        section[16] = 0x00

        // Stream 2: Audio AAC ADTS (0x0F) en PID 0x0101
        section[17] = STREAM_TYPE_AAC_ADTS.toByte()
        section[18] = (0xE0 or ((AUDIO_PID ushr 8) and 0x1F)).toByte()
        section[19] = (AUDIO_PID and 0xFF).toByte()
        section[20] = 0xF0.toByte()
        section[21] = 0x00

        val crc = crc32Mpeg2(section, 0, 22)
        section[22] = ((crc ushr 24) and 0xFF).toByte()
        section[23] = ((crc ushr 16) and 0xFF).toByte()
        section[24] = ((crc ushr 8) and 0xFF).toByte()
        section[25] = (crc and 0xFF).toByte()

        return wrapPsiInTsPacket(PMT_PID, nextPmtContinuity(), section)
    }

    private fun wrapPsiInTsPacket(pid: Int, cc: Int, section: ByteArray): ByteArray {
        val packet = ByteArray(TS_PACKET_SIZE) { 0xFF.toByte() }
        packet[0] = SYNC_BYTE.toByte()
        packet[1] = (0x40 or ((pid ushr 8) and 0x1F)).toByte()
        packet[2] = (pid and 0xFF).toByte()
        packet[3] = (0x10 or (cc and 0x0F)).toByte()
        packet[4] = 0x00
        System.arraycopy(section, 0, packet, 5, section.size)
        return packet
    }

    private fun crc32Mpeg2(data: ByteArray, offset: Int, length: Int): Int {
        var crc = 0xFFFFFFFF.toInt()
        for (i in offset until offset + length) {
            val idx = ((crc ushr 24) xor (data[i].toInt() and 0xFF)) and 0xFF
            crc = (crc shl 8) xor CRC32_TABLE[idx]
        }
        return crc
    }

    private fun nextPatContinuity(): Int {
        val v = patContinuity
        patContinuity = (patContinuity + 1) and 0x0F
        return v
    }

    private fun nextPmtContinuity(): Int {
        val v = pmtContinuity
        pmtContinuity = (pmtContinuity + 1) and 0x0F
        return v
    }

    private fun nextVideoContinuity(): Int {
        val v = videoContinuity
        videoContinuity = (videoContinuity + 1) and 0x0F
        return v
    }

    private fun nextAudioContinuity(): Int {
        val v = audioContinuity
        audioContinuity = (audioContinuity + 1) and 0x0F
        return v
    }
}
