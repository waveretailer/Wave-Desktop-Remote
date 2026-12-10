package com.wavemedia.remote.rtc

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

/**
 * One WebRTC connection between this screen and one WaveRetailer operator's browser.
 *
 *   screen ──(video track: H.264/VP8, DTLS-SRTP encrypted)──▶ browser
 *   screen ◀─(data channel "input": JSON taps/swipes/keys)─── browser
 *
 * The screen is always the offerer (it owns the media). Signalling messages are passed out
 * through [sendSignal] and back in via [onAnswer] / [onRemoteCandidate].
 */
class PeerSession(
    val sessionId: String,
    private val streamer: ScreenStreamer,
    iceServers: JSONArray,
    private val sendSignal: (JSONObject) -> Unit,
    private val onInput: (JSONObject) -> Unit,
    private val onClosed: (PeerSession) -> Unit
) {
    private val pc: PeerConnection
    private val inputChannel: DataChannel
    private var sender: RtpSender? = null
    private var closed = false
    private var joined = false
    private val pendingRemoteCandidates = mutableListOf<IceCandidate>()
    private var remoteDescriptionSet = false

    init {
        val config = PeerConnection.RTCConfiguration(parseIceServers(iceServers)).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            // Start gathering routes before the offer is made, so the first candidates go out sooner
            iceCandidatePoolSize = 2
        }

        pc = streamer.factory.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate) {
                sendSignal(JSONObject()
                    .put("type", "ice")
                    .put("sessionId", sessionId)
                    .put("candidate", JSONObject()
                        .put("candidate", c.sdp)
                        .put("sdpMid", c.sdpMid)
                        .put("sdpMLineIndex", c.sdpMLineIndex)))
            }

            override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
                Log.i(TAG, "[$sessionId] connection: $state")
                when (state) {
                    PeerConnection.PeerConnectionState.FAILED,
                    PeerConnection.PeerConnectionState.CLOSED -> close()
                    else -> Unit
                }
            }

            override fun onSignalingChange(s: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
            override fun onAddStream(s: MediaStream) {}
            override fun onRemoveStream(s: MediaStream) {}
            override fun onDataChannel(dc: DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver, s: Array<out MediaStream>) {}
        }) ?: error("Could not create PeerConnection")

        // Switch the capture to full quality now, not after connecting, so the first picture is
        // sharp and the encoder is already warm when the link comes up
        streamer.viewerJoined()
        joined = true

        sender = pc.addTrack(streamer.track, listOf("wave-screen"))
        tuneSender()

        inputChannel = pc.createDataChannel("input", DataChannel.Init().apply { ordered = true })
        inputChannel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previous: Long) {}
            override fun onStateChange() {
                if (inputChannel.state() == DataChannel.State.OPEN) sendHello()
            }
            override fun onMessage(buffer: DataChannel.Buffer) {
                val bytes = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
                runCatching { JSONObject(String(bytes, StandardCharsets.UTF_8)) }
                    .onSuccess(onInput)
                    .onFailure { Log.w(TAG, "Bad input message") }
            }
        })
    }

    /** Text legibility matters more than smooth motion for remote support of signage UIs. */
    private fun tuneSender() {
        val s = sender ?: return
        val params = s.parameters
        params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
        params.encodings.firstOrNull()?.apply {
            maxBitrateBps = 2_500_000
            minBitrateBps = 150_000
            maxFramerate = 20
        }
        s.setParameters(params)   // Java setter returns boolean, so no Kotlin property syntax
    }

    fun start() {
        pc.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(sdp: SessionDescription) {
                // Send the offer straight away; setting it locally runs alongside
                sendSignal(JSONObject()
                    .put("type", "offer")
                    .put("sessionId", sessionId)
                    .put("sdp", sdp.description))
                pc.setLocalDescription(SimpleSdpObserver(), sdp)
            }
            override fun onCreateFailure(error: String?) {
                Log.e(TAG, "createOffer failed: $error"); close()
            }
        }, MediaConstraints())
    }

    fun onAnswer(sdp: String) {
        pc.setRemoteDescription(object : SimpleSdpObserver() {
            override fun onSetSuccess() {
                remoteDescriptionSet = true
                pendingRemoteCandidates.forEach { pc.addIceCandidate(it) }
                pendingRemoteCandidates.clear()
            }
        }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    fun onRemoteCandidate(c: JSONObject) {
        val cand = IceCandidate(c.optString("sdpMid"), c.optInt("sdpMLineIndex"), c.getString("candidate"))
        if (remoteDescriptionSet) pc.addIceCandidate(cand) else pendingRemoteCandidates += cand
    }

    /** Tells the viewer the true panel size/orientation so it can map clicks precisely. */
    fun sendHello() = sendData(JSONObject()
        .put("t", "hello")
        .put("width", streamer.screenWidth)
        .put("height", streamer.screenHeight)
        .put("model", android.os.Build.MODEL))

    fun sendData(json: JSONObject) {
        if (inputChannel.state() != DataChannel.State.OPEN) return
        val bytes = json.toString().toByteArray(StandardCharsets.UTF_8)
        inputChannel.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
    }

    fun close() {
        if (closed) return
        closed = true
        if (joined) streamer.viewerLeft()
        runCatching { inputChannel.unregisterObserver(); inputChannel.close() }
        runCatching { pc.close(); pc.dispose() }
        onClosed(this)
    }

    private fun parseIceServers(arr: JSONArray): List<PeerConnection.IceServer> {
        val list = mutableListOf<PeerConnection.IceServer>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val urls = o.opt("urls").let { u ->
                if (u is JSONArray) (0 until u.length()).map { u.getString(it) } else listOf(u.toString())
            }
            val b = PeerConnection.IceServer.builder(urls)
            if (o.has("username")) b.setUsername(o.getString("username"))
            if (o.has("credential")) b.setPassword(o.getString("credential"))
            list += b.createIceServer()
        }
        if (list.isEmpty()) {
            list += PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
        }
        return list
    }

    open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) { Log.w(TAG, "SDP create failure: $error") }
        override fun onSetFailure(error: String?) { Log.w(TAG, "SDP set failure: $error") }
    }

    companion object { private const val TAG = "WavePeer" }
}
