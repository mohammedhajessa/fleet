package com.fleet.dpc.feature.notifications

import com.fleet.dpc.feature.notifications.KEY_ACKED_NOTIFICATION_IDS
import com.fleet.dpc.feature.notifications.NotificationEvent
import com.fleet.dpc.feature.notifications.NotificationQueue
import com.fleet.dpc.feature.notifications.applyNotificationAcks
import com.fleet.dpc.feature.notifications.buildNotificationBatch
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The heartbeat ack contract, tested without a device.
 *
 * This is the seam where a notification is either safely handed over or silently
 * lost, so the cases below are the ones that would lose data if they regressed:
 * a lost response, a partial acknowledgement, and a server that names nothing.
 */
class NotificationAckTest {

    private fun event(id: String, key: String = "key-$id") =
        NotificationEvent(id, key, "com.whatsapp", "WhatsApp", "Ahmed", "Hello", 1759500000000L, false)

    private fun response(vararg ackedIds: String) = JSONObject().apply {
        put(KEY_ACKED_NOTIFICATION_IDS, org.json.JSONArray(ackedIds.toList()))
    }

    @Test
    fun aFullAcknowledgementEmptiesTheQueue() {
        val queue = NotificationQueue()
        repeat(3) { i -> queue.add(event("evt-$i")) }

        val removed = applyNotificationAcks(queue, response("evt-0", "evt-1", "evt-2"))

        assertEquals(3, removed)
        assertEquals(0, queue.size())
    }

    // A lost response means the server stored the batch but the device never
    // learned it. The device resends, the server deduplicates on event_id, and
    // nothing is lost. This is the case the whole event-id design exists for.
    @Test
    fun aLostResponseResendsRatherThanLosingTheNotifications() {
        val queue = NotificationQueue()
        queue.add(event("evt-1"))

        // First heartbeat: the response never arrives, so nothing is acknowledged.
        val lost = applyNotificationAcks(queue, JSONObject())
        assertEquals(0, lost)
        assertEquals("an unacknowledged notification must stay queued", 1, queue.size())

        // The device resends the same event, and the server acknowledges it this time.
        val resent = buildNotificationBatch(queue)
        assertEquals("the resend must carry the same event id", "evt-1", NotificationEvent.fromJsonArray(resent).single().eventId)

        assertEquals(1, applyNotificationAcks(queue, response("evt-1")))
        assertEquals(0, queue.size())
    }

    // A partial acknowledgement must remove exactly what was acknowledged.
    @Test
    fun aPartialAcknowledgementRemovesOnlyWhatWasAcknowledged() {
        val queue = NotificationQueue()
        repeat(4) { i -> queue.add(event("evt-$i")) }

        val removed = applyNotificationAcks(queue, response("evt-0", "evt-2"))

        assertEquals(2, removed)
        assertEquals(listOf("evt-1", "evt-3"), queue.peek(10).map { it.eventId })
    }

    // A server that acknowledges nothing -- an old build, or one that skipped the
    // batch -- must not empty the queue.
    @Test
    fun anAbsentAcknowledgementRemovesNothing() {
        val queue = NotificationQueue()
        queue.add(event("evt-1"))

        assertEquals(0, applyNotificationAcks(queue, JSONObject()))
        assertEquals("a response with no acknowledgement must not empty the queue", 1, queue.size())
    }

    @Test
    fun anEmptyAcknowledgementRemovesNothing() {
        val queue = NotificationQueue()
        queue.add(event("evt-1"))

        assertEquals(0, applyNotificationAcks(queue, response()))
        assertEquals(1, queue.size())
    }

    @Test
    fun blankAcknowledgementIdsAreIgnored() {
        val queue = NotificationQueue()
        queue.add(event("evt-1"))

        val removed = applyNotificationAcks(queue, response("", "   "))

        assertEquals(0, removed)
        assertEquals("a blank id must not match an event and drop it", 1, queue.size())
    }

    // Acknowledging an id the device never sent is harmless, and must not be
    // treated as a reason to distrust the rest of the list.
    @Test
    fun unknownAcknowledgementIdsAreHarmless() {
        val queue = NotificationQueue()
        queue.add(event("evt-1"))

        val removed = applyNotificationAcks(queue, response("evt-unknown", "evt-1"))

        assertEquals(1, removed)
        assertEquals(0, queue.size())
    }

    // Peeking must not consume: the queue is only trimmed by an acknowledgement.
    @Test
    fun buildingABatchDoesNotConsumeTheQueue() {
        val queue = NotificationQueue()
        repeat(3) { i -> queue.add(event("evt-$i")) }

        repeat(3) { buildNotificationBatch(queue) }

        assertEquals("building a batch must not consume the queue", 3, queue.size())
    }

    @Test
    fun aBatchRespectsTheLimit() {
        val queue = NotificationQueue()
        repeat(10) { i -> queue.add(event("evt-$i")) }

        // The limit is a ceiling, not a target: with only 10 events queued the
        // batch is all 10. The ceiling itself is exercised by the queue-capacity
        // test, which queues more than BATCH_LIMIT.
        assertEquals(10, buildNotificationBatch(queue).length())
        assertEquals(2, buildNotificationBatch(queue, limit = 2).length())
        assertEquals("the un-sent remainder must still be queued", 10, queue.size())
    }

    @Test
    fun anEmptyQueueProducesAnEmptyBatch() {
        assertEquals(0, buildNotificationBatch(NotificationQueue()).length())
    }

    // The field name is the contract with the server. A mismatch would silently
    // stop all acknowledgement and resend every notification forever, so it is
    // pinned here rather than left to a passing integration test.
    @Test
    fun theAcknowledgementFieldNameMatchesTheServer() {
        assertEquals("acknowledged_notification_event_ids", KEY_ACKED_NOTIFICATION_IDS)
        assertTrue(
            "the heartbeat response must name the field this device reads",
            response("evt-1").has(KEY_ACKED_NOTIFICATION_IDS),
        )
    }
}
