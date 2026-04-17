package com.vpn.client

import android.app.Application
import android.os.Build
import android.util.Log
import com.vpn.client.config.SecureConfigStore
import com.vpn.client.model.ProcedureStatus
import com.vpn.client.util.CrashHandler
import com.vpn.client.util.ProcedureLogger
import java.io.File

/**
 * Application subclass.
 * Initializes crash handler on startup.
 *
 * Binaries (hysteria2, tun2socks, ygg-proxy) are packaged as .so files
 * in jniLibs/ and extracted by Android into nativeLibraryDir.
 * No manual extraction needed — nativeLibraryDir is always executable.
 */
class VpnClientApp : Application() {

    lateinit var crashHandler: CrashHandler
        private set

    override fun onCreate() {
        super.onCreate()

        // Install global crash handler
        val versionName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown"
        } catch (_: Exception) {
            "unknown"
        }

        crashHandler = CrashHandler(this, versionName)
        Thread.setDefaultUncaughtExceptionHandler(crashHandler)

        // Startup diagnostics — visible in procedure console + `adb logcat -s Startup`
        logStartupDiagnostics()
    }

    private fun logStartupDiagnostics() {
        val tag = "Startup"
        Log.i(tag, "=== VPN Client v${BuildConfig.VERSION_NAME} ===")
        Log.i(tag, "ABIs: ${Build.SUPPORTED_ABIS.toList()}")
        Log.i(tag, "nativeLibraryDir: ${applicationInfo.nativeLibraryDir}")

        // Log device info to procedure console
        ProcedureLogger.log("deviceInfo", ProcedureStatus.INFO,
            errorDetail = "ABI=${Build.SUPPORTED_ABIS[0]} Android=${Build.VERSION.SDK_INT}")

        // Enumerate native library directory
        val nativeDir = File(applicationInfo.nativeLibraryDir)
        if (nativeDir.isDirectory) {
            val files = nativeDir.listFiles()?.sortedBy { it.name } ?: emptyList()
            val fileList = files.joinToString(", ") { f ->
                "${f.name}(${String.format("%.1f", f.length() / 1_000_000.0)}MB)"
            }
            ProcedureLogger.log("nativeLibs", ProcedureStatus.INFO,
                errorDetail = fileList.ifEmpty { "EMPTY" })

            // Log each file to logcat
            files.forEach { f ->
                Log.i(tag, "  ${f.name}: size=${f.length()} exec=${f.canExecute()}")
            }
        } else {
            Log.e(tag, "nativeLibraryDir does not exist!")
            ProcedureLogger.log("nativeLibs", ProcedureStatus.FAIL,
                errorDetail = "nativeLibraryDir missing!")
        }

        // Config
        val hasConfig = try { SecureConfigStore(this).hasConfig() } catch (_: Exception) { false }
        Log.i(tag, "Config saved: $hasConfig")
        Log.i(tag, "=== Diagnostics done ===")
    }
}
