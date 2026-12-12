package com.fleet.dpc.feature.commands

import com.fleet.dpc.feature.notifications.NotificationDismissOutcome
import java.io.File
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real dispatcher and legacy outcome mapping, with only the Android listener callback modeled. */
class DismissNotificationCharacterizationTest {
    private fun cmd(uuid: String, type: String = "dismiss_notification", payload: Any? = null) = JSONObject()
        .put("command_uuid", uuid).put("command_type", type)
        .apply { if (payload != null) put("payload", payload) }

    @Test
    fun duplicatesAndPayloadVariantsProduceOrderedOutcomesWithoutDeduplication() {
        val calls = mutableListOf<Pair<String, String>>()
        val dispatcher = CommandDispatcher { type, payload, _ ->
            assertEquals("dismiss_notification", type)
            val key = payload.optString("notification_key")
            val id = payload.optString("event_id")
            calls += key to id
            val failure = CommandExecutor.dismissalFailure(NotificationDismissOutcome.CANCELLED)
            if (failure != null) error("${failure.ifEmpty { "the dismissal did not happen" }} (notification $id)")
        }
        val results = dispatcher.execute(JSONArray()
            .put("skip")
            .put(cmd("same", payload = JSONObject().put("notification_key", "a").put("event_id", "1")))
            .put(cmd("same", payload = "{\"notification_key\":\"a\",\"event_id\":\"1\"}"))
            .put(cmd("blank", payload = " "))
            .put(cmd("null", payload = JSONObject.NULL))
            .put(cmd("numeric", payload = JSONObject().put("notification_key", 5).put("event_id", 12))))
            .getJSONArray("results")
        assertEquals(listOf("a" to "1", "a" to "1", "" to "", "" to "", "5" to "12"), calls)
        assertEquals(listOf("same", "same", "blank", "null", "numeric"), (0 until results.length()).map {
            results.getJSONObject(it).getString("command_uuid")
        })
        for (i in 0 until results.length()) {
            assertEquals("acknowledged", results.getJSONObject(i).getString("status"))
            assertFalse(results.getJSONObject(i).has("error_message"))
        }
    }

    @Test
    fun missingAndInactiveNotificationsKeepExactErrorEnvelopeAndNextEntryRuns() {
        val calls = mutableListOf<String>()
        val results = CommandDispatcher { type, payload, uuid ->
            calls += "$uuid:$type"
            if (type == "dismiss_notification") {
                val failure = CommandExecutor.dismissalFailure(
                    if (uuid == "no-access") NotificationDismissOutcome.ACCESS_NOT_GRANTED
                    else NotificationDismissOutcome.NOT_FOUND,
                )
                if (failure != null) error("${failure.ifEmpty { "the dismissal did not happen" }} " +
                    "(notification ${payload.optString("event_id")})")
            }
        }.execute(JSONArray()
            .put(cmd("no-access", payload = JSONObject().put("event_id", "e1")))
            .put(cmd("not-found"))
            .put(cmd("other", "not_a_notification_command")))
            .getJSONArray("results")
        assertEquals(listOf("no-access:dismiss_notification", "not-found:dismiss_notification",
            "other:not_a_notification_command"), calls)
        for (i in 0..1) {
            assertEquals("error", results.getJSONObject(i).getString("status"))
            assertEquals("IllegalStateException", results.getJSONObject(i).getString("error_code"))
            assertEquals("${CommandExecutor.dismissalFailure(if (i == 0) NotificationDismissOutcome.ACCESS_NOT_GRANTED
                else NotificationDismissOutcome.NOT_FOUND)} (notification ${if (i == 0) "e1" else ""})",
                results.getJSONObject(i).getString("error_message"))
        }
        assertEquals("acknowledged", results.getJSONObject(2).getString("status"))
    }

    @Test
    fun malformedSerializedPayloadAbortsBeforeCallbackOrLaterResults() {
        val calls = mutableListOf<String>()
        val dispatcher = CommandDispatcher { _, _, uuid -> calls += uuid }
        assertThrows(JSONException::class.java) {
            dispatcher.execute(JSONArray().put(cmd("before"))
                .put(cmd("bad", payload = "{invalid"))
                .put(cmd("later")))
        }
        assertEquals(listOf("before"), calls)
    }

    @Test
    fun extractedSourcePinsTheNotificationListenerAndLoggingBoundaries() {
        val source = listOf(File("src/main/java/com/fleet/dpc/feature/commands/CommandExecutor.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/commands/CommandExecutor.kt")).first { it.isFile }.readText()
        assertTrue(source.contains("\"dismiss_notification\" to DismissNotificationCommandHandler(AndroidNotificationDismissal(context))"))
        assertFalse(source.contains("\"dismiss_notification\" -> dismissNotification(context, payload)"))
        val handler = listOf(File("src/main/java/com/fleet/dpc/feature/commands/DismissNotificationCommandHandler.kt"),
            File("app/src/main/java/com/fleet/dpc/feature/commands/DismissNotificationCommandHandler.kt"))
            .first { it.isFile }.readText()
        val body = handler.substringAfter("override fun execute(payload: JSONObject, uuid: String) {")
            .substringBefore("companion object {")
        val markers = listOf("payload.optString(\"notification_key\")", "payload.optString(\"event_id\")",
            "dismissal.dismiss(key)", "dismissalFailure(outcome)", "if (failure != null)",
            "dismissal.logSuccess(eventId)")
        var prior = -1
        for (marker in markers) {
            val found = body.indexOf(marker)
            assertTrue("missing or reordered: $marker", found > prior)
            prior = found
        }
        assertTrue(body.contains("failure.ifEmpty { \"the dismissal did not happen\" }"))
        assertFalse(body.contains("checkOwner("))
        val adapter = handler.substringAfter("internal class AndroidNotificationDismissal")
        assertTrue(adapter.contains("NotificationMonitor.dismissNotification(key)"))
        assertTrue(adapter.contains("Log.w(\"CommandExecutor\", \"dismissNotification: cancelled notification $" +
            "eventId on $" + "context\")"))
        assertTrue(source.contains("DismissNotificationCommandHandler.dismissalFailure(outcome)"))
    }
}
