package com.wavemedia.remote.signaling

import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.random.Random

/**
 * Persistent outbound WebSocket to the relay. Because the *screen* dials out, no inbound ports
 * or port-forwarding are needed at the store – it works behind any NAT / firewall that allows
 * HTTPS.
 *
 * All callbacks are delivered on the main thread.
 */
class SignalingClient(
    private val wsUrl: String,
    private val deviceToken: String,
    private val listener: Listener
) {
    interface Listener {
        fun onConnected()
        fun onDisconnected()
        fun onMessage(msg: JSONObject)
        fun onAuthRejected()
    }

    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)   // keeps NAT mappings alive, detects dead links
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val main = Handler(Looper.getMainLooper())
    private var socket: WebSocket? = null
    private var attempt = 0
    @Volatile private var stopped = false

    fun connect() {
        stopped = false
        val request = Request.Builder()
            .url(wsUrl)
            .header("Authorization", "Bearer $deviceToken")
            .build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                attempt = 0
                main.post { listener.onConnected() }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
                main.post { listener.onMessage(msg) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handleDrop(code)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "Signalling failure: ${t.message}")
                handleDrop(response?.code ?: 0)
            }
        })
    }

    private fun handleDrop(code: Int) {
        main.post { listener.onDisconnected() }
        // 4001 = token revoked / unknown device (custom close code) or HTTP 401 on upgrade
        if (code == 4001 || code == 401) {
            main.post { listener.onAuthRejected() }
            return
        }
        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        if (stopped) return
        // Exponential back-off 1s → 60s with jitter so a store-wide outage
        // doesn't cause every screen to reconnect at the same instant.
        val delay = min(60_000L, 1000L shl min(attempt, 6)) + Random.nextLong(0, 1500)
        attempt++
        main.postDelayed({ if (!stopped) connect() }, delay)
    }

    fun send(msg: JSONObject): Boolean = socket?.send(msg.toString()) ?: false

    fun close() {
        stopped = true
        main.removeCallbacksAndMessages(null)
        socket?.close(1000, "shutdown")
        socket = null
    }

    companion object { private const val TAG = "WaveSignal" }
}
