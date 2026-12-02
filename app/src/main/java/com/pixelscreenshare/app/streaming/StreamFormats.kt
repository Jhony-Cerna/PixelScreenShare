package com.pixelscreenshare.app.streaming

import java.io.ByteArrayOutputStream

/**
 * Contenedores soportados por el Samsung UN32J4300DG para streaming en vivo.
 */
enum class StreamContainer(
    val shortLabel: String,
    val extension: String,
    val mimeType: String,
    val dlnaProfile: String
) {
    MPEG_TS(
        shortLabel = "MPEG-TS (Cine + Audio)",
        extension = "ts",
        mimeType = "video/mpeg",
        dlnaProfile = "DLNA.ORG_PN=AVC_TS_MP_HD_AAC_ISO;DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=81100000000000000000000000000000"
    ),
    FLV(
        shortLabel = "FLV",
        extension = "flv",
        mimeType = "video/x-flv",
        dlnaProfile = "*"
    )
}

/**
 * Interfaz común para los multiplexores de streaming en vivo (MPEG-TS, FLV).
 */
interface LiveStreamMuxer {
    fun setCodecConfig(spsPpsAnnexB: ByteArray)
    fun setSilentAacRawFrame(rawAacBytes: ByteArray)
    fun enqueueRealAacAdtsFrame(adtsFrame: ByteArray) {}
    fun reset()
    fun buildStreamHeader(): ByteArray
    fun muxVideoFrame(h264AnnexB: ByteArray, presentationTimeUs: Long, isKeyFrame: Boolean): ByteArray
}

/**
 * Utilidades Annex-B <-> AVCC para contenedores FLV y Matroska (MKV).
 */
object AvcUtils {
    // AudioSpecificConfig ISO 14496-3 para AAC-LC, 48 kHz (idx=3), 2 canales estéreo
    val AAC_LC_48K_STEREO_CONFIG = byteArrayOf(0x11, 0x90.toByte())

    /**
     * Extrae todas las unidades NAL (sin el start code 00 00 01 / 00 00 00 01) de un buffer Annex-B.
     */
    fun splitAnnexBNals(data: ByteArray): List<ByteArray> {
        val starts = mutableListOf<Pair<Int, Int>>() // (startCodePos, nalDataStart)
        var i = 0
        while (i + 3 < data.size) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                if (data[i + 2] == 1.toByte()) {
                    starts.add(i to (i + 3))
                    i += 3
                    continue
                } else if (data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                    starts.add(i to (i + 4))
                    i += 4
                    continue
                }
            }
            i++
        }

        if (starts.isEmpty()) {
            return if (data.isNotEmpty()) listOf(data) else emptyList()
        }

        val nals = ArrayList<ByteArray>(starts.size)
        for (idx in starts.indices) {
            val nalStart = starts[idx].second
            val nalEnd = if (idx + 1 < starts.size) starts[idx + 1].first else data.size
            if (nalEnd > nalStart) {
                nals.add(data.copyOfRange(nalStart, nalEnd))
            }
        }
        return nals
    }

    /**
     * Construye un AVCDecoderConfigurationRecord (avcC) a partir de SPS y PPS en Annex-B.
     */
    fun buildAvcDecoderConfigRecord(spsPpsAnnexB: ByteArray): ByteArray? {
        val nals = splitAnnexBNals(spsPpsAnnexB)
        val sps = nals.firstOrNull { (it[0].toInt() and 0x1F) == 7 } ?: return null
        val pps = nals.firstOrNull { (it[0].toInt() and 0x1F) == 8 } ?: return null
        if (sps.size < 4) return null

        val out = ByteArrayOutputStream(11 + sps.size + pps.size)
        out.write(0x01) // configurationVersion
        out.write(sps[1].toInt() and 0xFF) // AVCProfileIndication
        out.write(sps[2].toInt() and 0xFF) // profile_compatibility
        out.write(sps[3].toInt() and 0xFF) // AVCLevelIndication
        out.write(0xFF) // 6 bits reserved + lengthSizeMinusOne=3 (4 bytes)
        out.write(0xE1) // 3 bits reserved + numOfSPS=1
        out.write((sps.size ushr 8) and 0xFF)
        out.write(sps.size and 0xFF)
        out.write(sps)
        out.write(0x01) // numOfPPS=1
        out.write((pps.size ushr 8) and 0xFF)
        out.write(pps.size and 0xFF)
        out.write(pps)
        return out.toByteArray()
    }

    /**
     * Convierte un frame Annex-B a formato AVCC (prefijo de longitud de 4 bytes por NAL),
     * filtrando SPS/PPS/AUD redundantes porque ya van en la cabecera del contenedor.
     */
    fun annexBToAvcc(h264AnnexB: ByteArray): ByteArray {
        val nals = splitAnnexBNals(h264AnnexB)
        val out = ByteArrayOutputStream(h264AnnexB.size + 16)
        for (nal in nals) {
            if (nal.isEmpty()) continue
            val nalType = nal[0].toInt() and 0x1F
            if (nalType == 7 || nalType == 8 || nalType == 9) continue
            val len = nal.size
            out.write((len ushr 24) and 0xFF)
            out.write((len ushr 16) and 0xFF)
            out.write((len ushr 8) and 0xFF)
            out.write(len and 0xFF)
            out.write(nal)
        }
        return out.toByteArray()
    }
}
