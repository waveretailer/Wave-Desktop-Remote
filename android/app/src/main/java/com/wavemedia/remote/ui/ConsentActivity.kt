package com.wavemedia.remote.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.wavemedia.remote.config.DeviceConfig
import com.wavemedia.remote.input.RemoteInputService
import com.wavemedia.remote.service.RemoteAgentService

/**
 * Invisible activity whose only job is to obtain screen-capture consent and hand the result to
 * RemoteAgentService. Launched at setup, after boot, and whenever capture is lost.
 */
class ConsentActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mpm = getSystemService(MediaProjectionManager::class.java)

        if (DeviceConfig(this).autoConsentEnabled) {
            RemoteInputService.consentArmed = true
            main.postDelayed({ RemoteInputService.consentArmed = false }, 15_000)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Deprecated("Activity result API not needed for this headless activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        RemoteInputService.consentArmed = false
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            RemoteAgentService.start(this, data)
        } else {
            RemoteAgentService.start(this)   // keep signalling alive; status = needs-consent
        }
        finish()
    }

    companion object {
        private const val REQ_CAPTURE = 1001

        fun launch(context: Context) {
            context.startActivity(
                Intent(context, ConsentActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            )
        }
    }
}
