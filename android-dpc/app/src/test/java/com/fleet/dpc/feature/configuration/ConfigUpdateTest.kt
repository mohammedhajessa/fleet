package com.fleet.dpc.feature.configuration

import com.fleet.dpc.feature.configuration.ConfigUpdate
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the signed configuration-update path.
 *
 * Every test signs a real payload with a real P-256 key, so the "accepts a
 * genuine update" case exercises the same verification a device runs rather than
 * a stubbed signature. The rejection cases each remove or corrupt exactly one
 * thing, so a passing test says which rule held.
 *
 * ECDSA signatures are non-deterministic (a fresh nonce per signature), so
 * tests never compare two signatures for equality; they verify or they do not.
 */
class ConfigUpdateTest {

    private val keyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    // The trust anchor travels as base64url, exactly like the payload and the
    // signature, so every opaque blob in the URI uses one alphabet. Standard
    // Base64 here would put + / = into a string production decodes as base64url
    // and reject.
    private val publicDerB64 = ConfigUpdate.b64urlEncode(keyPair.public.encoded)

    private fun sign(payload: ByteArray): String {
        val s = Signature.getInstance("SHA256withECDSA")
        s.initSign(keyPair.private)
        s.update(payload)
        return ConfigUpdate.b64urlEncode(s.sign())
    }

    /** Builds a signed, valid payload and returns its (payload, sig) pair. */
    private fun signedPayload(mutate: (JSONObject) -> Unit = {}): Pair<String, String> {
        val body = JSONObject()
            .put("v", ConfigUpdate.SCHEMA_VERSION)
            .put("server_url", "https://new.example.com")
            .put("nonce", "n-${System.nanoTime()}")
            .put("iat", 1_000L)
            .put("exp", 100_000L)
        mutate(body)
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        return ConfigUpdate.b64urlEncode(bytes) to sign(bytes)
    }

    private fun validate(
        payload: String,
        sig: String,
        key: String = publicDerB64,
        now: Long = 5_000L,
        org: String? = null,
        seen: Set<String> = emptySet(),
        lastIat: Long = 0L,
        deviceId: String? = null,
    ) = ConfigUpdate.parseAndValidate(payload, sig, key, now, org, seen, lastIat, deviceId)

    // --- happy path -----------------------------------------------------

    @Test
    fun acceptsAGenuineSignedUpdate() {
        val (p, s) = signedPayload()
        val result = validate(p, s)
        assertEquals("https://new.example.com", result.serverUrl)
        assertTrue(result.nonce.startsWith("n-"))
        assertEquals(1_000L, result.iat)
        assertEquals(100_000L, result.exp)
    }

    // --- device binding -------------------------------------------------

    @Test
    fun acceptsAnUpdateBoundToThisDevice() {
        val (p, s) = signedPayload { it.put("device_identifier", "android-abc") }
        assertEquals("https://new.example.com", validate(p, s, deviceId = "android-abc").serverUrl)
    }

    @Test
    fun refusesAnUpdateBoundToADifferentDevice() {
        // A URI minted for one device must be worthless on another, so one leaked
        // link cannot be used to redirect somebody else's hardware.
        val (p, s) = signedPayload { it.put("device_identifier", "android-abc") }
        assertThrows(ConfigUpdate.ValidationException::class.java) {
            validate(p, s, deviceId = "android-xyz")
        }
    }

    @Test
    fun refusesABoundUpdateOnADeviceWithNoIdentity() {
        val (p, s) = signedPayload { it.put("device_identifier", "android-abc") }
        assertThrows(ConfigUpdate.ValidationException::class.java) { validate(p, s, deviceId = null) }
    }

    @Test
    fun acceptsAnUnboundUpdateOnAnyDevice() {
        // A batch migration mints one URI for many devices, so naming no device
        // must stay valid everywhere.
        val (p, s) = signedPayload()
        assertEquals("https://new.example.com", validate(p, s, deviceId = "android-xyz").serverUrl)
    }

    @Test
    fun acceptsGatewayOnlyUpdate() {
        val (p, s) = signedPayload().let { (p, s) ->
            val body = JSONObject(String(ConfigUpdate.b64urlDecode(p), Charsets.UTF_8))
            body.remove("server_url")
            body.put("gateway_url", "wss://gw.example.com")
            val bytes = body.toString().toByteArray(Charsets.UTF_8)
            ConfigUpdate.b64urlEncode(bytes) to sign(bytes)
        }
        val result = validate(p, s)
        assertEquals("wss://gw.example.com", result.gatewayUrl)
        assertEquals(null, result.serverUrl)
    }

    @Test
    fun trailingSlashIsTrimmedFromServerUrl() {
        val (p, s) = signedPayload { it.put("server_url", "https://new.example.com/") }
        assertEquals("https://new.example.com", validate(p, s).serverUrl)
    }

    // --- signature ------------------------------------------------------

    @Test
    fun refusesTamperedPayload() {
        val (p, s) = signedPayload()
        val body = JSONObject(String(ConfigUpdate.b64urlDecode(p), Charsets.UTF_8))
        body.put("server_url", "https://attacker.example.com")
        val tampered = ConfigUpdate.b64urlEncode(body.toString().toByteArray(Charsets.UTF_8))
        // The payload is swapped but the signature is still the original one,
        // so verification must fail. This is the redirection attack the whole
        // feature exists to make impossible.
        assertThrows(ConfigUpdate.ValidationException::class.java) {
            validate(tampered, s)
        }
    }

    @Test
    fun refusesPayloadSignedByAnotherKey() {
        val attackerKey = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val body = JSONObject().put("v", 1).put("server_url", "https://evil.example.com")
            .put("nonce", "x").put("iat", 1L).put("exp", 100_000L)
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(attackerKey.private); update(bytes)
        }.let { ConfigUpdate.b64urlEncode(it.sign()) }
        assertThrows(ConfigUpdate.ValidationException::class.java) {
            validate(ConfigUpdate.b64urlEncode(bytes), sig)
        }
    }

    @Test
    fun refusesWhenKeyIsNotTheTrustAnchor() {
        val otherPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val otherB64 = ConfigUpdate.b64urlEncode(otherPair.public.encoded)
        val (p, s) = signedPayload()
        // Right key in the APK, but signature made by a different key.
        assertThrows(ConfigUpdate.ValidationException::class.java) { validate(p, s, key = otherB64) }
    }

    @Test
    fun refusesWhenNoSigningKeyIsConfigured() {
        val (p, s) = signedPayload()
        assertThrows(ConfigUpdate.ValidationException::class.java) { validate(p, s, key = "") }
    }

    // --- schema / version ----------------------------------------------

    @Test
    fun refusesUnknownSchemaVersion() {
        val (p, s) = signedPayload { it.put("v", 2) }
        assertThrows(ConfigUpdate.ValidationException::class.java) { validate(p, s) }
    }

    // --- expiry / replay -----------------------------------------------

    @Test
    fun refusesExpiredConfiguration() {
        val (p, s) = signedPayload { it.put("exp", 4_000L) }
        assertThrows(ConfigUpdate.ValidationException::class.java) { validate(p, s, now = 5_000L) }
    }

    @Test
    fun acceptsJustBeforeExpiry() {
        val (p, s) = signedPayload { it.put("exp", 4_000L) }
        assertEquals("https://new.example.com", validate(p, s, now = 3_999L).serverUrl)
    }

    @Test
    fun refusesConfigurationNotYetValid() {
        val (p, s) = signedPayload { it.put("iat", 50_000L) }
        assertThrows(ConfigUpdate.ValidationException::class.java) { validate(p, s, now = 5_000L) }
    }

    @Test
    fun allowsSmallClockSkewBehindIat() {
        // Device clock 100s behind the signer's iat; within the 300s allowance.
        val (p, s) = signedPayload { it.put("iat", 1_000L) }
        assertEquals("https://new.example.com", validate(p, s, now = 900L).serverUrl)
    }

    @Test
    fun refusesReplayOfAlreadyAppliedNonce() {
        val (p, s) = signedPayload { it.put("nonce", "seen-once") }
        assertThrows(ConfigUpdate.ValidationException::class.java) {
            validate(p, s, seen = setOf("seen-once"))
        }
    }

    @Test
    fun refusesRollbackToOlderConfiguration() {
        // A validly signed but older iat cannot undo a newer migration.
        val (p, s) = signedPayload { it.put("iat", 500L) }
        assertThrows(ConfigUpdate.ValidationException::class.java) {
            validate(p, s, now = 5_000L, lastIat = 900L)
        }
    }

    @Test
    fun acceptsFirstConfigurationWhenNoneApplied() {
        val (p, s) = signedPayload { it.put("iat", 500L) }
        assertEquals("https://new.example.com", validate(p, s, now = 5_000L, lastIat = 0L).serverUrl)
    }

    // --- org binding ----------------------------------------------------

    @Test
    fun refusesConfigurationForDifferentOrganization() {
        val (p, s) = signedPayload { it.put("org", "other-org") }
        assertThrows(ConfigUpdate.ValidationException::class.java) {
            validate(p, s, org = "my-org")
        }
    }

    @Test
    fun acceptsConfigurationForSameOrganization() {
        val (p, s) = signedPayload { it.put("org", "My-Org") }
        assertEquals("https://new.example.com", validate(p, s, org = "my-org").serverUrl)
    }

    // --- transport policy ----------------------------------------------

    @Test
    fun refusesPlainHttpServerUrl() {
        val (p, s) = signedPayload { it.put("server_url", "http://new.example.com") }
        assertThrows(ConfigUpdate.ValidationException::class.java) { validate(p, s) }
    }

    @Test
    fun acceptsWssGateway() {
        val (p, s) = signedPayload { it.put("gateway_url", "wss://gw.example.com") }
        assertEquals("wss://gw.example.com", validate(p, s).gatewayUrl)
    }

    // --- shape ----------------------------------------------------------

    @Test
    fun refusesPayloadWithNoTarget() {
        val (p, s) = signedPayload { it.remove("server_url") }
        assertThrows(ConfigUpdate.ValidationException::class.java) { validate(p, s) }
    }

    @Test
    fun refusesMissingNonce() {
        val (p, s) = signedPayload { it.remove("nonce") }
        assertThrows(ConfigUpdate.ValidationException::class.java) { validate(p, s) }
    }

    // --- base64url codec ------------------------------------------------

    @Test
    fun base64urlRoundTripsArbitraryBytes() {
        for (len in 0..64) {
            val data = ByteArray(len) { it.toByte() }
            val decoded = ConfigUpdate.b64urlDecode(ConfigUpdate.b64urlEncode(data))
            assertTrue("length $len", data.contentEquals(decoded))
        }
    }

    @Test
    fun base64urlUsesUrlSafeAlphabet() {
        // Bytes that would produce + and / in standard base64 must be - and _.
        val data = byteArrayOf(0xFB.toByte(), 0xFF.toByte(), 0xBF.toByte())
        val enc = ConfigUpdate.b64urlEncode(data)
        assertNotEquals(enc, Base64.getEncoder().encodeToString(data))
        assertTrue(enc.none { it == '+' || it == '/' || it == '=' })
    }

    @Test
    fun base64urlRejectsInvalidCharacter() {
        assertThrows(ConfigUpdate.ValidationException::class.java) {
            ConfigUpdate.b64urlDecode("abc\$def")
        }
    }
}
