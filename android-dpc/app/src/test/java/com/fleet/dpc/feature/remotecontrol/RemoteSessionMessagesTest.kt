package com.fleet.dpc.feature.remotecontrol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Direct tests of the existing device-to-gateway control message shapes. */
class RemoteSessionMessagesTest {
    private fun assertMessage(message: JSONObject, expected: Map<String, Any>) {
        assertEquals(expected.keys, message.keys().asSequence().toSet())
        expected.forEach { (key, value) -> assertEquals(value, message.get(key)) }
    }

    @Test fun pingAndStateRetainTheirFieldsAndTypes() {
        assertMessage(RemoteSessionMessages.pong(0), mapOf("type" to "pong", "t" to 0L))
        assertMessage(RemoteSessionMessages.pong(-9), mapOf("type" to "pong", "t" to -9L))
        assertMessage(RemoteSessionMessages.state("live"), mapOf("type" to "state", "state" to "live"))
    }

    @Test fun ackOnlyIncludesReasonWhenPresent() {
        val accepted = RemoteSessionMessages.ack(4, true, null)
        assertMessage(accepted, mapOf("type" to "ack", "seq" to 4, "accepted" to true))
        assertFalse(accepted.has("reason"))
        assertMessage(RemoteSessionMessages.ack(0, false, "stale_frame"),
            mapOf("type" to "ack", "seq" to 0, "accepted" to false, "reason" to "stale_frame"))
    }

    @Test fun metricsRetainAllSevenNumericFieldsInOrder() {
        val value = RemoteSessionMessages.Metrics(1, 2, 3, 4, 5, 6, 7)
        assertMessage(RemoteSessionMessages.metrics(value), mapOf("type" to "metrics",
            "capture_frames" to 1L, "capture_dropped" to 2L, "max_frame_ms" to 3L,
            "sum_frame_ms" to 4L, "input_events" to 5L, "max_input_ms" to 6L,
            "sum_input_ms" to 7L))
    }

    @Test fun errorPreservesItsCodeAndMessage() {
        assertMessage(RemoteSessionMessages.error("reconnect_failed", "max attempts reached"),
            mapOf("type" to "error", "code" to "reconnect_failed", "message" to "max attempts reached"))
    }
}
