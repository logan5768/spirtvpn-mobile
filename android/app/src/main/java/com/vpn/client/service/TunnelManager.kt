package com.vpn.client.service

import android.content.Context
import android.os.Build
import android.util.Log
import com.vpn.client.model.BinaryStartResult
import com.vpn.client.model.Hysteria2Config
import com.vpn.client.model.ProcedureStatus
import com.vpn.client.model.YggdrasilConfig
import com.vpn.client.util.ProcedureLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Manages tunnel transports:
 * - Hysteria2: native binary via subprocess → SOCKS5 on 127.0.0.1:1080
 * - Yggdrasil: ygg-proxy binary → mesh network → SOCKS5 on 127.0.0.1:10800
 *
 * Binaries are packaged as .so in jniLibs/ → extracted to nativeLibraryDir
 * (always executable, unlike filesDir which may have noexec on Android 10+).
 *
 * Each start method logs granular sub-procedures:
 *   findBinary(name) → writeConfig(name) → exec(name)
 * so the procedure console shows exactly where failure occurred.
 */
class TunnelManager(private val context: Context) {

    companion object {
        private const val TAG = "TunnelManager"
        private const val H2_BINARY = "hysteria2"
        private const val T2S_BINARY = "tun2socks"
        private const val YGG_PROXY_BINARY = "ygg-proxy"
        const val YGG_LOCAL_PORT = 10800

        init {
            System.loadLibrary("tun2socks_helper")
        }
    }

    // JNI methods for tun2socks (fork+dup2+exec to pass VPN fd)
    // Returns IntArray[pid, exec_errno]: pid=-1 on failure, exec_errno=0 on success
    private external fun nativeForkExecTun2Socks(vpnFd: Int, binaryPath: String, proxyUrl: String): IntArray
    private external fun nativeKillProcess(pid: Int)
    private external fun nativeIsProcessAlive(pid: Int): Boolean

    private var hysteria2Process: Process? = null
    private var yggProxyProcess: Process? = null
    private var tun2socksPid: Int = -1

    // ── Hysteria2 (subprocess) ──────────────────────────

    suspend fun startHysteria2(config: Hysteria2Config): BinaryStartResult = withContext(Dispatchers.IO) {
        stopHysteria2()

        // Sub-procedure 1: findBinary
        val binaryPath = loggedFindBinary(H2_BINARY)
            ?: return@withContext BinaryStartResult.Failure("findBinary", "$H2_BINARY not found")

        // Sub-procedure 2: writeConfig
        val configJson = buildHysteria2ConfigJson(config)
        val configFile = loggedWriteConfig(H2_BINARY, configJson, "hysteria2.json")
            ?: return@withContext BinaryStartResult.Failure("writeConfig", "failed to write config")

        // Sub-procedure 3: exec
        loggedExecProcess(
            name = H2_BINARY,
            binaryPath = binaryPath,
            args = listOf("client", "--config", configFile.absolutePath),
            waitMs = 1000,
            storeProcess = { hysteria2Process = it },
            stdoutPrefix = "H2"
        )
    }

    fun isHysteria2Running(): Boolean = hysteria2Process?.isAlive == true

    fun stopHysteria2() {
        hysteria2Process?.let { proc ->
            proc.destroy()
            try { proc.waitFor() } catch (_: Exception) {}
        }
        hysteria2Process = null
    }

    // ── Yggdrasil (ygg-proxy binary) ────────────────────

    suspend fun startYggdrasil(config: YggdrasilConfig): BinaryStartResult = withContext(Dispatchers.IO) {
        stopYggdrasil()

        // Sub-procedure 1: findBinary
        val binaryPath = loggedFindBinary(YGG_PROXY_BINARY)
            ?: return@withContext BinaryStartResult.Failure("findBinary", "$YGG_PROXY_BINARY not found")

        // Sub-procedure 2: writeConfig
        val configJson = buildYggProxyConfigJson(config)
        val configFile = loggedWriteConfig(YGG_PROXY_BINARY, configJson, "ygg_proxy_config.json")
            ?: return@withContext BinaryStartResult.Failure("writeConfig", "failed to write config")

        // Sub-procedure 3: exec
        loggedExecProcess(
            name = YGG_PROXY_BINARY,
            binaryPath = binaryPath,
            args = listOf("-config", configFile.absolutePath),
            waitMs = 2000,
            storeProcess = { yggProxyProcess = it },
            stdoutPrefix = "YGG",
            forwardToConsole = true
        )
    }

    fun isYggdrasilRunning(): Boolean = yggProxyProcess?.isAlive == true

    fun stopYggdrasil() {
        yggProxyProcess?.let { proc ->
            proc.destroy()
            try { proc.waitFor() } catch (_: Exception) {}
        }
        yggProxyProcess = null
    }

    // ── tun2socks (bridges tun fd → SOCKS5 proxy) ──────

    suspend fun startTun2Socks(vpnFd: Int, proxyUrl: String): BinaryStartResult = withContext(Dispatchers.IO) {
        stopTun2Socks()

        // Sub-procedure 1: findBinary
        val binaryPath = loggedFindBinary(T2S_BINARY)
            ?: return@withContext BinaryStartResult.Failure("findBinary", "$T2S_BINARY not found")

        // Sub-procedure 2: exec via JNI (with errno pipe)
        val start = System.currentTimeMillis()
        ProcedureLogger.log("exec($T2S_BINARY)", ProcedureStatus.START,
            errorDetail = "fd=$vpnFd proxy=$proxyUrl")

        val result = try {
            nativeForkExecTun2Socks(vpnFd, binaryPath, proxyUrl)
        } catch (e: Exception) {
            val duration = System.currentTimeMillis() - start
            ProcedureLogger.log("exec($T2S_BINARY)", ProcedureStatus.FAIL, duration,
                "JNI exception: ${e.message}")
            return@withContext BinaryStartResult.Failure("exec", "JNI exception: ${e.message}")
        }

        val pid = result[0]
        val execErrno = result[1]

        // exec failed — errno tells us exactly why
        if (pid < 0) {
            val duration = System.currentTimeMillis() - start
            val errMsg = if (execErrno > 0) {
                "exec failed: ${errnoToString(execErrno)} (errno=$execErrno)"
            } else {
                "fork failed"
            }
            ProcedureLogger.log("exec($T2S_BINARY)", ProcedureStatus.FAIL, duration, errMsg)
            return@withContext BinaryStartResult.Failure("exec", errMsg)
        }

        tun2socksPid = pid

        // exec succeeded (pipe confirmed) — brief wait to verify process stays alive
        Thread.sleep(300)

        val alive = nativeIsProcessAlive(pid)
        val duration = System.currentTimeMillis() - start

        if (alive) {
            ProcedureLogger.log("exec($T2S_BINARY)", ProcedureStatus.SUCCESS, duration,
                "pid=$pid alive after 300ms")
            BinaryStartResult.Success(pid)
        } else {
            ProcedureLogger.log("exec($T2S_BINARY)", ProcedureStatus.FAIL, duration,
                "pid=$pid crashed after exec (started but died)")
            BinaryStartResult.Failure("exec", "process crashed after start, pid=$pid")
        }
    }

    fun isTun2SocksRunning(): Boolean {
        val pid = tun2socksPid
        if (pid <= 0) return false
        return nativeIsProcessAlive(pid)
    }

    fun stopTun2Socks() {
        val pid = tun2socksPid
        if (pid > 0) {
            nativeKillProcess(pid)
            tun2socksPid = -1
        }
    }

    // ── Stop all ────────────────────────────────────────

    fun stopAll() {
        stopTun2Socks()
        stopHysteria2()
        stopYggdrasil()
    }

    // ── Granular sub-procedure helpers ────────────────────

    /**
     * Find binary by name, log the sub-procedure.
     * Search order: nativeLibraryDir (always executable) → filesDir → filesDir/bin
     */
    private fun loggedFindBinary(name: String): String? {
        val start = System.currentTimeMillis()

        val candidates = listOf(
            File(context.applicationInfo.nativeLibraryDir, "lib${name}.so"),
            File(context.filesDir, name),
            File(context.filesDir, "bin/$name"),
        )

        for (f in candidates) {
            if (f.exists()) {
                if (!f.canExecute()) f.setExecutable(true)
                val sizeMb = String.format("%.1f", f.length() / 1_000_000.0)
                val elfArch = verifyElfArch(f.absolutePath)
                val deviceAbi = Build.SUPPORTED_ABIS[0]
                val archStatus = when {
                    elfArch == "arm64" && deviceAbi == "arm64-v8a" -> "OK"
                    elfArch == "armv7" && deviceAbi == "armeabi-v7a" -> "OK"
                    elfArch == "armv7" && deviceAbi == "arm64-v8a" -> "OK(compat)"
                    elfArch == "unknown" -> "?"
                    else -> "MISMATCH"
                }
                val duration = System.currentTimeMillis() - start
                ProcedureLogger.log("findBinary($name)", ProcedureStatus.SUCCESS, duration,
                    "${f.name} ${sizeMb}MB ELF=$elfArch $archStatus")
                return f.absolutePath
            }
        }

        val duration = System.currentTimeMillis() - start
        val checked = candidates.joinToString(", ") { "${it.name}=${it.exists()}" }
        ProcedureLogger.log("findBinary($name)", ProcedureStatus.FAIL, duration,
            "not found [$checked]")
        return null
    }

    /**
     * Write config file, log the sub-procedure.
     */
    private fun loggedWriteConfig(name: String, content: String, filename: String): File? {
        val start = System.currentTimeMillis()
        return try {
            val file = File(context.filesDir, filename)
            file.writeText(content)
            val duration = System.currentTimeMillis() - start
            ProcedureLogger.log("writeConfig($name)", ProcedureStatus.SUCCESS, duration,
                "${content.length} bytes → $filename")
            file
        } catch (e: Exception) {
            val duration = System.currentTimeMillis() - start
            ProcedureLogger.log("writeConfig($name)", ProcedureStatus.FAIL, duration,
                "IOException: ${e.message}")
            null
        }
    }

    /**
     * Fork+exec a ProcessBuilder-based binary, log the sub-procedure.
     * Captures stderr separately for diagnostics.
     */
    private fun loggedExecProcess(
        name: String,
        binaryPath: String,
        args: List<String>,
        waitMs: Long,
        storeProcess: (Process) -> Unit,
        stdoutPrefix: String,
        forwardToConsole: Boolean = false
    ): BinaryStartResult {
        val start = System.currentTimeMillis()
        ProcedureLogger.log("exec($name)", ProcedureStatus.START)

        return try {
            val pb = ProcessBuilder(listOf(binaryPath) + args)
            pb.directory(context.filesDir)
            pb.redirectErrorStream(false) // separate stderr for diagnostics

            val proc = pb.start()

            // Capture stderr for diagnostics (first 5 lines)
            val stderrLines = mutableListOf<String>()
            Thread {
                try {
                    proc.errorStream.bufferedReader().forEachLine { line ->
                        synchronized(stderrLines) { if (stderrLines.size < 5) stderrLines.add(line) }
                        Log.w(TAG, "$stdoutPrefix-ERR: $line")
                    }
                } catch (_: Exception) {}
            }.start()

            // stdout reader
            Thread {
                try {
                    proc.inputStream.bufferedReader().forEachLine { line ->
                        Log.w(TAG, "$stdoutPrefix: $line")
                        if (forwardToConsole && !line.startsWith("[ygg-core]")) {
                            ProcedureLogger.logRaw("ygg: $line")
                        }
                    }
                } catch (_: Exception) {}
                Log.w(TAG, "$stdoutPrefix: ended, exit=${try { proc.exitValue() } catch (_: Exception) { "running" }}")
            }.start()

            Thread.sleep(waitMs)

            val duration = System.currentTimeMillis() - start

            if (proc.isAlive) {
                val pid = try {
                    // Process.pid() is Java 9+ / Android API 33+
                    // Fallback: read /proc/self/.. or just report -1
                    val pidMethod = proc.javaClass.getMethod("pid")
                    (pidMethod.invoke(proc) as Long).toInt()
                } catch (_: Exception) { -1 }
                storeProcess(proc)
                ProcedureLogger.log("exec($name)", ProcedureStatus.SUCCESS, duration,
                    "pid=$pid alive after ${waitMs}ms")
                BinaryStartResult.Success(pid)
            } else {
                val exitCode = try { proc.exitValue() } catch (_: Exception) { -1 }
                val stderr = synchronized(stderrLines) {
                    stderrLines.firstOrNull()?.take(80) ?: "(no stderr)"
                }
                ProcedureLogger.log("exec($name)", ProcedureStatus.FAIL, duration,
                    "exit=$exitCode stderr=\"$stderr\"")
                BinaryStartResult.Failure("exec", "exit=$exitCode stderr=$stderr")
            }
        } catch (e: Exception) {
            val duration = System.currentTimeMillis() - start
            ProcedureLogger.log("exec($name)", ProcedureStatus.FAIL, duration,
                "fork exception: ${e.message}")
            BinaryStartResult.Failure("exec", "fork exception: ${e.message}")
        }
    }

    /**
     * Read ELF header to verify binary architecture.
     * Returns "arm64", "armv7", or "unknown".
     */
    private fun verifyElfArch(path: String): String {
        return try {
            val file = File(path)
            if (!file.exists() || file.length() < 20) return "unknown"

            val header = ByteArray(20)
            file.inputStream().use { it.read(header) }

            // ELF magic: 0x7F 'E' 'L' 'F'
            if (header[0] != 0x7F.toByte() || header[1] != 'E'.code.toByte() ||
                header[2] != 'L'.code.toByte() || header[3] != 'F'.code.toByte()) {
                return "not_elf"
            }

            val elfClass = header[4].toInt() // 1=32-bit, 2=64-bit
            // e_machine at offset 18 (little-endian): 0x28=ARM, 0xB7=AArch64
            val machine = (header[18].toInt() and 0xFF) or ((header[19].toInt() and 0xFF) shl 8)

            when {
                elfClass == 2 && machine == 0xB7 -> "arm64"
                elfClass == 1 && machine == 0x28 -> "armv7"
                else -> "unknown(class=$elfClass,machine=0x${machine.toString(16)})"
            }
        } catch (_: Exception) {
            "read_error"
        }
    }

    /**
     * Map common errno values to human-readable strings.
     * Covers the most likely exec failures on Android.
     */
    private fun errnoToString(errno: Int): String = when (errno) {
        1  -> "EPERM (operation not permitted)"
        2  -> "ENOENT (binary not found)"
        8  -> "ENOEXEC (exec format error — wrong arch?)"
        12 -> "ENOMEM (out of memory)"
        13 -> "EACCES (permission denied — noexec mount?)"
        14 -> "EFAULT (bad address)"
        20 -> "ENOTDIR (not a directory)"
        21 -> "EISDIR (is a directory)"
        22 -> "EINVAL (invalid argument)"
        26 -> "ETXTBSY (text file busy)"
        28 -> "ENOSPC (no space left on device)"
        36 -> "ENAMETOOLONG (file name too long)"
        else -> "errno=$errno"
    }

    // ── Config builders ──────────────────────────────────

    private fun buildHysteria2ConfigJson(config: Hysteria2Config): String {
        return """
        {
            "server": "${config.server}",
            "auth": "${config.auth}",
            "tls": {
                "sni": "${config.sni}",
                "insecure": false
            },
            "socks5": {
                "listen": "127.0.0.1:1080"
            }
        }
        """.trimIndent()
    }

    private fun buildYggProxyConfigJson(config: YggdrasilConfig): String {
        val peersArray = config.peers.joinToString(",") { "\"$it\"" }
        return """
        {
            "peers": [$peersArray],
            "remote_addr": "[${config.proxyHost}]:${config.proxyPort}",
            "listen_addr": "127.0.0.1:$YGG_LOCAL_PORT"
        }
        """.trimIndent()
    }
}
