package com.fleet.dpc.feature.heartbeat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class KioskHeartbeatReportingTest {
    @Test fun protocolAndCapabilitySurviveHeartbeatJsonRoundTrip() {
        val request = HeartbeatRequest.build("device", "not-a-real-secret", "1.0.102",
            { JSONObject() }, { JSONObject() }, { JSONObject() },
            { JSONObject().put("kiosk_management", true).put("kiosk_state", JSONObject()
                .put("protocol", 1).put("revision", "0").put("lock_task_state", 0)
                .put("owner", "none").put("phase", "idle").put("features", 16)
                .put("observed_at", 1793181696525L)) }, { JSONArray() })
        val caps = JSONObject(request.toString()).getJSONObject("capabilities")
        assertTrue(caps.getBoolean("kiosk_management"))
        val kiosk = caps.getJSONObject("kiosk_state")
        assertEquals(1, kiosk.getInt("protocol")); assertEquals(0, kiosk.getInt("lock_task_state"))
        assertEquals(16, kiosk.getInt("features")); assertEquals(1793181696525L, kiosk.getLong("observed_at"))
    }
}
