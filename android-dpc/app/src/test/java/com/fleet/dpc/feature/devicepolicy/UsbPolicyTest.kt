package com.fleet.dpc.feature.devicepolicy

import com.fleet.dpc.feature.configuration.PolicySchema
import com.fleet.dpc.feature.configuration.ProfileApplicationException
import com.fleet.dpc.feature.configuration.ProfileApplicationResult
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UsbPolicyTest {
    private class Platform(
        override val apiLevel: Int = 34,
        override val deviceOwner: Boolean = true,
    ) : UsbPolicyPlatform {
        var own = false
        var external = false
        var signaling = true
        var supported = true
        var denyWrite = false
        var ignoreWrite = false
        var denyRead = false
        var portReads = 0
        val writes = mutableListOf<String>()
        override fun ownFileTransferDisabled(): Boolean {
            check(!denyRead) { "read-back unavailable" }
            return own
        }
        override fun effectiveFileTransferDisabled() = own || external
        override fun setFileTransferDisabled(disabled: Boolean) {
            if (denyWrite) throw SecurityException("denied")
            writes.add("file:$disabled")
            if (!ignoreWrite) own = disabled
        }
        override fun canControlDataSignaling(): Boolean { portReads++; return supported }
        override fun dataSignalingEnabled(): Boolean { portReads++; return signaling }
        override fun setDataSignalingEnabled(enabled: Boolean) {
            if (denyWrite) throw SecurityException("denied")
            writes.add("signaling:$enabled")
            if (!ignoreWrite) signaling = enabled
        }
    }

    private val file = UsbPolicy.FILE_TRANSFER
    private val data = UsbPolicy.DATA_SIGNALING

    @Test fun everyCombinationAndBothKeyOrdersHaveIndependentStableReadback() {
        for (fileDisabled in listOf(false, true)) for (dataDisabled in listOf(false, true)) {
            for (order in listOf(listOf(file, data), listOf(data, file))) {
                for (initialSignaling in listOf(false, true)) {
                    val platform = Platform().apply { signaling = initialSignaling }
                    val requested = mapOf(file to fileDisabled, data to dataDisabled)
                    repeat(3) {
                        for (key in order) UsbPolicy.apply(key, requested.getValue(key), platform)
                        for ((key, value) in requested) {
                            assertTrue(UsbPolicy.matches(key, value, platform))
                            assertEquals(value, UsbPolicy.observed(key, platform))
                        }
                    }
                    assertEquals(fileDisabled, platform.own)
                    assertEquals(!dataDisabled, platform.signaling)
                    assertEquals(if (initialSignaling == !dataDisabled) 0 else 1,
                        platform.writes.count { it.startsWith("signaling:") })
                    assertEquals(if (fileDisabled) 1 else 0, platform.writes.count { it.startsWith("file:") })
                }
            }
        }
    }

    @Test fun fileTransferRestrictionNeverTouchesThePortIncludingClearAndOldAndroid() {
        for (api in listOf(24, 25, 30, 31, 34, 36)) {
            val platform = Platform(api).apply { supported = false }
            for (disabled in listOf(true, true, false, false)) {
                UsbPolicy.apply(file, disabled, platform)
                assertTrue(UsbPolicy.matches(file, disabled, platform))
                assertEquals(disabled, UsbPolicy.observed(file, platform))
            }
            assertTrue(platform.signaling)
            assertEquals(0, platform.portReads)
            assertEquals(listOf("file:true", "file:false"), platform.writes)
        }
    }

    @Test fun oldAliasDisabledPortIsRecoveredOnlyByExplicitDataEnable() {
        val platform = Platform().apply { signaling = false }
        UsbPolicy.apply(file, true, platform)
        assertFalse(platform.signaling) // Never override an independent port-wide policy.
        UsbPolicy.apply(data, false, platform)
        repeat(5) {
            UsbPolicy.apply(file, true, platform)
            UsbPolicy.apply(data, false, platform)
        }
        assertEquals(listOf("file:true", "signaling:true"), platform.writes)
        assertTrue(platform.signaling)
        assertTrue(platform.own)
    }

    @Test fun removalNeverEnablesPortWhenIndependentDataBlockRemains() {
        val old = JSONObject().put(file, true).put(data, true)
        val next = JSONObject().put(data, true)
        val platform = Platform().apply { own = true; signaling = false }
        val removed = PolicySchema.removedKeys(old, next)
        assertEquals(setOf(file), removed)
        val defaults = PolicySchema.resetValues(old)
        for (key in removed) UsbPolicy.apply(key, defaults.getBoolean(key), platform)
        UsbPolicy.apply(data, true, platform)
        assertEquals(listOf("file:false"), platform.writes)
        assertFalse(platform.signaling)
    }

    @Test fun removingBothFieldsRestoresOnlyTheirOwnBaselinesAndIsIdempotent() {
        val previous = JSONObject().put(file, true).put(data, true)
        val cleared = PolicySchema.readBackState(previous, null)
        val platform = Platform().apply { own = true; signaling = false }
        repeat(2) {
            for (key in listOf(file, data)) {
                assertFalse(cleared.getBoolean(key))
                UsbPolicy.apply(key, cleared.getBoolean(key), platform)
                assertTrue(UsbPolicy.matches(key, false, platform))
            }
        }
        assertEquals(listOf("file:false", "signaling:true"), platform.writes)
    }

    @Test fun restrictionMappingAndDebuggingRemainDistinct() {
        assertEquals("no_usb_file_transfer", ProfileRestrictions.key(file, 24, true))
        assertNull(ProfileRestrictions.key(data, 34, true))
        assertEquals("no_debugging_features", ProfileRestrictions.key("fleetDpcDebuggingDisabled", 34, true))
        val calls = mutableListOf<String>()
        ProfileRestrictions.apply(file, true, 34, true, { calls.add("add:$it") }, { fail() })
        ProfileRestrictions.apply(file, false, 34, true, { fail() }, { calls.add("clear:$it") })
        assertEquals(listOf("add:no_usb_file_transfer", "clear:no_usb_file_transfer"), calls)
    }

    @Test fun allThreeFieldsCanVerifyTogetherWithoutDebuggingChangingUsb() {
        for (debuggingDisabled in listOf(false, true)) for (order in listOf(
            listOf(file, data, "fleetDpcDebuggingDisabled"),
            listOf("fleetDpcDebuggingDisabled", data, file),
        )) {
            val platform = Platform()
            var debugging = !debuggingDisabled
            val profile = JSONObject().put(file, true).put(data, false)
                .put("fleetDpcDebuggingDisabled", debuggingDisabled)
            PolicySchema.validate(profile, 34)
            for (key in order) {
                if (key == "fleetDpcDebuggingDisabled") {
                    ProfileRestrictions.apply(key, debuggingDisabled, 34, true,
                        { assertEquals("no_debugging_features", it); debugging = true },
                        { assertEquals("no_debugging_features", it); debugging = false })
                } else UsbPolicy.apply(key, profile.getBoolean(key), platform)
            }
            assertEquals(debuggingDisabled, debugging)
            assertTrue(UsbPolicy.matches(file, true, platform))
            assertTrue(UsbPolicy.matches(data, false, platform))
            assertEquals(listOf("file:true"), platform.writes)
        }
    }

    @Test fun anotherAuthorityKeepingFileRestrictionFailsClearReadback() {
        val platform = Platform().apply { own = true; external = true }
        UsbPolicy.apply(file, false, platform)
        assertFalse(platform.own)
        assertTrue(UsbPolicy.observed(file, platform))
        assertFalse(UsbPolicy.matches(file, false, platform))
        assertTrue(platform.signaling)
    }

    @Test fun bothUsbFieldsRejectNonOwnersWithoutReadingOrWritingPlatform() {
        for (key in listOf(file, data)) for (disabled in listOf(false, true)) {
            val platform = Platform(deviceOwner = false)
            assertThrows(UnsupportedOperationException::class.java) { UsbPolicy.apply(key, disabled, platform) }
            assertThrows(UnsupportedOperationException::class.java) { UsbPolicy.matches(key, disabled, platform) }
            assertThrows(UnsupportedOperationException::class.java) { UsbPolicy.observed(key, platform) }
            assertTrue(platform.writes.isEmpty())
            assertEquals(0, platform.portReads)
        }
    }

    @Test fun portSwitchStillRequiresApi31AndHardwareSupportInBothDirections() {
        for (platform in listOf(Platform(24), Platform(30), Platform().apply { supported = false })) {
            for (disabled in listOf(false, true)) {
                assertThrows(UnsupportedOperationException::class.java) { UsbPolicy.apply(data, disabled, platform) }
                assertThrows(UnsupportedOperationException::class.java) { UsbPolicy.matches(data, disabled, platform) }
                assertThrows(UnsupportedOperationException::class.java) { UsbPolicy.observed(data, platform) }
            }
            assertTrue(platform.writes.isEmpty())
        }
    }

    @Test fun malformedBooleansFailValidationForBothFields() {
        for (key in listOf(file, data)) for (bad in listOf("true", "false", 0, 1, JSONObject.NULL)) {
            assertThrows(IllegalArgumentException::class.java) { PolicySchema.validate(JSONObject().put(key, bad), 34) }
        }
    }

    @Test fun deniedAndIgnoredSettersNeverProduceVerifiedResults() {
        for (key in listOf(file, data)) for (ignored in listOf(false, true)) {
            val platform = Platform().apply { denyWrite = !ignored; ignoreWrite = ignored }
            val report = ProfileApplicationResult("d".repeat(64))
            report.setting(key, "apply", true, { UsbPolicy.apply(key, true, platform) }, {
                check(UsbPolicy.matches(key, true, platform)) { "read-back mismatch" }
                UsbPolicy.observed(key, platform)
            })
            assertFalse(report.verified)
            assertThrows(ProfileApplicationException::class.java) { report.requireVerified() }
            assertEquals("failed", report.json().getJSONArray("settings").getJSONObject(0).getString("status"))
        }
    }

    @Test fun usbObservationsMustBeExactBooleansIncludingRemoval() {
        for (key in listOf(file, data)) for (observed in listOf(null, "false", true)) {
            val report = ProfileApplicationResult("e".repeat(64))
            report.setting(key, "remove", false, {}, { observed })
            assertFalse(report.verified)
        }
    }

    @Test fun readbackFailuresAndUnknownFieldsFailClosed() {
        val platform = Platform().apply { denyRead = true }
        assertThrows(IllegalStateException::class.java) { UsbPolicy.apply(file, true, platform) }
        assertTrue(platform.writes.isEmpty())
        assertThrows(UnsupportedOperationException::class.java) { UsbPolicy.apply("unknown", false, Platform()) }
        assertThrows(UnsupportedOperationException::class.java) { UsbPolicy.matches("unknown", false, Platform()) }
    }

    private fun source(name: String) = listOf(File("src/main/java/com/fleet/dpc/feature/$name.kt"),
        File("app/src/main/java/com/fleet/dpc/feature/$name.kt")).first { it.isFile }.readText()

    @Test fun androidSetterAndBothReadbackPathsUseTheSameIndependentPolicySeam() {
        val executor = source("commands/CommandExecutor")
        assertTrue(executor.contains("UsbPolicy.FILE_TRANSFER, UsbPolicy.DATA_SIGNALING -> UsbPolicy.apply"))
        assertFalse(executor.contains("dpm.setUsbDataSignalingEnabled"))
        val verification = source("devicepolicy/PolicyVerification")
        assertTrue(verification.contains("UsbPolicy.matches(key"))
        assertTrue(verification.contains("UsbPolicy.observed(setting"))
        val adapter = source("devicepolicy/UsbPolicy")
        assertTrue(adapter.contains("dpm.getUserRestrictions(admin).getBoolean(UserManager.DISALLOW_USB_FILE_TRANSFER)"))
        assertTrue(adapter.contains("users.hasUserRestriction(UserManager.DISALLOW_USB_FILE_TRANSFER)"))
        assertTrue(adapter.contains("{ dpm.addUserRestriction(admin, it) }, { dpm.clearUserRestriction(admin, it) }"))
    }
}
