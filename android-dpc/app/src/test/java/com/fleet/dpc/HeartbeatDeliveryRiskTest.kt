package com.fleet.dpc

import com.fleet.dpc.core.network.HttpError
import com.fleet.dpc.feature.commands.CommandDispatcher
import com.fleet.dpc.feature.heartbeat.Heartbeat
import com.fleet.dpc.feature.notifications.KEY_ACKED_NOTIFICATION_IDS
import com.fleet.dpc.feature.notifications.NotificationEvent
import com.fleet.dpc.feature.notifications.NotificationQueue
import com.fleet.dpc.feature.notifications.applyNotificationAcks
import com.fleet.dpc.feature.notifications.buildNotificationBatch
import java.net.SocketTimeoutException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Uses the real queue, dispatcher and reportResults seam; Android runOnce still needs device tests.
 * In runOnce notification acks occur before file execution, and before reportResults (source guard below).
 */
class HeartbeatDeliveryRiskTest {
    private fun event(id: String) = NotificationEvent(
        id, "key-$id", "example.test", "Example", "title", "body", 1L, false,
    )

    private fun command(id: String, type: String, payload: Any? = null) = JSONObject()
        .put("command_uuid", id).put("command_type", type)
        .apply { if (payload != null) put("payload", payload) }

    private fun report(
        commands: JSONArray?, files: JSONArray,
        execute: (JSONArray) -> JSONObject = CommandDispatcher { _, _, _ -> }::execute,
        post: (JSONObject) -> Unit,
        wipe: () -> Unit = { error("unexpected wipe") },
    ): Int = Heartbeat.reportResults(commands, files, "example-device", "example-secret", execute, post, wipe)

    @Test fun partialNotificationAckPrecedesFileAndCommandResultsEvenIfTheirPostFails() {
        val queue = NotificationQueue().apply { add(event("one")); add(event("two")) }
        val response = JSONObject().put(KEY_ACKED_NOTIFICATION_IDS, JSONArray().put("one"))
            .put("file_requests", JSONArray().put(JSONObject().put("request_uuid", "file-1")))
            .put("commands", JSONArray().put(command("cmd-1", "inventory")))
        val steps = mutableListOf<String>()
        val sent = buildNotificationBatch(queue)
        assertEquals(listOf("one", "two"), (0 until sent.length()).map {
            sent.getJSONObject(it).getString("event_id")
        })
        assertEquals(1, applyNotificationAcks(queue, response))
        steps.add("ack")
        val files = JSONArray().put(JSONObject().put("request_uuid", "file-1")
            .put("ok", true).put("response", JSONObject().put("roots", JSONArray())))
        steps.add("file") // file work is already complete when reportResults is called
        assertEquals(listOf("two"), queue.peek(10).map { it.eventId })
        assertThrows(SocketTimeoutException::class.java) {
            report(response.getJSONArray("commands"), files, post = {
                steps.add("post")
                assertEquals("file-1", it.getJSONArray("file_results").getJSONObject(0).getString("request_uuid"))
                assertEquals("cmd-1", it.getJSONArray("results").getJSONObject(0).getString("command_uuid"))
                throw SocketTimeoutException("test result POST timeout")
            })
        }
        assertEquals(listOf("ack", "file", "post"), steps)
        assertEquals(listOf("two"), queue.peek(10).map { it.eventId })
        assertEquals("two", buildNotificationBatch(queue).getJSONObject(0).getString("event_id"))
        // The notification ack is independent of results POST; the file/command answer was NOT retained.
    }

    @Test fun filePostFailureThenLaterNotificationAckCanReexecuteTheSameFileRequest() {
        val queue = NotificationQueue().apply { add(event("delayed")) }
        val file = JSONArray().put(JSONObject().put("request_uuid", "same-file")
            .put("ok", false).put("error_message", "unavailable"))
        var executions = 0
        val sent = mutableListOf<JSONObject>()
        assertEquals(0, applyNotificationAcks(queue, JSONObject()))
        executions++ // fake completed file operation, before first result POST
        assertThrows(HttpError::class.java) {
            report(null, file, post = { sent.add(it); throw HttpError(500, "try again") })
        }
        assertEquals(1, queue.size())
        assertEquals(1, applyNotificationAcks(queue, JSONObject()
            .put(KEY_ACKED_NOTIFICATION_IDS, JSONArray().put("delayed"))))
        executions++ // server may resend pending request UUID; DPC has no file-result ledger
        assertEquals(1, report(null, file, post = sent::add))
        assertEquals(2, executions)
        assertEquals(2, sent.size)
        assertEquals("same-file", sent[1].getJSONArray("file_results").getJSONObject(0).getString("request_uuid"))
        assertFalse(sent[1].has("results"))
        assertEquals(0, queue.size())
    }

    @Test fun malformedCommandAfterFileCompletionAbortsCombinedPostAndDoesNotRetainAnswer() {
        val queue = NotificationQueue().apply { add(event("already-stored")) }
        assertEquals(1, applyNotificationAcks(queue, JSONObject()
            .put(KEY_ACKED_NOTIFICATION_IDS, JSONArray().put("already-stored"))))
        val calls = mutableListOf<String>()
        val dispatcher = CommandDispatcher { _, _, uuid -> calls.add(uuid) }
        val file = JSONArray().put(JSONObject().put("request_uuid", "file-complete")
            .put("ok", true).put("response", JSONObject().put("entries", JSONArray())))
        val commands = JSONArray().put(command("before", "legacy"))
            .put(command("bad", "inventory", "{invalid"))
            .put(command("after", "legacy"))
        var posts = 0
        assertThrows(JSONException::class.java) {
            report(commands, file, dispatcher::execute, { posts++ })
        }
        assertEquals(listOf("before"), calls)
        assertEquals(0, posts)
        assertEquals(0, queue.size())
        // No durable result queue exists; an operator must not infer this result was delivered.
    }

    @Test fun emptyAndPartiallyMalformedDispatcherEnvelopesStillTriggerTheLegacyPostShape() {
        val posts = mutableListOf<JSONObject>()
        val command = JSONArray().put(command("c", "inventory"))
        assertEquals(1, report(command, JSONArray(), execute = { JSONObject() }, post = posts::add))
        assertFalse("a missing results field stays absent, not a fabricated ack", posts[0].has("results"))
        val files = JSONArray().put(JSONObject().put("request_uuid", "f").put("ok", true))
        assertEquals(2, report(command, files, execute = {
            JSONObject().put("results", "not an array")
        }, post = posts::add))
        assertFalse(posts[1].has("results"))
        assertEquals(1, posts[1].getJSONArray("file_results").length())
        assertEquals(0, report(null, JSONArray(), post = posts::add))
        assertEquals(2, posts.size)
    }

    @Test fun interruptDuringSubmissionPropagatesWithoutSchedulingWipeOrRetry() {
        val calls = mutableListOf<String>()
        val command = JSONArray().put(command("wipe-1", "wipe"))
        val acknowledged: (JSONArray) -> JSONObject = {
            calls.add("execute")
            JSONObject().put("results", JSONArray().put(JSONObject()
                .put("command_uuid", "wipe-1").put("status", "acknowledged")))
        }
        assertThrows(InterruptedException::class.java) {
            report(command, JSONArray(), acknowledged, post = {
                calls.add("post")
                throw InterruptedException("test interruption")
            }, wipe = { calls.add("wipe") })
        }
        assertEquals(listOf("execute", "post"), calls)
        assertTrue(calls.none { it == "wipe" })
        // This is a thrown InterruptedException, not a real service cancellation test.
    }

    @Test fun resultEndpointHttpStatusesAreNotInterpretedAsExplicitUnenrollmentByTheReportSequence() {
        val commands = JSONArray().put(command("same", "inventory"))
        for (code in listOf(401, 403, 404, 429, 500)) {
            var attempts = 0
            val failure = assertThrows(HttpError::class.java) {
                report(commands, JSONArray(), post = {
                    attempts++
                    throw HttpError(code, "simulated response")
                })
            }
            assertEquals(code, failure.code)
            assertEquals(1, attempts)
        }
        // The runOnce catch (tested by a source guard) records a bounded diagnostic and
        // keeps enrollment for every status regardless of /heartbeat or /results origin.
        // This test does not call runOnce or mutate any enrollment state.
    }
}
