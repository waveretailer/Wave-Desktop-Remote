package com.wavemedia.remote.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.wavemedia.remote.R
import com.wavemedia.remote.config.DeviceConfig
import com.wavemedia.remote.config.EnrolmentApi
import com.wavemedia.remote.input.RemoteInputService
import com.wavemedia.remote.service.RemoteAgentService
import kotlinx.coroutines.launch

/**
 * One-time installer screen: pair → enable accessibility → allow capture.
 * After these steps the screen needs nobody in store: it reconnects after reboots and
 * accepts the screen-sharing prompt itself, so admins can log in remotely at any time.
 */
class SetupActivity : AppCompatActivity() {

    private lateinit var config: DeviceConfig
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)
        config = DeviceConfig(this)
        status = findViewById(R.id.statusText)

        val serverField = findViewById<EditText>(R.id.serverUrl).apply { setText(config.serverUrl) }
        val codeField = findViewById<EditText>(R.id.pairingCode)

        findViewById<Button>(R.id.enrolButton).setOnClickListener {
            val server = serverField.text.toString().trim()
            val code = codeField.text.toString().trim()
            if (code.isEmpty()) { toast("Enter the pairing code shown in WaveRetailer"); return@setOnClickListener }
            lifecycleScope.launch {
                runCatching { EnrolmentApi.enrol(server, code) }
                    .onSuccess {
                        config.serverUrl = server
                        config.deviceId = it.deviceId
                        config.deviceToken = it.deviceToken
                        toast("Paired as ${it.screenName.ifEmpty { it.deviceId }}")
                        refresh()
                    }
                    .onFailure { toast(it.message ?: "Pairing failed") }
            }
        }

        findViewById<Button>(R.id.accessibilityButton).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.startButton).setOnClickListener {
            if (!config.isEnrolled) { toast("Pair the screen first"); return@setOnClickListener }
            requestBatteryExemption()
            // Needed so the app can restart itself after a reboot without anyone at the screen
            if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
                toast("Turn on 'Display over other apps' for WaveRetailer Remote, then press 3 again")
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                return@setOnClickListener
            }
            ConsentActivity.launch(this)
        }

        findViewById<Button>(R.id.unpairButton).setOnClickListener {
            stopService(Intent(this, RemoteAgentService::class.java))
            config.clear()
            refresh()
        }
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun refresh() {
        val paired = config.isEnrolled
        val control = RemoteInputService.instance != null
        val autoStart = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this)
        status.text = buildString {
            append(if (paired) "✔ Paired (screen ${config.deviceId})\n" else "✖ Not paired\n")
            append(if (control) "✔ Remote control enabled\n" else "✖ Remote control (Accessibility) off\n")
            append(if (autoStart) "✔ Auto-start after reboot\n" else "✖ 'Display over other apps' not granted (needed for auto-start after reboot)\n")
            if (paired && control && autoStart) {
                append("\nAll set: admins can now log in remotely at any time. You can leave this screen.\n")
            }
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        val pm = getSystemService(PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
