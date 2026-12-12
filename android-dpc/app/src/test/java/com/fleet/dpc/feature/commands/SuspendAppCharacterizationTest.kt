package com.fleet.dpc.feature.commands

import com.fleet.dpc.core.persistence.DpcConfig
import java.io.File
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Characterizes dispatch before extraction; the callback models Android/DPM, not a live device. */
class SuspendAppCharacterizationTest {
    private fun command(uuid: String, type: String = "set_app_suspended", payload: Any? = null) = JSONObject()
        .put("command_uuid", uuid).put("command_type", type)
        .apply { if (payload != null) put("payload", payload) }

    @Test
    fun legacyDispatchKeepsPayloadDefaultsDuplicatesAndOrderedEnvelopes() {
        val calls = mutableListOf<String>()
        val results = CommandDispatcher { type, payload, uuid ->
            calls += "$uuid:$type:${payload.optString("package_name")}:${payload.optBoolean("suspended", true)}"
        }.execute(JSONArray()
            .put("skip")
            .put(command("same", payload = JSONObject().put("package_name", "com.example.app")))
            .put(command("other", "not_suspension"))
            .put(command("same", payload = "{\"package_name\":\"com.example.app\",\"suspended\":false}"))
            .put(command("blank", payload = "  "))
            .put(command("null", payload = JSONObject.NULL)))
            .getJSONArray("results")
        assertEquals(listOf("same:set_app_suspended:com.example.app:true", "other:not_suspension::true",
            "same:set_app_suspended:com.example.app:false", "blank:set_app_suspended::true",
            "null:set_app_suspended::true"), calls)
        assertEquals(listOf("same", "other", "same", "blank", "null"), (0 until results.length()).map {
            results.getJSONObject(it).getString("command_uuid")
        })
        for (i in 0 until results.length()) {
            assertEquals("acknowledged", results.getJSONObject(i).getString("status"))
            assertFalse(results.getJSONObject(i).has("error_message"))
        }
    }

    @Test
    fun ownerApiPackageSetterAndReadbackFailuresKeepDispatcherErrorTypesAndContinue() {
        val calls = mutableListOf<String>()
        val results = CommandDispatcher { type, _, uuid ->
            calls += "$uuid:$type"
            when (uuid) {
                "owner" -> error("not an active device/profile owner")
                "api" -> error("suspending apps requires Android 7.0 or newer")
                "missing" -> error("missing package_name")
                "absent" -> error("com.absent is not installed on this device")
                "setter" -> throw SecurityException("denied")
                "mismatch" -> error("could not suspend com.example.app on this device")
            }
        }.execute(JSONArray()
            .put(command("owner"))
            .put(command("api"))
            .put(command("missing"))
            .put(command("absent"))
            .put(command("setter"))
            .put(command("mismatch"))
            .put(command("next", "legacy_other")))
            .getJSONArray("results")
        val expected = listOf("not an active device/profile owner", "suspending apps requires Android 7.0 or newer",
            "missing package_name", "com.absent is not installed on this device", "denied",
            "could not suspend com.example.app on this device")
        for (i in expected.indices) {
            val row = results.getJSONObject(i)
            assertEquals("error", row.getString("status"))
            assertEquals(if (i == 4) "SecurityException" else "IllegalStateException", row.getString("error_code"))
            assertEquals(expected[i], row.getString("error_message"))
        }
        assertEquals("acknowledged", results.getJSONObject(6).getString("status"))
        assertEquals(7, calls.size)
    }

    @Test
    fun malformedSerializedJsonStillAbortsBeforeLegacyCallbackAndLaterCommand() {
        val calls = mutableListOf<String>()
        assertThrows(JSONException::class.java) {
            CommandDispatcher { _, _, uuid -> calls += uuid }.execute(JSONArray()
                .put(command("first"))
                .put(command("bad", payload = "{invalid"))
                .put(command("later")))
        }
        assertEquals(listOf("first"), calls)
    }

    @Test
    fun extractedSourcePinsOwnerApiLookupSetterAndBestEffortReadbackOrder() {
        val source = listOf(File("src/main/java/com/fleet/dpc/feature/commands/CommandExecutor.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/commands/CommandExecutor.kt")).first { it.isFile }.readText()
        assertTrue(source.contains("\"set_app_suspended\" to SuspendAppCommandHandler("))
        assertTrue(source.contains("{ checkOwner(dpm, admin) }"))
        assertTrue(source.contains("{ payload -> requirePackage(context, payload) }"))
        assertTrue(source.contains("AndroidAppSuspension(context, dpm, admin)"))
        assertFalse(source.contains("\"set_app_suspended\" -> setAppSuspended(context, dpm, admin, payload)"))
        val handler = listOf(File("src/main/java/com/fleet/dpc/feature/commands/SuspendAppCommandHandler.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/commands/SuspendAppCommandHandler.kt"))
            .first { it.isFile }.readText()
        val body = handler.substringAfter("override fun execute(payload: JSONObject, uuid: String) {")
            .substringBefore("internal class AndroidAppSuspension")
        val markers = listOf("checkOwner()", "suspension.sdkInt < Build.VERSION_CODES.N",
            "requirePackage(payload)", "payload.optBoolean(\"suspended\", true)",
            "suspension.setSuspended(packageName, suspend)", "suspension.isSuspended(packageName)",
            "actuallySuspended != null && actuallySuspended != suspend")
        var prior = -1
        for (marker in markers) {
            val found = body.indexOf(marker)
            assertTrue("missing or reordered: $marker", found > prior)
            prior = found
        }
        assertTrue(body.contains("error(\"suspending apps requires Android 7.0 or newer\")"))
        assertTrue(body.contains("error(\"could not ${'$'}{if (suspend) \"suspend\" else \"unsuspend\"} $" +
            "packageName on this device\")"))
        val adapter = handler.substringAfter("internal class AndroidAppSuspension")
        assertTrue(adapter.contains("dpm.setPackagesSuspended(admin, arrayOf(packageName), suspended)"))
        assertTrue(adapter.contains("runCatching {"))
        assertTrue(adapter.contains("context.packageManager.getApplicationInfo("))
        assertTrue(adapter.contains("PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_UNINSTALLED_PACKAGES"))
        assertTrue(adapter.contains("(info.flags and android.content.pm.ApplicationInfo.FLAG_SUSPENDED) != 0"))
        assertTrue(adapter.contains("}.getOrNull()"))
        assertFalse(body.contains("DpcConfig.markRemoved("))
    }
}
