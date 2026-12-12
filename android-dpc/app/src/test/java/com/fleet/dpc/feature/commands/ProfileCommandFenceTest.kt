package com.fleet.dpc.feature.commands

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProfileCommandFenceTest {
    @Test fun currentProfileRetryIsAllowedForReadBackAndRepair() {
        val fence = ProfileCommandFence.accept(100, "one", JSONObject())
        assertEquals(100, ProfileCommandFence.accept(100, "one", fence).getLong("generation"))
    }
    @Test fun oldKioskCannotReturnAfterNewProfileRemoval() {
        val fence = ProfileCommandFence.accept(200, "removal", JSONObject())
        for (generation in listOf(0L, 100L)) try {
            ProfileCommandFence.accept(generation, "old kiosk", fence); fail("stale profile accepted")
        } catch (_: IllegalArgumentException) { }
    }
    @Test fun sameGenerationCannotChangePolicy() {
        try { ProfileCommandFence.accept(100, "changed", ProfileCommandFence.accept(100, "one", JSONObject())); fail("conflict accepted") }
        catch (_: IllegalArgumentException) { }
    }
    @Test fun newerUpdateAndLegacyBootstrapAreSupported() {
        val legacy = ProfileCommandFence.accept(0, "legacy", JSONObject())
        assertEquals("new", ProfileCommandFence.accept(100, "new", legacy).getString("checksum"))
    }
}
