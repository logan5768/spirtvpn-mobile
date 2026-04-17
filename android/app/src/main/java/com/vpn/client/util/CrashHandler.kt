package com.vpn.client.util

import android.content.Context
import android.content.Intent
import android.os.Build
import com.vpn.client.model.VpnState
import com.vpn.client.ui.crash.CrashActivity
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Custom UncaughtExceptionHandler.
 *
 * On any unhandled exception:
 * 1. Saves crash report to file (stacktrace + procedure log + state)
 * 2. Launches CrashActivity in a separate process
 * 3. Kills the main process
 */
class CrashHandler(
    private val context: Context,
    private val appVersion: String
) : Thread.UncaughtExceptionHandler {

    private val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()

    /** Current VPN state — updated by VpnSupervisor */
    var lastState: VpnState = VpnState.IDLE

    companion object {
        private const val CRASH_FILE = "last_crash_report.txt"

        fun getCrashFile(context: Context): File =
            File(context.filesDir, CRASH_FILE)

        fun getLastReport(context: Context): String? {
            val file = getCrashFile(context)
            return if (file.exists()) file.readText() else null
        }

        fun clearReport(context: Context) {
            getCrashFile(context).delete()
        }
    }

    override fun uncaughtException(thread: Thread, throwable: Throwable) {
        try {
            val report = buildReport(throwable)
            getCrashFile(context).writeText(report)

            // Launch crash activity in separate process
            val intent = Intent(context, CrashActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            // Last resort — delegate to default handler
        }

        // Kill main process
        defaultHandler?.uncaughtException(thread, throwable)
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    private fun buildReport(throwable: Throwable): String {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val stacktrace = StringWriter().also { throwable.printStackTrace(PrintWriter(it)) }.toString()
        val procedureLog = ProcedureLogger.getLastLines(50)

        return buildString {
            appendLine("=== CRASH REPORT ===")
            appendLine("Time:       $timestamp")
            appendLine("Device:     ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("App:        vpn-client v$appVersion")
            appendLine("Last state: ${lastState.name}")
            appendLine()
            appendLine("=== PROCEDURE LOG (last 50 lines) ===")
            appendLine(procedureLog)
            appendLine()
            appendLine("=== STACKTRACE ===")
            appendLine(stacktrace)
        }
    }
}
