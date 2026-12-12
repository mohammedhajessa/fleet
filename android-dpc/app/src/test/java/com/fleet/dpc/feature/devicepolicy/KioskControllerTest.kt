package com.fleet.dpc.feature.devicepolicy

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class KioskControllerTest {
    private class Platform : KioskPlatform {
        override var startsEnabled = true // Keep dormant implementation regressions for future re-enablement.
        override var now = 1_000_000L
        override var bootId = 1L
        override var elapsed = 0L
        var permissionDenied = false
        override fun isLockTaskPermitted(packageName: String): Boolean {
            events.add("permission:$packageName")
            return packageName in list && !permissionDenied
        }
        var foreground: String? = null
        var wrongForeground = false
        var noForeground = false
        override fun foregroundPackage() = if (noForeground) null else if (wrongForeground) "com.android.launcher3" else foreground
        val events = mutableListOf<String>()
        var delay = 0
        var pending: String? = null
        var callbackDelay = 0
        var callbackPending: String? = null
        var freezeClock = false
        var pauseCount = 0
        var ignoreAllowlist = false
        var ignoreFeatures = false
        var compoundPolicy = false
        var restorationFails = false
        var journal = "{}"
        var list = listOf("com.baseline.app")
        var flags = 16
        var taskState = 0
        var entered: String? = null
        var launches = 0
        var homes = 0
        var denial: String? = null
        var launchFails = false
        var failedPackage: String? = null
        var attribute = true
        var pin = false
        override fun load() = JSONObject(journal)
        override fun save(value: JSONObject) { journal = value.toString() }
        override fun preflight(policy: KioskPolicy?) {
            check(taskState != 2) { "Screen Pinning" }
            denial?.let { error(it) }
        }
        override fun allowed() = list
        override fun features() = flags
        override fun state() = taskState
        override fun enteredPackage() = entered
        override fun clearAttribution() { entered = null }
        override fun setAllowed(packages: List<String>) {
            events.add("allowlist:$packages")
            check(!restorationFails || packages != listOf("com.baseline.app")) { "restoration blocked" }
            if (!ignoreAllowlist) list = packages
            if (compoundPolicy && packages.isEmpty()) flags = 16
            if (packages.isEmpty()) { taskState = 0; entered = null; foreground = null; pending = null }
        }
        override fun setFeatures(features: Int) {
            if (ignoreFeatures) return
            // Android's compound LockTaskPolicy removes an empty/NONE policy.
            // A subsequent packages-only creation defaults to GLOBAL_ACTIONS (16).
            flags = if (compoundPolicy && list.isEmpty() && features == 0) 16 else features
        }
        override fun launch(packageName: String) {
            launches++
            check(!launchFails && packageName != failedPackage) { "launch failed" }
            if (delay > 0) { pending = packageName; return }
            completeLaunch(packageName)
        }
        private fun completeLaunch(packageName: String) {
            taskState = if (pin) 2 else 1
            if (attribute) {
                if (callbackDelay > 0) callbackPending = packageName else entered = packageName
            }
            foreground = packageName
        }
        override fun home() { homes++ }
        override fun pause() {
            pauseCount++
            if (!freezeClock) elapsed += 100
            if (pending != null && --delay <= 0) { completeLaunch(pending!!); pending = null }
            if (callbackPending != null && --callbackDelay <= 0) { entered = callbackPending; callbackPending = null }
        }
    }
    private fun start(p: Platform, mode: String = "single") = JSONObject()
        .put("mode", mode).put("package_name", "com.brave.browser")
        .put("issued_at", p.now).put("expires_at", p.now + 300_000)
        .put("session_expires_at", p.now + 3_600_000)
        .put("expected_revision", JSONObject(p.journal).optString("revision", "0"))
    private fun rejected(block: () -> Unit) {
        try { block(); fail("expected rejection") } catch (_: IllegalArgumentException) { } catch (_: IllegalStateException) { }
    }
    @Test fun singleStartRequiresReadBackAndPackageAttribution() {
        val p = Platform(); val report = KioskController(p).command("one", start(p))
        assertTrue(report.getBoolean("confirmed")); assertEquals(1, report.getInt("lock_task_state"))
        assertEquals("com.brave.browser", report.getString("locked_package")); assertEquals(0, p.flags)
    }
    @Test fun productionStartsArePausedAndQueuedStartsCannotLaunch() {
        assertFalse(KioskAvailability.NEW_STARTS_ENABLED)
        val p = Platform(); p.startsEnabled = false
        try { KioskController(p).command("paused", start(p)); fail("paused start accepted") }
        catch (e: KioskOperationException) { assertEquals("kiosk_disabled", e.code) }
        assertEquals(0, p.launches); assertEquals(16, p.flags)
        assertEquals(listOf("com.baseline.app"), p.list); assertTrue(p.events.isEmpty())
        assertFalse(KioskController(p).report().getBoolean("starts_enabled"))
    }
    @Test fun pauseDoesNotBlockOwnedExitOrChangeBaseline() {
        val p = Platform(); KioskController(p).command("one", start(p)); p.startsEnabled = false; p.now++
        val report = KioskController(p).command("exit", start(p).put("mode", "none"))
        assertEquals(0, p.taskState); assertEquals("none", report.getString("owner"))
        assertEquals(listOf("com.baseline.app"), p.list); assertEquals(16, p.flags)
    }
    @Test fun pausePreventsNewPersistentPolicyAndTemporaryAdoption() {
        val p = Platform(); val policy = KioskPolicy.parse(start(p))!!; p.startsEnabled = false
        rejected { KioskController(p).profile(policy) }
        assertEquals("{}", p.journal); assertEquals(0, p.launches)
        p.startsEnabled = true; KioskController(p).command("one", start(p)); p.startsEnabled = false
        rejected { KioskController(p).profile(policy) }
        assertEquals("temporary", KioskController(p).report().getString("owner"))
    }
    @Test fun pauseKeepsExistingPersistentRecoveryAndProfileRemoval() {
        val p = Platform(); val policy = KioskPolicy.parse(start(p))!!
        KioskController(p).profile(policy); p.startsEnabled = false; p.taskState = 0; p.entered = null
        KioskController(p).recover(true)
        assertEquals(1, p.taskState); assertTrue(KioskController(p).matches(policy))
        rejected { KioskController(p).profile(KioskPolicy(listOf("com.example.app"), "com.example.app", 0)) }
        assertEquals("com.brave.browser", p.entered)
        KioskController(p).profile(null)
        assertEquals(0, p.taskState); assertEquals(listOf("com.baseline.app"), p.list)
    }
    @Test fun pausePreservesTemporaryExpiryAndRebootRecovery() {
        for (reboot in listOf(false, true)) {
            val p = Platform(); KioskController(p).command("one", start(p)); p.startsEnabled = false
            if (!reboot) p.now += 3_600_001
            KioskController(p).recover(reboot)
            assertEquals(0, p.taskState); assertEquals(listOf("com.baseline.app"), p.list)
        }
    }
    @Test fun braveAllowlistPrecedesPermissionAndLaunch() {
        val p = Platform(); p.list = emptyList()
        val report = KioskController(p).command("one", start(p))
        assertTrue(report.getBoolean("confirmed"))
        assertEquals("allowlist:[com.brave.browser]", p.events[0])
        assertEquals("permission:com.brave.browser", p.events[1])
        assertTrue(report.getJSONObject("diagnostics").getBoolean("is_lock_task_permitted"))
    }
    @Test fun compoundPolicyFromEmptyAllowlistRetainsExplicitNoFeatures() {
        val p = Platform(); p.compoundPolicy = true; p.list = emptyList()
        val report = KioskController(p).command("compound", start(p))
        assertTrue(report.getBoolean("confirmed"))
        assertEquals(0, p.flags); assertEquals(listOf("com.brave.browser"), p.list)
    }
    @Test fun compoundPolicyExitRestoresEmptyBaselineWithNonDefaultFeatures() {
        val p = Platform(); p.compoundPolicy = true; p.list = emptyList(); p.flags = 4
        KioskController(p).command("one", start(p)); p.now++
        KioskController(p).command("exit", start(p).put("mode", "none"))
        assertEquals(emptyList<String>(), p.list); assertEquals(4, p.flags)
        assertEquals(0, p.taskState); assertTrue(KioskController(p).report().getBoolean("confirmed"))
    }
    @Test fun compoundPolicyPersistentUpdateAndRemovalPreserveFeaturesAndBaseline() {
        val p = Platform(); p.compoundPolicy = true; p.list = emptyList(); p.flags = 4
        KioskController(p).profile(KioskPolicy.parse(start(p)))
        KioskController(p).profile(KioskPolicy(listOf("com.example.app"), "com.example.app", 0))
        assertEquals(0, p.flags); assertEquals("com.example.app", p.entered)
        KioskController(p).profile(null)
        assertEquals(emptyList<String>(), p.list); assertEquals(4, p.flags); assertEquals(0, p.taskState)
    }
    @Test fun compoundPolicyFailedReplacementRestoresPriorZeroFeatureLock() {
        val p = Platform(); p.compoundPolicy = true; p.list = emptyList()
        KioskController(p).command("one", start(p)); p.now++; p.failedPackage = "com.example.app"
        rejected { KioskController(p).command("two", start(p).put("package_name", "com.example.app")) }
        assertEquals(0, p.flags); assertEquals("com.brave.browser", p.entered)
        assertTrue(KioskController(p).report().getBoolean("confirmed"))
        assertEquals("verified", KioskController(p).report().getJSONObject("diagnostics").getString("rollback_result"))
    }
    @Test fun mismatchErrorContainsExactPackagesAndFeatureReadBack() {
        val p = Platform(); p.ignoreAllowlist = true
        try { KioskController(p).command("one", start(p)); fail("mismatch accepted") }
        catch (e: KioskOperationException) {
            assertEquals("kiosk_packages_readback_mismatch", e.code)
            assertTrue(e.message!!.contains("packages_expected=[com.brave.browser]"))
            assertTrue(e.message!!.contains("packages_actual=[com.baseline.app]"))
            assertTrue(e.message!!.contains("features_expected=0, features_actual=0"))
        }
        val d = KioskController(p).report().getJSONObject("diagnostics")
        assertEquals(0, d.getInt("lock_task_features_expected"))
        assertEquals(0, d.getInt("lock_task_features_after"))
        assertEquals(0, p.launches)
    }
    @Test fun featureMismatchRemainsAStartupFailureWithOriginalEvidenceAfterRollback() {
        val p = Platform(); p.list = emptyList(); p.ignoreFeatures = true
        try { KioskController(p).command("one", start(p)); fail("feature mismatch accepted") }
        catch (e: KioskOperationException) {
            assertEquals("kiosk_features_readback_mismatch", e.code)
            assertTrue(e.message!!.contains("features_expected=0, features_actual=16"))
        }
        val d = KioskController(p).report().getJSONObject("diagnostics")
        assertEquals(0, d.getInt("lock_task_features_expected")); assertEquals(16, d.getInt("lock_task_features_after"))
        assertEquals("com.brave.browser", d.getJSONArray("lock_task_packages_after").getString(0))
        assertEquals("verified", d.getString("rollback_result"))
        assertEquals(0, p.launches); assertEquals(emptyList<String>(), p.list)
    }
    @Test fun permissionDenialAfterSetterDoesNotLaunchAndRetainsDiagnostics() {
        val p = Platform(); p.permissionDenied = true
        rejected { KioskController(p).command("denied", start(p)) }
        assertEquals(0, p.launches); assertEquals(listOf("com.baseline.app"), p.list)
        val d = KioskController(p).report().getJSONObject("diagnostics")
        assertEquals("permission_denied", d.getString("failure_stage"))
        assertEquals("verified", d.getString("rollback_result"))
        assertFalse(d.getBoolean("is_lock_task_permitted"))
        assertEquals("com.brave.browser", d.getJSONArray("lock_task_packages_after").getString(0))
    }
    @Test fun readBackFailurePreventsLaunch() {
        val p = Platform(); p.ignoreAllowlist = true
        rejected { KioskController(p).command("one", start(p)) }
        assertEquals(0, p.launches)
        assertEquals("allowlist_application", KioskController(p).report().getJSONObject("diagnostics").getString("failure_stage"))
    }
    @Test fun asynchronousLaunchWaitsWithoutPrematureRollback() {
        val p = Platform(); p.delay = 25
        val report = KioskController(p).command("one", start(p))
        assertTrue(report.getBoolean("confirmed")); assertEquals(1, p.launches)
        assertEquals(26, report.getJSONObject("diagnostics").getInt("verification_attempts"))
        assertEquals(2500, report.getJSONObject("diagnostics").getLong("verification_elapsed_ms"))
        assertFalse(p.events.contains("allowlist:[]"))
    }
    @Test fun frozenClockStillHasHardVerificationBound() {
        val p = Platform(); p.freezeClock = true; p.delay = 1000
        rejected { KioskController(p).command("one", start(p)) }
        assertEquals(100, p.pauseCount); assertEquals(0, p.taskState)
        assertEquals("kiosk_verification_timeout", KioskController(p).report().getJSONObject("diagnostics").getString("failure_code"))
    }
    @Test fun delayedAdminCallbackIsAwaitedEvenAfterAppIsLockedAndForeground() {
        val p = Platform(); p.callbackDelay = 20
        val report = KioskController(p).command("one", start(p))
        assertTrue(report.getBoolean("confirmed")); assertEquals(20, p.pauseCount)
        assertEquals(1, p.launches)
    }
    @Test fun silentBackgroundLaunchSuppressionTimesOutAndRestoresBaseline() {
        val p = Platform(); p.delay = 1000
        rejected { KioskController(p).command("one", start(p)) }
        val d = KioskController(p).report().getJSONObject("diagnostics")
        assertEquals("startActivity_returned", d.getString("activity_launch_outcome"))
        assertEquals("kiosk_verification_timeout", d.getString("failure_code"))
        assertEquals(10_000, d.getLong("verification_elapsed_ms"))
        assertEquals("verified", d.getString("rollback_result"))
        assertEquals(listOf("com.baseline.app"), p.list)
    }
    @Test fun callbackAloneCannotVerifyWrongForeground() {
        val p = Platform(); p.wrongForeground = true
        rejected { KioskController(p).command("one", start(p)) }
        assertEquals("kiosk_wrong_foreground", KioskController(p).report().getJSONObject("diagnostics").getString("failure_code"))
        assertEquals(0, p.taskState)
    }
    @Test fun missingForegroundEvidenceFailsClosed() {
        val p = Platform(); p.noForeground = true
        rejected { KioskController(p).command("one", start(p)) }
        assertEquals("kiosk_verification_timeout", KioskController(p).report().getJSONObject("diagnostics").getString("failure_code"))
    }
    @Test fun rollbackFailureRetainsRecoveryJournalAndOriginalStage() {
        val p = Platform(); p.launchFails = true; p.restorationFails = true
        rejected { KioskController(p).command("one", start(p)) }
        val report = KioskController(p).report(); val d = report.getJSONObject("diagnostics")
        assertEquals("activity_launch", d.getString("failure_stage"))
        assertTrue(d.getString("rollback_result").startsWith("failed:"))
        assertTrue(JSONObject(p.journal).has("baseline")); assertFalse(report.getBoolean("confirmed"))
        p.restorationFails = false; KioskController(p).recover()
        assertEquals(listOf("com.baseline.app"), p.list)
    }
    @Test fun foreignAttributionCannotBeClearedByOwnedExitOrRecovery() {
        val p = Platform(); KioskController(p).command("one", start(p)); p.now++
        p.entered = "com.other.owner"; val before = p.events.size
        rejected { KioskController(p).command("exit", start(p).put("mode", "none")) }
        KioskController(p).recover()
        assertEquals(before, p.events.size); assertEquals(1, p.taskState)
    }
    @Test fun failedReplacementVerifiesPriorPolicyPermissionBeforeRestoringLaunch() {
        val p = Platform(); KioskController(p).command("one", start(p)); p.now++
        p.failedPackage = "com.example.app"
        rejected { KioskController(p).command("two", start(p).put("package_name", "com.example.app")) }
        val report = KioskController(p).report()
        assertTrue(report.getBoolean("confirmed")); assertEquals("com.brave.browser", report.getString("locked_package"))
        assertEquals("permission:com.brave.browser", p.events.last())
        assertEquals("verified", report.getJSONObject("diagnostics").getString("rollback_result"))
        assertEquals("activity_launch", report.getJSONObject("diagnostics").getString("failure_stage"))
        assertEquals(listOf("com.baseline.app"), JSONObject(p.journal).getJSONObject("baseline").getJSONArray("packages").let { listOf(it.getString(0)) })
    }
    @Test fun idleGlobalActionsFeatureIsNotAnUnownedLock() {
        val p = Platform(); p.list = emptyList()
        val report = KioskController(p).report()
        assertEquals(0, report.getInt("lock_task_state")); assertEquals(16, report.getInt("features"))
        assertTrue(report.getBoolean("confirmed")); assertEquals("none", report.getString("owner"))
        assertEquals(0, p.launches); assertEquals(0, p.homes)
    }
    @Test fun normalClockLagIsToleratedButExtremeSkewRejects() {
        val p = Platform(); val request = start(p); p.now -= 38_000
        assertTrue(KioskController(p).command("skewed", request).getBoolean("confirmed"))
        val p2 = Platform(); val request2 = start(p2); p2.now -= 150_000
        try { KioskController(p2).command("skewed2", request2); fail("extreme skew not rejected") }
        catch (e: KioskCommandTimingException) { assertEquals("kiosk_clock_skew", e.code) }
        assertEquals("{}", p2.journal); assertEquals(0, p2.launches); assertEquals(16, p2.flags)
    }
    @Test fun exitRestoresOriginalAllowlistAndFeatures() {
        val p = Platform(); KioskController(p).command("one", start(p)); p.now++
        KioskController(p).command("two", start(p).put("mode", "none"))
        assertEquals(listOf("com.baseline.app"), p.list); assertEquals(16, p.flags); assertEquals(0, p.taskState); assertEquals(1, p.homes)
    }
    @Test fun multiAppUsesPermittedLauncherAndHome() {
        val p = Platform(); val request = start(p, "multi").put("package_names", org.json.JSONArray(listOf("com.brave.browser", "com.example.home")))
            .put("launcher_package", "com.example.home").put("features", JSONObject().put("home", true))
        val report = KioskController(p).command("one", request)
        assertEquals("multi", report.getString("mode")); assertEquals("com.example.home", p.entered); assertEquals(4, p.flags)
    }
    @Test fun invalidPackageDoesNotMutate() { val p = Platform(); rejected { KioskController(p).command("one", start(p).put("package_name", "bad name")) }; assertEquals(0, p.launches) }
    @Test fun missingApplicationDoesNotMutate() = preflightFailure("missing application")
    @Test fun disabledApplicationDoesNotMutate() = preflightFailure("disabled application")
    @Test fun nonLaunchableApplicationDoesNotMutate() = preflightFailure("no launch activity")
    @Test fun unsupportedApiDoesNotMutate() = preflightFailure("API28 required")
    @Test fun nonOwnerDoesNotMutate() = preflightFailure("Device Owner required")
    @Test fun criticalPackageDoesNotMutate() = preflightFailure("active VPN/management package")
    private fun preflightFailure(reason: String) {
        val p = Platform(); p.denial = reason
        rejected { KioskController(p).command("one", start(p)) }
        assertEquals(listOf("com.baseline.app"), p.list); assertEquals(16, p.flags)
        assertEquals("one", JSONObject(p.journal).getString("revision")); assertFalse(JSONObject(p.journal).has("baseline"))
    }
    @Test fun duplicateIsNotLaunchedAgainAcrossProcessRestart() {
        val p = Platform(); val request = start(p)
        KioskController(p).command("one", request)
        assertTrue(KioskController(p).command("one", request).getBoolean("confirmed")); assertEquals(1, p.launches)
    }
    @Test fun expiredOfflineCommandDoesNotMutate() { val p = Platform(); val request = start(p); p.now += 300_001; rejected { KioskController(p).command("one", request) }; assertEquals(0, p.launches) }
    @Test fun lostResultRetryAfterExitReturnsOriginalOutcomeWithoutRelocking() {
        val p = Platform(); val request = start(p)
        KioskController(p).command("one", request); p.now++
        KioskController(p).command("two", start(p).put("mode", "none"))
        assertTrue(KioskController(p).command("one", request).getBoolean("confirmed"))
        assertEquals(0, p.taskState); assertEquals(1, p.launches)
    }
    @Test fun reusedUuidCannotChangePayload() {
        val p = Platform(); val request = start(p); KioskController(p).command("one", request)
        rejected { KioskController(p).command("one", request.put("package_name", "com.other.app")) }; assertEquals(1, p.launches)
    }
    @Test fun futureDatedCommandDoesNotMutate() { val p = Platform(); rejected { KioskController(p).command("one", start(p).put("issued_at", p.now + 150_000)) }; assertEquals(0, p.launches) }
    @Test fun conflictingRevisionDoesNotMutate() { val p = Platform(); rejected { KioskController(p).command("one", start(p).put("expected_revision", "old")) }; assertEquals(0, p.launches) }
    @Test fun allowlistAloneIsNeverSuccessful() {
        val p = Platform(); p.attribute = false
        rejected { KioskController(p).command("one", start(p)) }
        assertEquals(listOf("com.baseline.app"), p.list); assertEquals(0, p.taskState)
    }
    @Test fun screenPinningIsNeverSuccessful() { val p = Platform(); p.pin = true; rejected { KioskController(p).command("one", start(p)) }; assertEquals(0, p.taskState) }
    @Test fun existingUnownedLockIsNotCleared() { val p = Platform(); p.taskState = 1; rejected { KioskController(p).command("one", start(p)) }; assertEquals(1, p.taskState); assertEquals(listOf("com.baseline.app"), p.list) }
    @Test fun alreadyRunningAppIsRelaunchedOnceAndVerified() { val p = Platform(); KioskController(p).command("one", start(p)); KioskController(p).recover(); assertEquals(1, p.launches) }
    @Test fun crashRestartsApprovedTaskWithoutNetworking() { val p = Platform(); KioskController(p).command("one", start(p)); p.taskState = 0; p.entered = null; KioskController(p).recover(); assertEquals(2, p.launches); assertEquals(1, p.taskState) }
    @Test fun temporaryExpiryRestoresBaselineOffline() { val p = Platform(); KioskController(p).command("one", start(p)); p.now += 3_600_001; KioskController(p).recover(); assertEquals(0, p.taskState); assertEquals(16, p.flags) }
    @Test fun temporarySessionEndsAtReboot() { val p = Platform(); KioskController(p).command("one", start(p)); KioskController(p).recover(true); assertEquals(0, p.taskState); assertEquals("none", KioskController(p).report().getString("owner")) }
    @Test fun missedBootBroadcastCannotRestoreTemporaryKiosk() {
        val p = Platform(); KioskController(p).command("one", start(p)); p.bootId++
        KioskController(p).recover(); assertEquals(0, p.taskState); assertEquals(listOf("com.baseline.app"), p.list)
    }
    @Test fun failedPreflightCannotBeReplayedAfterPackageIsInstalled() {
        val p = Platform(); val command = start(p); p.denial = "missing application"
        rejected { KioskController(p).command("one", command) }; p.denial = null
        rejected { KioskController(p).command("one", command) }; assertEquals(0, p.launches)
    }
    @Test fun persistentSessionRecoversAfterReboot() {
        val p = Platform(); val policy = KioskPolicy.parse(start(p))!!
        KioskController(p).profile(policy); p.taskState = 0; p.entered = null
        KioskController(p).recover(true); assertTrue(KioskController(p).matches(policy)); assertEquals(2, p.launches)
    }
    @Test fun persistentPolicyRejectsDashboardExit() {
        val p = Platform(); KioskController(p).profile(KioskPolicy.parse(start(p)))
        rejected { KioskController(p).command("exit", start(p).put("mode", "none")) }; assertEquals(1, p.taskState)
    }
    @Test fun failedPersistentPreflightStillOwnsPolicyAndRecoversAfterInstall() {
        val p = Platform(); val policy = KioskPolicy.parse(start(p))!!; p.denial = "missing target"
        rejected { KioskController(p).profile(policy) }
        assertEquals("profile", KioskController(p).report().getString("owner"))
        assertFalse(KioskController(p).matches(policy))
        rejected { KioskController(p).command("override", start(p)) }
        p.denial = null; KioskController(p).recover()
        assertTrue(KioskController(p).matches(policy)); assertEquals(1, p.launches)
    }
    @Test fun removingFailedPersistentIntentDoesNotLaunchItLater() {
        val p = Platform(); p.denial = "missing target"
        rejected { KioskController(p).profile(KioskPolicy.parse(start(p))) }
        p.denial = null; KioskController(p).profile(null); KioskController(p).recover()
        assertEquals("none", KioskController(p).report().getString("owner")); assertEquals(0, p.launches)
    }
    @Test fun persistentUpdateAndRemovalRetainOriginalBaseline() {
        val p = Platform(); KioskController(p).profile(KioskPolicy.parse(start(p)))
        KioskController(p).profile(KioskPolicy(listOf("com.example.app"), "com.example.app", 16))
        KioskController(p).profile(null)
        assertEquals(listOf("com.baseline.app"), p.list); assertEquals(16, p.flags); assertTrue(KioskController(p).matches(null))
    }
    @Test fun profileAdoptsTemporaryOwnershipWithoutLosingBaseline() {
        val p = Platform(); KioskController(p).command("one", start(p)); KioskController(p).profile(KioskPolicy.parse(start(p)))
        KioskController(p).recover(true); assertEquals(1, p.taskState)
        KioskController(p).profile(null); assertEquals(listOf("com.baseline.app"), p.list)
    }
    @Test fun profileRemovalDoesNotClearUnrelatedTemporarySession() {
        val p = Platform(); KioskController(p).command("one", start(p)); KioskController(p).profile(null); assertEquals(1, p.taskState)
    }
    @Test fun failedLaunchRollsBackAndCannotReplay() {
        val p = Platform(); p.launchFails = true; val request = start(p)
        rejected { KioskController(p).command("one", request) }; p.launchFails = false
        rejected { KioskController(p).command("one", request) }; assertEquals(1, p.launches); assertEquals(16, p.flags)
    }
    @Test fun recoveryFailureIsDurablyReported() {
        val p = Platform(); KioskController(p).profile(KioskPolicy.parse(start(p))); p.taskState = 0; p.launchFails = true
        KioskController(p).recover(true)
        assertTrue(KioskController(p).report().getString("error").contains("recovery failed")); assertFalse(KioskController(p).report().getBoolean("confirmed"))
    }
    @Test fun flagDependenciesAndLauncherAreValidated() {
        val p = Platform()
        rejected { KioskPolicy.parse(start(p).put("features", JSONObject().put("overview", true))) }
        rejected { KioskPolicy.parse(start(p).put("features", JSONObject().put("notifications", true))) }
        rejected { KioskPolicy.parse(start(p, "multi").put("package_names", org.json.JSONArray(listOf("com.brave.browser", "com.example.app"))).put("launcher_package", "com.other.home")) }
    }
    @Test fun browserAndMultiAppConflictsValidateEveryTarget() {
        val profile = JSONObject("""{"fleetDpcKiosk":{"mode":"multi","packageNames":["com.brave.browser","com.example.home"],"launcherPackage":"com.example.home","features":{"home":true}},"fleetDpcAppInstallationPolicy":{"blockedPackages":["com.example.home"]}}""")
        rejected { com.fleet.dpc.feature.configuration.BrowserAppPolicySchema.validateCombined(profile) }
    }
}
