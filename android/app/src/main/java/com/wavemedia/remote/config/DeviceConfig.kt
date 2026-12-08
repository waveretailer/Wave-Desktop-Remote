package com.wavemedia.remote.config

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.wavemedia.remote.BuildConfig

/**
 * Persists the screen's identity and credentials, encrypted at rest with the Android Keystore.
 *
 * deviceId    – the WaveRetailer screen ID assigned at enrolment
 * deviceToken – long-lived secret used to authenticate the signalling socket
 *               (only its hash is stored server-side; it can be revoked from WaveRetailer)
 */
class DeviceConfig(context: Context) {

    private val prefs: SharedPreferences = EncryptedSharedPreferences.create(
        context,
        "wave_remote_secure",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    var serverUrl: String
        get() = prefs.getString(KEY_SERVER, BuildConfig.DEFAULT_SERVER_URL)!!
        set(v) = prefs.edit().putString(KEY_SERVER, v.trimEnd('/')).apply()

    var deviceId: String?
        get() = prefs.getString(KEY_DEVICE_ID, null)
        set(v) = prefs.edit().putString(KEY_DEVICE_ID, v).apply()

    var deviceToken: String?
        get() = prefs.getString(KEY_TOKEN, null)
        set(v) = prefs.edit().putString(KEY_TOKEN, v).apply()

    /** Max long edge of the streamed image. 1280 keeps bandwidth low on store broadband. */
    var maxStreamEdge: Int
        get() = prefs.getInt(KEY_MAX_EDGE, 1280)
        set(v) = prefs.edit().putInt(KEY_MAX_EDGE, v).apply()

    /**
     * Fallback for builds where `appops set … PROJECT_MEDIA allow` doesn't skip the consent
     * dialog: the accessibility service presses "Start now" for us – but only while this flag
     * is armed by ConsentActivity, so it can never click anything else in SystemUI.
     */
    var autoConsentEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CONSENT, true)
        set(v) = prefs.edit().putBoolean(KEY_AUTO_CONSENT, v).apply()

    val isEnrolled: Boolean get() = !deviceId.isNullOrEmpty() && !deviceToken.isNullOrEmpty()

    fun clear() = prefs.edit()
        .remove(KEY_DEVICE_ID)
        .remove(KEY_TOKEN)
        .apply()

    val wsUrl: String
        get() = serverUrl.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") + "/ws/device"

    companion object {
        private const val KEY_SERVER = "server_url"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_TOKEN = "device_token"
        private const val KEY_MAX_EDGE = "max_edge"
        private const val KEY_AUTO_CONSENT = "auto_consent"
    }
}
