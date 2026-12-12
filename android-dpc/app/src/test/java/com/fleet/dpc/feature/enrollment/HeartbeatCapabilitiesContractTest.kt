package com.fleet.dpc.feature.enrollment

import com.fleet.dpc.feature.heartbeat.HeartbeatRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Fleet Server's DeviceHeartbeatRequest.Capabilities.PasscodeTokenSetAt is *int64. */
class HeartbeatCapabilitiesContractTest {
    private fun request(epochMillis: Long?): JSONObject = HeartbeatRequest.build(
        "test-device", "test-secret", "1.0.99",
        osInfo = { JSONObject().put("api_level", 34) },
        hardwareInfo = { JSONObject().put("manufacturer", "Test") },
        appInventory = { JSONObject().put("apps", JSONArray()) },
        capabilities = { JSONObject().put("passcode_token_set_at", passcodeTokenSetAtJsonValue(epochMillis)) },
        notifications = { JSONArray() },
    )

    @Test fun provisionedResetTokenIsAScalarEpochMillisNotAnObject() {
        val body = request(1759500000000L)
        val value = body.getJSONObject("capabilities").get("passcode_token_set_at")
        assertFalse(value is JSONObject)
        assertEquals(1759500000000L, (value as Number).toLong())
        assertEquals(0, body.getJSONArray("notifications").length())
    }

    @Test fun noResetTokenKeepsExplicitNullWithoutInventingAnAcknowledgement() {
        val body = request(null)
        assertEquals(JSONObject.NULL, body.getJSONObject("capabilities").get("passcode_token_set_at"))
        assertFalse(body.has("acknowledged_notification_event_ids"))
    }
}
