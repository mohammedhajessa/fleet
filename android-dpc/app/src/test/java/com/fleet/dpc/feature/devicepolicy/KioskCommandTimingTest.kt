package com.fleet.dpc.feature.devicepolicy

import org.junit.Assert.*
import org.junit.Test

class KioskCommandTimingTest {
    private fun fails(code: String, issued: Long, expires: Long, now: Long): KioskCommandTimingException {
        try { KioskCommandTiming.validate(issued, expires, now); fail("unsafe deadline accepted") }
        catch (e: KioskCommandTimingException) { assertEquals(code, e.code); return e }
        error("unreachable")
    }
    @Test fun freshlyIssuedAndFiveSecondDeliveryAreValid() {
        KioskCommandTiming.validate(1_000_000,1_300_000,1_000_000)
        KioskCommandTiming.validate(1_000_000,1_300_000,1_005_000)
    }
    @Test fun extremeClockLagIsRejectedBeforeAnyKioskMutation() {
        val e=fails("kiosk_clock_skew",1_000_000,1_300_000,850_000)
        assertTrue(e.message!!.contains("150000")); assertTrue(e.message!!.contains("Check device/server"))
    }
    @Test fun twoMinuteFutureBoundaryHandlesNormalClockSkew() {
        KioskCommandTiming.validate(1_120_000,1_420_000,1_000_000)
        fails("kiosk_clock_skew",1_120_001,1_420_001,1_000_000)
    }
    @Test fun delayedWithinDeadlineAcceptedButAtDeadlineRejected() {
        KioskCommandTiming.validate(1_000_000,1_300_000,1_299_999)
        fails("kiosk_command_expired",1_000_000,1_300_000,1_300_000)
    }
    @Test fun clockAheadDoesNotExtendTheDeadline() { fails("kiosk_command_expired",1_000_000,1_300_000,1_400_000) }
    @Test fun invalidLifetimesAndMissingMetadataRemainRejected() {
        fails("kiosk_invalid_deadline",0,300_000,1)
        fails("kiosk_invalid_deadline",1_000_000,1_000_000,1_000_000)
        fails("kiosk_invalid_deadline",1_000_000,1_300_001,1_000_000)
    }
    @Test fun dispatcherReportsClockFailureAsStructuredErrorNotSuccess() {
        val dispatcher = com.fleet.dpc.feature.commands.CommandDispatcher(kiosk = { _, _ ->
            KioskCommandTiming.validate(1_000_000,1_300_000,850_000); org.json.JSONObject()
        }) { _, _, _ -> }
        val result = dispatcher.execute(org.json.JSONArray().put(org.json.JSONObject()
            .put("command_uuid", "skewed").put("command_type", "set_kiosk_mode"))).getJSONArray("results").getJSONObject(0)
        assertEquals("error", result.getString("status")); assertEquals("kiosk_clock_skew", result.getString("error_code"))
    }
}
