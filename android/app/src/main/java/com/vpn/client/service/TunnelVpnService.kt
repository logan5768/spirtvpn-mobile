package com.vpn.client.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.core.app.NotificationCompat
import com.vpn.client.R
import com.vpn.client.config.SecureConfigStore
import com.vpn.client.model.ProcedureStatus
import com.vpn.client.model.VpnState
import com.vpn.client.ui.main.MainActivity
import com.vpn.client.util.ProcedureLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow

/**
 * Android VpnService implementation.
 *
 * Runs as a ForegroundService. Lifecycle independent from Activity.
 * Delegates all connection logic to VpnSupervisor.
 *
 * Diagnostics: startVpn → buildVpnInterface → clearFdCloexec
 * Each step logged as a sub-procedure with timing and error detail.
 */
class TunnelVpnService : VpnService() {

    companion object {
        private const val TAG = "TunnelVpnService"
        private const val CHANNEL_ID = "vpn_channel"
        private const val NOTIFICATION_ID = 1
        const val ACTION_START = "com.vpn.client.START"
        const val ACTION_STOP = "com.vpn.client.STOP"

        /** Shared supervisor instance — accessible from Activity and Service */
        var supervisor: VpnSupervisor? = null
            private set
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var tunnelManager: TunnelManager
    private lateinit var configStore: SecureConfigStore

    val state: StateFlow<VpnState>?
        get() = supervisor?.state

    /** Raw fd from VPN tun interface — used by tun2socks */
    private var vpnInterface: android.os.ParcelFileDescriptor? = null

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Service created")

        tunnelManager = TunnelManager(this)
        configStore = SecureConfigStore(this)
        supervisor = VpnSupervisor(configStore, tunnelManager)

        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startVpn()
            ACTION_STOP -> stopVpn()
            else -> Log.w(TAG, "Unknown action: ${intent?.action}")
        }
        return START_STICKY
    }

    override fun onDestroy() {
        Log.i(TAG, "Service destroyed")
        supervisor?.stop()
        serviceScope.cancel()
        supervisor = null
        super.onDestroy()
    }

    // ── VPN lifecycle ───────────────────────────────────

    private fun startVpn() {
        val startTime = System.currentTimeMillis()
        ProcedureLogger.log("startVpn()", ProcedureStatus.START)

        startForeground(NOTIFICATION_ID, buildNotification("Connecting..."))

        // Apply exclusion list
        applyExclusionList()

        // Establish the VPN interface
        vpnInterface = buildVpnInterface()
        if (vpnInterface == null) {
            val duration = System.currentTimeMillis() - startTime
            ProcedureLogger.log("startVpn()", ProcedureStatus.FAIL, duration,
                "VPN interface not established")
            stopSelf()
            return
        }

        val fd = vpnInterface!!.fd
        // Clear FD_CLOEXEC so child processes (tun2socks) can inherit this fd
        clearFdCloexec(vpnInterface!!.fileDescriptor, fd)

        val duration = System.currentTimeMillis() - startTime
        ProcedureLogger.log("startVpn()", ProcedureStatus.SUCCESS, duration,
            "fd=$fd → supervisor.startChain()")

        // Start the connection chain with the VPN fd
        supervisor?.vpnFd = fd
        supervisor?.startChain(serviceScope)
    }

    private fun stopVpn() {
        supervisor?.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * Build VPN interface using VpnService.Builder.
     * Routes all traffic through the tunnel.
     * Logged as sub-procedure with specific failure reason.
     */
    private fun buildVpnInterface(): android.os.ParcelFileDescriptor? {
        val start = System.currentTimeMillis()
        ProcedureLogger.log("buildVpnInterface()", ProcedureStatus.START)

        return try {
            val builder = Builder()
                .setSession("VPN Client")
                .addAddress("10.0.0.2", 24)
                .addRoute("0.0.0.0", 0)           // Route all IPv4
                .addRoute("::", 0)                 // Route all IPv6 (prevent leaks)
                // AdGuard DNS "no IPv6" — returns only A records, no AAAA.
                // This forces apps to use IPv4 so VPS without IPv6 still works.
                .addDnsServer("94.140.14.140")
                .addDnsServer("94.140.14.141")
                .setMtu(1500)

            // CRITICAL: Exclude our own app from VPN routing!
            // Hysteria2 subprocess inherits our app's UID.
            // Without this, H2 traffic loops through the VPN tunnel
            // that isn't working yet → routing loop → SOCKS5 never opens.
            builder.addDisallowedApplication(applicationContext.packageName)

            // Apply user exclusion list
            val excluded = configStore.loadExcludedApps()
            var excludedOk = 0
            var excludedFail = 0
            for (packageName in excluded) {
                try {
                    builder.addDisallowedApplication(packageName)
                    excludedOk++
                } catch (e: Exception) {
                    excludedFail++
                    ProcedureLogger.log("buildVpnInterface()", ProcedureStatus.INFO,
                        errorDetail = "skip uninstalled: $packageName")
                }
            }

            val pfd = builder.establish()
            val duration = System.currentTimeMillis() - start

            if (pfd != null) {
                ProcedureLogger.log("buildVpnInterface()", ProcedureStatus.SUCCESS, duration,
                    "fd=${pfd.fd}, mtu=1500, excluded=${excludedOk + 1}" +
                        if (excludedFail > 0) " ($excludedFail skipped)" else "")
                pfd
            } else {
                ProcedureLogger.log("buildVpnInterface()", ProcedureStatus.FAIL, duration,
                    "establish() returned null — VPN permission revoked?")
                null
            }
        } catch (e: Exception) {
            val duration = System.currentTimeMillis() - start
            ProcedureLogger.log("buildVpnInterface()", ProcedureStatus.FAIL, duration,
                "${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    /**
     * applyExclusionList() — list might contain uninstalled packages
     */
    private fun applyExclusionList() {
        val start = System.currentTimeMillis()
        ProcedureLogger.log("applyExclusionList()", ProcedureStatus.START)

        try {
            val excluded = configStore.loadExcludedApps()
            val duration = System.currentTimeMillis() - start
            ProcedureLogger.log(
                "applyExclusionList()",
                ProcedureStatus.SUCCESS,
                duration,
                "${excluded.size} apps excluded"
            )
        } catch (e: Exception) {
            val duration = System.currentTimeMillis() - start
            ProcedureLogger.log("applyExclusionList()", ProcedureStatus.FAIL, duration, e.message)
        }
    }

    /**
     * Clear FD_CLOEXEC flag on a file descriptor so it survives fork+exec
     * into subprocess (tun2socks). Os.fcntlInt() is API 29+, so on older
     * devices we use Libcore.os via reflection (light grey list on API 28).
     *
     * Logged as sub-procedure — reflection failures are captured.
     */
    private fun clearFdCloexec(fileDescriptor: java.io.FileDescriptor, fdNum: Int) {
        val start = System.currentTimeMillis()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                Os.fcntlInt(fileDescriptor, OsConstants.F_SETFD, 0)
                val duration = System.currentTimeMillis() - start
                ProcedureLogger.log("clearFdCloexec()", ProcedureStatus.SUCCESS, duration,
                    "API ${Build.VERSION.SDK_INT} Os.fcntlInt fd=$fdNum")
            } else {
                val libcore = Class.forName("libcore.io.Libcore")
                val osField = libcore.getDeclaredField("os")
                osField.isAccessible = true
                val osInstance = osField.get(null)!!
                val fcntlInt = osInstance.javaClass.getMethod(
                    "fcntlInt",
                    java.io.FileDescriptor::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
                fcntlInt.invoke(osInstance, fileDescriptor, OsConstants.F_SETFD, 0)
                val duration = System.currentTimeMillis() - start
                ProcedureLogger.log("clearFdCloexec()", ProcedureStatus.SUCCESS, duration,
                    "API ${Build.VERSION.SDK_INT} Libcore reflection fd=$fdNum")
            }
        } catch (e: Exception) {
            val duration = System.currentTimeMillis() - start
            ProcedureLogger.log("clearFdCloexec()", ProcedureStatus.FAIL, duration,
                "${e.javaClass.simpleName}: ${e.message}")
            Log.e(TAG, "Failed to clear FD_CLOEXEC on fd=$fdNum", e)
        }
    }

    // ── Notification ────────────────────────────────────

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "VPN Service",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "VPN connection status"
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("VPN Client")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }
}
