package com.wavemedia.remote.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject

/**
 * Injects remote input on a standard (non-rooted, non-system-signed) Android screen.
 *
 * Accessibility gestures are the only public API that lets a normal app tap/swipe on top of
 * OTHER apps (e.g. the WaveRetailer Kiosk Player, Android Settings, a Wi-Fi dialog).
 * If Wave ever ships system-signed firmware on its own players, [ShellInputFallback] can be used
 * instead – see README.
 *
 * Input protocol (coordinates are normalised 0..1 of the real panel, so the viewer doesn't need
 * to know the stream's scaled resolution):
 *   {"t":"tap","x":0.5,"y":0.5}
 *   {"t":"longpress","x":0.5,"y":0.5}
 *   {"t":"swipe","x1":..,"y1":..,"x2":..,"y2":..,"ms":300}
 *   {"t":"global","a":"back|home|recents|notifications|quicksettings|power"}
 *   {"t":"text","v":"hello"}            – appended to the focused field
 *   {"t":"key","k":"enter|backspace|clear"}
 */
class RemoteInputService : AccessibilityService() {

    override fun onServiceConnected() {
        instance = this
        Log.i(TAG, "Remote input ready")
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (consentArmed) ConsentAutoAccept.tryAccept(this, event)
    }

    fun handle(cmd: JSONObject) {
        when (cmd.optString("t")) {
            "tap" -> tap(cmd.getDouble("x"), cmd.getDouble("y"), 50)
            "longpress" -> tap(cmd.getDouble("x"), cmd.getDouble("y"), 800)
            "swipe" -> swipe(
                cmd.getDouble("x1"), cmd.getDouble("y1"),
                cmd.getDouble("x2"), cmd.getDouble("y2"),
                cmd.optLong("ms", 300).coerceIn(50, 3000)
            )
            "global" -> globalAction(cmd.optString("a"))
            "text" -> typeText(cmd.optString("v"))
            "key" -> key(cmd.optString("k"))
            else -> Log.w(TAG, "Unknown input: $cmd")
        }
    }

    // ---- gestures --------------------------------------------------------------------------

    private fun tap(nx: Double, ny: Double, durationMs: Long) {
        val (x, y) = toPx(nx, ny)
        val path = Path().apply { moveTo(x, y) }
        dispatch(GestureDescription.StrokeDescription(path, 0, durationMs))
    }

    private fun swipe(nx1: Double, ny1: Double, nx2: Double, ny2: Double, durationMs: Long) {
        val (x1, y1) = toPx(nx1, ny1)
        val (x2, y2) = toPx(nx2, ny2)
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        dispatch(GestureDescription.StrokeDescription(path, 0, durationMs))
    }

    private fun dispatch(stroke: GestureDescription.StrokeDescription) {
        val ok = dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        if (!ok) Log.w(TAG, "dispatchGesture rejected")
    }

    private fun globalAction(name: String) {
        val action = when (name) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quicksettings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power" -> GLOBAL_ACTION_POWER_DIALOG
            else -> return
        }
        performGlobalAction(action)
    }

    // ---- text ------------------------------------------------------------------------------

    private fun focusedField(): AccessibilityNodeInfo? =
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

    private fun typeText(text: String) {
        val node = focusedField() ?: return
        val current = node.text?.toString().takeUnless { node.isShowingHintTextCompat() } ?: ""
        setText(node, current + text)
    }

    private fun key(k: String) {
        val node = focusedField() ?: return
        when (k) {
            "backspace" -> {
                val cur = node.text?.toString().orEmpty()
                if (cur.isNotEmpty() && !node.isShowingHintTextCompat()) setText(node, cur.dropLast(1))
            }
            "clear" -> setText(node, "")
            "enter" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
        }
    }

    private fun setText(node: AccessibilityNodeInfo, value: String) {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun AccessibilityNodeInfo.isShowingHintTextCompat(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isShowingHintText

    // ---- helpers ---------------------------------------------------------------------------

    @Suppress("DEPRECATION")
    private fun toPx(nx: Double, ny: Double): Pair<Float, Float> {
        val wm = getSystemService(WindowManager::class.java)
        val (w, h) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            wm.maximumWindowMetrics.bounds.let { it.width() to it.height() }
        } else {
            DisplayMetrics().also { wm.defaultDisplay.getRealMetrics(it) }.let { it.widthPixels to it.heightPixels }
        }
        val x = (nx.coerceIn(0.0, 1.0) * (w - 1)).toFloat()
        val y = (ny.coerceIn(0.0, 1.0) * (h - 1)).toFloat()
        return x to y
    }

    companion object {
        private const val TAG = "WaveInput"

        @Volatile var instance: RemoteInputService? = null
            private set

        /** Set by ConsentActivity only while the MediaProjection dialog is expected on screen. */
        @Volatile var consentArmed = false
    }
}
