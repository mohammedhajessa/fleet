package com.fleet.dpc.feature.heartbeat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class InventoryDeltaReporterTest {
    private fun body() = HeartbeatRequest.build("device", "secret", "137",
        { JSONObject().put("battery_level", "80") }, { JSONObject().put("model", "Example") },
        { JSONObject().put("apps", JSONArray().put(JSONObject().put("package_name", "example.app"))) },
        { JSONObject().put("kiosk_state", JSONObject().put("observed_at", 1)) },
        { JSONArray().put(JSONObject().put("event_id", "pending")) }, "policy", "read-back")

    private fun accepted(full: Boolean = false) = JSONObject().put("inventory_reporting", JSONObject()
        .put("version", 1).put("request_full", full).put("baselines", JSONObject().apply {
            InventoryDeltaReporter.SECTIONS.forEach { put(it, "a".repeat(64)) }
        }))

    @Test fun firstReportAndLegacyResponsesAlwaysSendFullInventory() {
        val reporter = InventoryDeltaReporter()
        repeat(3) {
            val prepared = reporter.prepare("scope", body(), it.toLong())
            InventoryDeltaReporter.SECTIONS.forEach { assertTrue(prepared.body.has(it)) }
            reporter.acknowledge(prepared, JSONObject(), it.toLong())
            assertFalse(reporter.needsResync())
        }
    }

    @Test fun omitsOnlyAcknowledgedUnchangedSectionsAndPreservesEveryLiveField() {
        val reporter = InventoryDeltaReporter()
        val first = reporter.prepare("scope", body(), 0)
        reporter.acknowledge(first, accepted(), 1)
        val next = reporter.prepare("scope", body(), 6_000).body
        InventoryDeltaReporter.SECTIONS.forEach { assertFalse(next.has(it)) }
        assertEquals(3, next.getJSONObject("inventory_baseline").length())
        for (key in listOf("device_identifier", "secret", "dpc_version", "capabilities", "notifications",
            "applied_profile_checksum", "read_back_profile_checksum")) assertTrue(key, next.has(key))
        assertEquals("pending", next.getJSONArray("notifications").getJSONObject(0).getString("event_id"))
        assertTrue(first.body.has("hardware_info")) // No mutation of a prior request.
    }

    @Test fun changedAppStateOrPermissionsAreSentAtTheNextNormalHeartbeat() {
        val reporter = InventoryDeltaReporter()
        reporter.acknowledge(reporter.prepare("scope", body(), 0), accepted(), 1)
        val current = body()
        current.getJSONObject("app_inventory").getJSONArray("apps").getJSONObject(0)
            .put("enabled", false).put("permission_states", JSONObject().put("camera", "denied"))
        val next = reporter.prepare("scope", current, 6_000).body
        assertTrue(next.has("app_inventory")); assertFalse(next.has("hardware_info")); assertFalse(next.has("os_info"))
    }

    @Test fun lostHttpResponseDoesNotAdvanceTheBaseline() {
        val reporter = InventoryDeltaReporter()
        reporter.prepare("scope", body(), 0) // Simulate HTTP timeout, no acknowledge.
        val retry = reporter.prepare("scope", body(), 6_000).body
        InventoryDeltaReporter.SECTIONS.forEach { assertTrue(retry.has(it)) }
        assertFalse(retry.has("inventory_baseline"))
    }

    @Test fun periodicSnapshotsCommandsAndProcessRestartForceFullInventory() {
        val reporter = InventoryDeltaReporter(fullIntervalMs = 10_000)
        reporter.acknowledge(reporter.prepare("scope", body(), 0), accepted(), 1)
        assertFalse(reporter.prepare("scope", body(), 6_000).full)
        assertTrue(reporter.prepare("scope", body(), 10_001).full)
        reporter.forceNextFull()
        assertTrue(reporter.prepare("scope", body(), 7_000).full)
        assertTrue(InventoryDeltaReporter().prepare("scope", body(), 7_000).full)
    }

    @Test fun restoredServerBaselineRequestsImmediateBoundedResync() {
        val reporter = InventoryDeltaReporter()
        reporter.acknowledge(reporter.prepare("scope", body(), 0), accepted(), 1)
        reporter.acknowledge(reporter.prepare("scope", body(), 6_000), accepted(full = true), 6_001)
        assertTrue(reporter.needsResync())
        val repair = reporter.prepare("scope", body(), 6_002)
        assertTrue(repair.full)
        reporter.acknowledge(repair, accepted(), 6_003)
        assertFalse(reporter.needsResync())
    }

    @Test fun invalidOrUnsupportedAcknowledgementsCannotEnableOmission() {
        for (response in listOf(JSONObject(), JSONObject().put("inventory_reporting", JSONObject().put("version", 2)),
            JSONObject().put("inventory_reporting", JSONObject().put("version", 1).put("baselines", JSONObject().put("os_info", "x"))))) {
            val reporter = InventoryDeltaReporter()
            reporter.acknowledge(reporter.prepare("scope", body(), 0), response, 1)
            assertTrue(reporter.prepare("scope", body(), 6_000).full)
        }
    }

    @Test fun credentialOrServerChangesAndLateAcknowledgementsCannotReuseState() {
        val reporter = InventoryDeltaReporter()
        val old = reporter.prepare("old", body(), 0)
        reporter.prepare("new", body(), 1)
        reporter.acknowledge(old, accepted(), 2)
        assertTrue(reporter.prepare("new", body(), 3).full)
        assertNotEquals(InventoryDeltaReporter.identity("server", "device", "secret"), InventoryDeltaReporter.identity("other", "device", "secret"))
        assertNotEquals(InventoryDeltaReporter.identity("server", "device", "secret"), InventoryDeltaReporter.identity("server", "device", "rotated"))
    }

    @Test fun objectKeyOrderDoesNotCauseUnnecessaryResends() {
        val reporter = InventoryDeltaReporter()
        val first = body().put("hardware_info", JSONObject("{\"a\":1,\"b\":2}"))
        reporter.acknowledge(reporter.prepare("scope", first, 0), accepted(), 1)
        val next = body().put("hardware_info", JSONObject("{\"b\":2,\"a\":1}"))
        assertFalse(reporter.prepare("scope", next, 6_000).body.has("hardware_info"))
    }

    @Test fun commandInvalidationCannotBeLostToAnOlderInFlightAcknowledgement() {
        val reporter = InventoryDeltaReporter()
        val pending = reporter.prepare("scope", body(), 0)
        reporter.forceNextFull()
        reporter.acknowledge(pending, accepted(), 1)
        assertTrue(reporter.prepare("scope", body(), 2).full)
    }
}
