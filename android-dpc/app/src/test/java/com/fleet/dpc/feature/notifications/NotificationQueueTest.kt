package com.fleet.dpc.feature.notifications

import com.fleet.dpc.feature.notifications.NotificationEvent
import com.fleet.dpc.feature.notifications.NotificationQueue
import com.fleet.dpc.feature.notifications.buildNotificationBatch
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The queue and the wire format are pure, so they are tested here rather than on
 * a device. The listener that fills the queue is the part that cannot be, and that
 * is called out in the class documentation.
 */
class NotificationQueueTest {

    private fun event(
        eventId: String,
        key: String = "key-$eventId",
        pkg: String = "com.whatsapp",
        app: String = "WhatsApp",
        title: String = "Ahmed",
        body: String = "Hello",
        postedAt: Long = 1759500000000L,
        ongoing: Boolean = false,
    ) = NotificationEvent(eventId, key, pkg, app, title, body, postedAt, ongoing)

    // The whole privacy story is "only these eight fields leave the device". If a
    // field is added to the model without thought, this fails rather than shipping
    // content to the server.
    @Test
    fun serializedNotificationCarriesExactlyTheAllowedFields() {
        val json = event("evt-1").toJson()

        val expected = setOf(
            "event_id", "key", "package_name", "app_name",
            "title", "body", "ongoing", "posted_at",
        )
        val actual = json.keys().asSequence().toSet()

        assertEquals(
            "the serialized notification must carry exactly the agreed fields; got " +
                (actual - expected).toString() + " extra and " + (expected - actual).toString() + " missing",
            expected,
            actual,
        )
    }

    @Test
    fun serializedNotificationSurvivesARoundTrip() {
        val original = event("evt-1", title = "Ünïcode ✓ title", body = "line one\nline two", ongoing = true)
        val restored = NotificationEvent.fromJson(JSONObject(original.toJson().toString()))

        assertEquals(original, restored)
    }

    @Test
    fun batchRoundTrips() {
        val batch = listOf(event("evt-1"), event("evt-2"), event("evt-3"))

        val array = NotificationEvent.toJsonArray(batch)
        val restored = NotificationEvent.fromJsonArray(array)

        assertEquals(3, array.length())
        assertEquals(batch, restored)
    }

    @Test
    fun anAbsentArrayIsAnEmptyBatchNotAFailure() {
        assertEquals(emptyList<NotificationEvent>(), NotificationEvent.fromJsonArray(null))
    }

    // The queue is bounded, and drops the oldest. A device that is offline for a
    // while must not fill the app's memory with notifications.
    @Test
    fun queueDropsTheOldestWhenFull() {
        val queue = NotificationQueue(capacity = 3)
        repeat(4) { i -> queue.add(event("evt-$i")) }

        assertEquals(3, queue.size())
        val ids = queue.peek(10).map { it.eventId }
        assertEquals("the oldest must be the one dropped", "evt-1", ids.first())
        assertEquals(listOf("evt-1", "evt-2", "evt-3"), ids)
    }

    @Test
    fun peekReturnsOldestFirstAndRespectsTheLimit() {
        val queue = NotificationQueue()
        repeat(5) { i -> queue.add(event("evt-$i")) }

        val batch = queue.peek(2)
        assertEquals(2, batch.size)
        assertEquals(listOf("evt-0", "evt-1"), batch.map { it.eventId })
        assertEquals("peeking must not consume the queue", 5, queue.size())
    }

    @Test
    fun peekOfZeroOrLessReturnsNothing() {
        val queue = NotificationQueue()
        queue.add(event("evt-1"))

        assertTrue(queue.peek(0).isEmpty())
        assertTrue(queue.peek(-5).isEmpty())
    }

    // Acknowledgement is the only thing that removes an event. Anything the
    // server did not say it holds stays, because the server does not have it.
    @Test
    fun acknowledgeRemovesOnlyTheAcknowledged() {
        val queue = NotificationQueue()
        queue.add(event("evt-1"))
        queue.add(event("evt-2"))
        queue.add(event("evt-3"))

        val removed = queue.acknowledge(listOf("evt-1", "evt-3"))

        assertEquals(2, removed)
        assertEquals(listOf("evt-2"), queue.peek(10).map { it.eventId })
    }

    @Test
    fun acknowledgeOfUnknownIdsRemovesNothing() {
        val queue = NotificationQueue()
        queue.add(event("evt-1"))

        val removed = queue.acknowledge(listOf("evt-nope", "evt-also-nope"))

        assertEquals(0, removed)
        assertEquals("an unknown acknowledgement must not empty the queue", 1, queue.size())
    }

    @Test
    fun acknowledgeOfNothingIsANoOp() {
        val queue = NotificationQueue()
        queue.add(event("evt-1"))

        assertEquals(0, queue.acknowledge(emptyList()))
        assertEquals(1, queue.size())
    }

    // A notification that updates re-posts under the same key. One notification
    // must not become a stream of near-identical rows, and the replacement must
    // keep the original id and timestamp so an update is not mistaken for a new
    // notification arriving later.
    @Test
    fun anUpdatedNotificationReplacesRatherThanDuplicates() {
        val queue = NotificationQueue()
        queue.add(event("evt-1", key = "shared-key", title = "Downloading", postedAt = 1000L))
        queue.add(event("evt-2", key = "other-key", title = "Something else", postedAt = 2000L))
        queue.add(event("evt-3", key = "shared-key", title = "Download complete", postedAt = 3000L))

        assertEquals("the same key must not produce two events", 2, queue.size())

        // The replacement happens in place, so the updated event keeps its original
        // position at the head rather than moving to the end.
        assertEquals(listOf("evt-1", "evt-2"), queue.peek(10).map { it.eventId })

        val updated = queue.peek(10).first { it.key == "shared-key" }
        assertEquals("Download complete", updated.title)
        assertEquals("the original id must survive an update", "evt-1", updated.eventId)
        assertEquals("the original timestamp must survive an update", 1000L, updated.postedAtMillis)
    }

    // A notification that is dismissed and later posts again is genuinely new, and
    // the acknowledged event has already left the queue, so it is not collapsed
    // into the old one.
    @Test
    fun aRePostedNotificationAfterAcknowledgementIsANewEvent() {
        val queue = NotificationQueue()
        queue.add(event("evt-1", key = "shared-key", postedAt = 1000L))
        queue.acknowledge(listOf("evt-1"))

        queue.add(event("evt-2", key = "shared-key", postedAt = 5000L))

        assertEquals(1, queue.size())
        val stored = queue.peek(1).single()
        assertEquals("evt-2", stored.eventId)
        assertEquals(5000L, stored.postedAtMillis)
        assertNotEquals("evt-1", stored.eventId)
    }

    @Test
    fun clearEmptiesTheQueue() {
        val queue = NotificationQueue()
        repeat(3) { i -> queue.add(event("evt-$i")) }

        queue.clear()

        assertEquals(0, queue.size())
        assertTrue(queue.peek(10).isEmpty())
    }

    // The batch limit is what keeps a heartbeat body bounded, so it has to be
    // enforced against a queue larger than the limit -- and the remainder must
    // survive for the next heartbeat rather than being dropped.
    @Test
    fun batchLimitIsSmallerThanTheQueue() {
        assertTrue(
            "a heartbeat must never send the whole queue",
            NotificationQueue.BATCH_LIMIT < NotificationQueue.DEFAULT_CAPACITY,
        )

        val queue = NotificationQueue()
        val queued = NotificationQueue.BATCH_LIMIT + 20
        repeat(queued) { i -> queue.add(event("evt-$i")) }

        assertEquals(NotificationQueue.BATCH_LIMIT, buildNotificationBatch(queue).length())
        assertEquals(
            "the un-sent remainder must still be queued",
            queued,
            queue.size(),
        )
    }
}
