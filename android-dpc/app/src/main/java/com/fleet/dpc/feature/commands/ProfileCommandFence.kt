package com.fleet.dpc.feature.commands

import org.json.JSONObject

/** Order the existing merged-profile commands, including kiosk removal tombstones. */
internal object ProfileCommandFence {
    fun accept(generation: Long, checksum: String, saved: JSONObject): JSONObject {
        val last = saved.optLong("generation", 0)
        require(generation >= last && (generation != last || last == 0L || checksum == saved.optString("checksum"))) {
            "stale/conflicting profile command generation; wait for current policy reconciliation"
        }
        return JSONObject().put("generation", generation).put("checksum", checksum)
    }
}
