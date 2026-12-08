package com.wavemedia.remote.boot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.wavemedia.remote.config.DeviceConfig
import com.wavemedia.remote.ui.ConsentActivity

/**
 * Brings the agent back after a power cut / reboot / app update.
 *
 * Starting an activity from the background needs SYSTEM_ALERT_WINDOW ("Display over other apps")
 * on Android 10+ – granted during provisioning. A short delay lets the Kiosk Player and
 * SystemUI finish starting first.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!DeviceConfig(context).isEnrolled) return
        val app = context.applicationContext
        val pending = goAsync()   // keep the process alive for the short delay
        Handler(Looper.getMainLooper()).postDelayed({
            ConsentActivity.launch(app)
            pending.finish()
        }, 5_000)
    }
}
