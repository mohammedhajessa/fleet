package com.fleet.dpc

import android.app.admin.DevicePolicyManager
import com.fleet.dpc.feature.commands.directResetWithdrawn
import com.fleet.dpc.feature.devicepolicy.PasswordPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The clear and unlock paths depend on a policy relaxation that actually
 * reaches every requirement. These pin the two ways that previously went wrong,
 * both of which failed only on a device whose policy had been configured with
 * per-class minimums -- so the tests that would have caught them need a policy
 * that has one.
 *
 * `Build.VERSION.SDK_INT` is 0 in a plain unit test, so the complexity branch is
 * skipped and these are deterministic. That is fine: complexity is relaxed
 * alongside everything else and is not where the failure was.
 */
class PasswordPolicyTest {

    private val perClassPolicy = DevicePolicyManager.PASSWORD_QUALITY_UNSPECIFIED.let {
        PasswordPolicy.Policy(
            quality = it,
            minLength = 0,
            minLetters = 1,
            minNumeric = 1,
            minSymbols = 1,
        )
    }

    @Test
    fun aPerClassMinimumAloneCountsAsForbiddingAnEmptyCredential() {
        // The device that produced this had a minimum length of 0 and no
        // complexity requirement, so relaxation decided there was nothing to
        // relax and returned without lowering the per-class minimums. The clear
        // then failed against "at least 1 number", which nobody had removed.
        assertTrue(perClassPolicy.forbidsEmpty)
    }

    @Test
    fun onlyEachKindOfPerClassMinimumIsEnoughToForbidAnEmptyCredential() {
        val base = PasswordPolicy.Policy()
        assertFalse(base.forbidsEmpty)

        listOf(
            base.copy(minLength = 1),
            base.copy(minLetters = 1),
            base.copy(minNumeric = 1),
            base.copy(minSymbols = 1),
            base.copy(minNonLetter = 1),
            base.copy(minUpperCase = 1),
            base.copy(minLowerCase = 1),
        ).forEach { policy ->
            assertTrue("a per-class minimum should forbid an empty credential", policy.forbidsEmpty)
        }
    }

    @Test
    fun anEmptyCredentialIsNotHeldToQualityOrComplexity() {
        // relaxForEmpty lowers quality to NUMERIC, which requires a non-empty
        // credential. Holding "" to that would make the lock screen impossible
        // to remove on any device where relaxation had to touch the quality at
        // all, which is the same failure as above arriving by a different road.
        //
        // The policy here is the one relaxForEmpty actually produces: every
        // requirement lowered, not just the quality. Leaving a per-class minimum
        // in place is what the neighbouring test covers.
        val fullyRelaxed = PasswordPolicy.Policy(
            quality = DevicePolicyManager.PASSWORD_QUALITY_NUMERIC,
            minLength = 0,
        )

        assertEquals(emptyList<String>(), PasswordPolicy.violations(fullyRelaxed, ""))
    }

    @Test
    fun anEmptyCredentialStillReportsAPerClassMinimumThatWasNotRelaxed() {
        // The point of the check above is that relaxation works, not that an
        // empty credential is waved through. If a minimum survives relaxation it
        // must still be named, or a clear would fail on the device with an error
        // nobody can act on.
        val problems = PasswordPolicy.violations(perClassPolicy, "")

        assertEquals(3, problems.size)
        assertTrue(problems.any { it.contains("number") })
        assertTrue(problems.any { it.contains("letter") })
        assertTrue(problems.any { it.contains("symbol") })
    }

    @Test
    fun aRealPasscodeIsStillHeldToThePolicy() {
        // Nothing here loosens set or change passcode: an administrator who
        // configured a requirement still gets refused when they pick something
        // that does not meet it.
        val problems = PasswordPolicy.violations(perClassPolicy, "1234")

        assertEquals(2, problems.size)
        assertTrue(problems.any { it.contains("letter") })
        assertTrue(problems.any { it.contains("symbol") })
    }

    @Test
    fun aPasscodeMeetingThePolicyIsAccepted() {
        assertEquals(emptyList<String>(), PasswordPolicy.violations(perClassPolicy, "Ab1!"))
    }

    @Test
    fun aPolicyThatForbidsNothingNeedsNoRelaxation() {
        // The device from the previous bug reported a minimum length of 0 and no
        // complexity requirement, which is why only the per-class minimums were
        // standing in the way. A policy with none of those at all is already
        // clearable, and must not be touched: rewriting a policy that was never
        // blocking anything risks changing one the administrator set on purpose.
        val permissive = PasswordPolicy.Policy(quality = DevicePolicyManager.PASSWORD_QUALITY_COMPLEX)

        assertFalse(permissive.forbidsEmpty)
    }
}

/**
 * The direct reset route was believed to be a fallback for devices that never
 * activate a token. A device here answered "Device admin can no longer call
 * resetPassword()", so AOSP has withdrawn it for device administrators
 * entirely and it cannot be a fallback on any current Android release. It has
 * to be recognised as an absent route rather than as a failed attempt.
 */
class DirectResetRemovalTest {

    @Test
    fun theWithdrawalIsRecognisedFromThePlatformMessage() {
        val e = SecurityException("Device admin can no longer call resetPassword()")

        assertTrue(directResetWithdrawn(e))
    }

    @Test
    fun theWithdrawalIsRecognisedThroughAWrappingCause() {
        val inner = SecurityException("Device admin can no longer call resetPassword()")
        val wrapped = RuntimeException("could not set the passcode", inner)

        assertTrue(directResetWithdrawn(wrapped))
    }

    @Test
    fun aGenuineRefusalIsNotMistakenForTheWithdrawal() {
        // The distinction the whole reporting change rests on: a policy refusal
        // is worth reporting as a route that was tried, and a removed API is not.
        val refused = SecurityException("Password quality does not meet the policy")

        assertFalse(directResetWithdrawn(refused))
    }

    @Test
    fun aCyclicCauseChainTerminates() {
        val a = RuntimeException("outer")
        val b = RuntimeException("inner", a)
        a.initCause(b)

        // Must return rather than loop forever; a command worker hanging would
        // stall every command queued behind it.
        assertFalse(directResetWithdrawn(a))
    }
}
