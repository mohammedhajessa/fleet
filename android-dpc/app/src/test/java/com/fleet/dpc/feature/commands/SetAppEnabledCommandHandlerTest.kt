package com.fleet.dpc.feature.commands

import android.content.pm.PackageManager
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Handler behavior with JVM fakes; no Android PM/DPM state is changed or proven. */
class SetAppEnabledCommandHandlerTest {
    private class Device : AppStateController, AppEnabledSettings {
        val calls = mutableListOf<String>()
        var ownerError: Exception? = null
        var packageError: Exception? = null
        var openError: Exception? = null
        var setterError: Exception? = null
        var getterError: Exception? = null
        var state: Int = PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        val handler = SetAppEnabledCommandHandler({
            calls += "owner"
            ownerError?.let { throw it }
        }, { payload ->
            val name = payload.optString("package_name")
            calls += "package:$name"
            if (name.isBlank()) kotlin.error("missing package_name")
            packageError?.let { throw it }
            name
        }, this)

        override fun open(): AppEnabledSettings {
            calls += "open"
            openError?.let { throw it }
            return this
        }
        override fun set(packageName: String, desired: Int) {
            calls += "set:$packageName:$desired"
            setterError?.let { throw it }
            state = desired
        }
        override fun get(packageName: String): Int {
            calls += "get:$packageName"
            getterError?.let { throw it }
            return state
        }
        fun dispatch(batch: JSONArray, legacy: MutableList<String> = mutableListOf()) =
            CommandDispatcher(mapOf("set_app_enabled" to handler)) { type, _, uuid ->
                legacy += "$uuid:$type"
            }.execute(batch).getJSONArray("results")
    }

    private fun cmd(uuid: String, payload: Any? = null, type: String = "set_app_enabled") = JSONObject()
        .put("command_uuid", uuid).put("command_type", type)
        .apply { if (payload != null) put("payload", payload) }

    private fun error(row: JSONObject, code: String, message: String) {
        assertEquals("error", row.getString("status"))
        assertEquals(code, row.getString("error_code"))
        assertEquals(message, row.getString("error_message"))
    }

    @Test fun enableDefaultAndDisableSameInstalledPackageInOrderedMixedDuplicateBatch() {
        val device = Device()
        val legacy = mutableListOf<String>()
        val rows = device.dispatch(JSONArray().put("ignored")
            .put(cmd("same", JSONObject().put("package_name", "com.example.test").put("enabled", false)))
            .put(cmd("legacy", type = "set_app_hidden"))
            .put(cmd("same", "{\"package_name\":\"com.example.test\"}")), legacy)
        assertEquals(listOf("owner", "package:com.example.test", "open", "set:com.example.test:2", "get:com.example.test",
            "owner", "package:com.example.test", "open", "set:com.example.test:0", "get:com.example.test"), device.calls)
        assertEquals(listOf("legacy:set_app_hidden"), legacy)
        assertEquals(listOf("same", "legacy", "same"), (0 until rows.length()).map {
            rows.getJSONObject(it).getString("command_uuid")
        })
        (0 until rows.length()).forEach {
            assertEquals("acknowledged", rows.getJSONObject(it).getString("status"))
            assertFalse(rows.getJSONObject(it).has("error_code"))
        }
    }

    @Test fun ownerAndPackageFailuresHappenBeforePackageManager() {
        val device = Device().apply { ownerError = IllegalStateException("not an active device/profile owner") }
        error(device.dispatch(JSONArray().put(cmd("owner"))).getJSONObject(0),
            "IllegalStateException", "not an active device/profile owner")
        assertEquals(listOf("owner"), device.calls)
        device.ownerError = IllegalStateException("admin not active")
        error(device.dispatch(JSONArray().put(cmd("inactive"))).getJSONObject(0),
            "IllegalStateException", "admin not active")
        device.ownerError = null
        val rows = device.dispatch(JSONArray().put(cmd("missing"))
            .put(cmd("blank", JSONObject().put("package_name", "   ")))
            .put(cmd("null", JSONObject().put("package_name", JSONObject.NULL))))
        (0 until rows.length()).forEach { error(rows.getJSONObject(it), "IllegalStateException", "missing package_name") }
        device.packageError = IllegalStateException("com.absent is not installed on this device")
        error(device.dispatch(JSONArray().put(cmd("absent", JSONObject().put("package_name", "com.absent"))))
            .getJSONObject(0), "IllegalStateException", "com.absent is not installed on this device")
        assertFalse(device.calls.contains("open"))
    }

    @Test fun malformedEnabledValuesFollowOrgJsonOptBooleanRatherThanValidation() {
        for ((value, expected) in listOf("false" to 2, "TRUE" to 0, "not-a-boolean" to 0, 1 to 0, JSONObject.NULL to 0)) {
            val device = Device()
            val row = device.dispatch(JSONArray().put(cmd("variant",
                JSONObject().put("package_name", "com.example.test").put("enabled", value)))).getJSONObject(0)
            assertEquals("acknowledged", row.getString("status"))
            assertTrue(device.calls.contains("set:com.example.test:$expected"))
        }
    }

    @Test fun malformedNonBlankPackageNameIsPassedThroughToSharedPresenceCheck() {
        val device = Device().apply { packageError = IllegalStateException("42 is not installed on this device") }
        val row = device.dispatch(JSONArray().put(cmd("numeric",
            JSONObject().put("package_name", 42).put("enabled", false)))).getJSONObject(0)
        error(row, "IllegalStateException", "42 is not installed on this device")
        assertEquals(listOf("owner", "package:42"), device.calls)
    }

    @Test fun securityExceptionOnlyAtSetterGetsWrappedOtherFailuresRetainBoundary() {
        val payload = JSONObject().put("package_name", "com.example.test")
        val device = Device().apply { setterError = SecurityException("denied") }
        error(device.dispatch(JSONArray().put(cmd("denied", payload))).getJSONObject(0), "IllegalStateException",
            "Android refused to enable com.example.test. Enabling and disabling apps requires device-owner status, and some preinstalled system apps cannot be changed: denied")
        assertFalse(device.calls.any { it.startsWith("get:") })
        device.setterError = IllegalArgumentException("invalid state")
        error(device.dispatch(JSONArray().put(cmd("other", payload))).getJSONObject(0), "IllegalArgumentException", "invalid state")
        device.setterError = null
        device.openError = SecurityException("pm unavailable")
        error(device.dispatch(JSONArray().put(cmd("open", payload))).getJSONObject(0), "SecurityException", "pm unavailable")
        device.openError = null
        device.setterError = SecurityException("blocked")
        error(device.dispatch(JSONArray().put(cmd("system", JSONObject().put("package_name", "com.system.settings")
            .put("enabled", false)))).getJSONObject(0), "IllegalStateException",
            "Android refused to disable com.system.settings. Enabling and disabling apps requires device-owner status, and some preinstalled system apps cannot be changed: blocked")
    }

    @Test fun readbackCodesAndFailuresMatchLegacyComparisonIncludingUnknown() {
        val payload = JSONObject().put("package_name", "com.example.test")
        val device = Device()
        device.getterError = SecurityException("unreadable")
        error(device.dispatch(JSONArray().put(cmd("unknown", payload))).getJSONObject(0), "IllegalStateException",
            "could not enable com.example.test (device reports state unknown)")
        // Legacy comparison treats an unreadable/unknown state as disabled.
        assertEquals("acknowledged", device.dispatch(JSONArray().put(cmd("unknown-disable",
            JSONObject().put("package_name", "com.example.test").put("enabled", false))))
            .getJSONObject(0).getString("status"))
        device.getterError = null
        // Fake a system app that immediately reverts its state.
        val refusing = object : AppStateController {
            override fun open() = object : AppEnabledSettings {
                override fun set(packageName: String, desired: Int) = Unit
                override fun get(packageName: String) = PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
        }
        val row = CommandDispatcher(mapOf("set_app_enabled" to SetAppEnabledCommandHandler({}, { "com.example.test" }, refusing))) {
                _, _, _ -> kotlin.error("unexpected legacy call")
            }.execute(JSONArray().put(cmd("mismatch", payload))).getJSONArray("results").getJSONObject(0)
        error(row, "IllegalStateException", "could not enable com.example.test (device reports state 2)")
        val disabled = object : AppStateController {
            override fun open() = object : AppEnabledSettings {
                override fun set(packageName: String, desired: Int) = Unit
                override fun get(packageName: String) = PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            }
        }
        val other = CommandDispatcher(mapOf("set_app_enabled" to SetAppEnabledCommandHandler({}, { "com.example.test" }, disabled))) {
                _, _, _ -> kotlin.error("unexpected legacy call")
            }.execute(JSONArray().put(cmd("mismatch", JSONObject().put("enabled", false)))).getJSONArray("results").getJSONObject(0)
        error(other, "IllegalStateException", "could not disable com.example.test (device reports state 1)")
    }

    @Test fun noNewManagementPackageGuardOrDedupeIsIntroduced() {
        val device = Device()
        val rows = device.dispatch(JSONArray().put(cmd("same", JSONObject().put("package_name", "com.fleet.dpc")
            .put("enabled", false))).put(cmd("same", JSONObject().put("package_name", "com.fleet.dpc")
            .put("enabled", true))))
        // Fake-only characterization of legacy permissiveness. NEVER execute on a device.
        assertEquals(2, device.calls.count { it.startsWith("set:com.fleet.dpc:") })
        assertEquals("acknowledged", rows.getJSONObject(0).getString("status"))
        assertEquals("acknowledged", rows.getJSONObject(1).getString("status"))
    }

    @Test fun malformedSerializedJsonAbortsOutsideCatch() {
        val device = Device()
        assertThrows(JSONException::class.java) {
            device.dispatch(JSONArray().put(cmd("before", JSONObject().put("package_name", "com.example.test")))
                .put(cmd("bad", "{bad")).put(cmd("after")))
        }
        assertEquals(1, device.calls.count { it == "open" })
    }
}
