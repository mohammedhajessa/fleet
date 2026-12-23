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
        val effectiveTier: String? = null,
        val networkState: String? = null,
        val queuedBytes: Long? = null,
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
        value.effectiveTier?.let { put("effective_tier", it) }
        value.networkState?.let { put("network_state", it) }
        value.queuedBytes?.let { put("queued_bytes", it) }
    }

    fun error(code: String, message: String): JSONObject = JSONObject().apply {
        put("type", "error")
        put("code", code)
        put("message", message)
    }
}
