package com.fleet.dpc.feature.commands

import com.fleet.dpc.feature.notifications.NotificationDismissOutcome
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Production handler and dispatcher with only the live NotificationListenerService faked. */
class DismissNotificationCommandHandlerTest {
    private class Listener : NotificationDismissal {
        val calls = mutableListOf<String>()
        var result = NotificationDismissOutcome.CANCELLED
        var failure: Exception? = null
        override fun dismiss(key: String): NotificationDismissOutcome {
            calls += "dismiss:$key"
            failure?.let { throw it }
            return result
        }
        override fun logSuccess(eventId: String) { calls += "log:$eventId" }
    }

    private fun cmd(uuid: String, type: String = "dismiss_notification", payload: Any? = null) = JSONObject()
        .put("command_uuid", uuid).put("command_type", type)
        .apply { if (payload != null) put("payload", payload) }

    private fun execute(listener: Listener, commands: JSONArray, legacy: MutableList<String> = mutableListOf()) =
        CommandDispatcher(mapOf("dismiss_notification" to DismissNotificationCommandHandler(listener))) { type, _, uuid ->
            legacy += "$uuid:$type"
        }.execute(commands).getJSONArray("results")

    @Test
    fun duplicatePayloadsPreserveOrderedResultsAndOnlySuccessLogs() {
        val listener = Listener()
        val legacy = mutableListOf<String>()
        val results = execute(listener, JSONArray()
            .put("skip")
            .put(cmd("same", payload = JSONObject().put("notification_key", "n").put("event_id", "e")))
            .put(cmd("other", "not_a_notification_command"))
            .put(cmd("same", payload = "{\"notification_key\":\"n\",\"event_id\":\"e\"}"))
            .put(cmd("blank", payload = JSONObject.NULL)), legacy)
        assertEquals(listOf("dismiss:n", "log:e", "dismiss:n", "log:e", "dismiss:", "log:"), listener.calls)
        assertEquals(listOf("other:not_a_notification_command"), legacy)
        assertEquals(listOf("same", "other", "same", "blank"), (0 until results.length()).map {
            results.getJSONObject(it).getString("command_uuid")
        })
        for (i in 0 until results.length()) {
            assertEquals("acknowledged", results.getJSONObject(i).getString("status"))
            assertFalse(results.getJSONObject(i).has("error_code"))
        }
    }

    @Test
    fun inactiveAndNoAccessErrorsRetainExactWordingAndNeverLogSuccess() {
        val listener = Listener().apply { result = NotificationDismissOutcome.NOT_FOUND }
        val payload = JSONObject().put("notification_key", "n").put("event_id", "e")
        val inactive = execute(listener, JSONArray().put(cmd("missing", payload = payload)))
        assertEquals("error", inactive.getJSONObject(0).getString("status"))
        assertEquals("IllegalStateException", inactive.getJSONObject(0).getString("error_code"))
        assertEquals("that notification is no longer active on the device; it expired or was " +
            "dismissed there already (notification e)", inactive.getJSONObject(0).getString("error_message"))
        listener.result = NotificationDismissOutcome.ACCESS_NOT_GRANTED
        val denied = execute(listener, JSONArray().put(cmd("no-access")))
        assertEquals("notification access is not enabled on this device, so Fleet cannot " +
            "dismiss its notifications. Enable it in Android Settings, under Notification access " +
            "(notification )", denied.getJSONObject(0).getString("error_message"))
        assertEquals(listOf("dismiss:n", "dismiss:"), listener.calls)
    }

    @Test
    fun listenerExceptionPassesThroughDispatcherAndLaterEntryRuns() {
        val listener = Listener().apply { failure = SecurityException("listener denied") }
        val legacy = mutableListOf<String>()
        val result = execute(listener, JSONArray().put(cmd("fail", payload = JSONObject().put("notification_key", "n")))
            .put(cmd("next", "unsupported")), legacy)
        assertEquals("SecurityException", result.getJSONObject(0).getString("error_code"))
        assertEquals("listener denied", result.getJSONObject(0).getString("error_message"))
        assertEquals("acknowledged", result.getJSONObject(1).getString("status"))
        assertEquals(listOf("dismiss:n"), listener.calls)
        assertEquals(listOf("next:unsupported"), legacy)
    }

    @Test
    fun malformedSerializedPayloadAbortsBeforeHandler() {
        val listener = Listener()
        assertThrows(JSONException::class.java) {
            execute(listener, JSONArray().put(cmd("bad", payload = "{invalid"))
                .put(cmd("later", payload = JSONObject().put("notification_key", "n"))))
        }
        assertTrue(listener.calls.isEmpty())
    }
}
