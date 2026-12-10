package com.wavemedia.remote.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.wavemedia.remote.R
import com.wavemedia.remote.WaveRemoteApp
import com.wavemedia.remote.config.DeviceConfig
import com.wavemedia.remote.config.EnrolmentApi
import com.wavemedia.remote.input.RemoteInputService
import com.wavemedia.remote.rtc.PeerSession
import com.wavemedia.remote.rtc.ScreenStreamer
import com.wavemedia.remote.signaling.SignalingClient
import com.wavemedia.remote.ui.ConsentActivity
import com.wavemedia.remote.ui.SetupActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * The agent. Runs as a foreground service for as long as the screen is on.
 *
 * State machine:
 *   NO_CAPTURE  – connected to relay, but no screen-capture consent yet (reports "needs-consent")
 *   READY       – capture held at 1 fps idle, waiting for an operator
 *   IN_SESSION  – ≥1 operator connected; streaming at full quality, accepting input
 */
class RemoteAgentService : Service(), SignalingClient.Listener {

    private lateinit var config: DeviceConfig
    private var signaling: SignalingClient? = null
    private var streamer: ScreenStreamer? = null
    private val sessions = mutableMapOf<String, PeerSession>()
    private val sessionOperators = mutableMapOf<String, String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var wakeLock: PowerManager.WakeLock? = null
    private var connected = false

    // TURN logins from the relay last an hour, so keep them instead of fetching on every connect
    private var cachedIce: JSONArray? = null
    private var cachedIceAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        config = DeviceConfig(this)
        // Start in "specialUse" so we can hold the signalling socket before capture consent exists.
        goForeground(withProjection = false)
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WaveRemote:agent")
            .apply { setReferenceCounted(false); acquire() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!config.isEnrolled) { stopSelf(); return START_NOT_STICKY }

        // Consent result handed over from ConsentActivity / SetupActivity
        intent?.getParcelableExtraCompat<Intent>(EXTRA_PROJECTION_DATA)?.let { data ->
            goForeground(withProjection = true)   // must happen BEFORE getMediaProjection (Android 14)
            startCapture(data)
        }

        if (signaling == null) {
            signaling = SignalingClient(config.wsUrl, config.deviceToken!!, this).also { it.connect() }
        }
        return START_STICKY
    }

    // ---- capture ---------------------------------------------------------------------------

    private fun startCapture(projectionData: Intent) {
        streamer?.release()
        streamer = runCatching {
            ScreenStreamer(this, projectionData, config.maxStreamEdge) {
                // Capture revoked (user pressed "stop sharing" or the OS killed it)
                scope.launch { onCaptureLost() }
            }
        }.onFailure { Log.e(TAG, "Capture start failed", it) }.getOrNull()
        reportStatus()
    }

    private fun onCaptureLost() {
        sessions.values.toList().forEach { it.close() }
        streamer?.release(); streamer = null
        goForeground(withProjection = false)
        reportStatus()
        ConsentActivity.launch(this)   // try to re-acquire (auto-accepted on provisioned screens)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        streamer?.onScreenConfigChanged()
        sessions.values.forEach { it.sendHello() }   // tell viewers about the new orientation
    }

    // ---- signalling ------------------------------------------------------------------------

    override fun onConnected() {
        connected = true
        reportStatus()
        updateNotification()
        scope.launch { iceServers() }   // warm the cache so the first connect doesn't wait for it
    }

    override fun onDisconnected() {
        connected = false
        updateNotification()
        // WebRTC sessions survive brief signalling drops (media is peer-to-peer / via TURN).
    }

    override fun onAuthRejected() {
        Log.w(TAG, "Device token rejected – screen was removed from WaveRetailer")
        config.clear()
        stopSelf()
    }

    override fun onMessage(msg: JSONObject) {
        val sessionId = msg.optString("sessionId")
        when (msg.optString("type")) {
            "session-start" -> startSession(sessionId, msg.optString("operatorName", "WaveRetailer operator"))
            "answer" -> sessions[sessionId]?.onAnswer(msg.getString("sdp"))
            "ice" -> sessions[sessionId]?.onRemoteCandidate(msg.getJSONObject("candidate"))
            "session-end" -> sessions[sessionId]?.close()
            "request-consent" -> if (streamer == null) ConsentActivity.launch(this)
            "ping" -> signaling?.send(JSONObject().put("type", "pong"))
        }
    }

    private suspend fun iceServers(): JSONArray {
        val cached = cachedIce
        if (cached != null && System.currentTimeMillis() - cachedIceAt < ICE_CACHE_MS) return cached
        val fresh = runCatching { EnrolmentApi.iceServers(config.serverUrl, config.deviceToken!!) }.getOrNull()
        if (fresh != null && fresh.length() > 0) {
            cachedIce = fresh
            cachedIceAt = System.currentTimeMillis()
            return fresh
        }
        return cached ?: JSONArray()
    }

    private fun startSession(sessionId: String, operatorName: String) {
        val s = streamer
        if (s == null) {
            signaling?.send(JSONObject().put("type", "session-error").put("sessionId", sessionId)
                .put("reason", "needs-consent"))
            ConsentActivity.launch(this)
            return
        }
        if (RemoteInputService.instance == null) {
            // Still stream (view-only) but warn the operator
            signaling?.send(JSONObject().put("type", "session-warning").put("sessionId", sessionId)
                .put("reason", "input-disabled"))
        }
        scope.launch {
            val session = PeerSession(
                sessionId = sessionId,
                streamer = s,
                iceServers = iceServers(),
                sendSignal = { signaling?.send(it) },
                onInput = { cmd -> scope.launch { RemoteInputService.instance?.handle(cmd) } },
                onClosed = { closed -> scope.launch { onSessionClosed(closed) } }
            )
            sessions[sessionId] = session
            sessionOperators[sessionId] = operatorName
            session.start()
            updateNotification()
        }
    }

    private fun onSessionClosed(session: PeerSession) {
        sessions.remove(session.sessionId)
        sessionOperators.remove(session.sessionId)
        signaling?.send(JSONObject().put("type", "session-ended").put("sessionId", session.sessionId))
        updateNotification()
    }

    private fun reportStatus() {
        val s = streamer
        signaling?.send(JSONObject()
            .put("type", "status")
            .put("capture", if (s != null) "ready" else "needs-consent")
            .put("input", RemoteInputService.instance != null)
            .put("width", s?.screenWidth ?: 0)
            .put("height", s?.screenHeight ?: 0)
            .put("model", Build.MODEL)
            .put("android", Build.VERSION.RELEASE)
            .put("appVersion", packageManager.getPackageInfo(packageName, 0).versionName))
    }

    // ---- foreground notification -------------------------------------------------------------

    private fun goForeground(withProjection: Boolean) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (withProjection) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && withProjection) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else 0
        ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), type)
    }

    private fun buildNotification(): Notification {
        val text = when {
            sessions.isNotEmpty() -> getString(R.string.notif_active, sessionOperators.values.joinToString())
            connected -> getString(R.string.notif_idle)
            else -> getString(R.string.notif_offline)
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, SetupActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, WaveRemoteApp.NOTIF_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification() {
        getSystemService(android.app.NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
    }

    override fun onDestroy() {
        sessions.values.toList().forEach { it.close() }
        streamer?.release()
        signaling?.close()
        wakeLock?.release()
        scope.cancel()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private inline fun <reified T : android.os.Parcelable> Intent.getParcelableExtraCompat(key: String): T? =
        if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(key, T::class.java) else getParcelableExtra(key)

    companion object {
        private const val TAG = "WaveAgent"
        private const val NOTIF_ID = 42
        private const val ICE_CACHE_MS = 30 * 60_000L   // relay TURN logins are valid for 60 minutes
        const val EXTRA_PROJECTION_DATA = "projection_data"

        fun start(context: Context, projectionData: Intent? = null) {
            val i = Intent(context, RemoteAgentService::class.java)
            projectionData?.let { i.putExtra(EXTRA_PROJECTION_DATA, it) }
            androidx.core.content.ContextCompat.startForegroundService(context, i)
        }
    }
}
