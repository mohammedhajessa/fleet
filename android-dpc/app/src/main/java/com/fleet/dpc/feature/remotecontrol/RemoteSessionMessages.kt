package com.fleet.dpc.feature.remotecontrol

import org.json.JSONObject

/** Outbound control messages; transport, input admission and timing stay with the session manager. */
internal object RemoteSessionMessages {
    fun pong(t: Long): JSONObject = JSONObject().put("type", "pong").put("t", t)

    fun ack(seq: Int, accepted: Boolean, reason: String?): JSONObject = JSONObject().apply {
        put("type", "ack")
        put("seq", seq)
        put("accepted", accepted)
        if (reason != null) put("reason", reason)
    }

    fun state(state: String): JSONObject = JSONObject().put("type", "state").put("state", state)

    data class Metrics(
        val captureFrames: Long,
        val captureDropped: Long,
        val maxFrameMs: Long,
        val sumFrameMs: Long,
        val inputEvents: Long,
        val maxInputMs: Long,
        val sumInputMs: Long,
    )

    fun metrics(value: Metrics): JSONObject = JSONObject().apply {
        put("type", "metrics")
        put("capture_frames", value.captureFrames)
        put("capture_dropped", value.captureDropped)
        put("max_frame_ms", value.maxFrameMs)
        put("sum_frame_ms", value.sumFrameMs)
        put("input_events", value.inputEvents)
        put("max_input_ms", value.maxInputMs)
        put("sum_input_ms", value.sumInputMs)
    }

    fun error(code: String, message: String): JSONObject = JSONObject().apply {
        put("type", "error")
        put("code", code)
        put("message", message)
    }
}
