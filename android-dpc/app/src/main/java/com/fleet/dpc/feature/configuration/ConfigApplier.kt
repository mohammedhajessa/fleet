package com.fleet.dpc.feature.configuration

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.fleet.dpc.core.network.DpcApi
import com.fleet.dpc.core.network.HttpError
import com.fleet.dpc.core.persistence.DpcConfig
import org.json.JSONObject

/**
 * Applies a validated configuration update, and is the part that decides whether
 * the device actually moves.
 *
 * [ConfigUpdate] answers "is this URI authentic and well-formed". This answers
 * "should the device bet its connection on it" -- and the rule is that it moves
 * only when the *new* server confirms it recognises this device's existing
 * identity. That single check is what makes the whole feature safe:
 *
 *  - A moved Fleet (same database, new address) still knows the device's
 *    identifier and secret, so the probe succeeds and the device moves.
 *  - A *different* Fleet does not, so the probe is refused, and the device stays
 *    where it is. It is never silently re-enrolled against a server it cannot
 *    authenticate to -- re-enrollment is a separate, explicitly authorized
 *    operation, never a side effect of a URL change.
 *  - An unreachable server fails the probe, and the device keeps its last known
 *    working address rather than committing to a dead one.
 *
 * The commit happens only after a successful probe, so there is no window where a
 * bad address is written and has to be rolled back. "Rollback" here is simply
 * *not committing*.
 */
object ConfigApplier {

    private const val TAG = "ConfigApplier"

    /** What the probe of the candidate server came back with. */
    sealed class ProbeOutcome {
        /** The candidate server authenticated this device's existing credentials. */
        data class Authenticated(val gatewayUrl: String?) : ProbeOutcome()

        /** The server answered but does not recognise this device (401/403). */
        data class Rejected(val httpStatus: Int) : ProbeOutcome()

        /** The server could not be reached, or answered something unusable. */
        data class Unreachable(val reason: String) : ProbeOutcome()
    }

    /** The decision, separated from Android so it is testable on the JVM. */
    sealed class Outcome {
        /** Endpoints were committed; the device now points at the new address. */
        data class Applied(val serverUrl: String?, val gatewayUrl: String?) : Outcome()

        /** Nothing to do: the payload named the address the device already uses. */
        object NoChange : Outcome()

        /** Refused; the device keeps its current, working configuration. */
        data class Refused(val reason: String) : Outcome()
    }

    /**
     * Decides the outcome of a configuration move, without touching any state.
     *
     * Pure so the interesting cases -- same-address no-op, a rejected identity, an
     * unreachable server -- can be asserted against plain values rather than a
     * device. `candidateServer` null means the payload carried no server change.
     */
    fun decide(
        candidateServer: String?,
        candidateGateway: String?,
        currentServer: String?,
        probe: ProbeOutcome?,
    ): Outcome {
        val normalizedCandidate = candidateServer?.trimEnd('/')
        val serverChanged = normalizedCandidate != null &&
            !normalizedCandidate.equals(currentServer?.trimEnd('/'), ignoreCase = true)

        if (!serverChanged) {
            // A gateway-only update, or a payload naming the current address. The
            // gateway is learned from the heartbeat anyway, so this is a no-op the
            // caller may still choose to record; there is nothing to probe.
            return if (candidateGateway != null) {
                Outcome.Applied(normalizedCandidate ?: currentServer, candidateGateway)
            } else {
                Outcome.NoChange
            }
        }

        // The device is being moved to a new server. Only a successful probe may
        // commit it.
        return when (probe) {
            is ProbeOutcome.Authenticated ->
                Outcome.Applied(normalizedCandidate, candidateGateway ?: probe.gatewayUrl)

            is ProbeOutcome.Rejected ->
                Outcome.Refused(
                    "the new server does not recognise this device " +
                        "(HTTP ${probe.httpStatus}); moving it would need a new " +
                        "enrollment, which is not done automatically",
                )

            is ProbeOutcome.Unreachable ->
                Outcome.Refused("the new server could not be reached: ${probe.reason}")

            // A moved server always requires a probe; reaching here without one is
            // a programming error, and refusing is the safe answer.
            null -> Outcome.Refused("no probe was made against the new server")
        }
    }

    /**
     * Runs a validated update against live state: probe, then commit or refuse.
     *
     * The probe posts a heartbeat to the candidate server using the credentials
     * already on the device. Success means that server accepts this device, so the
     * move is safe. [onApplied] is invoked only after a successful commit, so the
     * caller can restart the heartbeat loop and file channel against the new
     * address without ever doing so on a refused update.
     */
    fun apply(
        context: Context,
        validated: ConfigUpdate.Validated,
        prefs: SharedPreferences = prefsFor(context),
        probe: (String) -> ProbeOutcome = { realProbe(context, it) },
        onApplied: (Outcome.Applied) -> Unit = {},
    ): Outcome {
        if (!DpcConfig.isEnrolled(context)) {
            return Outcome.Refused("this device is not enrolled; nothing to re-point")
        }

        val currentServer = DpcConfig.serverUrl(context)
        val outcome = decide(
            candidateServer = validated.serverUrl,
            candidateGateway = validated.gatewayUrl,
            currentServer = currentServer,
            probe = if (validated.serverUrl != null) probe(validated.serverUrl) else null,
        )

        when (outcome) {
            is Outcome.Applied -> {
                DpcConfig.updateEndpoints(context, outcome.serverUrl, outcome.gatewayUrl)
                // Recorded only on success, so a refused URI can be presented
                // again later without being mistaken for an applied one, and an
                // applied one can never be replayed.
                DpcConfig.recordConfigApplied(prefs, validated.nonce, validated.iat)
                Log.w(
                    TAG,
                    "configuration applied: server=${outcome.serverUrl} " +
                        "gateway=${outcome.gatewayUrl} (was $currentServer)",
                )
                onApplied(outcome)
            }

            is Outcome.Refused -> Log.w(TAG, "configuration refused: ${outcome.reason}")
            Outcome.NoChange -> Log.i(TAG, "configuration named the current address; no change")
        }
        return outcome
    }

    /**
     * The real probe: a heartbeat to the candidate server with the device's
     * existing credentials.
     *
     * Deliberately minimal -- only the fields authentication needs -- so the probe
     * is cheap and does not push a full vitals payload at a server that may turn
     * out not to be this device's. A 401/403 is treated as "this server does not
     * know this device", which is the one outcome that must never cause a move.
     */
    private fun realProbe(context: Context, serverUrl: String): ProbeOutcome {
        val deviceId = DpcConfig.deviceIdentifier(context)
        val secret = DpcConfig.secret(context)
        if (deviceId.isNullOrBlank() || secret.isNullOrBlank()) {
            return ProbeOutcome.Unreachable("this device has no stored credentials")
        }
        return try {
            val body = JSONObject()
                .put("device_identifier", deviceId)
                .put("secret", secret)
            val resp = DpcApi.post(
                serverUrl.trimEnd('/'),
                "/api/v1/fleet/android_dpc/heartbeat",
                body,
            )
            ProbeOutcome.Authenticated(
                gatewayUrl = resp.optString("gateway_url").takeIf { it.isNotBlank() },
            )
        } catch (e: HttpError) {
            if (e.code == 401 || e.code == 403) {
                ProbeOutcome.Rejected(e.code)
            } else {
                ProbeOutcome.Unreachable("HTTP ${e.code}")
            }
        } catch (e: Exception) {
            ProbeOutcome.Unreachable(e.message ?: e.javaClass.simpleName)
        }
    }

    // Split out so tests can pass a map-backed store without an Android Context.
    private fun prefsFor(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences("fleet_dpc", Context.MODE_PRIVATE)
}
