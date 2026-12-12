package com.fleet.dpc.feature.commands

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Runs the production handler/dispatcher with only Android package lookup and launch faked. */
class LaunchAppCommandHandlerTest {
    private fun command(uuid: String, type: String = "launch_app", payload: Any? = null) = JSONObject()
        .put("command_uuid", uuid).put("command_type", type)
        .apply { if (payload != null) put("payload", payload) }

    private class Device {
        val calls = mutableListOf<String>()
        var packageFailure: Exception? = null
        var resolverFailure: Exception? = null
        var startFailure: Exception? = null
        val handler = LaunchAppCommandHandler({ payload ->
            val name = payload.optString("package_name")
            if (name.isBlank()) error("missing package_name")
            calls += "lookup:$name"
            packageFailure?.let { throw it }
            name
        }, AppLauncher { name ->
            calls += "resolve:$name"
            resolverFailure?.let { throw it }
            calls += "NEW_TASK:$name"
            val start: () -> Unit = { // Represents startActivity, not intent resolution or addFlags.
                calls += "start:$name"
                startFailure?.let { throw it }
            }
            start
        })

        fun dispatch(commands: JSONArray, legacy: MutableList<String> = mutableListOf()): JSONArray =
            CommandDispatcher(mapOf("launch_app" to handler)) { type, _, uuid ->
                legacy += "$uuid:$type"
            }.execute(commands).getJSONArray("results")
    }

    private fun assertError(results: JSONArray, index: Int, uuid: String, code: String, message: String) {
        val result = results.getJSONObject(index)
        assertEquals(uuid, result.getString("command_uuid"))
        assertEquals("error", result.getString("status"))
        assertEquals(code, result.getString("error_code"))
        assertEquals(message, result.getString("error_message"))
    }

    @Test
    fun repeatedLaunchesAndOtherCommandsKeepOrderingAndLegacyRouting() {
        val device = Device()
        val legacy = mutableListOf<String>()
        val results = device.dispatch(JSONArray()
            .put("skip")
            .put(command("same", payload = JSONObject().put("package_name", "com.example.app")))
            .put(command("other", "other_command"))
            .put(command("same", payload = "{\"package_name\":\"com.example.app\"}"))
            .put(command("inventory", "inventory")), legacy)

        assertEquals(listOf("lookup:com.example.app", "resolve:com.example.app", "NEW_TASK:com.example.app",
            "start:com.example.app", "lookup:com.example.app", "resolve:com.example.app",
            "NEW_TASK:com.example.app", "start:com.example.app"), device.calls)
        assertEquals(listOf("other:other_command"), legacy)
        assertEquals(listOf("same", "other", "same", "inventory"), (0 until results.length()).map {
            results.getJSONObject(it).getString("command_uuid")
        })
        for (i in 0 until results.length()) {
            assertEquals("acknowledged", results.getJSONObject(i).getString("status"))
            assertFalse(results.getJSONObject(i).has("error_code"))
        }
    }

    @Test
    fun missingPackageOrLookupErrorDoesNotResolveAndDispatcherContinues() {
        val device = Device()
        val missing = device.dispatch(JSONArray().put(command("missing")))
        assertError(missing, 0, "missing", "IllegalStateException", "missing package_name")
        assertTrue(device.calls.isEmpty())

        device.packageFailure = IllegalStateException("com.absent is not installed on this device")
        val results = device.dispatch(JSONArray()
            .put(command("first", payload = JSONObject().put("package_name", "com.absent")))
            .put(command("next", payload = JSONObject().put("package_name", "com.absent"))))
        assertError(results, 0, "first", "IllegalStateException", "com.absent is not installed on this device")
        assertError(results, 1, "next", "IllegalStateException", "com.absent is not installed on this device")
        assertEquals(listOf("lookup:com.absent", "lookup:com.absent"), device.calls)
    }

    @Test
    fun resolverErrorsAreNotRewrappedButStartExceptionsAre() {
        val device = Device()
        val payload = JSONObject().put("package_name", "com.example.app")
        device.resolverFailure = IllegalStateException("com.example.app has no launcher activity")
        assertError(device.dispatch(JSONArray().put(command("no-launcher", payload = payload))), 0,
            "no-launcher", "IllegalStateException", "com.example.app has no launcher activity")
        device.resolverFailure = SecurityException("resolver denied")
        assertError(device.dispatch(JSONArray().put(command("resolver", payload = payload))), 0,
            "resolver", "SecurityException", "resolver denied")
        device.resolverFailure = null
        device.startFailure = SecurityException("background denied")
        assertError(device.dispatch(JSONArray().put(command("start", payload = payload))), 0,
            "start", "IllegalStateException", "could not launch com.example.app: background denied")
        assertEquals(listOf("lookup:com.example.app", "resolve:com.example.app",
            "lookup:com.example.app", "resolve:com.example.app",
            "lookup:com.example.app", "resolve:com.example.app", "NEW_TASK:com.example.app",
            "start:com.example.app"), device.calls)
    }

    @Test
    fun malformedSerializedPayloadAbortsBeforeHandlerOrLaterCommands() {
        val device = Device()
        assertThrows(JSONException::class.java) {
            device.dispatch(JSONArray().put(command("bad", payload = "{oops"))
                .put(command("later", payload = JSONObject().put("package_name", "com.example.app"))))
        }
        assertTrue(device.calls.isEmpty())
    }

    @Test
    fun nullExceptionMessageIsPreservedInStartError() {
        val device = Device().apply { startFailure = SecurityException() }
        val results = device.dispatch(JSONArray().put(command("null-message",
            payload = JSONObject().put("package_name", "com.example.app"))))
        assertError(results, 0, "null-message", "IllegalStateException", "could not launch com.example.app: null")
    }
}
