package com.vpn.client.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.vpn.client.BuildConfig
import com.vpn.client.config.SecureConfigStore
import com.vpn.client.databinding.ActivitySettingsBinding
import com.vpn.client.network.ProvisionClient
import com.vpn.client.util.CrashHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings screen:
 * - 8-digit code input + "Get Config" button
 * - Installed apps with checkboxes for tunnel exclusion
 * - "Send Last Crash Report" button
 */
class SettingsActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "SettingsActivity"
    }

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var configStore: SecureConfigStore
    private lateinit var provisionClient: ProvisionClient
    private val appItems = mutableListOf<AppItem>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        configStore = SecureConfigStore(this)
        provisionClient = ProvisionClient(BuildConfig.PROVISION_URL)

        setupCodeInput()
        setupAppList()
        setupCrashReport()
    }

    // ── Code Input ──────────────────────────────────────

    private fun setupCodeInput() {
        binding.btnGetConfig.setOnClickListener {
            val code = binding.etCode.text.toString().trim()
            if (code.length != 8 || !code.all { it.isDigit() }) {
                binding.tvProvisionStatus.text = "Error: code must be exactly 8 digits"
                binding.tvProvisionStatus.setTextColor(0xFFE94560.toInt())
                return@setOnClickListener
            }

            binding.btnGetConfig.isEnabled = false
            binding.tvProvisionStatus.text = "Requesting config..."
            binding.tvProvisionStatus.setTextColor(0xFFFFA500.toInt())

            lifecycleScope.launch {
                val result = provisionClient.provision(code)

                withContext(Dispatchers.Main) {
                    binding.btnGetConfig.isEnabled = true

                    when (result) {
                        is ProvisionClient.ProvisionResult.Success -> {
                            Log.i(TAG, "Provision OK: h2=${result.config.hysteria2.server}, ygg=${result.config.yggdrasil.proxyHost}")
                            configStore.saveConfig(result.config)
                            binding.tvProvisionStatus.text = "Config saved successfully!"
                            binding.tvProvisionStatus.setTextColor(0xFF53DF83.toInt())
                        }
                        is ProvisionClient.ProvisionResult.Error -> {
                            Log.e(TAG, "Provision error: ${result.code} ${result.message}")
                            val msg = when (result.message) {
                                "invalid_code" -> "Invalid code"
                                "code_used" -> "Code already used"
                                "rate_limit_exceeded" -> "Too many attempts, wait 10 min"
                                else -> "Error: ${result.message} (HTTP ${result.code})"
                            }
                            binding.tvProvisionStatus.text = msg
                            binding.tvProvisionStatus.setTextColor(0xFFE94560.toInt())
                        }
                        is ProvisionClient.ProvisionResult.NetworkError -> {
                            Log.e(TAG, "Provision network error", result.exception)
                            binding.tvProvisionStatus.text = "Network error: ${result.exception.message}"
                            binding.tvProvisionStatus.setTextColor(0xFFE94560.toInt())
                        }
                    }
                }
            }
        }
    }

    // ── App Exclusion List ──────────────────────────────

    private fun setupAppList() {
        val excludedApps = configStore.loadExcludedApps()
        val pm = packageManager

        lifecycleScope.launch(Dispatchers.IO) {
            val installedApps = pm.getInstalledApplications(0)
                .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 } // user apps only
                .sortedBy { pm.getApplicationLabel(it).toString().lowercase() }
                .map { appInfo ->
                    AppItem(
                        packageName = appInfo.packageName,
                        appName = pm.getApplicationLabel(appInfo).toString(),
                        icon = try { pm.getApplicationIcon(appInfo) } catch (_: Exception) { null },
                        isExcluded = excludedApps.contains(appInfo.packageName)
                    )
                }

            withContext(Dispatchers.Main) {
                appItems.clear()
                appItems.addAll(installedApps)

                val adapter = AppListAdapter(appItems) { item, isExcluded ->
                    // Save immediately on toggle
                    val current = configStore.loadExcludedApps().toMutableSet()
                    if (isExcluded) current.add(item.packageName)
                    else current.remove(item.packageName)
                    configStore.saveExcludedApps(current)
                }

                binding.rvApps.layoutManager = LinearLayoutManager(this@SettingsActivity)
                binding.rvApps.adapter = adapter
            }
        }
    }

    // ── Crash Report ────────────────────────────────────

    private fun setupCrashReport() {
        binding.btnCrashReport.setOnClickListener {
            val report = CrashHandler.getLastReport(this)
            if (report == null) {
                Toast.makeText(this, getString(com.vpn.client.R.string.no_crash_report), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            // Share via Android share sheet
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, report)
                putExtra(Intent.EXTRA_SUBJECT, "VPN Client Crash Report")
            }
            startActivity(Intent.createChooser(shareIntent, "Share crash report"))
        }
    }
}
