package com.fleet.dpc.feature.notifications

import org.json.JSONArray
import org.json.JSONObject

/**
 * One notification as the device reports it to Fleet.
 *
 * The field set is fixed and deliberately small. A notification listener can reach
 * the full extras bundle, the `Notification` object and its `PendingIntent`; none
 * of these is recorded. The bundle carries large blobs, embedded images and
 * arbitrary app-specific keys, so reading it would turn monitoring into a bulk
 * content store for whatever the device displays. Only the title and body are
 * kept, because they are what an administrator reads.
 *
 * This class holds no Android types, so the queue and the wire format can be
 * tested without a device.
 */
data class NotificationEvent(
    /**
     * Generated when the notification is first captured and reused for every retry
     * of it.
     *
     * Re-delivery is therefore idempotent: Fleet acknowledges the ids it holds and
     * the device drops them from its queue, whereas a fresh id per attempt would
     * create a new row whenever a response was lost.
     */
    val eventId: String,
    /** The Android notification key, as accepted by `cancelNotification`. */
    val key: String,
    val packageName: String,
    /**
     * Human-readable app label, resolved at post time so a later rename or
     * uninstall cannot rewrite what history says the app was called.
     */
    val appName: String,
    val title: String,
    val body: String,
    /** When the notification appeared on this device, in epoch milliseconds. */
    val postedAtMillis: Long,
    /** Ongoing, such as an active call. The closest proxy for "still active". */
    val ongoing: Boolean,
) {
    /** Serializes this event to the heartbeat wire format. */
    fun toJson(): JSONObject = JSONObject().apply {
        put("event_id", eventId)
        put("key", key)
        put("package_name", packageName)
        put("app_name", appName)
        put("title", title)
        put("body", body)
        put("ongoing", ongoing)
        put("posted_at", postedAtMillis)
    }

    companion object {
        /** Parses an event from the heartbeat wire format. */
        fun fromJson(json: JSONObject): NotificationEvent = NotificationEvent(
            eventId = json.optString("event_id"),
            key = json.optString("key"),
            packageName = json.optString("package_name"),
            appName = json.optString("app_name"),
            title = json.optString("title"),
            body = json.optString("body"),
            postedAtMillis = json.optLong("posted_at"),
            ongoing = json.optBoolean("ongoing"),
        )

        /** Serializes [events] as a JSON array. */
        fun toJsonArray(events: List<NotificationEvent>): JSONArray =
            JSONArray().also { array -> events.forEach { array.put(it.toJson()) } }

        /** Parses events from a JSON array, skipping entries that are not objects. */
        fun fromJsonArray(array: JSONArray?): List<NotificationEvent> {
            if (array == null) return emptyList()
            val out = ArrayList<NotificationEvent>(array.length())
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let { out.add(fromJson(it)) }
            }
            return out
        }
    }
}

/**
 * Pending notification queue for this device.
 *
 * The queue is in memory only and bounded by design: it is a transport buffer, not
 * storage, so notification content is never written to disk, where it would
 * outlive the process on a device that holds private content. The trade-off is
 * that undelivered notifications are lost when the DPC process dies or the device
 * reboots, which is acceptable in exchange for not persisting message bodies.
 *
 * Access is synchronized because notification callbacks arrive on the main thread
 * while the heartbeat drains the queue on a worker thread.
 */
class NotificationQueue(private val capacity: Int = DEFAULT_CAPACITY) {

    private val events = ArrayDeque<NotificationEvent>(capacity)

    /**
     * Adds an event, evicting the oldest entry when the queue is full.
     *
     * An event whose Android key is already queued replaces the existing entry
     * rather than being added alongside it. A notification that updates (a download
     * progressing, a chat message gaining a reaction) re-posts under the same key,
     * and one notification should not become a stream of near-identical rows. The
     * replacement keeps the original event id and timestamp, so an update is not
     * mistaken for a later notification.
     */
    @Synchronized
    fun add(event: NotificationEvent) {
        val existing = events.indexOfFirst { it.key == event.key }
        if (existing >= 0) {
            events[existing] = event.copy(
                eventId = events[existing].eventId,
                postedAtMillis = events[existing].postedAtMillis,
            )
            return
        }

        if (events.size >= capacity) {
            events.removeFirst()
        }
        events.addLast(event)
    }

    /** The oldest-first events to send next, at most [limit] of them. */
    @Synchronized
    fun peek(limit: Int): List<NotificationEvent> {
        if (limit <= 0) return emptyList()
        return events.take(limit)
    }

    /**
     * Removes acknowledged events and returns how many were removed.
     *
     * Only ids that Fleet reported as held are removed. Any other event stays
     * queued for the next attempt, because a notification the server did not accept
     * is one the server does not have.
     */
    @Synchronized
    fun acknowledge(acknowledgedIds: Collection<String>): Int {
        if (acknowledgedIds.isEmpty()) return 0
        val ids = acknowledgedIds.toSet()
        val before = events.size
        val iterator = events.iterator()
        while (iterator.hasNext()) {
            if (ids.contains(iterator.next().eventId)) iterator.remove()
        }
        return before - events.size
    }

    /** Number of queued events. */
    @Synchronized
    fun size(): Int = events.size

    /** Removes every queued event. */
    @Synchronized
    fun clear() = events.clear()

    companion object {
        /** Maximum number of events retained in the queue. */
        const val DEFAULT_CAPACITY = 200

        /** Maximum number of events sent per heartbeat; bounds the request body. */
        const val BATCH_LIMIT = 50
    }
}

/**
 * The notifications to include in one heartbeat request.
 *
 * Bounded by [limit] so a device that has been offline for a while cannot send an
 * unbounded body. Peeking does not consume the queue: events are removed only once
 * the server reports that it holds them.
 */
fun buildNotificationBatch(
    queue: NotificationQueue,
    limit: Int = NotificationQueue.BATCH_LIMIT,
): JSONArray = NotificationEvent.toJsonArray(queue.peek(limit))

/**
 * Drops the events Fleet acknowledged from the pending queue.
 *
 * Only ids returned by the server are removed. Everything else stays queued,
 * because a notification the server did not acknowledge is one the server does not
 * have, and removing it would lose it permanently.
 *
 * Removing an event from this queue is a transport detail, not a deletion from
 * Fleet's history, which is kept until an administrator removes it.
 */
fun applyNotificationAcks(queue: NotificationQueue, response: JSONObject): Int {
    val acknowledged = response.optJSONArray(KEY_ACKED_NOTIFICATION_IDS) ?: return 0
    val ids = mutableListOf<String>()
    for (i in 0 until acknowledged.length()) {
        acknowledged.optString(i)?.takeIf { it.isNotBlank() }?.let { ids.add(it) }
    }
    if (ids.isEmpty()) return 0
    return queue.acknowledge(ids)
}

/** The heartbeat response field naming the events the server now holds. */
const val KEY_ACKED_NOTIFICATION_IDS = "acknowledged_notification_event_ids"
