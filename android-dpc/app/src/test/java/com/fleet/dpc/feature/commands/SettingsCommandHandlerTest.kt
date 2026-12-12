package com.fleet.dpc.feature.commands

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercises the real settings handler with a fake Android intent/permission boundary. */
class SettingsCommandHandlerTest {
    private class Navigator : SettingsNavigator {
        val calls = mutableListOf<String>()
        var granted = false
        var notificationFound = true
        var settingsFound = true
        var appFilesFound = true
        var listFilesFound = true

        override fun hasAllFilesAccess(): Boolean {
            calls += "access"
            return granted
        }
        override fun openNotificationAccess(): Boolean {
            calls += "notification"
            return notificationFound
        }
        override fun openSettings(): Boolean {
            calls += "settings"
            return settingsFound
        }
        override fun openAllFilesForApp(): Boolean {
            calls += "app-files"
            return appFilesFound
        }
        override fun openAllFilesList(): Boolean {
            calls += "list-files"
            return listFilesFound
        }
    }

    private fun command(uuid: String, type: String, payload: Any? = null) = JSONObject()
        .put("command_uuid", uuid).put("command_type", type)
        .apply { if (payload != null) put("payload", payload) }

    private fun dispatch(navigator: Navigator, commands: JSONArray, legacy: MutableList<String> = mutableListOf()) =
        CommandDispatcher(SettingsCommandHandler(navigator).handlers()) { type, _, uuid ->
            legacy += "$uuid:$type"
        }.execute(commands).getJSONArray("results")

    @Test
    fun directSettingsPathsIgnorePayloadAndRetainOrderedDuplicateAcknowledgments() {
        val navigator = Navigator()
        val legacy = mutableListOf<String>()
        val results = dispatch(navigator, JSONArray()
            .put(command("a", "open_notification_access_settings", JSONObject().put("unused", true)))
            .put(command("b", "open_all_files_access_settings", "{\"unused\":0}"))
            .put(command("a", "open_notification_access_settings", JSONObject.NULL))
            .put(command("c", "inventory"))
            .put(command("d", "lock")), legacy)

        assertEquals(listOf("notification", "access", "app-files", "notification"), navigator.calls)
        assertEquals(listOf("d:lock"), legacy)
        assertEquals(listOf("a", "b", "a", "c", "d"), (0 until results.length()).map {
            results.getJSONObject(it).getString("command_uuid")
        })
        for (i in 0 until results.length()) {
            val result = results.getJSONObject(i)
            assertEquals("acknowledged", result.getString("status"))
            assertFalse(result.has("error_code"))
            assertFalse(result.has("error_message"))
        }
    }

    @Test
    fun notificationAccessFallsBackOnlyWhenDedicatedScreenIsMissing() {
        val navigator = Navigator().apply { notificationFound = false }
        val results = dispatch(navigator, JSONArray().put(command("n", "open_notification_access_settings")))
        assertEquals(listOf("notification", "settings"), navigator.calls)
        assertEquals("acknowledged", results.getJSONObject(0).getString("status"))
    }

    @Test
    fun bothMissingNotificationScreensReportOriginalMessageAndFollowingCommandStillRuns() {
        val navigator = Navigator().apply { notificationFound = false; settingsFound = false }
        val results = dispatch(navigator, JSONArray()
            .put(command("n", "open_notification_access_settings"))
            .put(command("next", "open_all_files_access_settings")))
        assertEquals(listOf("notification", "settings", "access", "app-files"), navigator.calls)
        assertEquals("error", results.getJSONObject(0).getString("status"))
        assertEquals("IllegalStateException", results.getJSONObject(0).getString("error_code"))
        assertEquals("this device has no notification access settings screen to open. " +
            "Enable it manually in Android Settings, under Notification access",
            results.getJSONObject(0).getString("error_message"))
        assertEquals("acknowledged", results.getJSONObject(1).getString("status"))
    }

    @Test
    fun allFilesAccessAlreadyGrantedSkipsBothScreensAndUnavailableAppScreenUsesList() {
        val granted = Navigator().apply { this.granted = true }
        assertEquals("acknowledged", dispatch(granted,
            JSONArray().put(command("g", "open_all_files_access_settings")))
            .getJSONObject(0).getString("status"))
        assertEquals(listOf("access"), granted.calls)

        val fallback = Navigator().apply { appFilesFound = false }
        assertEquals("acknowledged", dispatch(fallback,
            JSONArray().put(command("f", "open_all_files_access_settings")))
            .getJSONObject(0).getString("status"))
        assertEquals(listOf("access", "app-files", "list-files"), fallback.calls)
    }

    @Test
    fun neitherAllFilesScreenReportsOriginalErrorAndUnrelatedExceptionsDoNotFallBack() {
        val missing = Navigator().apply { appFilesFound = false; listFilesFound = false }
        val result = dispatch(missing, JSONArray().put(command("f", "open_all_files_access_settings")))
            .getJSONObject(0)
        assertEquals("error", result.getString("status"))
        assertEquals("IllegalStateException", result.getString("error_code"))
        assertEquals("this device has no All files access screen to open. Turn it on in Android " +
            "Settings under Apps, Special app access, All files access", result.getString("error_message"))
        assertEquals(listOf("access", "app-files", "list-files"), missing.calls)

        val broken = object : SettingsNavigator {
            override fun hasAllFilesAccess(): Boolean = false
            override fun openNotificationAccess(): Boolean = throw SecurityException("denied")
            override fun openSettings(): Boolean = error("must not fall back")
            override fun openAllFilesForApp(): Boolean = false
            override fun openAllFilesList(): Boolean = false
        }
        val legacy = mutableListOf<String>()
        val errors = CommandDispatcher(SettingsCommandHandler(broken).handlers()) { type, _, _ ->
            legacy += type
        }.execute(JSONArray().put(command("n", "open_notification_access_settings"))
            .put(command("u", "unknown"))).getJSONArray("results")
        assertEquals("SecurityException", errors.getJSONObject(0).getString("error_code"))
        assertEquals("denied", errors.getJSONObject(0).getString("error_message"))
        assertEquals(listOf("unknown"), legacy)
        assertTrue(errors.getJSONObject(1).getString("status") == "acknowledged")
    }

    @Test
    fun malformedSerializedSettingsPayloadStillAbortsBeforeAnySettingsAction() {
        val navigator = Navigator()
        assertThrows(JSONException::class.java) {
            dispatch(navigator, JSONArray()
                .put(command("bad", "open_notification_access_settings", "{bad"))
                .put(command("later", "open_all_files_access_settings")))
        }
        assertTrue(navigator.calls.isEmpty())
    }
}
