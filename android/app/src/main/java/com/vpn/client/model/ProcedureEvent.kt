package com.vpn.client.model

/**
 * Status of a single procedure execution — displayed in the debug console.
 *
 * Example log line:
 *   [14:32:05.001]  loadConfig()  START
 *   [14:32:05.043]  loadConfig()  SUCCESS  (42ms)
 */
enum class ProcedureStatus {
    START, SUCCESS, FAIL, TIMEOUT, RETRY, ANOMALY, INFO
}

data class ProcedureEvent(
    val timestamp: Long = System.currentTimeMillis(),
    val procedureName: String,
    val status: ProcedureStatus,
    val durationMs: Long? = null,
    val errorDetail: String? = null
) {
    fun formatLine(): String {
        val time = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
            .format(java.util.Date(timestamp))
        if (status == ProcedureStatus.INFO) {
            return "[$time] $procedureName"
        }
        val duration = if (durationMs != null) "(${durationMs}ms)" else ""
        val error = if (errorDetail != null) " [$errorDetail]" else ""
        return "[$time]  ${procedureName.padEnd(28)} ${status.name.padEnd(8)} $duration$error"
    }
}
