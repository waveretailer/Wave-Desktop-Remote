package com.wavemedia.remote.input

import android.util.Log
import org.json.JSONObject

/**
 * Optional input path for Wave-supplied players that are ROOTED or where this APK is signed with
 * the OEM platform key (android:sharedUserId="android.uid.system"). Uses the `input` shell tool,
 * which also supports hardware keys (volume, power, DPAD for Android TV boxes) that the
 * accessibility API can't send.
 *
 * Not used by default. Enable by routing commands here in RemoteAgentService when
 * [isAvailable] is true.
 */
object ShellInputFallback {

    private const val TAG = "WaveShellInput"

    val isAvailable: Boolean by lazy {
        runCatching { Runtime.getRuntime().exec(arrayOf("su", "-c", "id")).waitFor() == 0 }.getOrDefault(false)
    }

    fun handle(cmd: JSONObject, screenW: Int, screenH: Int) {
        fun px(v: Double, max: Int) = (v.coerceIn(0.0, 1.0) * (max - 1)).toInt()
        val args: List<String> = when (cmd.optString("t")) {
            "tap" -> listOf("input", "tap", px(cmd.getDouble("x"), screenW).toString(), px(cmd.getDouble("y"), screenH).toString())
            "longpress" -> {
                val x = px(cmd.getDouble("x"), screenW).toString(); val y = px(cmd.getDouble("y"), screenH).toString()
                listOf("input", "swipe", x, y, x, y, "800")
            }
            "swipe" -> listOf("input", "swipe",
                px(cmd.getDouble("x1"), screenW).toString(), px(cmd.getDouble("y1"), screenH).toString(),
                px(cmd.getDouble("x2"), screenW).toString(), px(cmd.getDouble("y2"), screenH).toString(),
                cmd.optLong("ms", 300).toString())
            "keycode" -> listOf("input", "keyevent", cmd.getInt("code").toString())   // e.g. 24 = VOLUME_UP, 26 = POWER
            "text" -> listOf("input", "text", cmd.optString("v").replace(" ", "%s"))
            else -> return
        }
        runCatching {
            // ProcessBuilder with an arg list – never interpolate remote input into a shell string
            ProcessBuilder(listOf("su", "-c") + args.joinToString(" ") { shellQuote(it) }).start()
        }.onFailure { Log.w(TAG, "shell input failed: ${it.message}") }
    }

    private fun shellQuote(s: String) = "'" + s.replace("'", "'\\''") + "'"
}
