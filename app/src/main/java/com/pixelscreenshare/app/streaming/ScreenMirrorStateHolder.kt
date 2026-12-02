package com.pixelscreenshare.app.streaming

import com.pixelscreenshare.app.diagnostic.DiagnosticLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class MirrorPhase(val label: String) {
    IDLE("Transmisión en vivo detenida"),
    STARTING("Iniciando captura y servidor MPEG-TS..."),
    STREAMING("Transmitiendo pantalla en vivo"),
    ERROR("Error en la transmisión en vivo")
}

data class MirrorUiState(
    val phase: MirrorPhase = MirrorPhase.IDLE,
    val isWebMode: Boolean = false,
    val targetTvName: String? = null,
    val streamUrl: String? = null,
    val webUrls: List<String> = emptyList(),
    val connectedTvRemote: String? = null,
    val detail: String? = null
)

/**
 * Puente ligero de estado y logger compartido entre el servicio en primer plano
 * de MediaProjection y el ViewModel de la interfaz.
 */
object ScreenMirrorStateHolder {
    private val _state = MutableStateFlow(MirrorUiState())
    val state: StateFlow<MirrorUiState> = _state.asStateFlow()

    @Volatile
    var sharedLogger: DiagnosticLogger? = null

    fun updateState(newState: MirrorUiState) {
        _state.value = newState
    }

    fun updateDetail(detail: String, connectedTvRemote: String? = _state.value.connectedTvRemote) {
        _state.value = _state.value.copy(
            detail = detail,
            connectedTvRemote = connectedTvRemote
        )
    }

    fun resetToIdle(detail: String? = null) {
        _state.value = MirrorUiState(phase = MirrorPhase.IDLE, detail = detail)
    }
}
