package com.fleet.dpc.feature.commands

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PolicyResultContractTest {
    @Test fun onlySuccessfullyVerifiedProfileClaimsReadback() {
        val ok = JSONObject().put("command_uuid", "a").put("command_type", "apply_profile")
        val bad = JSONObject().put("command_uuid", "b").put("command_type", "apply_profile")
        val other = JSONObject().put("command_uuid", "c").put("command_type", "lock")
        val result = CommandDispatcher(applyProfile = {
            if (++calls == 2) error("device rejected setting")
            JSONObject().put("version", 1).put("checksum", "a".repeat(64)).put("settings", JSONArray())
        }) { _, _, _ -> }
            .execute(JSONArray().put(ok).put(bad).put(other)).getJSONArray("results")
        assertEquals("policy_verified", result.getJSONObject(0).getString("error_code"))
        assertEquals(1, result.getJSONObject(0).getJSONObject("policy_verification").getInt("version"))
        assertEquals("error", result.getJSONObject(1).getString("status"))
        assertNotEquals("policy_verified", result.getJSONObject(1).optString("error_code"))
        assertFalse(result.getJSONObject(2).has("error_code"))
    }

    @Test fun legacySetterAcknowledgementCannotClaimVerification() {
        val command = JSONObject().put("command_uuid", "old").put("command_type", "apply_profile")
        val result = CommandDispatcher { _, _, _ -> }.execute(JSONArray().put(command)).getJSONArray("results").getJSONObject(0)
        assertEquals("acknowledged", result.getString("status"))
        assertFalse(result.has("error_code"))
        assertFalse(result.has("policy_verification"))
    }

    private var calls = 0
}
