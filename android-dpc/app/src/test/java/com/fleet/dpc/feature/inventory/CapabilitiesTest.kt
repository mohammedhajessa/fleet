package com.fleet.dpc.feature.inventory

import com.fleet.dpc.feature.inventory.Capabilities
import com.fleet.dpc.feature.inventory.RemoteCapabilities
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Whether the app can tell that *its own* accessibility service is on, and what
 * that means for the remote subsystem.
 *
 * The substring match this replaces (`value.contains(packageName)`) is the kind
 * of check that is right in every case anyone thinks to try and wrong in the
 * cases nobody does. The tests below are written against the specific ways it
 * was wrong, because a general assertion like "reports true when enabled" would
 * have passed against the buggy implementation too.
 */
class CapabilitiesTest {

    private val me = "com.fleet.dpc"

    // --- accessibilityServiceEnabled -------------------------------------

    @Test
    fun `a device with no accessibility services set reports false`() {
        assertFalse(Capabilities.accessibilityServiceEnabled(null, me))
        assertFalse(Capabilities.accessibilityServiceEnabled("", me))
        assertFalse(Capabilities.accessibilityServiceEnabled("   ", me))
    }

    @Test
    fun `our own enabled service is detected`() {
        assertTrue(
            Capabilities.accessibilityServiceEnabled(
                "com.fleet.dpc/com.fleet.dpc.feature.remotecontrol.FleetAccessibilityService",
                me,
            ),
        )
    }

    @Test
    fun `ours is detected among services belonging to other apps`() {
        val setting = "com.google.android.talk/com.google.android.talk.OverlayService:" +
            "com.fleet.dpc/com.fleet.dpc.feature.remotecontrol.FleetAccessibilityService:" +
            "com.android.talkback/com.google.android.accessibility.talkback.TalkBackService"
        assertTrue(Capabilities.accessibilityServiceEnabled(setting, me))
    }

    @Test
    fun `a different package that merely begins with ours is not ours`() {
        // The whole reason for parsing: "com.fleet.dpcx" contains the string
        // "com.fleet.dpc", so the old contains() check reported our service as
        // enabled when somebody else's was.
        val setting = "com.fleet.dpcx/com.fleet.dpcx.SomeService"
        assertFalse(Capabilities.accessibilityServiceEnabled(setting, me))
    }

    @Test
    fun `our package name appearing inside another service class is not ours`() {
        // Same defect, other half: the match used to be against the entire
        // string, so a foreign package whose class name happened to contain ours
        // would have counted as our service being switched on.
        val setting = "com.acme/com.acme.impl.com.fleet.dpc.Capture"
        assertFalse(Capabilities.accessibilityServiceEnabled(setting, me))
    }

    @Test
    fun `the short class form is understood`() {
        // Some builds write pkg/.ShortName rather than the fully qualified class.
        assertTrue(Capabilities.accessibilityServiceEnabled("com.fleet.dpc/.feature.remotecontrol.FleetAccessibilityService", me))
    }

    @Test
    fun `malformed entries are skipped instead of failing the probe`() {
        // A capability that cannot be read has to fall back to false, not throw:
        // this runs on every heartbeat and would otherwise fail the whole report.
        val setting = "::com.fleet.dpc/:not-an-entry:com.fleet.dpc/.feature.remotecontrol.FleetAccessibilityService"
        assertTrue(Capabilities.accessibilityServiceEnabled(setting, me))

        val allGarbage = "::::/:/nonsense"
        assertFalse(Capabilities.accessibilityServiceEnabled(allGarbage, me))
    }

    @Test
    fun `another package with a longer shared prefix is not ours`() {
        assertFalse(Capabilities.accessibilityServiceEnabled("com.fleet.dpc.new/com.x.S", "com.fleet.dpc"))
    }

    // --- canonicalComponent ----------------------------------------------

    @Test
    fun `the short form expands to the full class name`() {
        assertEquals(
            "com.fleet.dpc/com.fleet.dpc.feature.remotecontrol.FleetAccessibilityService",
            Capabilities.canonicalComponent("com.fleet.dpc/.feature.remotecontrol.FleetAccessibilityService"),
        )
    }

    @Test
    fun `entries that cannot be parsed yield null rather than an exception`() {
        assertNull(Capabilities.canonicalComponent(""))
        assertNull(Capabilities.canonicalComponent("/OnlyAClass"))
        assertNull(Capabilities.canonicalComponent("com.fleet.dpc/"))
        assertNull(Capabilities.canonicalComponent("no-slash-at-all"))
        assertNull(Capabilities.canonicalComponent("  "))
    }

    @Test
    fun `surrounding whitespace is not part of the component`() {
        assertEquals(
            "com.fleet.dpc/com.fleet.dpc.feature.remotecontrol.FleetAccessibilityService",
            Capabilities.canonicalComponent("  com.fleet.dpc/com.fleet.dpc.feature.remotecontrol.FleetAccessibilityService "),
        )
    }

    // --- remoteCapabilities ----------------------------------------------

    @Test
    fun `a modern device with the service on is fully supported`() {
        val caps = Capabilities.remoteCapabilities(
            sdkInt = 36,
            accessibilityEnabled = true,
            screenCaptureDisabledByPolicy = false,
        )
        assertTrue(caps.accessibilityEnabled)
        assertTrue(caps.screenCaptureSupported)
        assertTrue(caps.remoteControlSupported)
        assertNull(caps.screenCaptureBlockedReason)
    }

    @Test
    fun `an Android 10 device can still be driven even though it cannot be seen`() {
        // The distinction that must not be lost: control does not depend on the
        // SDK, so losing the picture must not cost the input.
        val caps = Capabilities.remoteCapabilities(
            sdkInt = 29,
            accessibilityEnabled = true,
            screenCaptureDisabledByPolicy = false,
        )
        assertTrue(caps.remoteControlSupported)
        assertFalse(caps.screenCaptureSupported)
        assertTrue(
            "the reason must name the SDK floor, since no setting can remove it",
            caps.screenCaptureBlockedReason!!.contains("30"),
        )
    }

    @Test
    fun `capture becomes available exactly at API 30`() {
        assertFalse(
            "API 29 is the last version without takeScreenshot()",
            Capabilities.remoteCapabilities(29, true, false).screenCaptureSupported,
        )
        assertTrue(
            Capabilities.remoteCapabilities(30, true, false).screenCaptureSupported,
        )
    }

    @Test
    fun `a policy that forbids capture blocks capture but leaves control alone`() {
        val caps = Capabilities.remoteCapabilities(
            sdkInt = 36,
            accessibilityEnabled = true,
            screenCaptureDisabledByPolicy = true,
        )
        assertTrue(caps.remoteControlSupported)
        assertFalse(caps.screenCaptureSupported)
        assertEquals("screen capture is disabled by device policy", caps.screenCaptureBlockedReason)
    }

    @Test
    fun `without the accessibility service neither half works`() {
        val caps = Capabilities.remoteCapabilities(
            sdkInt = 36,
            accessibilityEnabled = false,
            screenCaptureDisabledByPolicy = false,
        )
        assertFalse(caps.remoteControlSupported)
        assertFalse(caps.screenCaptureSupported)
        assertEquals("the accessibility service is not enabled", caps.screenCaptureBlockedReason)
    }

    @Test
    fun `the blocker that cannot be fixed is reported before the one that can`() {
        // On an Android 10 device with the service off, telling an admin to
        // enable accessibility would send them to do something that could not
        // produce a frame anyway. The SDK floor has to win.
        val caps = Capabilities.remoteCapabilities(
            sdkInt = 29,
            accessibilityEnabled = false,
            screenCaptureDisabledByPolicy = false,
        )
        assertFalse(caps.screenCaptureSupported)
        assertFalse(caps.remoteControlSupported)
        assertTrue(
            "must name the SDK floor, not the service",
            caps.screenCaptureBlockedReason!!.contains("API 30"),
        )
    }

    @Test
    fun `a refused read falls back to unsupported rather than throwing`() {
        // The permissive default in the policy probe is "not disabled", which
        // reaches here as false; this asserts the other direction holds too --
        // anything unexpected still lands on a coherent, non-throwing answer.
        val caps = Capabilities.remoteCapabilities(sdkInt = 36, accessibilityEnabled = false, screenCaptureDisabledByPolicy = true)
        assertEquals("screen capture is disabled by device policy", caps.screenCaptureBlockedReason)
    }

    // --- remoteCapabilityJson: the wire contract --------------------------

    @Test
    fun `all three capability keys are present and independent`() {
        val json = Capabilities.remoteCapabilityJson(
            Capabilities.remoteCapabilities(sdkInt = 29, accessibilityEnabled = true, screenCaptureDisabledByPolicy = false),
        )
        assertTrue(json.has("accessibility_enabled"))
        assertTrue(json.has("screen_capture_supported"))
        assertTrue(json.has("remote_control_supported"))
        assertTrue(json.has("screen_capture_blocked_reason"))
        assertTrue(json.getBoolean("accessibility_enabled"))
        assertFalse(json.getBoolean("screen_capture_supported"))
        assertTrue(json.getBoolean("remote_control_supported"))
    }

    @Test
    fun `remote_screen is an alias for the capture fact and never a constant`() {
        // The original defect: remote_screen was written as the literal true
        // while nothing anywhere established that the device could capture.
        val supported = Capabilities.remoteCapabilityJson(
            Capabilities.remoteCapabilities(36, true, false),
        )
        val unsupported = Capabilities.remoteCapabilityJson(
            Capabilities.remoteCapabilities(29, true, false),
        )
        assertTrue(supported.getBoolean("remote_screen"))
        assertFalse(
            "remote_screen must follow the probe, not stay pinned to true",
            unsupported.getBoolean("remote_screen"),
        )
        assertEquals(
            supported.getBoolean("remote_screen"),
            supported.getBoolean("screen_capture_supported"),
        )
        assertEquals(
            unsupported.getBoolean("remote_screen"),
            unsupported.getBoolean("screen_capture_supported"),
        )
    }

    @Test
    fun `remote_ui_interaction follows the control fact`() {
        val granted = Capabilities.remoteCapabilityJson(
            Capabilities.remoteCapabilities(36, true, false),
        )
        val denied = Capabilities.remoteCapabilityJson(
            Capabilities.remoteCapabilities(36, false, false),
        )
        assertTrue(granted.getBoolean("remote_ui_interaction"))
        assertFalse(denied.getBoolean("remote_ui_interaction"))
        assertEquals(
            granted.getBoolean("remote_ui_interaction"),
            granted.getBoolean("remote_control_supported"),
        )
    }

    @Test
    fun `the blocked reason is null rather than absent when capture works`() {
        val json = Capabilities.remoteCapabilityJson(
            Capabilities.remoteCapabilities(36, true, false),
        )
        assertTrue(
            "null (JSON null) means 'it can', so the key must exist with that value",
            json.has("screen_capture_blocked_reason"),
        )
        assertTrue(json.isNull("screen_capture_blocked_reason"))
    }

    @Test
    fun `the blocked reason carries the wording when capture cannot work`() {
        val json = Capabilities.remoteCapabilityJson(
            Capabilities.remoteCapabilities(29, true, false),
        )
        assertTrue(json.getString("screen_capture_blocked_reason").contains("Android 11"))
    }

    @Test
    fun `the capability block is valid JSON and every value is a boolean`() {
        val json = Capabilities.remoteCapabilityJson(
            Capabilities.remoteCapabilities(36, true, false),
        )
        // Round-tripping catches a key written with a value type that would not
        // serialise, which would otherwise only show up as a parse failure later.
        val parsed = JSONObject(json.toString())
        for (key in listOf(
            "accessibility_enabled",
            "screen_capture_supported",
            "remote_control_supported",
            "remote_screen",
            "remote_ui_interaction",
        )) {
            assertEquals("$key must be a boolean", Boolean::class.javaObjectType, parsed.get(key).javaClass)
        }
    }
}
