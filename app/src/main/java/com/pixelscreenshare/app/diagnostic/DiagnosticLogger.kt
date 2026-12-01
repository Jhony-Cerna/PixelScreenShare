package com.pixelscreenshare.app.diagnostic

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong

/**
 * Niveles de severidad para el registro de diagnóstico.
 */
enum class LogLevel(val label: String) {
    INFO("INFO"),
    SUCCESS("OK"),
    WARNING("AVISO"),
    ERROR("ERROR")
}

/**
 * Representa una línea individual del registro de diagnóstico.
 */
data class DiagnosticLogEntry(
    val id: Long,
    val timestamp: String,
    val level: LogLevel,
    val category: String,
    val message: String
) {
    fun toFormattedLine(): String {
        return "[$timestamp] [${level.label}] [$category] $message"
    }
}

/**
 * Registrador de diagnóstico seguro para múltiples hilos.
 * Guarda los eventos en memoria para mostrarlos en Compose y los replica en Logcat.
 */
class DiagnosticLogger(
    private val maxEntries: Int = 500
) {
    companion object {
        private const val LOGCAT_TAG = "PixelScreenShare"
    }

    private val idGenerator = AtomicLong(0L)
    private val timeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

    private val _entries = MutableStateFlow<List<DiagnosticLogEntry>>(emptyList())
    val entries: StateFlow<List<DiagnosticLogEntry>> = _entries.asStateFlow()

    fun info(category: String, message: String) {
        log(LogLevel.INFO, category, message)
    }

    fun success(category: String, message: String) {
        log(LogLevel.SUCCESS, category, message)
    }

    fun warning(category: String, message: String) {
        log(LogLevel.WARNING, category, message)
    }

    fun error(category: String, message: String) {
        log(LogLevel.ERROR, category, message)
    }

    fun log(level: LogLevel, category: String, message: String) {
        val timestamp = LocalTime.now().format(timeFormatter)
        val entry = DiagnosticLogEntry(
            id = idGenerator.incrementAndGet(),
            timestamp = timestamp,
            level = level,
            category = category,
            message = message
        )

        val logcatMessage = "[${entry.category}] ${entry.message}"
        when (level) {
            LogLevel.INFO, LogLevel.SUCCESS -> Log.i(LOGCAT_TAG, logcatMessage)
            LogLevel.WARNING -> Log.w(LOGCAT_TAG, logcatMessage)
            LogLevel.ERROR -> Log.e(LOGCAT_TAG, logcatMessage)
        }

        _entries.update { current ->
            val updated = current + entry
            if (updated.size > maxEntries) {
                updated.takeLast(maxEntries)
            } else {
                updated
            }
        }
    }

    fun clear() {
        _entries.value = emptyList()
    }

    /**
     * Genera un reporte en texto plano listo para copiar o compartir.
     */
    fun exportAsText(headerInfo: String = ""): String {
        val builder = StringBuilder()
        builder.appendLine("=== REPORTE DE DIAGNÓSTICO: PIXEL SCREEN SHARE ===")
        if (headerInfo.isNotBlank()) {
            builder.appendLine(headerInfo.trim())
        }
        builder.appendLine("--------------------------------------------------")
        val snapshot = _entries.value
        if (snapshot.isEmpty()) {
            builder.appendLine("(Sin registros)")
        } else {
            snapshot.forEach { entry ->
                builder.appendLine(entry.toFormattedLine())
            }
        }
        builder.appendLine("==================================================")
        return builder.toString()
    }
}