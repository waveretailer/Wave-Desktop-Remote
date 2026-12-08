package com.wavemedia.remote.rtc

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.PeerConnectionFactory
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

/**
 * Owns the single MediaProjection for the lifetime of the agent service.
 *
 * Why one long-lived capture instead of one per session?
 * On Android 14+ a MediaProjection token can create exactly ONE virtual display and the consent
 * intent can't be reused. So we grab the screen once (at boot / setup) and keep it, throttling to
 * a tiny 1 fps thumbnail when nobody is watching and jumping to full quality when a WaveRetailer
 * operator connects. The idle stream also lets WaveRetailer show a live-ish preview if wanted.
 */
class ScreenStreamer(
    private val context: Context,
    projectionResultData: Intent,
    private val maxEdge: Int,
    onProjectionStopped: () -> Unit
) {
    val eglBase: EglBase = EglBase.create()

    val factory: PeerConnectionFactory = PeerConnectionFactory.builder()
        .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
        .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
        .createPeerConnectionFactory()

    private val capturer = ScreenCapturerAndroid(projectionResultData, object : MediaProjection.Callback() {
        override fun onStop() = onProjectionStopped()   // user/OS revoked capture → need new consent
    })

    private val textureHelper = SurfaceTextureHelper.create("WaveScreenCapture", eglBase.eglBaseContext)
    private val source: VideoSource = factory.createVideoSource(/* isScreencast = */ true)
    val track: VideoTrack

    /** Real panel resolution (e.g. 1920x1080, 3840x2160, portrait 1080x1920). */
    val screenWidth: Int
    val screenHeight: Int

    private var activeViewers = 0

    init {
        val (w, h) = realScreenSize()
        screenWidth = w; screenHeight = h
        capturer.initialize(textureHelper, context, source.capturerObserver)
        val (iw, ih) = scaled(IDLE_EDGE)
        capturer.startCapture(iw, ih, IDLE_FPS)
        source.adaptOutputFormat(iw, ih, IDLE_FPS)
        track = factory.createVideoTrack("wave-screen", source)
    }

    /** Ref-counted: full quality while at least one operator session is open. */
    @Synchronized fun viewerJoined() {
        if (activeViewers++ == 0) {
            val (w, h) = scaled(maxEdge)
            setFormat(w, h, ACTIVE_FPS)
        }
    }

    @Synchronized fun viewerLeft() {
        activeViewers = (activeViewers - 1).coerceAtLeast(0)
        if (activeViewers == 0) {
            val (w, h) = scaled(IDLE_EDGE)
            setFormat(w, h, IDLE_FPS)
        }
    }

    /** Rotation / resolution change on the panel. */
    fun onScreenConfigChanged() {
        val (w, h) = scaled(if (activeViewers > 0) maxEdge else IDLE_EDGE)
        setFormat(w, h, if (activeViewers > 0) ACTIVE_FPS else IDLE_FPS)
    }

    /**
     * ScreenCapturerAndroid ignores its fps argument (it emits a frame whenever the screen changes,
     * which on signage playing video is constantly), so the frame rate is capped on the VideoSource.
     */
    private fun setFormat(w: Int, h: Int, fps: Int) {
        capturer.changeCaptureFormat(w, h, fps)
        source.adaptOutputFormat(w, h, fps)
    }

    fun release() {
        runCatching { capturer.stopCapture() }
        capturer.dispose()
        track.dispose()
        source.dispose()
        textureHelper.dispose()
        factory.dispose()
        eglBase.release()
    }

    private fun scaled(edge: Int): Pair<Int, Int> {
        val (w, h) = realScreenSize()
        val scale = minOf(1f, edge.toFloat() / maxOf(w, h))
        // Encoders want even dimensions
        return ((w * scale).toInt() and 1.inv()) to ((h * scale).toInt() and 1.inv())
    }

    @Suppress("DEPRECATION")
    private fun realScreenSize(): Pair<Int, Int> {
        val wm = context.getSystemService(WindowManager::class.java)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.maximumWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    companion object {
        private const val IDLE_EDGE = 320
        private const val IDLE_FPS = 1
        private const val ACTIVE_FPS = 20   // plenty for UI work; keeps encoder load low on signage SoCs
    }
}
