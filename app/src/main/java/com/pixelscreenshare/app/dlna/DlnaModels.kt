package com.pixelscreenshare.app.dlna

/**
 * Televisor / receptor DLNA (UPnP MediaRenderer:1) descubierto en la red local o Wi-Fi Direct.
 */
data class DlnaRenderer(
    val friendlyName: String,
    val modelName: String,
    val host: String,
    val port: Int,
    val locationUrl: String,
    val avTransportControlUrl: String,
    val udn: String,
    val discoverySource: String
)

/**
 * Estado del módulo de prueba DLNA (Etapa 1A).
 */
enum class DlnaCastPhase(val label: String) {
    IDLE("Listo para buscar TVs DLNA"),
    DISCOVERING("Buscando receptores DLNA (SSDP + Wi-Fi Direct)..."),
    SENDING("Enviando pantalla de prueba al TV..."),
    PLAYING("Orden Play aceptada por el TV"),
    ERROR("Error en prueba DLNA")
}

data class DlnaUiState(
    val phase: DlnaCastPhase = DlnaCastPhase.IDLE,
    val detail: String? = null,
    val activeMediaUrl: String? = null,
    val lastTvRequestFrom: String? = null
)
