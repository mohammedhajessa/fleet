package com.fleet.dpc.feature.commands

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Production handler + dispatcher; Android owner, package and DPM operations are faked. */
class SuspendAppCommandHandlerTest {
    private class Device : AppSuspension {
        val calls = mutableListOf<String>()
        override var sdkInt = 34
        var ownerFailure: Exception? = null
        var packageFailure: Exception? = null
        var setterFailure: Exception? = null
        var readback: Boolean? = null
        val handler = SuspendAppCommandHandler({
            calls += "owner"
            ownerFailure?.let { throw it }
        }, { payload ->
            val name = payload.optString("package_name")
            calls += "package:$name"
            if (name.isBlank()) error("missing package_name")
            packageFailure?.let { throw it }
            name
        }, this)

        override fun setSuspended(packageName: String, suspended: Boolean) {
            calls += "set:$packageName:$suspended"
            setterFailure?.let { throw it }
        }

        override fun isSuspended(packageName: String): Boolean? {
            calls += "read:$packageName"
            return readback
        }

        fun execute(commands: JSONArray, legacy: MutableList<String> = mutableListOf()) =
            CommandDispatcher(mapOf("set_app_suspended" to handler)) { type, _, uuid ->
                legacy += "$uuid:$type"
            }.execute(commands).getJSONArray("results")
    }

    private fun cmd(uuid: String, type: String = "set_app_suspended", payload: Any? = null) = JSONObject()
        .put("command_uuid", uuid).put("command_type", type)
        .apply { if (payload != null) put("payload", payload) }

    private fun assertError(row: JSONObject, code: String, message: String) {
        assertEquals("error", row.getString("status"))
        assertEquals(code, row.getString("error_code"))
        assertEquals(message, row.getString("error_message"))
    }

    @Test
    fun duplicateUuidAndDefaultSuspendAndExplicitUnsuspendPreserveOrder() {
        val device = Device()
        val legacy = mutableListOf<String>()
        val results = device.execute(JSONArray()
            .put("skip")
            .put(cmd("same", payload = JSONObject().put("package_name", "com.example.app")))
            .put(cmd("legacy", "set_app_hidden"))
            .put(cmd("same", payload = "{\"package_name\":\"com.example.app\",\"suspended\":false}")), legacy)
        assertEquals(listOf("owner", "package:com.example.app", "set:com.example.app:true", "read:com.example.app",
            "owner", "package:com.example.app", "set:com.example.app:false", "read:com.example.app"), device.calls)
        assertEquals(listOf("legacy:set_app_hidden"), legacy)
        assertEquals(listOf("same", "legacy", "same"), (0 until results.length()).map {
            results.getJSONObject(it).getString("command_uuid")
        })
        for (i in 0 until results.length()) {
            assertEquals("acknowledged", results.getJSONObject(i).getString("status"))
            assertFalse(results.getJSONObject(i).has("error_code"))
        }
    }

    @Test
    fun ownerAndApiChecksPrecedePackageLookupAndSetter() {
        val device = Device().apply { ownerFailure = IllegalStateException("not an active device/profile owner") }
        assertError(device.execute(JSONArray().put(cmd("owner"))).getJSONObject(0),
            "IllegalStateException", "not an active device/profile owner")
        assertEquals(listOf("owner"), device.calls)

        device.ownerFailure = null
        device.sdkInt = 23 // Preserve the legacy compatibility branch, even though current minSdk is 24.
        assertError(device.execute(JSONArray().put(cmd("api"))).getJSONObject(0),
            "IllegalStateException", "suspending apps requires Android 7.0 or newer")
        assertEquals(listOf("owner", "owner"), device.calls)
    }

    @Test
    fun missingAndInvisiblePackagesNeverReachDpm() {
        val device = Device()
        assertError(device.execute(JSONArray().put(cmd("missing"))).getJSONObject(0),
            "IllegalStateException", "missing package_name")
        device.packageFailure = IllegalStateException("com.invisible is not installed on this device")
        assertError(device.execute(JSONArray().put(cmd("invisible",
            payload = JSONObject().put("package_name", "com.invisible")))).getJSONObject(0),
            "IllegalStateException", "com.invisible is not installed on this device")
        assertEquals(listOf("owner", "package:", "owner", "package:com.invisible"), device.calls)
    }

    @Test
    fun setterFailurePropagatesButUnreadableStateAcknowledgesAndMismatchFails() {
        val device = Device().apply { setterFailure = SecurityException("DPM denied") }
        val payload = JSONObject().put("package_name", "com.example.app")
        assertError(device.execute(JSONArray().put(cmd("denied", payload = payload))).getJSONObject(0),
            "SecurityException", "DPM denied")
        assertEquals(listOf("owner", "package:com.example.app", "set:com.example.app:true"), device.calls)
        device.setterFailure = null
        val unknown = device.execute(JSONArray().put(cmd("unknown", payload = payload))).getJSONObject(0)
        assertEquals("acknowledged", unknown.getString("status"))
        device.readback = false
        assertError(device.execute(JSONArray().put(cmd("mismatch", payload = payload))).getJSONObject(0),
            "IllegalStateException", "could not suspend com.example.app on this device")
        device.readback = true
        assertError(device.execute(JSONArray().put(cmd("unsuspend",
            payload = JSONObject().put("package_name", "com.example.app").put("suspended", false)))).getJSONObject(0),
            "IllegalStateException", "could not unsuspend com.example.app on this device")
    }

    @Test
    fun malformedSerializedPayloadAbortsBeforeHandlerAndLaterEntry() {
        val device = Device()
        assertThrows(JSONException::class.java) {
            device.execute(JSONArray().put(cmd("bad", payload = "{invalid"))
                .put(cmd("later", payload = JSONObject().put("package_name", "com.example.app"))))
        }
        assertTrue(device.calls.isEmpty())
    }
}
