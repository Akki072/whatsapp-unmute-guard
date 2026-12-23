package com.unmuteguard.app.data

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class GuardLogEntry(
    val timestamp: String,
    val message: String,
    val isHighlight: Boolean = false
)

data class GuardUiState(
    val isGuardEnabled: Boolean = true,
    val isInWhatsAppCall: Boolean = false,
    val isSelfMutedPaused: Boolean = false,
    val isOverlayRunning: Boolean = false,
    val isAccessibilityConnected: Boolean = false,
    val autoUnmuteCount: Int = 0,
    val statusLine: String = "Waiting for WhatsApp call",
    val logs: List<GuardLogEntry> = emptyList()
)

object GuardStateBus {

    private const val MAX_LOG_ENTRIES = 60
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _state = MutableStateFlow(GuardUiState())
    val state: StateFlow<GuardUiState> = _state.asStateFlow()

    @Volatile
    var pendingResumeFromSelfMute: Boolean = false

    @Volatile
    var pendingUiInspectDump: Boolean = false

    fun setGuardEnabled(enabled: Boolean) {
        _state.update {
            it.copy(
                isGuardEnabled = enabled,
                isSelfMutedPaused = if (enabled) it.isSelfMutedPaused else false,
                statusLine = if (enabled) {
                    if (it.isInWhatsAppCall) "Guard active on WhatsApp call" else "Armed — waiting for call"
                } else {
                    "Guard paused"
                }
            )
        }
    }

    fun setAccessibilityConnected(connected: Boolean) {
        _state.update { it.copy(isAccessibilityConnected = connected) }
    }

    fun setOverlayRunning(running: Boolean) {
        _state.update { it.copy(isOverlayRunning = running) }
    }

    fun setInWhatsAppCall(inCall: Boolean) {
        _state.update { current ->
            if (current.isInWhatsAppCall == inCall) return@update current
            current.copy(
                isInWhatsAppCall = inCall,
                isSelfMutedPaused = if (!inCall) false else current.isSelfMutedPaused,
                statusLine = when {
                    !current.isGuardEnabled -> "Guard paused"
                    inCall -> "Guard active on WhatsApp call"
                    else -> "Armed — waiting for call"
                }
            )
        }
    }

    fun setSelfMutedPaused(paused: Boolean) {
        _state.update { current ->
            if (current.isSelfMutedPaused == paused) return@update current
            current.copy(
                isSelfMutedPaused = paused,
                statusLine = when {
                    !current.isGuardEnabled -> "Guard paused"
                    paused -> "Respecting your manual mute"
                    current.isInWhatsAppCall -> "Guard active on WhatsApp call"
                    else -> "Armed — waiting for call"
                }
            )
        }
    }

    fun recordAutoUnmute(reason: String) {
        _state.update {
            it.copy(
                autoUnmuteCount = it.autoUnmuteCount + 1,
                isSelfMutedPaused = false,
                statusLine = "Auto-unmuted (${it.autoUnmuteCount + 1}x)"
            )
        }
        log("Auto-unmuted: $reason", isHighlight = true)
    }

    fun resetCounter() {
        _state.update { it.copy(autoUnmuteCount = 0) }
    }

    fun clearLogs() {
        _state.update { it.copy(logs = emptyList()) }
    }

    /**
     * Proactively reduces retained log entries under Android 17's App Memory Limiter pressure.
     */
    fun trimLogsForLowMemory(keepLatest: Int = 15) {
        _state.update { current ->
            if (current.logs.size <= keepLatest) current
            else current.copy(logs = current.logs.take(keepLatest))
        }
    }

    fun log(message: String, isHighlight: Boolean = false) {
        try {
            if (isHighlight) {
                Log.i("UnmuteGuard", message)
            } else {
                Log.d("UnmuteGuard", message)
            }
        } catch (_: Throwable) {
            // Safe no-op during JVM unit tests
        }
        val stamp = synchronized(timeFormat) { timeFormat.format(Date()) }
        val entry = GuardLogEntry(timestamp = stamp, message = message, isHighlight = isHighlight)
        _state.update { current ->
            val updated = (listOf(entry) + current.logs).take(MAX_LOG_ENTRIES)
            current.copy(logs = updated)
        }
    }
}
