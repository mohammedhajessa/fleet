package com.fleet.dpc.feature.devicepolicy

import com.fleet.dpc.feature.devicepolicy.PasswordToken
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The reset-password token is what lets Fleet remove or replace a lock screen,
 * and it is the only route on a modern Android: the direct reset API was
 * withdrawn. So a token the platform is not holding is not a cosmetic problem,
 * it is every passcode command refused for the life of the install.
 *
 * The case these pin is a set the platform refused. The platform then reports no
 * active token, and because a credential is present there is nothing to
 * confirm -- but the old re-arm test keyed on the credential alone, so it read
 * that state as "waiting for the user", reported it to the dashboard as an
 * unlock the user should perform, and never handed the token over again. The
 * unlock it asked for could not change anything, which is exactly the failure a
 * person reports as "I unlocked it and it still does not work".
 */
class PasswordTokenTest {

    @Test
    fun aTokenThePlatformNeverTookIsReArmedEvenWithACredentialSet() {
        // No credential entry can activate a token the platform does not have,
        // so this must re-arm rather than wait.
        assertTrue(PasswordToken.shouldReArm(active = false, deviceSecure = true, tokenSetAt = null))
    }

    @Test
    fun theOldTestWouldHaveSkippedTheVeryCaseThatNeededReArming() {
        // The previous decision, spelled out, so the regression is visible
        // rather than described: inactive and credential-protected meant "leave
        // it alone", and a refused hand-over is exactly that shape.
        val active = false
        val deviceSecure = true
        val oldDecision = !active && !deviceSecure

        assertFalse(oldDecision)
        assertTrue(PasswordToken.shouldReArm(active, deviceSecure, tokenSetAt = null))
    }

    @Test
    fun aGenuinelyPendingTokenIsLeftAlone() {
        // The platform was handed a token and is waiting for the user to confirm
        // it. Handing it another one would reset the very confirmation being
        // waited on, so this must not re-arm.
        assertFalse(PasswordToken.shouldReArm(active = false, deviceSecure = true, tokenSetAt = 1_700_000_000_000))
    }

    @Test
    fun aTokenOnAnUnlockedDeviceIsStillReArmed() {
        // An active token is what the platform reports when no credential is
        // set, so inactive-and-unsecured means the token is gone. This is the
        // case the original test covered and it must keep working.
        assertTrue(PasswordToken.shouldReArm(active = false, deviceSecure = false, tokenSetAt = 1_700_000_000_000))
    }

    @Test
    fun anActiveTokenIsNeverReArmed() {
        assertFalse(PasswordToken.shouldReArm(active = true, deviceSecure = true, tokenSetAt = 123))
        assertFalse(PasswordToken.shouldReArm(active = true, deviceSecure = false, tokenSetAt = null))
    }

    @Test
    fun aRefusalIsReportedAheadOfAdviceToUnlock() {
        // Both states leave the token inactive, but only one can be answered by
        // unlocking. Sending an administrator to unlock for a token the
        // platform never took is advice that cannot work.
        val refused = PasswordToken.State(
            tokenStored = true,
            tokenActive = false,
            deviceSecure = true,
            supported = true,
            setByFleet = false,
            tokenError = "the device declined the token without saying why",
        )

        val reason = refused.blockedReason.orEmpty()
        assertTrue(reason.contains("would not accept Fleet's reset token"))
        assertFalse(reason.contains("unlock the device"))
    }

    @Test
    fun aRefusedEscrowTokenSaysTheLockCannotBeRemovedRemotely() {
        // This is the message a device with destroyed escrow data gets, and it
        // has to rule Fleet out rather than offer a step. The escrow data is
        // created once at user creation and cannot be recreated, so any
        // instruction that sounds like a fix -- "set a passcode and retry" --
        // sends an administrator to a screen that cannot change the outcome.
        val refused = PasswordToken.State(
            tokenStored = true,
            tokenActive = false,
            deviceSecure = true,
            supported = true,
            setByFleet = false,
            tokenError = "Escrow token is disabled on the current user",
        )

        val reason = refused.blockedReason.orEmpty()
        assertTrue(reason.contains("Escrow token is disabled on the current user"))
        assertTrue(reason.contains("cannot be recreated"))
        assertTrue(reason.contains("on the device itself"))
        assertFalse(reason.contains("unlock the device"))
        assertFalse(reason.contains("Setting a passcode"))
    }

    @Test
    fun aPendingTokenStillTellsTheAdminToUnlockOnce() {
        // The one state where unlocking does help must keep saying so. A token
        // that was handed over and not refused is the platform waiting for the
        // user to enter the credential that activates it.
        val pending = PasswordToken.State(
            tokenStored = true,
            tokenActive = false,
            deviceSecure = true,
            supported = true,
            setByFleet = false,
            tokenSetAt = 1_700_000_000_000,
        )

        val reason = pending.blockedReason.orEmpty()
        assertTrue(reason.contains("unlock the device"))
        assertFalse(reason.contains("would not accept Fleet's reset token"))
    }

    @Test
    fun anActiveTokenHasNoBlockedReason() {
        val ready = PasswordToken.State(
            tokenStored = true,
            tokenActive = true,
            deviceSecure = true,
            supported = true,
            setByFleet = false,
            tokenSetAt = 1_700_000_000_000,
        )
        assertTrue(ready.canControlImmediately)
        assertTrue(ready.commandPossible)
        assertFalse(ready.blockedReason != null)
    }
}
