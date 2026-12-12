package com.fleet.dpc.feature.commands

import java.io.File
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Legacy source contract plus dispatcher fakes; does not exercise a real PackageManager. */
class SetAppEnabledCharacterizationTest {
    private fun cmd(uuid: String, type: String = "set_app_enabled", payload: Any? = null) = JSONObject()
        .put("command_uuid", uuid).put("command_type", type)
        .apply { if (payload != null) put("payload", payload) }

    @Test fun legacyDispatchRetainsPayloadDefaultsDuplicatesAndOrdering() {
        val calls = mutableListOf<String>()
        val results = CommandDispatcher { type, payload, uuid ->
            calls += "$uuid:$type:${payload.optString("package_name")}:${payload.optBoolean("enabled", true)}"
        }.execute(JSONArray().put("skip")
            .put(cmd("same", payload = JSONObject().put("package_name", "com.example.test")))
            .put(cmd("other", "set_app_hidden"))
            .put(cmd("same", payload = "{\"package_name\":\"com.example.test\",\"enabled\":false}"))
            .put(cmd("blank", payload = "   "))
            .put(cmd("null", payload = JSONObject.NULL))).getJSONArray("results")
        assertEquals(listOf("same:set_app_enabled:com.example.test:true", "other:set_app_hidden::true",
            "same:set_app_enabled:com.example.test:false", "blank:set_app_enabled::true",
            "null:set_app_enabled::true"), calls)
        assertEquals(listOf("same", "other", "same", "blank", "null"), (0 until results.length()).map {
            results.getJSONObject(it).getString("command_uuid")
        })
        (0 until results.length()).forEach {
            assertEquals("acknowledged", results.getJSONObject(it).getString("status"))
            assertFalse(results.getJSONObject(it).has("error_message"))
        }
    }

    @Test fun legacyDispatcherKeepsErrorsAndContinuesFollowingCommands() {
        val calls = mutableListOf<String>()
        val results = CommandDispatcher { _, _, uuid ->
            calls += uuid
            when (uuid) {
                "owner" -> error("not an active device/profile owner")
                "inactive" -> error("admin not active")
                "missing" -> error("missing package_name")
                "absent" -> error("com.absent is not installed on this device")
                "denied" -> error("Android refused to disable com.system.app. Enabling and disabling apps requires device-owner status, and some preinstalled system apps cannot be changed: denied")
                "state" -> error("could not enable com.example.test (device reports state unknown)")
                "unexpected" -> throw IllegalArgumentException("bad state")
            }
        }.execute(JSONArray().put(cmd("owner")).put(cmd("inactive")).put(cmd("missing"))
            .put(cmd("absent")).put(cmd("denied")).put(cmd("state")).put(cmd("unexpected"))
            .put(cmd("next", "other"))).getJSONArray("results")
        assertEquals(listOf("owner", "inactive", "missing", "absent", "denied", "state", "unexpected", "next"), calls)
        assertEquals(listOf("not an active device/profile owner", "admin not active", "missing package_name",
            "com.absent is not installed on this device",
            "Android refused to disable com.system.app. Enabling and disabling apps requires device-owner status, and some preinstalled system apps cannot be changed: denied",
            "could not enable com.example.test (device reports state unknown)", "bad state"),
            (0..6).map { results.getJSONObject(it).getString("error_message") })
        (0..5).forEach { assertEquals("IllegalStateException", results.getJSONObject(it).getString("error_code")) }
        assertEquals("IllegalArgumentException", results.getJSONObject(6).getString("error_code"))
        assertEquals("acknowledged", results.getJSONObject(7).getString("status"))
    }

    @Test fun malformedSerializedPayloadAbortsBeforeCallback() {
        val calls = mutableListOf<String>()
        assertThrows(JSONException::class.java) {
            CommandDispatcher { _, _, uuid -> calls += uuid }.execute(JSONArray().put(cmd("first"))
                .put(cmd("invalid", payload = "{bad")).put(cmd("never")))
        }
        assertEquals(listOf("first"), calls)
    }

    @Test fun extractedSourcePinsChecksStateConstantsExceptionBoundaryAndMissingSelfGuard() {
        val src = listOf(File("src/main/java/com/fleet/dpc/feature/commands/CommandExecutor.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/commands/CommandExecutor.kt")).first { it.isFile }.readText()
        assertTrue(src.contains("\"set_app_enabled\" to SetAppEnabledCommandHandler("))
        assertFalse(src.contains("\"set_app_enabled\" -> setAppEnabled(context, dpm, admin, payload)"))
        assertTrue(src.contains("{ checkOwner(dpm, admin) }"))
        assertTrue(src.contains("{ payload -> requirePackage(context, payload) }"))
        assertTrue(src.contains("AndroidAppStateController(context)"))
        val handler = listOf(File("src/main/java/com/fleet/dpc/feature/commands/SetAppEnabledCommandHandler.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/commands/SetAppEnabledCommandHandler.kt"))
            .first { it.isFile }.readText()
        val body = handler.substringAfter("override fun execute(payload: JSONObject, uuid: String) {")
            .substringBefore("internal class AndroidAppStateController")
        var previous = -1
        for (marker in listOf("checkOwner()", "requirePackage(payload)",
            "payload.optBoolean(\"enabled\", true)", "appState.open()", "COMPONENT_ENABLED_STATE_DEFAULT",
            "COMPONENT_ENABLED_STATE_DISABLED", "try {", "pm.set(packageName, desired)",
            "catch (e: SecurityException)",
            "runCatching { pm.get(packageName) }.getOrNull()",
            "state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED", "state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT",
            "if (isEnabled != enable)")) {
            val found = body.indexOf(marker)
            assertTrue("missing or reordered: $marker", found > previous)
            previous = found
        }
        assertTrue(body.contains("Android refused to ${'$'}{if (enable) \"enable\" else \"disable\"} ${'$'}packageName."))
        assertTrue(body.contains("(device reports state ${'$'}{state ?: \"unknown\"})"))
        assertFalse("No legacy guard prevents self-disable", body.contains("context.packageName == packageName"))
        assertFalse(body.contains("com.fleet.dpc"))
        val adapter = handler.substringAfter("internal class AndroidAppStateController")
        assertTrue(adapter.contains("val pm = context.packageManager"))
        assertTrue(adapter.contains("pm.setApplicationEnabledSetting(packageName, desired, PackageManager.DONT_KILL_APP)"))
        assertTrue(adapter.contains("pm.getApplicationEnabledSetting(packageName)"))
        assertTrue(src.contains("if (packageName.isBlank()) error(\"missing package_name\")"))
        assertTrue(src.contains("if (!isPresent(context, packageName))"))
        assertTrue(src.contains("PackageManager.MATCH_DISABLED_COMPONENTS or"))
        assertTrue(src.contains("PackageManager.MATCH_UNINSTALLED_PACKAGES"))
        assertTrue(src.contains("dpm.isDeviceOwnerApp(admin.packageName) || isProfileOwnerCall(dpm, admin)"))
    }
}
