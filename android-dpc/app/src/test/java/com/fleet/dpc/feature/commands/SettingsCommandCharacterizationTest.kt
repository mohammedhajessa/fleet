package com.fleet.dpc.feature.commands

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pre-extraction contract: the production dispatcher, with the current legacy action boundary. */
class SettingsCommandCharacterizationTest {
    private fun command(uuid: String, type: String, payload: Any? = null) = JSONObject()
        .put("command_uuid", uuid).put("command_type", type)
        .apply { if (payload != null) put("payload", payload) }

    @Test
    fun settingsCommandsPreservePayloadVariantsOrderDuplicatesAndAcknowledgments() {
        val calls = mutableListOf<Triple<String, String, String>>()
        val dispatcher = CommandDispatcher { type, payload, uuid ->
            calls.add(Triple(uuid, type, payload.toString()))
        }
        val results = dispatcher.execute(JSONArray()
            .put(command("one", "open_notification_access_settings", JSONObject().put("unused", 1)))
            .put(command("two", "open_all_files_access_settings", "{\"unused\":2}"))
            .put(command("one", "open_notification_access_settings", JSONObject.NULL))
            .put(command("three", "open_all_files_access_settings", "  "))
            .put(command("four", "open_notification_access_settings", 42))
            .put(command("five", "open_all_files_access_settings")))
            .getJSONArray("results")

        assertEquals(listOf(
            Triple("one", "open_notification_access_settings", "{\"unused\":1}"),
            Triple("two", "open_all_files_access_settings", "{\"unused\":2}"),
            Triple("one", "open_notification_access_settings", "{}"),
            Triple("three", "open_all_files_access_settings", "{}"),
            Triple("four", "open_notification_access_settings", "{}"),
            Triple("five", "open_all_files_access_settings", "{}"),
        ), calls)
        assertEquals(calls.map { it.first }, (0 until results.length()).map {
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
    fun aSettingsFailureProducesTheExistingEnvelopeAndDoesNotStopTheBatch() {
        val calls = mutableListOf<String>()
        val results = CommandDispatcher { type, _, uuid ->
            calls.add(uuid)
            if (type == "open_all_files_access_settings") error("no settings screen")
        }.execute(JSONArray()
            .put(command("fail", "open_all_files_access_settings"))
            .put(command("after", "open_notification_access_settings")))
            .getJSONArray("results")

        assertEquals(listOf("fail", "after"), calls)
        assertEquals("error", results.getJSONObject(0).getString("status"))
        assertEquals("IllegalStateException", results.getJSONObject(0).getString("error_code"))
        assertEquals("no settings screen", results.getJSONObject(0).getString("error_message"))
        assertEquals("acknowledged", results.getJSONObject(1).getString("status"))
    }

    @Test
    fun extractedAndroidAdapterKeepsIntentsAndFacadeRouting() {
        val source = listOf(
            File("src/main/java/com/fleet/dpc/feature/commands/SettingsCommandHandler.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/commands/SettingsCommandHandler.kt"),
        ).first { it.isFile }.readText()
        val facade = listOf(
            File("src/main/java/com/fleet/dpc/feature/commands/CommandExecutor.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/commands/CommandExecutor.kt"),
        ).first { it.isFile }.readText()
        assertTrue(facade.contains("SettingsCommandHandler(AndroidSettingsNavigator(context) {"))
        assertTrue(facade.contains("EnrollmentWorker.hasAllFilesAccess()"))
        assertFalse(facade.contains("\"open_notification_access_settings\" ->"))
        assertFalse(facade.contains("\"open_all_files_access_settings\" ->"))
        assertTrue(source.contains("\"open_notification_access_settings\" to CommandHandler"))
        assertTrue(source.contains("\"open_all_files_access_settings\" to CommandHandler"))
        assertFalse(source.contains("EnrollmentWorker"))
        assertTrue(source.contains("allFilesAccess().also { granted ->"))
        assertTrue(source.contains("Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION"))
        assertTrue(source.contains("Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION"))
        assertTrue(source.contains("Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
        assertTrue(source.contains("Settings.ACTION_SETTINGS"))
        assertTrue(source.contains("catch (e: ActivityNotFoundException)"))
        assertTrue(source.contains("Intent.FLAG_ACTIVITY_NEW_TASK"))
    }
}
