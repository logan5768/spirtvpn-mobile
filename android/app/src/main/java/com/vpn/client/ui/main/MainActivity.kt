package com.vpn.client.ui.main

import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.vpn.client.VpnClientApp
import com.vpn.client.databinding.ActivityMainBinding
import com.vpn.client.model.ProcedureStatus
import com.vpn.client.model.VpnState
import com.vpn.client.service.TunnelVpnService
import com.vpn.client.ui.settings.SettingsActivity
import com.vpn.client.util.ProcedureLogger
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Debug UI — single screen showing:
 * - Current VPN state enum
 * - Active tunnel name
 * - Live procedure timers
 * - Scrolling procedure console
 * - Connect/Disconnect button
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var vpnPermissionRetries = 0
    private val MAX_VPN_RETRIES = 3

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            ProcedureLogger.log("initVpnService()", ProcedureStatus.SUCCESS)
            startVpnService()
        } else {
            vpnPermissionRetries++
            if (vpnPermissionRetries < MAX_VPN_RETRIES) {
                ProcedureLogger.log("initVpnService()", ProcedureStatus.RETRY, errorDetail = "attempt ${vpnPermissionRetries + 1}")
                requestVpnPermission()
            } else {
                ProcedureLogger.log("initVpnService()", ProcedureStatus.FAIL, errorDetail = "max retries exceeded")
                Toast.makeText(this, "VPN permission required", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Update crash handler state reference
        (application as? VpnClientApp)?.crashHandler?.lastState = VpnState.IDLE

        setupButtons()
        observeState()
        observeConsole()
        startTimerUpdates()
    }

    private fun setupButtons() {
        binding.btnConnect.setOnClickListener {
            val supervisor = TunnelVpnService.supervisor
            val currentState = supervisor?.state?.value ?: VpnState.IDLE

            if (currentState.isConnected || currentState != VpnState.IDLE) {
                // Disconnect
                stopVpnService()
            } else {
                // Connect
                vpnPermissionRetries = 0
                ProcedureLogger.log("initVpnService()", ProcedureStatus.START)
                requestVpnPermission()
            }
        }

        binding.btnSwitch.setOnClickListener {
            TunnelVpnService.supervisor?.switchTransport(lifecycleScope)
        }

        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    private fun requestVpnPermission() {
        val intent = VpnService.prepare(this)
        if (intent != null) {
            vpnPermissionLauncher.launch(intent)
        } else {
            // Already permitted
            ProcedureLogger.log("initVpnService()", ProcedureStatus.SUCCESS, errorDetail = "already permitted")
            startVpnService()
        }
    }

    private fun startVpnService() {
        val intent = Intent(this, TunnelVpnService::class.java).apply {
            action = TunnelVpnService.ACTION_START
        }
        startForegroundService(intent)
    }

    private fun stopVpnService() {
        val intent = Intent(this, TunnelVpnService::class.java).apply {
            action = TunnelVpnService.ACTION_STOP
        }
        startService(intent)
    }

    // ── Observers ───────────────────────────────────────

    private fun observeState() {
        lifecycleScope.launch {
            // Poll supervisor state (it may not exist yet)
            while (isActive) {
                val supervisor = TunnelVpnService.supervisor
                if (supervisor != null) {
                    supervisor.state.collectLatest { state ->
                        updateStateUI(state)
                        // Update crash handler
                        (application as? VpnClientApp)?.crashHandler?.lastState = state
                    }
                }
                delay(500)
            }
        }
    }

    private fun updateStateUI(state: VpnState) {
        binding.tvState.text = state.name
        binding.tvTunnel.text = "Tunnel: ${state.activeTunnel ?: "none"}"

        // Color code the state
        val color = when {
            state.isConnected -> 0xFF53DF83.toInt()  // green
            state.isError -> 0xFFE94560.toInt()      // red
            state == VpnState.IDLE -> 0xFFAAAAAA.toInt()  // gray
            else -> 0xFFFFA500.toInt()               // orange (in progress)
        }
        binding.tvState.setTextColor(color)

        // Button text
        binding.btnConnect.text = if (state == VpnState.IDLE) "Connect" else "Disconnect"

        // Switch transport button
        when (state) {
            VpnState.CONNECTED_HYSTERIA2 -> {
                binding.btnSwitch.visibility = View.VISIBLE
                binding.btnSwitch.text = "Switch to Yggdrasil"
                binding.btnSwitch.isEnabled = true
            }
            VpnState.CONNECTED_YGGDRASIL -> {
                binding.btnSwitch.visibility = View.VISIBLE
                binding.btnSwitch.text = "Switch to Hysteria2"
                binding.btnSwitch.isEnabled = true
            }
            VpnState.SWITCHING_TO_HYSTERIA2, VpnState.SWITCHING_TO_YGGDRASIL -> {
                binding.btnSwitch.visibility = View.VISIBLE
                binding.btnSwitch.text = "Switching…"
                binding.btnSwitch.isEnabled = false
            }
            else -> {
                binding.btnSwitch.visibility = View.GONE
            }
        }
    }

    private fun observeConsole() {
        lifecycleScope.launch {
            ProcedureLogger.events.collectLatest { events ->
                val text = events.joinToString("\n") { it.formatLine() }
                binding.tvConsole.text = text

                // Auto-scroll to bottom
                binding.scrollConsole.post {
                    binding.scrollConsole.fullScroll(android.view.View.FOCUS_DOWN)
                }
            }
        }
    }

    /**
     * Update active procedure timers every 100ms for live countdown display.
     */
    private fun startTimerUpdates() {
        lifecycleScope.launch {
            while (isActive) {
                val timers = ProcedureLogger.activeTimers.value
                if (timers.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    val lines = timers.map { (name, startTime) ->
                        val elapsed = (now - startTime) / 1000.0
                        "$name  ${String.format("%.1fs", elapsed)}"
                    }
                    binding.tvTimers.text = lines.joinToString("\n")
                } else {
                    binding.tvTimers.text = "(no active procedures)"
                }
                delay(100)
            }
        }
    }
}
