package com.fleet.dpc.feature.heartbeat

import kotlin.random.Random
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Reproduces the real v138 issue: normal use changes radio/storage/battery every five seconds. */
class InventoryWakeTriggerTest {
    private fun body(tick: Int = 0): JSONObject = JSONObject()
        .put("hardware_info", JSONObject().put("model", "Synthetic"))
        .put("app_inventory", JSONObject().put("apps", JSONArray().put(JSONObject()
            .put("package_name", "com.example.synthetic").put("enabled", true))))
        .put("os_info", JSONObject()
            .put("api_level", 34).put("encryption_status", "ACTIVE").put("adb_enabled", false)
            .put("is_device_secure", true).put("total_storage", "64000000000")
            .put("remaining_storage", (32000000000L - tick * 4096).toString())
            .put("battery_level", (80 - tick % 5).toString())
            .put("battery", JSONObject().put("level", 80 - tick % 5).put("temperature", 300 + tick)
                .put("voltage", 4000 + tick).put("charging", tick % 2 == 0))
            .put("network", JSONObject().put("wifi_enabled", true).put("wifi_connected", true)
                .put("wifi_ssid", "Synthetic-WiFi").put("wifi_ip", "192.0.2.1")
                .put("wifi_rssi", -55 - tick % 20).put("wifi_link_speed", 72 + tick)
                .put("wifi_frequency", if (tick % 2 == 0) 2412 else 5180)))

    private fun accepted() = JSONObject().put("inventory_reporting", JSONObject().put("version", 1)
        .put("baselines", JSONObject().apply { InventoryDeltaReporter.SECTIONS.forEach { put(it, "a".repeat(64)) } }))

    private fun ready(): InventoryDeltaReporter = InventoryDeltaReporter().also {
        it.acknowledge(it.prepare("scope", body(), 0), accepted(), 0)
    }

    @Test fun normalRadioStorageAndBatteryFluctuationsDoNotWakeHttps() {
        val reporter = ready()
        for (tick in 1..24) assertFalse("routine sample $tick must wait for the periodic tick", reporter.hasChanges(body(tick)))
    }

    @Test fun eachRoutineFieldIsIndividuallyDeferredButStillTransmitted() {
        for (field in listOf("battery", "battery_level", "remaining_storage", "wifi_rssi", "wifi_link_speed", "wifi_frequency")) {
            val reporter = ready()
            val current = body()
            val os = current.getJSONObject("os_info")
            if (field.startsWith("wifi_")) os.getJSONObject("network").put(field, 123)
            else os.put(field, if (field == "battery") JSONObject().put("temperature", 399) else "changed")
            assertFalse(field, reporter.hasChanges(current))
            val periodic = reporter.prepare("scope", current, 60_000)
            assertTrue(field, periodic.body.has("os_info"))
        }
    }

    @Test fun periodicReportIncludesLatestUnfilteredTelemetryWithoutMutatingCollectors() {
        val reporter = ready()
        val current = body(12)
        val original = current.toString()
        assertFalse(reporter.hasChanges(current))
        assertEquals(original, current.toString())
        val report = reporter.prepare("scope", current, 60_000)
        val os = report.body.getJSONObject("os_info")
        assertEquals(current.getJSONObject("os_info").toString(), os.toString())
        assertEquals(-67, os.getJSONObject("network").getInt("wifi_rssi"))
        assertEquals(312, os.getJSONObject("battery").getInt("temperature"))
        assertFalse(report.body.has("hardware_info"))
        assertFalse(report.body.has("app_inventory"))
        reporter.acknowledge(report, accepted(), 60_001)
        assertFalse(reporter.hasChanges(body(13)))
        assertFalse(reporter.prepare("scope", body(12), 60_002).body.has("os_info"))
    }

    @Test fun connectionIdentityAndConnectivityChangesStillWakeImmediately() {
        for (field in listOf("wifi_enabled", "wifi_connected", "wifi_ssid", "wifi_ip", "new_security_field")) {
            val reporter = ready()
            val current = body(1)
            val network = current.getJSONObject("os_info").getJSONObject("network")
            network.put(field, when (field) {
                "wifi_enabled", "wifi_connected" -> false
                else -> "changed"
            })
            assertTrue(field, reporter.hasChanges(current))
        }
    }

    @Test fun securityOsHardwareAndAppChangesStillWakeImmediately() {
        for (field in listOf("adb_enabled", "is_device_secure", "encryption_status", "api_level", "total_storage", "new_policy_field")) {
            val reporter = ready()
            val current = body(1)
            current.getJSONObject("os_info").put(field, "changed")
            assertTrue(field, reporter.hasChanges(current))
        }
        val reporter = ready()
        assertTrue(reporter.hasChanges(body(1).put("hardware_info", JSONObject().put("model", "changed"))))
        val current = body(1)
        current.getJSONObject("app_inventory").getJSONArray("apps").getJSONObject(0).put("enabled", false)
        assertTrue(reporter.hasChanges(current))
    }

    @Test fun failedRequestCannotAcknowledgeAnUrgentChangeOrItsTelemetry() {
        val reporter = ready()
        val current = body(1)
        current.getJSONObject("os_info").put("adb_enabled", true)
        reporter.prepare("scope", current, 5_000) // Lost HTTP response, no acknowledge.
        assertTrue(reporter.hasChanges(current))
        val retry = reporter.prepare("scope", current, 10_000)
        assertTrue(retry.body.has("os_info"))
        reporter.acknowledge(retry, accepted(), 10_001)
        assertFalse(reporter.hasChanges(current))
    }

    @Test fun identityAndLateAcknowledgementCannotReuseWakeBaselines() {
        val reporter = ready()
        val old = reporter.prepare("scope", body(1), 5_000)
        val changed = body(2).put("hardware_info", JSONObject().put("model", "new identity"))
        reporter.prepare("other", changed, 6_000)
        reporter.acknowledge(old, accepted(), 6_001)
        assertFalse(reporter.hasChanges(changed)) // No established baseline for this identity yet.
        assertTrue(reporter.prepare("other", changed, 6_002).full)
    }

    @Test fun firstReportPostCommandAndQuarterHourFullSnapshotsRemainComplete() {
        val reporter = ready()
        reporter.forceNextFull()
        val commandReport = reporter.prepare("scope", body(1), 5_000)
        assertTrue(commandReport.full)
        reporter.acknowledge(commandReport, accepted(), 5_001)
        assertFalse(reporter.prepare("scope", body(2), 60_000).full)
        val full = reporter.prepare("scope", body(3), 900_000)
        assertTrue(full.full)
        assertTrue(InventoryDeltaReporter.SECTIONS.all { full.body.has(it) })
    }

    @Test fun sixHundredActiveDevicesDoNotCreateFiveSecondTelemetryPolls() {
        val random = Random(139)
        val reporters = List(600) { ready() }
        val due = LongArray(600) { WakeTiming.initialMillis(random.nextDouble()) }
        var urgentRequests = 0
        var periodicRequests = 0
        for (tick in 1..24) {
            val now = tick * 5_000L
            for (device in reporters.indices) {
                val complete = body(tick)
                val reporter = reporters[device]
                if (reporter.hasChanges(complete)) urgentRequests++
                if (now >= due[device]) {
                    val report = reporter.prepare("scope", complete, now)
                    assertTrue(report.body.has("os_info"))
                    reporter.acknowledge(report, accepted(), now)
                    periodicRequests++
                    due[device] = now + WakeTiming.heartbeatMillis(random.nextDouble())
                }
            }
        }
        assertEquals(0, urgentRequests)
        assertTrue("actual periodic requests: $periodicRequests", periodicRequests in 800..1500)
        assertTrue(periodicRequests < 600 * 24 / 5) // Far below a five-second report on every sample.
    }
}
