package com.fleet.dpc.feature.configuration

import android.content.Context
import android.content.SharedPreferences
import com.fleet.dpc.BuildConfig
import com.fleet.dpc.core.network.AndroidDeviceRequestKey
import com.fleet.dpc.core.network.DeviceRequestSigner
import com.fleet.dpc.core.network.HeartbeatHttp
import com.fleet.dpc.core.network.HttpError
import com.fleet.dpc.core.persistence.DpcConfig
import com.fleet.dpc.feature.heartbeat.WakeSignals
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.ByteString.Companion.encodeUtf8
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
 *    identifier and approved signing key, so the probe succeeds and the device moves.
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
            normalizedCandidate.toHttpUrlOrNull() != currentServer?.trimEnd('/')?.toHttpUrlOrNull()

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
     * The candidate must prove it holds the existing binding before the endpoint
     * and replay guard can change. Reads from the former server are unnecessary.
     */
    fun apply(
        context: Context,
        validated: ConfigUpdate.Validated,
        onApplied: (Outcome.Applied) -> Unit = {},
    ): Outcome {
        val prefs = context.applicationContext.getSharedPreferences("fleet_dpc", Context.MODE_PRIVATE)
        val outcome = apply(prefs, validated, HeartbeatHttp(), AndroidDeviceRequestKey::load)
        if (outcome is Outcome.Applied) {
            WakeSignals.request()
            onApplied(outcome)
        }
        return outcome
    }

    internal fun applyCommand(
        context: Context,
        uuid: String,
        wire: JSONObject,
        onApplied: (Outcome.Applied) -> Unit,
    ) {
        val prefs = context.applicationContext.getSharedPreferences("fleet_dpc", Context.MODE_PRIVATE)
        when (val outcome = applyCommand(prefs, uuid, wire, BuildConfig.CONFIG_UPDATE_PUBLIC_KEY,
            HeartbeatHttp(), AndroidDeviceRequestKey::load)) {
            is Outcome.Applied -> {
                WakeSignals.request()
                onApplied(outcome)
            }
            is Outcome.Refused -> error("config_update refused: ${outcome.reason}")
            Outcome.NoChange -> Unit
        }
    }

    internal fun applyCommand(
        prefs: SharedPreferences,
        uuid: String,
        wire: JSONObject,
        publicKey: String,
        http: HeartbeatHttp,
        loadKey: (String) -> DeviceRequestSigner,
    ): Outcome {
        val binding = DpcConfig.endpointBinding(prefs)
            ?: return Outcome.Refused("a confirmed reporting key is required to change endpoints")
        val payload = wire.getString("payload")
        val signature = wire.getString("sig")
        require(UUID.fromString(uuid).toString() == uuid && payload.length in 1..6144 && signature.length in 1..128)
        // A redelivery after a lost result must acknowledge only the exact
        // command and signed envelope committed with the address.
        val receipt = "$uuid\n$payload\n$signature".encodeUtf8().sha256().hex()
        if (DpcConfig.configCommandAcknowledged(prefs, receipt)) return Outcome.NoChange
        val validated = ConfigUpdate.parseAndValidate(
            payload, signature, publicKey, System.currentTimeMillis() / 1000L,
            seenNonces = DpcConfig.appliedConfigNonces(prefs),
            lastAppliedIat = DpcConfig.lastAppliedConfigIat(prefs),
            currentDeviceIdentifier = binding.device,
        )
        return apply(prefs, validated, http, loadKey, commandReceipt = receipt)
    }

    internal fun apply(
        prefs: SharedPreferences,
        validated: ConfigUpdate.Validated,
        http: HeartbeatHttp,
        loadKey: (String) -> DeviceRequestSigner,
    ): Outcome = apply(prefs, validated, http, loadKey, commandReceipt = null)

    private fun apply(
        prefs: SharedPreferences,
        validated: ConfigUpdate.Validated,
        http: HeartbeatHttp,
        loadKey: (String) -> DeviceRequestSigner,
        commandReceipt: String?,
    ): Outcome {
        val binding = DpcConfig.endpointBinding(prefs)
            ?: return Outcome.Refused("a confirmed reporting key is required to change endpoints")
        if (DpcConfig.rotationNeedsResume(prefs)) return Outcome.Refused("finish reporting key rotation before changing endpoints")
        if (validated.deviceIdentifier != binding.device || validated.iat <= 0 ||
            validated.exp <= validated.iat || validated.exp <= System.currentTimeMillis() / 1000L ||
            validated.iat <= DpcConfig.lastAppliedConfigIat(prefs) ||
            validated.nonce in DpcConfig.appliedConfigNonces(prefs)
        ) return Outcome.Refused("configuration is out of scope, expired or already superseded")

        val server = validated.serverUrl
        val candidate = server?.toHttpUrlOrNull()
        if (server != null && (candidate == null || !candidate.isHttps || candidate.username.isNotEmpty() ||
                candidate.password.isNotEmpty() || candidate.query != null || candidate.fragment != null)
        ) return Outcome.Refused("candidate must be an HTTPS address without credentials, query or fragment")
        val gateway = validated.gatewayUrl
        if (gateway != null && !(gateway.startsWith("wss://", ignoreCase = true) ||
                gateway.startsWith("https://", ignoreCase = true))) {
            return Outcome.Refused("candidate gateway must use TLS")
        }
        val outcome = decide(
            candidateServer = candidate?.toString()?.trimEnd('/'),
            candidateGateway = gateway,
            currentServer = binding.server,
            probe = if (candidate != null && candidate != binding.server.toHttpUrlOrNull()) {
                probeBinding(http, candidate.toString(), binding, loadKey)
            } else null,
        )
        if (outcome is Outcome.Refused) return outcome
        val applied = outcome as? Outcome.Applied
        if (!DpcConfig.commitEndpointUpdate(
                prefs, binding, applied?.serverUrl, applied?.gatewayUrl,
                validated.nonce, validated.iat, validated.exp, commandReceipt,
            )
        ) {
            return Outcome.Refused("configuration changed or could not be saved")
        }
        return outcome
    }

    private fun probeBinding(
        http: HeartbeatHttp,
        serverUrl: String,
        binding: DpcConfig.EndpointBinding,
        loadKey: (String) -> DeviceRequestSigner,
    ): ProbeOutcome {
        return try {
            val signer = loadKey(binding.signingBinding)
            val receipt = http.post(serverUrl, HeartbeatHttp.VERIFY_BINDING,
                JSONObject().put("enrollment_id", binding.device), signer)
            val uuid = receipt.getString("host_uuid")
            check(UUID.fromString(uuid).toString() == uuid && (binding.hostUuid == null || binding.hostUuid == uuid) &&
                receipt.getString("key_id") == signer.keyId &&
                receipt.getString("management_mode") == binding.mode)
            ProbeOutcome.Authenticated(gatewayUrl = null)
        } catch (e: HttpError) {
            if (e.code == 401 || e.code == 403) {
                ProbeOutcome.Rejected(e.code)
            } else {
                ProbeOutcome.Unreachable("HTTP ${e.code}")
            }
        } catch (_: Exception) {
            ProbeOutcome.Unreachable("could not verify the enrolled device binding")
        }
    }
}
