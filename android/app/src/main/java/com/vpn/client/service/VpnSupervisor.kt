package com.vpn.client.service

import android.util.Log
import com.vpn.client.config.SecureConfigStore
import com.vpn.client.model.ProcedureStatus
import com.vpn.client.model.VpnConfig
import com.vpn.client.model.VpnState
import com.vpn.client.util.ProcedureLogger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * VPN connection chain supervisor.
 *
 * Orchestrates the full procedure chain from config loading
 * through Hysteria2 → fallback Yggdrasil → watchdog.
 *
 * Architecture rule: one procedure = one failure point.
 * Each procedure is timed, logged, and has a unique state.
 */
class VpnSupervisor(
    private val configStore: SecureConfigStore,
    private val tunnelManager: TunnelManager
) {
    companion object {
        private const val TAG = "VpnSupervisor"
        private const val TIMEOUT_CONNECT_H2 = 10_000L   // 10 sec
        private const val TIMEOUT_CONNECT_YG = 45_000L   // 45 sec — mesh needs time to find routes
        private const val TIMEOUT_START_PROC = 5_000L     // 5 sec
        private const val WATCHDOG_INTERVAL = 5_000L      // 5 sec
        /** Max restarts within RESTART_WINDOW_MS before it's an ANOMALY */
        private const val MAX_RESTARTS_BEFORE_ANOMALY = 3
        /** Sliding window for restart counting (60 seconds) */
        private const val RESTART_WINDOW_MS = 60_000L
    }

    private val _state = MutableStateFlow(VpnState.IDLE)
    val state: StateFlow<VpnState> = _state.asStateFlow()

    private var supervisorJob: Job? = null
    private var watchdogJob: Job? = null
    private var currentConfig: VpnConfig? = null

    // ── Restart anomaly tracking ────────────────────────
    /** How many watchdog-triggered restarts happened in the current window */
    private var restartCount = 0
    /** Timestamp of the first restart in the current window */
    private var windowStartTimestamp = 0L

    /** Callback for VpnService — supervisor tells the service which apps to exclude */
    var onVpnServiceReady: (() -> Unit)? = null

    /** VPN tun file descriptor — set by TunnelVpnService before startChain() */
    var vpnFd: Int = -1

    /**
     * Start the full connection chain.
     * Called from VpnService after VPN permission is granted.
     */
    fun startChain(scope: CoroutineScope) {
        if (supervisorJob?.isActive == true) {
            Log.w(TAG, "Chain already running")
            return
        }

        supervisorJob = scope.launch {
            ProcedureLogger.clear()
            restartCount = 0
            windowStartTimestamp = 0L
            runChain()
        }
    }

    /**
     * Stop everything — disconnect, kill processes, cancel watchdog.
     */
    fun stop() {
        _state.value = VpnState.DISCONNECTING

        watchdogJob?.cancel()
        supervisorJob?.cancel()
        tunnelManager.stopAll()  // stops tun2socks, H2, Ygg
        restartCount = 0
        windowStartTimestamp = 0L

        _state.value = VpnState.IDLE
        ProcedureLogger.log("disconnect", ProcedureStatus.SUCCESS)
    }

    // ── Manual transport switch ─────────────────────────

    /**
     * Switch between Hysteria2 and Yggdrasil at runtime.
     * Only works when already connected. Stops current tunnel,
     * starts the other one, re-bridges tun2socks.
     */
    fun switchTransport(scope: CoroutineScope) {
        val currentState = _state.value
        if (!currentState.isConnected) return

        watchdogJob?.cancel()

        scope.launch(Dispatchers.IO) {
            val config = currentConfig ?: return@launch

            if (currentState == VpnState.CONNECTED_HYSTERIA2) {
                _state.value = VpnState.SWITCHING_TO_YGGDRASIL
                ProcedureLogger.log("switchTransport()", ProcedureStatus.START, errorDetail = "H2 → Yggdrasil")
                tunnelManager.stopTun2Socks()
                tunnelManager.stopHysteria2()

                if (tryYggdrasil(config)) {
                    _state.value = VpnState.CONNECTED_YGGDRASIL
                    ProcedureLogger.log("switchTransport()", ProcedureStatus.SUCCESS, errorDetail = "now Yggdrasil")
                    startWatchdog(isHysteria2 = false)
                } else {
                    ProcedureLogger.log("switchTransport()", ProcedureStatus.FAIL, errorDetail = "Yggdrasil failed")
                    _state.value = VpnState.ERROR_ALL_FAILED
                }
            } else {
                _state.value = VpnState.SWITCHING_TO_HYSTERIA2
                ProcedureLogger.log("switchTransport()", ProcedureStatus.START, errorDetail = "Yggdrasil → H2")
                tunnelManager.stopTun2Socks()
                tunnelManager.stopYggdrasil()

                if (tryHysteria2(config)) {
                    _state.value = VpnState.CONNECTED_HYSTERIA2
                    ProcedureLogger.log("switchTransport()", ProcedureStatus.SUCCESS, errorDetail = "now Hysteria2")
                    startWatchdog(isHysteria2 = true)
                } else {
                    ProcedureLogger.log("switchTransport()", ProcedureStatus.FAIL, errorDetail = "H2 failed")
                    _state.value = VpnState.ERROR_ALL_FAILED
                }
            }
        }
    }

    // ── Chain ───────────────────────────────────────────

    private suspend fun runChain() {
        // Stop previous tunnels before restarting chain
        tunnelManager.stopTun2Socks()
        tunnelManager.stopHysteria2()
        tunnelManager.stopYggdrasil()

        // 1. loadConfig()
        if (!procedure_loadConfig()) {
            _state.value = VpnState.ERROR_NO_CONFIG
            return
        }

        val config = currentConfig!!

        // 2. Hysteria2 path
        val h2Connected = tryHysteria2(config)

        if (h2Connected) {
            _state.value = VpnState.CONNECTED_HYSTERIA2
            startWatchdog(isHysteria2 = true)
            return
        }

        // 3. Fallback to Yggdrasil
        _state.value = VpnState.FALLBACK_YGGDRASIL
        ProcedureLogger.log("fallbackYggdrasil", ProcedureStatus.START)

        val ygConnected = tryYggdrasil(config)

        if (ygConnected) {
            _state.value = VpnState.CONNECTED_YGGDRASIL
            ProcedureLogger.log("fallbackYggdrasil", ProcedureStatus.SUCCESS)
            startWatchdog(isHysteria2 = false)
            return
        }

        // 4. Both failed
        ProcedureLogger.log("fallbackYggdrasil", ProcedureStatus.FAIL)
        _state.value = VpnState.ERROR_ALL_FAILED
    }

    // ── Procedures ──────────────────────────────────────

    /**
     * loadConfig() — config absent / corrupted.
     * Sub-procedures (initEncryptedPrefs, field validation) are logged by SecureConfigStore.
     * Supervisor only sets the VPN state.
     */
    private fun procedure_loadConfig(): Boolean {
        _state.value = VpnState.LOADING_CONFIG

        return try {
            val config = configStore.loadConfig()
            if (config != null) {
                currentConfig = config
                true
            } else {
                // SecureConfigStore already logged the specific reason
                false
            }
        } catch (e: Exception) {
            // SecureConfigStore already logged the exception
            false
        }
    }

    /**
     * Start Hysteria2 binary.
     * Sub-procedures (findBinary, writeConfig, exec) are logged by TunnelManager.
     * Supervisor only handles TIMEOUT (its own concern).
     */
    private suspend fun procedure_startHysteria2(config: VpnConfig): Boolean {
        _state.value = VpnState.STARTING_HYSTERIA2

        return try {
            val result = withTimeout(TIMEOUT_START_PROC) {
                tunnelManager.startHysteria2(config.hysteria2)
            }
            result.isSuccess
        } catch (e: TimeoutCancellationException) {
            ProcedureLogger.log("startHysteria2()", ProcedureStatus.TIMEOUT,
                errorDetail = "exceeded ${TIMEOUT_START_PROC}ms")
            false
        }
    }

    /**
     * connectHysteria2Tunnel() — server unreachable, timeout > 10 sec
     * Checks: local SOCKS5 proxy at 127.0.0.1:1080 responds.
     * Logs detailed failure reason from waitForSocks5.
     */
    private suspend fun procedure_connectHysteria2(): Boolean {
        _state.value = VpnState.CONNECTING_HYSTERIA2
        val start = System.currentTimeMillis()
        ProcedureLogger.log("connectHysteria2Tunnel()", ProcedureStatus.START)

        return try {
            val result = withTimeout(TIMEOUT_CONNECT_H2) {
                waitForSocks5("127.0.0.1", 1080, TIMEOUT_CONNECT_H2) {
                    tunnelManager.isHysteria2Running()
                }
            }
            val duration = System.currentTimeMillis() - start

            if (result.success) {
                ProcedureLogger.log("connectHysteria2Tunnel()", ProcedureStatus.SUCCESS, duration,
                    "${result.attempts} attempts")
            } else {
                ProcedureLogger.log("connectHysteria2Tunnel()", ProcedureStatus.FAIL, duration,
                    result.failReason)
            }
            result.success
        } catch (e: TimeoutCancellationException) {
            val duration = System.currentTimeMillis() - start
            ProcedureLogger.log("connectHysteria2Tunnel()", ProcedureStatus.TIMEOUT, duration)
            false
        }
    }

    /**
     * Start Yggdrasil (ygg-proxy) binary.
     * Sub-procedures (findBinary, writeConfig, exec) are logged by TunnelManager.
     * Supervisor only handles TIMEOUT (its own concern).
     */
    private suspend fun procedure_startYggdrasil(config: VpnConfig): Boolean {
        _state.value = VpnState.STARTING_YGGDRASIL

        return try {
            val result = withTimeout(TIMEOUT_START_PROC) {
                tunnelManager.startYggdrasil(config.yggdrasil)
            }
            result.isSuccess
        } catch (e: TimeoutCancellationException) {
            ProcedureLogger.log("startYggdrasil()", ProcedureStatus.TIMEOUT,
                errorDetail = "exceeded ${TIMEOUT_START_PROC}ms")
            false
        }
    }

    /**
     * connectYggdrasilTunnel() — waits for ygg-proxy's local TCP forwarder
     * at 127.0.0.1:10800 to become available (means mesh route found).
     * Logs detailed failure reason from waitForSocks5.
     */
    private suspend fun procedure_connectYggdrasil(): Boolean {
        _state.value = VpnState.CONNECTING_YGGDRASIL
        val start = System.currentTimeMillis()
        ProcedureLogger.log("connectYggdrasilTunnel()", ProcedureStatus.START)

        return try {
            val result = withTimeout(TIMEOUT_CONNECT_YG) {
                waitForSocks5("127.0.0.1", TunnelManager.YGG_LOCAL_PORT, TIMEOUT_CONNECT_YG) {
                    tunnelManager.isYggdrasilRunning()
                }
            }
            val duration = System.currentTimeMillis() - start

            if (result.success) {
                ProcedureLogger.log("connectYggdrasilTunnel()", ProcedureStatus.SUCCESS, duration,
                    "${result.attempts} attempts")
            } else {
                ProcedureLogger.log("connectYggdrasilTunnel()", ProcedureStatus.FAIL, duration,
                    result.failReason)
            }
            result.success
        } catch (e: TimeoutCancellationException) {
            val duration = System.currentTimeMillis() - start
            ProcedureLogger.log("connectYggdrasilTunnel()", ProcedureStatus.TIMEOUT, duration)
            false
        }
    }

    // ── tun2socks procedure ────────────────────────────

    /**
     * Start tun2socks — bridges VPN tun fd to the active SOCKS5 proxy.
     * Sub-procedures (findBinary, exec) are logged by TunnelManager.
     * Supervisor only checks vpnFd precondition and handles TIMEOUT.
     */
    private suspend fun procedure_startTun2Socks(proxyUrl: String): Boolean {
        if (vpnFd < 0) {
            ProcedureLogger.log("startTun2Socks()", ProcedureStatus.FAIL,
                errorDetail = "vpnFd=$vpnFd (not set)")
            return false
        }

        return try {
            val result = withTimeout(TIMEOUT_START_PROC) {
                tunnelManager.startTun2Socks(vpnFd, proxyUrl)
            }
            result.isSuccess
        } catch (e: TimeoutCancellationException) {
            ProcedureLogger.log("startTun2Socks()", ProcedureStatus.TIMEOUT,
                errorDetail = "exceeded ${TIMEOUT_START_PROC}ms")
            false
        }
    }

    // ── Composite sequences ─────────────────────────────

    private suspend fun tryHysteria2(config: VpnConfig): Boolean {
        if (!procedure_startHysteria2(config)) return false
        if (!procedure_connectHysteria2()) {
            tunnelManager.stopHysteria2()
            return false
        }
        // Bridge tun → SOCKS5 via tun2socks
        if (!procedure_startTun2Socks("socks5://127.0.0.1:1080")) {
            tunnelManager.stopHysteria2()
            return false
        }
        return true
    }

    private suspend fun tryYggdrasil(config: VpnConfig): Boolean {
        if (!procedure_startYggdrasil(config)) return false
        if (!procedure_connectYggdrasil()) {
            tunnelManager.stopYggdrasil()
            return false
        }
        // ygg-proxy forwards 127.0.0.1:10800 → remote SOCKS5 via mesh
        if (!procedure_startTun2Socks("socks5://127.0.0.1:${TunnelManager.YGG_LOCAL_PORT}")) {
            tunnelManager.stopYggdrasil()
            return false
        }
        return true
    }

    // ── Watchdog ────────────────────────────────────────

    /**
     * holdConnection() — monitors active tunnel, restarts chain on drop.
     *
     * Every watchdog-triggered restart is logged. If restarts exceed
     * MAX_RESTARTS_BEFORE_ANOMALY within RESTART_WINDOW_MS,
     * an ANOMALY event is emitted — something is fundamentally wrong
     * (e.g. server keeps dropping, binary keeps crashing).
     */
    private fun startWatchdog(isHysteria2: Boolean) {
        watchdogJob?.cancel()

        watchdogJob = CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            val procName = if (isHysteria2) "holdHysteria2Connection()" else "holdYggdrasilConnection()"
            ProcedureLogger.log(procName, ProcedureStatus.START)

            while (isActive) {
                delay(WATCHDOG_INTERVAL)

                val tunnelAlive = if (isHysteria2) {
                    tunnelManager.isHysteria2Running()
                } else {
                    tunnelManager.isYggdrasilRunning()
                }
                val alive = tunnelAlive && tunnelManager.isTun2SocksRunning()

                if (!alive) {
                    ProcedureLogger.log(procName, ProcedureStatus.FAIL, errorDetail = "connection dropped")
                    Log.w(TAG, "Watchdog detected connection drop, restarting chain")

                    // ── Track restart frequency ─────────────
                    val now = System.currentTimeMillis()

                    // Reset window if it expired
                    if (now - windowStartTimestamp > RESTART_WINDOW_MS) {
                        restartCount = 0
                        windowStartTimestamp = now
                    }

                    restartCount++

                    // Log every restart with its ordinal
                    ProcedureLogger.log(
                        "watchdogRestart()",
                        ProcedureStatus.RETRY,
                        errorDetail = "restart #$restartCount in ${(now - windowStartTimestamp) / 1000}s window"
                    )

                    // Anomaly: too many restarts in a short period
                    if (restartCount >= MAX_RESTARTS_BEFORE_ANOMALY) {
                        ProcedureLogger.log(
                            "watchdogRestart()",
                            ProcedureStatus.ANOMALY,
                            errorDetail = "$restartCount restarts in ${RESTART_WINDOW_MS / 1000}s — possible crash loop"
                        )
                        Log.e(TAG, "ANOMALY: $restartCount restarts within ${RESTART_WINDOW_MS / 1000}s")
                    }

                    // Restart the full chain
                    CoroutineScope(Dispatchers.IO).launch {
                        runChain()
                    }
                    return@launch
                }
            }
        }
    }

    // ── Connectivity checks ─────────────────────────────

    /**
     * Result of SOCKS5 wait with diagnostic details.
     */
    data class WaitResult(
        val success: Boolean,
        val attempts: Int,
        val failReason: String
    )

    /**
     * Universal SOCKS5 probe — polls until TCP connect to host:port succeeds.
     * Used for both Hysteria2 (localhost:1080) and Yggdrasil ([ipv6]:1080).
     *
     * Returns WaitResult with detailed failure reason:
     * - "process died at attempt #N" — binary crashed during wait
     * - "timeout: N attempts, last error=..." — all attempts failed
     *
     * @param isProcessAlive lambda to check if the underlying process is still running;
     *        returns false immediately if the process has died.
     */
    private suspend fun waitForSocks5(
        host: String,
        port: Int,
        timeoutMs: Long,
        isProcessAlive: () -> Boolean
    ): WaitResult {
        val deadline = System.currentTimeMillis() + timeoutMs
        var attempts = 0
        var lastError: String = "no attempts"

        while (System.currentTimeMillis() < deadline) {
            if (!isProcessAlive()) {
                return WaitResult(false, attempts,
                    "process died at attempt #$attempts, last=$lastError")
            }

            attempts++
            try {
                java.net.Socket().use { socket ->
                    val addr = java.net.InetSocketAddress(host, port)
                    socket.connect(addr, 2000)
                    return WaitResult(true, attempts, "")
                }
            } catch (e: Exception) {
                lastError = e.javaClass.simpleName +
                    (e.message?.let { ": ${it.take(50)}" } ?: "")
                delay(500)
            }
        }
        return WaitResult(false, attempts,
            "timeout: $attempts attempts, last=$lastError")
    }
}
