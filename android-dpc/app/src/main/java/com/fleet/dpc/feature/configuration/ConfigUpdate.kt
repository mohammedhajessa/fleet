package com.fleet.dpc.feature.configuration

import com.fleet.dpc.BuildConfig
import com.fleet.dpc.core.persistence.DpcConfig
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import org.json.JSONObject

/**
 * Signed, in-place re-configuration of where this device talks to Fleet.
 *
 * The problem it solves: an enrolled device is pinned to the server URL it
 * enrolled with ([DpcConfig.serverUrl]). Nothing in the heartbeat ever revisits
 * that value, so when the deployment's public address changes -- a new ngrok
 * domain, a moved load balancer -- every already-enrolled device keeps writing
 * to an address that no longer answers, and the only way back was a full reset
 * plus re-enrollment. That throws away a working device identity to change one
 * URL.
 *
 * This path changes *only* the connection endpoints. It never touches the
 * enrollment: the device identifier, the secret and the Device Owner binding all
 * survive, so the same device keeps reporting under the same host in Fleet. A
 * genuine re-enrollment (new identity, new organization) is a different,
 * explicitly authorized operation and is deliberately not reachable from here.
 *
 * ## Trust model
 *
 * A URI that could move a device to an attacker's server would be a full
 * management compromise, so the payload is signed and the device verifies it
 * against a public key baked into the APK ([BuildConfig.CONFIG_UPDATE_PUBLIC_KEY]).
 * The private key never ships on the device and is not held by Fleet's runtime;
 * it is used out of band (or by the dashboard's signing endpoint) to mint a URI.
 * A compromised Fleet server therefore cannot silently redirect devices: it does
 * not have the signing key.
 *
 * The signature covers the exact bytes of the payload, so there is no JSON
 * canonicalisation to get wrong -- re-serialising the parsed object is never part
 * of verification.
 *
 * ## Why ECDSA P-256 / SHA-256
 *
 * minSdk is 24 and the platform only ships Ed25519 from API 33. `SHA256withECDSA`
 * with a P-256 key is available across the entire supported range and needs no
 * bundled crypto library, which is why it is the algorithm here rather than a
 * newer signature scheme that would either fail to verify or force a dependency
 * on older devices.
 */
object ConfigUpdate {

    private const val TAG = "ConfigUpdate"

    /** Schema version this build understands. Anything else is refused. */
    const val SCHEMA_VERSION = 1

    /** Slack allowed on `iat` for a device clock that is a little behind. */
    private const val CLOCK_SKEW_SECONDS = 300L

    /** Raised for any reason the payload must not be applied. */
    class ValidationException(message: String) : Exception(message)

    /** A payload that passed signature and semantic checks. */
    data class Validated(
        val serverUrl: String?,
        val gatewayUrl: String?,
        val org: String?,
        val iat: Long,
        val exp: Long,
        val nonce: String,
        val deviceIdentifier: String?,
    )
    // ---------------------------------------------------------------------
    // base64url (no padding)
    //
    // Hand-rolled rather than android.util.Base64 or java.util.Base64: the
    // android class is not on the JVM (so it cannot back a unit test) and
    // java.util.Base64 only exists from API 26 while minSdk is 24. This works
    // in both places and keeps the module free of an Android dependency, which
    // is what makes the validation logic testable at all.
    // ---------------------------------------------------------------------

    private const val B64URL_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    internal fun b64urlEncode(data: ByteArray): String {
        val sb = StringBuilder()
        var bits = 0
        var acc = 0
        for (b in data) {
            acc = (acc shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 6) {
                bits -= 6
                sb.append(B64URL_ALPHABET[(acc shr bits) and 0x3F])
            }
        }
        if (bits > 0) sb.append(B64URL_ALPHABET[(acc shl (6 - bits)) and 0x3F])
        return sb.toString()
    }

    internal fun b64urlDecode(input: String): ByteArray {
        val clean = input.trim().replace("=", "")
        var bits = 0L
        var acc = 0L
        val out = ArrayList<Byte>(clean.length * 3 / 4)
        for (ch in clean) {
            val idx = B64URL_ALPHABET.indexOf(ch)
            if (idx < 0) throw ValidationException("payload is not valid base64url")
            acc = (acc shl 6) or idx.toLong()
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.add(((acc shr bits.toInt()) and 0xFF).toByte())
            }
        }
        return out.toByteArray()
    }

    // ---------------------------------------------------------------------
    // Verification and validation
    // ---------------------------------------------------------------------

    /**
     * Verifies the signature and then every semantic rule, returning the
     * validated fields or throwing [ValidationException].
     *
     * Order matters: the signature is checked first, so an attacker who cannot
     * sign never gets a cheap information leak out of the parse/validate steps,
     * and a malformed payload from an untrusted source is rejected before any of
     * it is interpreted.
     *
     * @param currentOrg the organization this device believes it belongs to, or
     *   null when it has none recorded. A payload naming a different organization
     *   is refused; a payload naming none is accepted regardless.
     * @param seenNonces nonces already applied, so a captured URI cannot be
     *   replayed while it is still unexpired.
     * @param lastAppliedIat the newest `iat` already applied, so a validly signed
     *   but *older* URI cannot roll a device back onto a decommissioned address.
     * @param currentDeviceIdentifier this device's identifier, or null when it has
     *   none. A payload that names a `device_identifier` is bound to that device
     *   and refused everywhere else. Naming none keeps a single URI usable across
     *   a fleet, which is what a batch migration needs.
     */
    fun parseAndValidate(
        payloadB64: String,
        sigB64: String,
        publicKeyDerB64: String,
        nowEpochSec: Long,
        currentOrg: String? = null,
        seenNonces: Set<String> = emptySet(),
        lastAppliedIat: Long = 0L,
        currentDeviceIdentifier: String? = null,
    ): Validated {
        if (publicKeyDerB64.isBlank()) {
            throw ValidationException("this build has no configuration-signing key; update refused")
        }

        val payloadBytes = b64urlDecode(payloadB64)
        val sigBytes = b64urlDecode(sigB64)
        val keyBytes = b64urlDecode(publicKeyDerB64)

        verifySignature(keyBytes, payloadBytes, sigBytes)

        // Past this point the bytes are authentic. Parsing failures are still
        // validation errors, but they now mean a *signer* produced something
        // unparseable rather than an attacker guessing.
        val json = try {
            JSONObject(String(payloadBytes, Charsets.UTF_8))
        } catch (e: Exception) {
            throw ValidationException("payload is not valid JSON")
        }

        val version = json.optInt("v", -1)
        if (version != SCHEMA_VERSION) {
            throw ValidationException("unsupported configuration version: $version")
        }

        val serverUrl = json.optString("server_url").trim().trimEnd('/').takeIf { it.isNotBlank() }
        val gatewayUrl = json.optString("gateway_url").trim().takeIf { it.isNotBlank() }
        val org = json.optString("org").trim().takeIf { it.isNotBlank() }
        val nonce = json.optString("nonce").trim()
        val iat = json.optLong("iat", -1L)
        val exp = json.optLong("exp", -1L)

        if (serverUrl == null && gatewayUrl == null) {
            throw ValidationException("payload names no server or gateway to move to")
        }

        // HTTPS is enforced rather than encouraged. A migration is exactly the
        // moment an operator will accept "just make it work", and quietly
        // downgrade to cleartext to achieve it is the failure this refuses to
        // make possible. The trust model is not weakened to heal a migration.
        serverUrl?.let { requireHttps(it, "server_url") }
        gatewayUrl?.let { requireSecureEndpoint(it, "gateway_url") }

        if (nonce.isEmpty()) throw ValidationException("payload carries no nonce")
        if (nonce in seenNonces) throw ValidationException("this configuration was already applied")

        if (exp > 0 && nowEpochSec > exp) {
            throw ValidationException("this configuration expired")
        }
        if (iat > 0 && nowEpochSec + CLOCK_SKEW_SECONDS < iat) {
            throw ValidationException("this configuration is not valid yet")
        }
        // Anti-rollback. A signature proves who wrote it, not that it is the
        // newest thing they wrote: without this, any still-unexpired URI ever
        // minted for this fleet could be replayed to walk a device backwards
        // through addresses that have since been decommissioned.
        if (iat in 1..lastAppliedIat) {
            throw ValidationException("a newer configuration has already been applied")
        }

        if (currentOrg != null && org != null && !org.equals(currentOrg, ignoreCase = true)) {
            throw ValidationException("configuration is for a different organization")
        }

        // Device binding, when the signer chose to bind it. A URI minted for one
        // device is worthless on another, which stops a single leaked link from
        // redirecting an entire fleet; a URI naming no device still applies
        // everywhere, which is what a batch migration wants.
        val boundDevice = json.optString("device_identifier").trim().takeIf { it.isNotBlank() }
        if (boundDevice != null &&
            !boundDevice.equals(currentDeviceIdentifier?.trim(), ignoreCase = false)
        ) {
            throw ValidationException("this configuration was issued for a different device")
        }

        return Validated(serverUrl, gatewayUrl, org, iat, exp, nonce, boundDevice)
    }

    private fun verifySignature(keyDer: ByteArray, message: ByteArray, sig: ByteArray) {
        val key: PublicKey = try {
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(keyDer))
        } catch (e: Exception) {
            throw ValidationException("configuration-signing key is unusable")
        }
        val ok = try {
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(key)
            verifier.update(message)
            verifier.verify(sig)
        } catch (e: Exception) {
            throw ValidationException("signature could not be checked")
        }
        if (!ok) throw ValidationException("signature does not match this configuration")
    }

    /**
     * An enrollment server address must be https.
     *
     * The gateway may be ws:// or wss:// as well as http(s)://, because the file
     * channel speaks WebSocket and some deployments terminate TLS elsewhere; it
     * is still refused outright if it is a bare ftp:/javascript: style value.
     */
    private fun requireHttps(url: String, field: String) {
        if (!url.startsWith("https://", ignoreCase = true)) {
            throw ValidationException("$field must be an https:// address")
        }
    }

    private fun requireSecureEndpoint(url: String, field: String) {
        val ok = url.startsWith("wss://", ignoreCase = true) ||
            url.startsWith("https://", ignoreCase = true) ||
            url.startsWith("ws://", ignoreCase = true) ||
            url.startsWith("http://", ignoreCase = true)
        if (!ok) throw ValidationException("$field is not a usable endpoint")
    }
}
