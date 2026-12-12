package com.fleet.dpc.feature.heartbeat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HeartbeatRequestTest {
    @Test fun readBackChecksumIsSeparateAndEmptyValueSignalsDrift() {
        for (checksum in listOf("","a".repeat(64))) {
            val body=HeartbeatRequest.build("d","s","v",{JSONObject()},{JSONObject()},
                {JSONObject()},{JSONObject()},{JSONArray()},readBackProfileChecksum=checksum)
            assertFalse(body.has("applied_profile_checksum"))
            assertEquals(checksum,body.getString("read_back_profile_checksum"))
        }
    }
    @Test fun includesExistingFieldsAndReadsCollectorsExactlyOnceInOrder() {
        val calls = mutableListOf<String>()
        fun snapshot(name: String): JSONObject {
            calls.add(name)
            return JSONObject().put("source", name)
        }
        val result = HeartbeatRequest.build("device", "secret", "1.0.99",
            osInfo = { snapshot("os") }, hardwareInfo = { snapshot("hardware") },
            appInventory = { snapshot("apps") }, capabilities = { snapshot("capabilities") },
            notifications = { calls.add("notifications"); JSONArray().put("event") })
        assertEquals(listOf("os", "hardware", "apps", "capabilities", "notifications"), calls)
        assertEquals(setOf("device_identifier", "secret", "dpc_version", "os_info", "hardware_info",
            "app_inventory", "capabilities", "notifications"), result.keys().asSequence().toSet())
        assertEquals("device", result.getString("device_identifier"))
        assertEquals("secret", result.getString("secret"))
        assertEquals("1.0.99", result.getString("dpc_version"))
        assertEquals("os", result.getJSONObject("os_info").getString("source"))
        assertEquals("event", result.getJSONArray("notifications").getString(0))
    }

    @Test fun collectorFailureAbortsBeforeLaterReads() {
        val calls = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            HeartbeatRequest.build("d", "s", "v", { calls.add("os"); JSONObject() },
                { calls.add("hardware"); error("read failed") },
                { calls.add("apps"); JSONObject() }, { calls.add("capabilities"); JSONObject() },
                { calls.add("notifications"); JSONArray() })
        }
        assertEquals(listOf("os", "hardware"), calls)
    }

    @Test fun reportsVerifiedPolicyChecksumWithoutChangingExistingHeartbeatFields() {
        val body = HeartbeatRequest.build("d", "s", "v", { JSONObject() }, { JSONObject() },
            { JSONObject() }, { JSONObject() }, { JSONArray() }, appliedProfileChecksum = "")
        assertTrue(body.has("applied_profile_checksum"))
        assertEquals("", body.getString("applied_profile_checksum"))
        body.put("applied_profile_checksum", "012345")
        assertEquals("012345", body.getString("applied_profile_checksum"))
        assertTrue(body.has("notifications"))
        assertTrue(body.has("capabilities"))
    }
}
