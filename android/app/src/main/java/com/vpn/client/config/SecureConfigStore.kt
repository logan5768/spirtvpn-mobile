package com.vpn.client.config

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import com.vpn.client.model.Hysteria2Config
import com.vpn.client.model.ProcedureStatus
import com.vpn.client.model.VpnConfig
import com.vpn.client.model.YggdrasilConfig
import com.vpn.client.util.ProcedureLogger

/**
 * Encrypted storage for VPN configs using EncryptedSharedPreferences.
 *
 * All operations are logged via ProcedureLogger for diagnostics:
 * - initEncryptedPrefs() — MasterKey + EncryptedSharedPreferences init
 * - loadConfig() — per-field loading with null detection
 * - saveConfig() — write confirmation
 */
class SecureConfigStore(private val context: Context) {

    companion object {
        private const val FILE_NAME = "vpn_secure_config"
        private const val KEY_H2_SERVER = "h2_server"
        private const val KEY_H2_AUTH = "h2_auth"
        private const val KEY_H2_SNI = "h2_sni"
        private const val KEY_YG_PEERS = "yg_peers"
        private const val KEY_YG_PROXY_HOST = "yg_proxy_host"
        private const val KEY_YG_PROXY_PORT = "yg_proxy_port"
        private const val KEY_CONFIG_SAVED = "config_saved"
        private const val KEY_EXCLUDED_APPS = "excluded_apps"
    }

    private var prefs: SharedPreferences? = null

    /**
     * Initialize EncryptedSharedPreferences with MasterKey.
     * Logged as sub-procedure — can fail on KeyStore corruption.
     */
    private fun getPrefs(): SharedPreferences {
        prefs?.let { return it }

        val start = System.currentTimeMillis()
        return try {
            val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
            val esp = EncryptedSharedPreferences.create(
                FILE_NAME,
                masterKeyAlias,
                context.applicationContext,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            val duration = System.currentTimeMillis() - start
            ProcedureLogger.log("initEncryptedPrefs()", ProcedureStatus.SUCCESS, duration,
                "AES256_GCM master key OK")
            prefs = esp
            esp
        } catch (e: Exception) {
            val duration = System.currentTimeMillis() - start
            ProcedureLogger.log("initEncryptedPrefs()", ProcedureStatus.FAIL, duration,
                "${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
    }

    /**
     * Save VPN config to encrypted storage.
     */
    fun saveConfig(config: VpnConfig) {
        val start = System.currentTimeMillis()
        try {
            getPrefs().edit().apply {
                putString(KEY_H2_SERVER, config.hysteria2.server)
                putString(KEY_H2_AUTH, config.hysteria2.auth)
                putString(KEY_H2_SNI, config.hysteria2.sni)
                putString(KEY_YG_PEERS, config.yggdrasil.peers.joinToString(","))
                putString(KEY_YG_PROXY_HOST, config.yggdrasil.proxyHost)
                putInt(KEY_YG_PROXY_PORT, config.yggdrasil.proxyPort)
                putBoolean(KEY_CONFIG_SAVED, true)
                apply()
            }
            val duration = System.currentTimeMillis() - start
            ProcedureLogger.log("saveConfig()", ProcedureStatus.SUCCESS, duration,
                "h2=${config.hysteria2.server}, ygg=${config.yggdrasil.peers.size} peers")
        } catch (e: Exception) {
            val duration = System.currentTimeMillis() - start
            ProcedureLogger.log("saveConfig()", ProcedureStatus.FAIL, duration,
                "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * Load VPN config from encrypted storage.
     * Returns null if config is absent or corrupted.
     * Logs which specific field is missing on failure.
     */
    fun loadConfig(): VpnConfig? {
        val start = System.currentTimeMillis()

        val p = try {
            getPrefs()
        } catch (e: Exception) {
            // initEncryptedPrefs already logged the failure
            return null
        }

        if (!p.getBoolean(KEY_CONFIG_SAVED, false)) {
            val duration = System.currentTimeMillis() - start
            ProcedureLogger.log("loadConfig()", ProcedureStatus.FAIL, duration,
                "config_saved flag is false (no config)")
            return null
        }

        return try {
            val h2Server = p.getString(KEY_H2_SERVER, null)
            if (h2Server == null) {
                logMissingField(start, KEY_H2_SERVER); return null
            }

            val h2Auth = p.getString(KEY_H2_AUTH, null)
            if (h2Auth == null) {
                logMissingField(start, KEY_H2_AUTH); return null
            }

            val h2Sni = p.getString(KEY_H2_SNI, null)
            if (h2Sni == null) {
                logMissingField(start, KEY_H2_SNI); return null
            }

            val ygPeersRaw = p.getString(KEY_YG_PEERS, null)
            if (ygPeersRaw == null) {
                logMissingField(start, KEY_YG_PEERS); return null
            }
            val ygPeers = ygPeersRaw.split(",").filter { it.isNotBlank() }
            if (ygPeers.isEmpty()) {
                logMissingField(start, "$KEY_YG_PEERS (empty after split)"); return null
            }

            val ygProxyHost = p.getString(KEY_YG_PROXY_HOST, null)
            if (ygProxyHost == null) {
                logMissingField(start, KEY_YG_PROXY_HOST); return null
            }

            val ygProxyPort = p.getInt(KEY_YG_PROXY_PORT, 1080)

            val config = VpnConfig(
                hysteria2 = Hysteria2Config(server = h2Server, auth = h2Auth, sni = h2Sni),
                yggdrasil = YggdrasilConfig(peers = ygPeers, proxyHost = ygProxyHost, proxyPort = ygProxyPort)
            )

            val duration = System.currentTimeMillis() - start
            ProcedureLogger.log("loadConfig()", ProcedureStatus.SUCCESS, duration,
                "h2=$h2Server, ygg=${ygPeers.size} peers")
            config
        } catch (e: Exception) {
            val duration = System.currentTimeMillis() - start
            ProcedureLogger.log("loadConfig()", ProcedureStatus.FAIL, duration,
                "${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private fun logMissingField(startMs: Long, fieldName: String) {
        val duration = System.currentTimeMillis() - startMs
        ProcedureLogger.log("loadConfig()", ProcedureStatus.FAIL, duration,
            "field $fieldName returned null")
    }

    /**
     * Check if a config exists in storage.
     */
    fun hasConfig(): Boolean = try {
        getPrefs().getBoolean(KEY_CONFIG_SAVED, false)
    } catch (_: Exception) {
        false
    }

    /**
     * Clear stored config.
     */
    fun clearConfig() {
        try {
            getPrefs().edit().clear().apply()
        } catch (_: Exception) {}
    }

    // ── Exclusion list ──────────────────────────────────

    fun saveExcludedApps(packageNames: Set<String>) {
        try {
            getPrefs().edit()
                .putStringSet(KEY_EXCLUDED_APPS, packageNames)
                .apply()
        } catch (_: Exception) {}
    }

    fun loadExcludedApps(): Set<String> {
        return try {
            getPrefs().getStringSet(KEY_EXCLUDED_APPS, emptySet()) ?: emptySet()
        } catch (_: Exception) {
            emptySet()
        }
    }
}
