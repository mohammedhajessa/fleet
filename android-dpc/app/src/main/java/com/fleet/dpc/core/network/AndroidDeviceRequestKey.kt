package com.fleet.dpc.core.network

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.spec.ECGenParameterSpec

/** Reopens an app-owned key without exporting private key material. */
internal object AndroidDeviceRequestKey {
    private const val PROVIDER = "AndroidKeyStore"
    private val aliasPattern = Regex("fleet_dpc_request_[A-Za-z0-9_-]{1,64}")
    private val fingerprintPattern = Regex("[a-f0-9]{64}")

    fun load(binding: String): DeviceRequestSigner {
        val (alias, keyId) = binding.split(':', limit = 2).also {
            require(it.size == 2 && fingerprintPattern.matches(it[1])) { "Invalid reporting key binding" }
        }
        return open(alias, keyId)
    }

    @Synchronized
    fun open(alias: String, expectedKeyId: String?): DeviceRequestSigner {
        require(aliasPattern.matches(alias)) { "Invalid reporting key alias" }
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        if (!store.containsAlias(alias)) {
            // Only a draft without a recorded fingerprint can generate a key.
            // If an approved key was lost, do not replace it silently.
            check(expectedKeyId == null) { "Reporting key unavailable" }
            val params = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build()
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).apply {
                initialize(params)
            }.generateKeyPair()
        }
        val key = store.getKey(alias, null) as? PrivateKey ?: error("Reporting key unavailable")
        val publicKey = store.getCertificate(alias)?.publicKey ?: error("Reporting certificate unavailable")
        return DeviceRequestSigner(key, publicKey).also {
            check(expectedKeyId == null || it.keyId == expectedKeyId) { "Reporting key does not match enrolled identity" }
        }
    }
}
