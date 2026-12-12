package com.fleet.dpc.feature.commands

import java.io.File
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Characterizes the existing launch_app dispatch contract without changing production code.
 * The callback below MODELS the pre-extraction legacy branches, not Android's
 * PackageManager or startActivity: the source guard pins the extracted wiring and Android runtime
 * validation remains required for installed/hidden/suspended/visibility/background outcomes.
 */
class LaunchAppCharacterizationTest {
    private fun command(uuid: String, payload: Any? = null) = JSONObject()
        .put("command_uuid", uuid).put("command_type", "launch_app")
        .apply { if (payload != null) put("payload", payload) }

    private data class DeviceAnswer(
        val present: Boolean = true,
        val launcher: Boolean = true,
        val lookupFailure: Exception? = null,
        val resolveFailure: Exception? = null,
        val launchFailure: Exception? = null,
    )

    private fun dispatcher(
        answer: DeviceAnswer = DeviceAnswer(),
        calls: MutableList<String>,
    ) = CommandDispatcher { type, payload, uuid ->
        assertEquals("launch_app", type) // unknown types still use the legacy callback
        val pkg = payload.optString("package_name")
        if (pkg.isBlank()) error("missing package_name")
        calls.add("$uuid:lookup:$pkg")
        answer.lookupFailure?.let { throw it }
        if (!answer.present) error("$pkg is not installed on this device")
        calls.add("$uuid:resolve:$pkg")
        answer.resolveFailure?.let { throw it }
        if (!answer.launcher) error("$pkg has no launcher activity")
        calls.add("$uuid:NEW_TASK:$pkg")
        try {
            answer.launchFailure?.let { throw it }
            calls.add("$uuid:start:$pkg")
        } catch (e: Exception) {
            error("could not launch $pkg: ${e.message}")
        }
    }

    private fun result(results: JSONArray, i: Int) = results.getJSONObject(i)

    private fun assertError(results: JSONArray, i: Int, uuid: String, code: String, message: String) {
        val row = result(results, i)
        assertEquals(uuid, row.getString("command_uuid"))
        assertEquals("error", row.getString("status"))
        assertEquals(code, row.getString("error_code"))
        assertEquals(message, row.getString("error_message"))
    }

    @Test
    fun visibleLaunchCallbackAndDuplicateUuidProduceTwoOrderedAcknowledgments() {
        val calls = mutableListOf<String>()
        val results = dispatcher(calls = calls).execute(JSONArray()
            .put("not a command")
            .put(command("same", JSONObject().put("package_name", "com.example.app")))
            .put(command("same", "{\"package_name\":\"com.example.app\"}")))
            .getJSONArray("results")

        assertEquals(listOf("same:lookup:com.example.app", "same:resolve:com.example.app",
            "same:NEW_TASK:com.example.app", "same:start:com.example.app",
            "same:lookup:com.example.app", "same:resolve:com.example.app",
            "same:NEW_TASK:com.example.app", "same:start:com.example.app"), calls)
        assertEquals(2, results.length())
        for (i in 0 until results.length()) {
            assertEquals("same", result(results, i).getString("command_uuid"))
            assertEquals("acknowledged", result(results, i).getString("status"))
            assertFalse(result(results, i).has("error_code"))
            assertFalse(result(results, i).has("error_message"))
        }
    }

    @Test
    fun absentNullBlankAndNonStringPackageIdentifiersKeepOptStringAndMissingErrorBehavior() {
        val calls = mutableListOf<String>()
        val results = dispatcher(calls = calls).execute(JSONArray()
            .put(command("absent"))
            .put(command("null", JSONObject().put("package_name", JSONObject.NULL)))
            .put(command("empty", JSONObject().put("package_name", "")))
            .put(command("spaces", JSONObject().put("package_name", "  \t")))
            .put(command("number", JSONObject().put("package_name", 17)))
            .put(command("bad-name", JSONObject().put("package_name", "not a valid package"))))
            .getJSONArray("results")

        for (i in 0..3) assertError(results, i, listOf("absent", "null", "empty", "spaces")[i],
            "IllegalStateException", "missing package_name")
        assertEquals("acknowledged", result(results, 4).getString("status"))
        assertEquals("acknowledged", result(results, 5).getString("status"))
        assertTrue(calls.contains("number:lookup:17"))
        assertTrue(calls.contains("bad-name:lookup:not a valid package"))
        // The code does NOT validate package-name syntax. Android may reject a malformed name.
    }

    @Test
    fun nonObjectOrBlankPayloadFallsBackToEmptyObjectAndBadSerializedJsonAbortsBeforeCatch() {
        val calls = mutableListOf<String>()
        val dispatcher = dispatcher(calls = calls)
        val results = dispatcher.execute(JSONArray()
            .put(command("blank", "  "))
            .put(command("number", 2))
            .put(command("array", JSONArray().put(1))))
            .getJSONArray("results")
        for (i in 0 until results.length()) {
            assertError(results, i, listOf("blank", "number", "array")[i],
                "IllegalStateException", "missing package_name")
        }
        assertTrue(calls.isEmpty())

        assertThrows(JSONException::class.java) {
            dispatcher.execute(JSONArray()
                .put(command("before", JSONObject().put("package_name", "com.example.app")))
                .put(command("bad", "{invalid"))
                .put(command("after", JSONObject().put("package_name", "com.example.app"))))
        }
        assertTrue(calls.any { it == "before:start:com.example.app" })
        assertFalse(calls.any { it.startsWith("after:") })
    }

    @Test
    fun packageLookupUnavailableIsReportedAsNotInstalledAndNextCommandStillRuns() {
        val calls = mutableListOf<String>()
        val missing = dispatcher(DeviceAnswer(present = false), calls)
        val results = missing.execute(JSONArray().put(command("first", JSONObject().put("package_name", "com.missing")))
            .put(command("second", JSONObject().put("package_name", "com.other"))))
            .getJSONArray("results")
        assertError(results, 0, "first", "IllegalStateException", "com.missing is not installed on this device")
        assertError(results, 1, "second", "IllegalStateException", "com.other is not installed on this device")
        assertEquals(listOf("first:lookup:com.missing", "second:lookup:com.other"), calls)
        // Package visibility restrictions that yield NameNotFoundException take this same route.
        // MATCH_UNINSTALLED_PACKAGES may also make an uninstalled package *appear* present.
    }

    @Test
    fun presentButNoLauncherReportsOriginalErrorWithoutStart() {
        val calls = mutableListOf<String>()
        val results = dispatcher(DeviceAnswer(launcher = false), calls)
            .execute(JSONArray().put(command("disabled", JSONObject().put("package_name", "com.example.app"))))
            .getJSONArray("results")
        assertError(results, 0, "disabled", "IllegalStateException", "com.example.app has no launcher activity")
        assertEquals(listOf("disabled:lookup:com.example.app", "disabled:resolve:com.example.app"), calls)
        // A disabled/hidden app can reach this branch, but Android behavior is OEM/API dependent.
    }

    @Test
    fun activityStartExceptionIsWrappedButResolverAndLookupFailuresKeepOriginalTypes() {
        val payload = JSONObject().put("package_name", "com.example.app")
        val started = dispatcher(DeviceAnswer(launchFailure = SecurityException("background denied")), mutableListOf())
            .execute(JSONArray().put(command("start", payload))).getJSONArray("results")
        assertError(started, 0, "start", "IllegalStateException", "could not launch com.example.app: background denied")

        val resolved = dispatcher(DeviceAnswer(resolveFailure = SecurityException("resolver denied")), mutableListOf())
            .execute(JSONArray().put(command("resolve", payload))).getJSONArray("results")
        assertError(resolved, 0, "resolve", "SecurityException", "resolver denied")

        val lookup = dispatcher(DeviceAnswer(lookupFailure = SecurityException("visibility denied")), mutableListOf())
            .execute(JSONArray().put(command("lookup", payload))).getJSONArray("results")
        assertError(lookup, 0, "lookup", "SecurityException", "visibility denied")
    }

    @Test
    fun backgroundLaunchThatReturnsNormallyStillAcknowledgesEvenIfNoUiIsShown() {
        val calls = mutableListOf<String>()
        val results = dispatcher(calls = calls).execute(JSONArray()
            .put(command("background", JSONObject().put("package_name", "com.example.app"))))
            .getJSONArray("results")
        assertEquals("acknowledged", result(results, 0).getString("status"))
        assertEquals("background:start:com.example.app", calls.last())
        // This models a silent background-start restriction. Only a device can establish
        // whether the activity actually became visible; JVM tests cannot prove it.
    }

    @Test
    fun sourcePinsTheSharedPackageCheckAndExtractedLaunchBoundaries() {
        fun inOrder(body: String, vararg markers: String) {
            var previous = -1
            for (marker in markers) {
                val next = body.indexOf(marker)
                assertTrue("missing or reordered: $marker", next > previous)
                previous = next
            }
        }
        val source = listOf(
            File("src/main/java/com/fleet/dpc/feature/commands/CommandExecutor.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/commands/CommandExecutor.kt"),
        ).first { it.isFile }.readText()
        assertTrue(source.contains("\"launch_app\" to LaunchAppCommandHandler("))
        assertTrue(source.contains("{ payload -> requirePackage(context, payload) }"))
        assertTrue(source.contains("AndroidAppLauncher(context)"))
        assertFalse(source.contains("\"launch_app\" -> launchApp(context, payload)"))
        val require = source.substringAfter("private fun requirePackage(context: Context, cmd: JSONObject): String {")
            .substringBefore("private fun setAppHidden(")
        inOrder(require, "cmd.optString(\"package_name\")", "if (packageName.isBlank())",
            "if (!isPresent(context, packageName))")
        assertTrue(require.contains("error(\"missing package_name\")"))
        assertTrue(require.contains("error(\"$" + "packageName is not installed on this device\")"))
        val presence = source.substringAfter("private fun isPresent(context: Context, packageName: String): Boolean = try {")
            .substringBefore("private fun isInstalled(")
        assertTrue(presence.contains("context.packageManager.getPackageInfo("))
        assertTrue(presence.contains("PackageManager.MATCH_DISABLED_COMPONENTS or"))
        assertTrue(presence.contains("PackageManager.MATCH_UNINSTALLED_PACKAGES"))
        assertTrue(presence.contains("catch (_: PackageManager.NameNotFoundException)"))
        val launch = listOf(
            File("src/main/java/com/fleet/dpc/feature/commands/LaunchAppCommandHandler.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/commands/LaunchAppCommandHandler.kt"),
        ).first { it.isFile }.readText()
        val handler = launch.substringAfter("override fun execute(payload: JSONObject, uuid: String) {")
            .substringBefore("internal class AndroidAppLauncher")
        inOrder(handler, "requirePackage(payload)", "launcher.prepareLaunch(packageName)", "try {",
            "start()", "catch (e: Exception)")
        val adapter = launch.substringAfter("override fun prepareLaunch(packageName: String): () -> Unit {")
        inOrder(adapter, "getLaunchIntentForPackage(packageName)", "intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)",
            "return { context.startActivity(intent) }")
        assertTrue(adapter.contains("error(\"$" + "packageName has no launcher activity\")"))
        assertTrue(handler.contains("error(\"could not launch $" + "packageName: ${'$'}{e.message}\")"))
        assertFalse(handler.contains("checkOwner("))
        assertFalse(handler.contains("isApplicationHidden("))
        assertFalse(handler.contains("isPackageSuspended("))
        val manifest = listOf(File("src/main/AndroidManifest.xml"), File("app/src/main/AndroidManifest.xml"))
            .first { it.isFile }.readText()
        assertTrue(manifest.contains("android.permission.QUERY_ALL_PACKAGES"))
    }
}
