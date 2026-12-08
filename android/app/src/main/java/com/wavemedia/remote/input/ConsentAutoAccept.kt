package com.wavemedia.remote.input

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Unattended screens have nobody to press "Start now" on the Android screen-capture dialog after
 * a reboot. Preferred fix is provisioning with `adb shell appops set com.wavemedia.remote
 * PROJECT_MEDIA allow` (skips the dialog on most builds). This is the fallback.
 *
 * Safety rails:
 *  - only active while [RemoteInputService.consentArmed] is true (armed by ConsentActivity for
 *    ~15 s while our own capture request is showing);
 *  - only looks at SystemUI / the system capture dialog packages;
 *  - on Android 14+ first picks "A single app"/"Entire screen" → "Entire screen", then "Start".
 */
object ConsentAutoAccept {

    private val DIALOG_PACKAGES = setOf("com.android.systemui", "android")

    // Add translations used on your fleet (screens set to Irish, Malay, Chinese locales etc.)
    private val ENTIRE_SCREEN = listOf("Entire screen", "Share entire screen", "Record entire screen")
    private val START = listOf("Start now", "Start", "Share screen", "Allow")

    fun tryAccept(service: AccessibilityService, event: AccessibilityEvent) {
        if (event.packageName?.toString() !in DIALOG_PACKAGES) return
        val root = service.rootInActiveWindow ?: return

        // Android 14 spinner: choose "Entire screen" if offered
        findByText(root, ENTIRE_SCREEN)?.let { if (!it.isSelected) clickNodeOrParent(it) }

        findByText(root, START)?.let { node ->
            if (node.isEnabled && clickNodeOrParent(node)) {
                RemoteInputService.consentArmed = false
            }
        }
    }

    private fun findByText(root: AccessibilityNodeInfo, labels: List<String>): AccessibilityNodeInfo? {
        for (label in labels) {
            root.findAccessibilityNodeInfosByText(label)
                ?.firstOrNull { it.text?.toString().equals(label, ignoreCase = true) }
                ?.let { return it }
        }
        return null
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        while (n != null) {
            if (n.isClickable) return n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            n = n.parent
        }
        return false
    }
}
