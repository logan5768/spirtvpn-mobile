package com.vpn.client.util

import android.util.Log
import com.vpn.client.model.ProcedureEvent
import com.vpn.client.model.ProcedureStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Central procedure log — collects events for the debug console.
 * Keeps the last 200 lines, exposes them as StateFlow for UI.
 */
object ProcedureLogger {

    private const val TAG = "Procedure"
    private const val MAX_LINES = 200

    private val _events = MutableStateFlow<List<ProcedureEvent>>(emptyList())
    val events: StateFlow<List<ProcedureEvent>> = _events.asStateFlow()

    /** Currently running procedure timers: name → startTimeMs */
    private val _activeTimers = MutableStateFlow<Map<String, Long>>(emptyMap())
    val activeTimers: StateFlow<Map<String, Long>> = _activeTimers.asStateFlow()

    fun log(
        procedureName: String,
        status: ProcedureStatus,
        durationMs: Long? = null,
        errorDetail: String? = null
    ) {
        val event = ProcedureEvent(
            procedureName = procedureName,
            status = status,
            durationMs = durationMs,
            errorDetail = errorDetail
        )

        // Mirror to logcat so adb can read it
        val logLine = event.formatLine()
        when (status) {
            ProcedureStatus.FAIL, ProcedureStatus.TIMEOUT, ProcedureStatus.ANOMALY ->
                Log.e(TAG, logLine)
            ProcedureStatus.SUCCESS ->
                Log.i(TAG, logLine)
            ProcedureStatus.START, ProcedureStatus.RETRY ->
                Log.d(TAG, logLine)
            ProcedureStatus.INFO ->
                Log.d(TAG, logLine)
        }

        val current = _events.value.toMutableList()
        current.add(event)
        if (current.size > MAX_LINES) {
            current.removeAt(0)
        }
        _events.value = current

        // Manage active timers
        when (status) {
            ProcedureStatus.START -> {
                _activeTimers.value = _activeTimers.value + (procedureName to event.timestamp)
            }
            ProcedureStatus.SUCCESS, ProcedureStatus.FAIL, ProcedureStatus.TIMEOUT -> {
                _activeTimers.value = _activeTimers.value - procedureName
            }
            ProcedureStatus.RETRY -> { /* keep timer running */ }
            ProcedureStatus.ANOMALY -> {
                _activeTimers.value = _activeTimers.value - procedureName
            }
            ProcedureStatus.INFO -> { /* no timer */ }
        }
    }

    /** Log a raw text line (from subprocess output) — shown as-is in console */
    fun logRaw(text: String) {
        val event = ProcedureEvent(
            procedureName = text,
            status = ProcedureStatus.INFO
        )
        Log.d(TAG, text)
        val current = _events.value.toMutableList()
        current.add(event)
        if (current.size > MAX_LINES) {
            current.removeAt(0)
        }
        _events.value = current
    }

    fun clear() {
        _events.value = emptyList()
        _activeTimers.value = emptyMap()
    }

    /**
     * Get last N formatted lines for crash report.
     */
    fun getLastLines(count: Int = 50): String {
        return _events.value
            .takeLast(count)
            .joinToString("\n") { it.formatLine() }
    }
}
