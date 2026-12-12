package com.fleet.dpc.feature.configuration

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProfileSchedulePlanTest {
    private val utc = 1794218400000L
    private val nonce = "a".repeat(32)
    private val base = """{"screenCaptureDisabled":true}"""
    private val timed = """{"cameraDisabled":true,"maximumTimeToLock":"60s","passwordRequirements":{"passwordMinimumLength":8},"screenCaptureDisabled":true}"""
    private fun state(at: Long, json: String) = JSONObject().put("at_ms", at).put("profile_json", json)
        .put("checksum", ProfileSchedulePlan.hash(json))
    private fun packet() = JSONObject().put("protocol", 1).put("nonce", nonce)
        .put("revision", "b".repeat(64)).put("server_time_ms", utc).put("expires_ms", utc + 36*60*60*1000L)
        .put("states", JSONArray().put(state(utc, base)).put(state(utc+60_000, timed)).put(state(utc+120_000, base)))
        .put("fallback", state(utc, timed))
    private fun receive(packet: JSONObject = packet(), start: Long = 1000, end: Long = 1000,
        previous: ProfileSchedulePlan? = null, boot: Int = 5) =
        ProfileSchedulePlan.receive(packet, nonce, start, end, boot, "identity", previous)
    private fun at(plan: ProfileSchedulePlan, delta: Long, boot: Int = 5) = plan.current(1000+delta,boot,"identity")

    @Test fun transitionsUseMonotonicTimeWithInclusiveStartAndExclusiveEnd() {
        val plan = receive()
        assertEquals(base,at(plan,59_999).profileJson)
        assertEquals(timed,at(plan,60_000).profileJson)
        assertEquals(timed,at(plan,119_999).profileJson)
        assertEquals(base,at(plan,120_000).profileJson)
    }

    @Test fun userWallClockAndTimeZoneAreNotInputs() {
        val plan = receive()
        // Changing device epoch/time-zone has no route into this API.
        assertEquals(base,at(plan,120_000).profileJson)
        assertEquals(base,at(plan,121_000).profileJson)
        val source = source("configuration/ProfileSchedulePlan")
        assertFalse(source.contains("System.currentTimeMillis"))
        assertFalse(source.contains("ZoneId.systemDefault"))
        assertFalse(source.contains("TimeZone.getDefault"))
    }

    @Test fun serverTimeRollbackCannotReopenAPreviousWindow() {
        val old = receive()
        val next = receive(packet(), start=122_000,end=122_000,previous=old)
        assertEquals(base,next.current(122_000,5,"identity").profileJson)
        assertTrue(next.lowerAt(122_000) >= utc+121_000)
    }

    @Test fun processRestartRestoresAnchorWithinSameBoot() {
        val original = receive()
        val restored = ProfileSchedulePlan(JSONObject(original.json().toString()))
        assertEquals(timed,at(restored,70_000).profileJson)
        assertEquals(base,at(restored,125_000).profileJson)
    }

    @Test fun rebootElapsedResetAndUnknownBootUseExplicitFallback() {
        val plan = receive()
        assertFalse(plan.trusted(2000,6,"identity"))
        assertEquals(timed,plan.current(2000,6,"identity").profileJson)
        assertEquals(timed,plan.current(0,5,"identity").profileJson)
        assertEquals(timed,plan.current(2000,-1,"identity").profileJson)
        assertEquals(timed,receive(boot=-1).current(2000,-1,"identity").profileJson)
    }

    @Test fun expirationUsesFallbackRatherThanDeviceClockOrLastRelaxedState() {
        val plan = receive()
        assertEquals(base,at(plan,200_000).profileJson)
        assertEquals(timed,at(plan,36*60*60*1000L).profileJson)
        assertFalse(plan.trusted(1000+36*60*60*1000L,5,"identity"))
    }

    @Test fun administratorCanExplicitlyPauseOnUntrustedTime() {
        val raw = packet().put("fallback",state(utc,base))
        assertEquals(base,at(receive(raw),1,boot=6).profileJson)
    }

    @Test fun roundTripUncertaintyUsesFallbackAtBoundaryOnly() {
        val raw = packet().put("fallback",state(utc,""))
        val plan = receive(raw,start=900,end=1000)
        assertEquals(base,at(plan,59_800).profileJson)
        assertEquals("",at(plan,59_950).profileJson)
        assertEquals(timed,at(plan,60_000).profileJson)
    }

    @Test fun lostOrWithheldPlanCannotKeepOpeningOldWindows() {
        val plan = ProfileSchedulePlan(receive().json().put("blocked",true))
        assertEquals(timed,at(plan,200_000).profileJson)
        assertFalse(plan.trusted(2000,5,"identity"))
    }

    @Test fun responseNonceAndTimingRejectReplayAndStalls() {
        assertThrows(IllegalArgumentException::class.java) { receive(packet().put("nonce","c".repeat(32))) }
        assertThrows(IllegalArgumentException::class.java) { receive(start=0,end=45_001) }
        assertThrows(IllegalArgumentException::class.java) { receive(start=1001,end=1000) }
    }

    @Test fun malformedOrUnboundedPlansCannotReachSetters() {
        for (change in listOf<(JSONObject) -> Unit>(
            { it.put("protocol",2) }, { it.put("revision","bad") },
            { it.put("expires_ms",utc) }, { it.put("expires_ms",utc+36*60*60*1000L+1) },
            { it.put("states",JSONArray()) },
            { it.getJSONArray("states").getJSONObject(1).put("at_ms",utc-1) },
            { it.getJSONArray("states").getJSONObject(0).put("at_ms",utc+1) },
            { it.getJSONArray("states").getJSONObject(1).put("checksum","0".repeat(64)) },
            { it.put("fallback",state(utc,"[]")) },
            { it.put("states",JSONArray((0..256).map { i -> state(utc+i,base) })) },
            { it.put("fallback",state(utc,JSONObject().put("huge","x".repeat(400*1024)).toString())) }
        )) {
            val raw = packet(); change(raw)
            assertThrows(Exception::class.java) { receive(raw) }
        }
    }

    @Test fun allSupportedSettingsTravelUnchangedAndRemovalIsNullNotInversion() {
        val json = """{"cameraDisabled":false,"maximumTimeToLock":"60s","passwordRequirements":{"passwordMinimumLength":8},"fleetDpcApplications":[{"packageName":"org.example.app","hidden":true}]}"""
        val raw = packet().put("states",JSONArray().put(state(utc,json)).put(state(utc+60_000,"")))
        val plan = receive(raw)
        val command = at(plan,0).command()
        assertEquals(4,command.getJSONObject("profile").length())
        assertFalse(command.getJSONObject("profile").getBoolean("cameraDisabled"))
        assertEquals("60s",command.getJSONObject("profile").getString("maximumTimeToLock"))
        assertTrue(at(plan,60_000).command().isNull("profile"))
    }

    @Test fun enrollmentChangesCannotReuseTrustedAnchors() {
        val plan = receive()
        assertFalse(plan.trusted(2000,5,"replacement"))
        assertEquals("identity",plan.json().getString("identity"))
    }

    @Test fun pausingRemovesOnlySettingsAbsentFromTheCompleteMergedPolicy() {
        val old = JSONObject(timed)
        val next = JSONObject(base)
        val removed = PolicySchema.removedKeys(old,next)
        assertTrue(removed.contains("cameraDisabled"))
        assertTrue(removed.contains("maximumTimeToLock"))
        assertTrue(removed.contains("passwordRequirements"))
        assertFalse(removed.contains("screenCaptureDisabled"))
        assertTrue(next.getBoolean("screenCaptureDisabled"))
        val resets = PolicySchema.resetValues(old)
        assertFalse(resets.getBoolean("cameraDisabled"))
        assertEquals(0L,resets.getLong("maximumTimeToLock"))
    }

    @Test fun runtimeWiringPersistsEnrollmentScopedStateAndKeepsNetworkOffTimer() {
        val runtime = source("configuration/ProfileScheduleRuntime")
        assertTrue(runtime.contains("synchronized(CommandExecutor)"))
        assertTrue(runtime.contains("PolicySchema.validate"))
        assertTrue(runtime.contains("storeProfileScheduleState"))
        assertTrue(runtime.contains("attempted"))
        assertFalse(runtime.contains("DpcApi.post"))
        val executor = source("commands/CommandExecutor")
        assertTrue(executor.contains("ProfileScheduleRuntime.authorize(context, checksum)"))
        assertTrue(executor.contains("if (!scheduled)"))
        val service = source("heartbeat/HeartbeatService")
        assertTrue(service.contains("scheduleWithFixedDelay"))
        assertTrue(service.contains("scheduleExecutor.shutdownNow()"))
    }

    private fun source(name: String): String = listOf(File("src/main/java/com/fleet/dpc/feature/$name.kt"),
        File("app/src/main/java/com/fleet/dpc/feature/$name.kt")).first { it.isFile }.readText()
}
