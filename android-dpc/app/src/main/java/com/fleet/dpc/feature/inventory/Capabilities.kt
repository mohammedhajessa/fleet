package com.fleet.dpc.feature.inventory

import org.json.JSONObject

/**
 * What the remote screen + remote control subsystem can actually do on *this*
 * device, reported as three independent facts.
 *
 * They are kept apart deliberately. Both defects in the old capability block were
 * collapses of distinctions:
 *
 *  - `remote_screen` was a hardcoded `true`, so a device with no way to reach its
 *    own screen advertised that it had one, and a session could be started
 *    against it that would never produce a single frame.
 *  - "supported" was treated as one thing, so a device that could be *driven* but
 *    not *seen* would have been written off as wholly unsupported, throwing away
 *    working control because the picture was unavailable.
 *
 * An Android 10 device with accessibility switched on is exactly that second
 * case: gestures and node actions work, `takeScreenshot` does not exist. It
 * reports [remoteControlSupported] true and [screenCaptureSupported] false, and
 * the dashboard offers control while saying plainly that there will be no
 * picture. The reverse -- modern SDK, accessibility never granted -- reports the
 * opposite pair, so "waiting on a person" is distinguishable from "waiting on a
 * new device".
 *
 * Every field here is a statement about right now, not about what the hardware
 * could do once somebody changes a setting. That is what makes it safe to gate a
 * session on.
 */
data class RemoteCapabilities(
    /** Our accessibility service is enabled, so input can be injected at all. */
    val accessibilityEnabled: Boolean,
    /** A frame can be captured from this device today. */
    val screenCaptureSupported: Boolean,
    /** Input can be injected into this device today. */
    val remoteControlSupported: Boolean,
    /** Why capture is unavailable, or null when capture is available. */
    val screenCaptureBlockedReason: String?,
)

object Capabilities {

    /**
     * `AccessibilityService.takeScreenshot()` first appeared in Android 11
     * (API 30). Below that there is no accessibility route to the framebuffer at
     * all, and this app deliberately does not use MediaProjection, so there is no
     * fallback: the capability is simply false on older devices.
     */
    const val SCREEN_CAPTURE_MIN_SDK = 30

    /**
     * Whether an accessibility service belonging to [packageName] is switched on.
     *
     * `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` is a colon-separated list
     * of flattened component names, e.g.
     * `com.fleet.dpc/com.fleet.dpc.feature.remotecontrol.FleetAccessibilityService:com.other/.Other`.
     *
     * The previous implementation was `value.contains(packageName)`, which looks
     * for our package name *anywhere* in the string. It returns true for a
     * service from a package that merely begins with ours (`com.fleet.dpcx`) and
     * true when our name appears in somebody else's class name. Parsing each
     * entry and comparing the package part gives the same answer in the cases
     * that actually occur and a different, correct one in the cases that do not.
     *
     * Malformed entries are skipped rather than allowed to fail the probe: a
     * capability that cannot be read falls back to false, it does not throw and
     * take the heartbeat down with it.
     */
    fun accessibilityServiceEnabled(enabledServicesSetting: String?, packageName: String): Boolean {
        if (enabledServicesSetting.isNullOrBlank()) return false
        val prefix = "$packageName/"
        return enabledServicesSetting
            .split(':')
            .mapNotNull { canonicalComponent(it) }
            .any { it.startsWith(prefix) }
    }

    /**
     * Derives the three remote capabilities from the things that can be observed
     * without side effects.
     *
     * The order of the capture checks matters. The SDK floor is examined first
     * because it is the one blocker no action can fix; on an Android 10 device,
     * reporting "enable the accessibility service" first would send an admin off
     * to do something that cannot possibly produce a frame. The unfixable
     * blocker is named before the fixable ones.
     *
     * [control] deliberately does not consult the SDK. `ACTION_CLICK`,
     * `ACTION_SET_TEXT` and the other node actions are far older than our minSdk
     * and `dispatchGesture` arrived in API 24, which is already the floor -- so
     * being unable to see the screen never implies being unable to touch it.
     */
    fun remoteCapabilities(
        sdkInt: Int,
        accessibilityEnabled: Boolean,
        screenCaptureDisabledByPolicy: Boolean,
    ): RemoteCapabilities {
        val control = accessibilityEnabled

        val capture: Boolean
        val reason: String?
        when {
            sdkInt < SCREEN_CAPTURE_MIN_SDK -> {
                capture = false
                reason =
                    "requires Android 11 (API $SCREEN_CAPTURE_MIN_SDK); this device runs API $sdkInt"
            }
            screenCaptureDisabledByPolicy -> {
                capture = false
                reason = "screen capture is disabled by device policy"
            }
            !accessibilityEnabled -> {
                capture = false
                reason = "the accessibility service is not enabled"
            }
            else -> {
                capture = true
                reason = null
            }
        }

        return RemoteCapabilities(
            accessibilityEnabled = accessibilityEnabled,
            screenCaptureSupported = capture,
            remoteControlSupported = control,
            screenCaptureBlockedReason = reason,
        )
    }

    /**
     * The remote capability keys exactly as they are sent on the wire.
     *
     * Kept here, next to the probe that decides them, so a key's name and the
     * fact it reports cannot be changed independently. The previous bug -- a
     * `remote_screen` of `true` written as a literal while the truth was
     * unavailable -- was only possible because the value and its meaning were
     * separated across the file; [remote_screen][JSONObject] here is an alias
     * for [screen_capture_supported] and the test asserts it stays one.
     *
     * `remote_screen` and `remote_ui_interaction` are legacy names still read by
     * the existing dashboard rows. They used to describe MediaProjection, which
     * this app has never used, so they now carry the accessibility-based facts
     * they should always have carried.
     */
    fun remoteCapabilityJson(remote: RemoteCapabilities): JSONObject = JSONObject().apply {
        put("accessibility_enabled", remote.accessibilityEnabled)
        put("screen_capture_supported", remote.screenCaptureSupported)
        put("remote_control_supported", remote.remoteControlSupported)
        // Same shape as passcode_blocked_reason: null means "it can", so the
        // key's value is the signal and its absence is not needed.
        put("screen_capture_blocked_reason", remote.screenCaptureBlockedReason ?: JSONObject.NULL)
        put("remote_screen", remote.screenCaptureSupported)
        put("remote_ui_interaction", remote.remoteControlSupported)
    }

    /**
     * Normalises one flattened component to `package/class`, resolving the
     * `.ShortName` form that some builds write into the setting, or returns null
     * when the entry cannot be parsed at all.
     *
     * `ComponentName.unflattenFromString` would do this, but it is an Android
     * class and its methods are stubs in a plain JVM unit test, so the same
     * three rules are written out here to keep the probe testable.
     */
    internal fun canonicalComponent(flat: String): String? {
        val trimmed = flat.trim()
        val slash = trimmed.indexOf('/')
        if (slash <= 0 || slash == trimmed.length - 1) return null
        val pkg = trimmed.substring(0, slash)
        var cls = trimmed.substring(slash + 1)
        if (cls.startsWith(".")) cls = pkg + cls
        return "$pkg/$cls"
    }
}
