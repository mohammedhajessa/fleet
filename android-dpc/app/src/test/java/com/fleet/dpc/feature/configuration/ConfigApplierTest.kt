package com.fleet.dpc.feature.configuration

import com.fleet.dpc.feature.configuration.ConfigApplier
import com.fleet.dpc.feature.configuration.ConfigApplier.Outcome
import com.fleet.dpc.feature.configuration.ConfigApplier.ProbeOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the decision that moves a device between servers.
 *
 * The rules being defended are the ones that make a URL change safe to hand to a
 * device that may be standing at a dead server:
 *
 *  - A device only moves when the *new* server confirms it recognises it.
 *  - A server that does not know the device never causes a move (that would be a
 *    silent re-enrollment, which a URL change must never trigger).
 *  - An unreachable new device leaves the device exactly where it was.
 *  - Naming the current address is a no-op, not a reason to probe the network.
 */
class ConfigApplierTest {

    private val current = "https://old.example.com"

    private fun decide(
        server: String?,
        gateway: String? = null,
        probe: ProbeOutcome? = null,
        currentServer: String? = current,
    ) = ConfigApplier.decide(server, gateway, currentServer, probe)

    @Test
    fun movesWhenNewServerAuthenticatesTheDevice() {
        val outcome = decide(
            server = "https://new.example.com",
            probe = ProbeOutcome.Authenticated(gatewayUrl = "wss://gw.example.com"),
        )
        assertEquals(Outcome.Applied("https://new.example.com", "wss://gw.example.com"), outcome)
    }

    @Test
    fun movesWithoutGatewayWhenProbeOffersNone() {
        val outcome = decide(
            server = "https://new.example.com",
            probe = ProbeOutcome.Authenticated(gatewayUrl = null),
        )
        assertEquals(Outcome.Applied("https://new.example.com", null), outcome)
    }

    @Test
    fun refusesWhenNewServerDoesNotRecogniseTheDevice() {
        // The one outcome that must never move a device: a different Fleet that
        // does not know this identity. Moving would abandon a working enrollment.
        val outcome = decide(server = "https://new.example.com", probe = ProbeOutcome.Rejected(401))
        assertTrue("expected a refusal, got $outcome", outcome is Outcome.Refused)
    }

    @Test
    fun refusalReasonNamesTheEnrollmentTrap() {
        val outcome = decide(server = "https://new.example.com", probe = ProbeOutcome.Rejected(403))
        val reason = (outcome as Outcome.Refused).reason
        assertTrue("reason should mention enrollment: $reason", reason.contains("enrollment"))
    }

    @Test
    fun refusesWhenNewServerIsUnreachable() {
        val outcome = decide(
            server = "https://new.example.com",
            probe = ProbeOutcome.Unreachable("connection refused"),
        )
        assertTrue(outcome is Outcome.Refused)
    }

    @Test
    fun refusesWhenNoProbeWasMade() {
        // Moving to a new server without ever asking it is never allowed.
        val outcome = decide(server = "https://new.example.com", probe = null)
        assertTrue(outcome is Outcome.Refused)
    }

    @Test
    fun namingTheCurrentAddressIsANoOp() {
        assertEquals(Outcome.NoChange, decide(server = current, probe = null))
    }

    @Test
    fun currentAddressComparisonIgnoresTrailingSlash() {
        // The stored URL is kept without a trailing slash; a payload that adds one
        // still names the same server and must not trigger a move or a probe.
        assertEquals(Outcome.NoChange, decide(server = "$current/", probe = null))
    }

    @Test
    fun currentAddressComparisonIgnoresCase() {
        assertEquals(Outcome.NoChange, decide(server = "https://OLD.example.com", probe = null))
    }

    @Test
    fun gatewayOnlyUpdateDoesNotProbe() {
        // No server change, so the network is not touched; the gateway is applied.
        val outcome = decide(server = null, gateway = "wss://gw.example.com", probe = null)
        assertEquals(Outcome.Applied(current, "wss://gw.example.com"), outcome)
    }

    @Test
    fun gatewayOnlyUpdateWithSameServerAppliesGateway() {
        val outcome = decide(server = current, gateway = "wss://gw2.example.com", probe = null)
        assertEquals(Outcome.Applied(current, "wss://gw2.example.com"), outcome)
    }

    @Test
    fun payloadWithNeitherServerNorGatewayIsANoOp() {
        assertEquals(Outcome.NoChange, decide(server = null, gateway = null, probe = null))
    }

    @Test
    fun probeGatewayIsUsedWhenPayloadOmitsOne() {
        // The payload moved the server but said nothing about the gateway; the
        // value the new server handed back during the probe fills the gap.
        val outcome = decide(
            server = "https://new.example.com",
            gateway = null,
            probe = ProbeOutcome.Authenticated(gatewayUrl = "wss://from-probe.example.com"),
        )
        assertEquals(Outcome.Applied("https://new.example.com", "wss://from-probe.example.com"), outcome)
    }

    @Test
    fun payloadGatewayWinsOverProbeGateway() {
        // An explicit gateway in the signed payload is authoritative; the probe's
        // value is only a fallback.
        val outcome = decide(
            server = "https://new.example.com",
            gateway = "wss://explicit.example.com",
            probe = ProbeOutcome.Authenticated(gatewayUrl = "wss://from-probe.example.com"),
        )
        assertEquals(Outcome.Applied("https://new.example.com", "wss://explicit.example.com"), outcome)
    }

    @Test
    fun failedProbeCannotCommitEvenWhenASignedGatewayIsPresent() {
        val outcome = decide(
            server = "https://new.example.com/",
            gateway = "wss://new-gateway.example.com",
            probe = ProbeOutcome.Unreachable("timeout"),
        )
        assertEquals(Outcome.Refused("the new server could not be reached: timeout"), outcome)
    }

    @Test
    fun authorizationFailuresNameTheHttpCodeAndNeverMoveEndpoints() {
        for (code in listOf(401, 403)) {
            val outcome = decide(
                server = "https://new.example.com",
                gateway = "wss://new-gateway.example.com",
                probe = ProbeOutcome.Rejected(code),
            )
            assertEquals(Outcome.Refused("the new server does not recognise this device " +
                "(HTTP $code); moving it would need a new enrollment, which is not done automatically"), outcome)
        }
    }

    @Test
    fun gatewayOnlyUpdateRetainsCurrentServerAndExplicitGateway() {
        assertEquals(Outcome.Applied(current, "wss://new-gateway.example.com"),
            decide(server = null, gateway = "wss://new-gateway.example.com",
                probe = ProbeOutcome.Rejected(403)))
    }
}
