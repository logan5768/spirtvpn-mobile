package com.vpn.client.ui.crash

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.vpn.client.R
import com.vpn.client.databinding.ActivityCrashBinding
import com.vpn.client.util.CrashHandler

/**
 * Crash report screen — shown in a separate process (:crash_process)
 * after an unhandled exception.
 *
 * Displays the crash report and provides:
 * - "Copy Report" — copies to clipboard
 * - "Share" — opens Android share sheet (Telegram, email, etc.)
 *
 * This replaces the default "app has stopped" dialog with
 * actionable information the user can send to the developer.
 */
class CrashActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCrashBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCrashBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val report = CrashHandler.getLastReport(this) ?: "No crash report found."
        binding.tvCrashReport.text = report

        binding.btnCopy.setOnClickListener {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Crash Report", report))
            Toast.makeText(this, getString(R.string.copied), Toast.LENGTH_SHORT).show()
        }

        binding.btnShare.setOnClickListener {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, report)
                putExtra(Intent.EXTRA_SUBJECT, "VPN Client Crash Report")
            }
            startActivity(Intent.createChooser(shareIntent, "Share crash report"))
        }
    }
}
