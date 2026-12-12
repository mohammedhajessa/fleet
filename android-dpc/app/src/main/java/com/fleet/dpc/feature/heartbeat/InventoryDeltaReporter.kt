package com.fleet.dpc.feature.heartbeat

import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** In-memory, acknowledged whole-section deltas. Never caches command/policy/live capability data. */
internal class InventoryDeltaReporter(
    private val fullIntervalMs: Long = 900_000L,
    private val initialPhase: Double = 1.0,
) {
    private var identity: String? = null
    private var signatures = emptyMap<String, String>()
    private var wakeSignatures = emptyMap<String, String>()
    private var baselines = emptyMap<String, String>()
    private var fullAt: Long? = null
    private var nextFullAt: Long? = null
    private var forceFull = true
    private var resync = false
    private var generation = 0L

    data class Prepared(
        val body: JSONObject,
        internal val identity: String,
        internal val generation: Long,
        internal val signatures: Map<String, String>,
        internal val wakeSignatures: Map<String, String>,
        internal val full: Boolean,
    )

    @Synchronized fun prepare(scope: String, complete: JSONObject, nowMs: Long): Prepared {
        if (identity != scope) {
            identity = scope
            signatures = emptyMap()
            wakeSignatures = emptyMap()
            baselines = emptyMap()
            fullAt = null
            nextFullAt = null
            forceFull = true
            resync = false
            generation++
        }
        val snapshot = SECTIONS.associateWith { digest(canonical(complete.getJSONObject(it))) }
        val wakeSnapshot = snapshot + ("os_info" to wakeOSDigest(complete.getJSONObject("os_info")))
        val full = forceFull || fullAt == null || nowMs < fullAt!! || nowMs >= (nextFullAt ?: 0L)
        // Shallow-copy the envelope only; collectors have already finished and
        // their section objects are not mutated by this reporter.
        val body = JSONObject().apply { complete.keys().forEach { put(it, complete.get(it)) } }
        val omitted = JSONObject()
        if (!full) for (section in SECTIONS) {
            val baseline = baselines[section]
            if (baseline != null && snapshot[section] == signatures[section]) {
                body.remove(section)
                omitted.put(section, baseline)
            }
        }
        body.put("inventory_reporting_version", 1)
        if (omitted.length() > 0) body.put("inventory_baseline", omitted)
        return Prepared(body, scope, generation, snapshot, wakeSnapshot, SECTIONS.all { body.has(it) })
    }

    /** Call only after a successful HTTP response; failed/lost responses never advance the baseline. */
    @Synchronized fun acknowledge(prepared: Prepared, response: JSONObject, nowMs: Long) {
        if (prepared.identity != identity || prepared.generation != generation) return
        val reporting = response.optJSONObject("inventory_reporting")
        val accepted = reporting?.optJSONObject("baselines")
        val valid = reporting?.optInt("version") == 1 && accepted != null && SECTIONS.all {
            accepted.optString(it).matches(Regex("[0-9a-f]{64}"))
        }
        if (!valid || reporting?.optBoolean("request_full") == true) {
            signatures = emptyMap()
            wakeSignatures = emptyMap()
            baselines = emptyMap()
            fullAt = null
            nextFullAt = null
            forceFull = true
            // Only explicit new-server resync asks for another immediate cycle.
            // Legacy servers get full reports at the normal, unchanged cadence.
            resync = valid && reporting?.optBoolean("request_full") == true
            generation++
            return
        }
        signatures = prepared.signatures
        wakeSignatures = prepared.wakeSignatures
        baselines = SECTIONS.associateWith { accepted!!.getString(it) }
        if (prepared.full) {
            val first = fullAt == null
            fullAt = nowMs
            if (first || nowMs >= (nextFullAt ?: 0L)) {
                nextFullAt = nowMs + if (first) (fullIntervalMs * initialPhase.coerceIn(0.0, 1.0)).toLong() else fullIntervalMs
            }
        }
        forceFull = false
        resync = false
    }

    @Synchronized fun forceNextFull() { forceFull = true; generation++ }
    @Synchronized fun needsResync(): Boolean = resync
    /** Urgent trigger only. Wire deltas still compare the complete, unfiltered sections. */
    @Synchronized fun hasChanges(complete: JSONObject): Boolean = wakeSignatures.isNotEmpty() &&
        SECTIONS.any {
            val section = complete.getJSONObject(it)
            val current = if (it == "os_info") wakeOSDigest(section) else digest(canonical(section))
            current != wakeSignatures[it]
        }

    companion object {
        val SECTIONS = listOf("hardware_info", "os_info", "app_inventory")
        private val ROUTINE_OS_FIELDS = setOf("battery", "battery_level", "remaining_storage")
        private val ROUTINE_NETWORK_FIELDS = setOf("wifi_rssi", "wifi_link_speed", "wifi_frequency")
        fun identity(server: String, device: String, secret: String): String = digest("$server\u0000$device\u0000$secret")

        // Sensor/free-space fluctuations must not wake the network every local
        // five-second sample. Keep unknown fields urgent by default; retain
        // Wi-Fi enabled/connected, SSID/IP, security, OS and app state changes.
        // This projection is used ONLY for wake decisions, never request bodies
        // or acknowledged server digests. Do not mutate collector snapshots.
        private fun wakeOSDigest(os: JSONObject): String {
            val projected = JSONObject()
            os.keys().forEach { key ->
                if (key !in ROUTINE_OS_FIELDS) {
                    val value = os.get(key)
                    projected.put(key, if (key == "network" && value is JSONObject) {
                        JSONObject().apply {
                            value.keys().forEach { field ->
                                if (field !in ROUTINE_NETWORK_FIELDS) put(field, value.get(field))
                            }
                        }
                    } else value)
                }
            }
            return digest(canonical(projected))
        }

        private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

        private fun canonical(value: Any?): String = when (value) {
            null, JSONObject.NULL -> "null"
            is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") {
                JSONObject.quote(it) + ":" + canonical(value.get(it))
            }
            is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
            is String -> JSONObject.quote(value)
            else -> value.toString()
        }
    }
}
