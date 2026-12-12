package com.fleet.dpc.feature.configuration

import java.security.MessageDigest
import org.json.JSONObject

/** Pure, monotonic evaluator. Neither wall time nor the device's time zone is an input. */
internal class ProfileSchedulePlan(private val saved: JSONObject) {
    data class State(val checksum: String, val profileJson: String) {
        fun command(): JSONObject = JSONObject().put("checksum", checksum)
            .put("profile", if (profileJson.isEmpty()) JSONObject.NULL else JSONObject(profileJson))
    }

    private val plan = saved.getJSONObject("plan")
    val identity: String = saved.getString("identity")
    val revision: String = plan.getString("revision")
    val fallback: State = state(plan.getJSONObject("fallback"))
    private val anchor = saved.getLong("received_elapsed_ms")
    private val lower = saved.getLong("lower_ms")
    private val uncertainty = saved.getLong("uncertainty_ms")
    private val states = plan.getJSONArray("states")
    private val timeline: List<State>

    init {
        require(plan.getInt("protocol") == 1 && revision.matches(Regex("[a-f0-9]{64}"))) { "Invalid schedule protocol/revision" }
        require(states.length() in 1..256 && plan.toString().toByteArray().size <= 384 * 1024) { "Schedule plan exceeds limits" }
        require(plan.getLong("expires_ms") > plan.getLong("server_time_ms") &&
            plan.getLong("expires_ms") - plan.getLong("server_time_ms") <= 36L * 60 * 60 * 1000) { "Invalid schedule lifetime" }
        require(anchor >= 0 && uncertainty in 0..45_000) { "Invalid schedule time anchor" }
        var previous = plan.getLong("server_time_ms") - 1
        val parsed = mutableListOf<State>()
        for (i in 0 until states.length()) {
            val value = states.getJSONObject(i)
            val at = value.getLong("at_ms")
            require(at > previous && at < plan.getLong("expires_ms")) { "Unordered schedule transitions" }
            if (i == 0) require(at == plan.getLong("server_time_ms")) { "Missing initial schedule state" }
            parsed.add(state(value))
            previous = at
        }
        timeline = parsed
    }

    fun lowerAt(elapsed: Long): Long = lower + (elapsed - anchor).coerceAtLeast(0)
    fun upperAt(elapsed: Long): Long = lowerAt(elapsed) + uncertainty

    fun trusted(elapsed: Long, boot: Int, identity: String): Boolean =
        !saved.optBoolean("blocked") && identity == this.identity && boot >= 0 &&
            boot == saved.getInt("boot") && elapsed >= anchor && upperAt(elapsed) < plan.getLong("expires_ms")

    fun current(elapsed: Long, boot: Int, identity: String): State {
        if (!trusted(elapsed, boot, identity)) return fallback
        val first = at(lowerAt(elapsed))
        val last = at(upperAt(elapsed))
        // Close to a boundary, choose the administrator's explicit fallback rather
        // than guess which side of an uncertain network round trip is correct.
        return if (first == last) first else fallback
    }

    private fun at(utc: Long): State {
        var index = 0
        for (i in 1 until states.length()) {
            if (states.getJSONObject(i).getLong("at_ms") > utc) break
            index = i
        }
        return timeline[index]
    }

    fun json(): JSONObject = JSONObject(saved.toString())

    companion object {
        fun hash(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

        private fun state(raw: JSONObject): State {
            val policy = raw.getString("profile_json")
            require(policy.isEmpty() || JSONObject(policy).length() > 0) { "Invalid scheduled policy" }
            require(raw.getString("checksum") == hash(policy)) { "Scheduled policy checksum mismatch" }
            return State(raw.getString("checksum"), policy)
        }

        fun receive(plan: JSONObject, nonce: String, started: Long, received: Long, boot: Int,
            identity: String, previous: ProfileSchedulePlan?): ProfileSchedulePlan {
            require(plan.getString("nonce") == nonce && nonce.matches(Regex("[a-f0-9]{32}"))) { "Schedule response is not bound to this heartbeat" }
            require(received >= started && received - started <= 45_000) { "Untrusted schedule response timing" }
            val server = plan.getLong("server_time_ms")
            require(server in 946684800000L..7258118400000L) { "Invalid Fleet UTC time" }
            // A changed device clock cannot affect this anchor. Nor may a later
            // server response rewind our trusted time within the same enrollment/boot.
            val sameBoot = previous?.saved?.let { it.optInt("boot", -1) == boot && it.optString("identity") == identity } == true
            val floor = if (sameBoot) maxOf(server, previous!!.lowerAt(received)) else server
            val upper = if (sameBoot) maxOf(server + received - started, previous!!.upperAt(received)) else server + received - started
            return ProfileSchedulePlan(JSONObject().put("plan", plan).put("identity", identity).put("boot", boot)
                .put("received_elapsed_ms", received).put("lower_ms", floor).put("uncertainty_ms", upper - floor))
        }
    }
}
