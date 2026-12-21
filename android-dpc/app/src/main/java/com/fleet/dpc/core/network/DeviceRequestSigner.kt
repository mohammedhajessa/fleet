package com.fleet.dpc.core.network

import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import okhttp3.HttpUrl
import okhttp3.Request
import okio.ByteString.Companion.toByteString

/** Signs the exact bytes transmitted by the control-plane HTTP client. */
internal class DeviceRequestSigner(private val privateKey: PrivateKey, publicKey: PublicKey) {
    init {
        require(publicKey is ECPublicKey && publicKey.params.curve.field.fieldSize == 256)
    }

    val keyId: String = publicKey.encoded.toByteString().sha256().hex()
    val publicKeySpki: String = publicKey.encoded.toByteString().base64()

    fun sign(request: Request.Builder, url: HttpUrl, body: ByteArray) {
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
            url.query == null && url.fragment == null && url.encodedPath.matches(unescapedPath)) {
            "Invalid signed reporting endpoint"
        }
        val host = if (':' in url.host) "[${url.host}]" else url.host
        val authority = if (url.port == 443) host else "$host:${url.port}"
        val contentDigest = "sha-256=:${body.toByteString().sha256().base64()}:"
        val created = System.currentTimeMillis() / 1000
        val nonce = ByteArray(16).also(random::nextBytes).toByteString().base64Url().trimEnd('=')
        val components = """("@method" "@authority" "@path" "@query" "content-type" "content-digest")"""
        val params = "$components;created=$created;expires=${created + 60};nonce=\"$nonce\";keyid=\"$keyId\""
        val base = """
            "@method": POST
            "@authority": $authority
            "@path": ${url.encodedPath}
            "@query": ?
            "content-type": $CONTENT_TYPE
            "content-digest": $contentDigest
            "@signature-params": $params
        """.trimIndent()
        val der = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(base.toByteArray(Charsets.UTF_8))
            sign()
        }
        val signature = p256SignatureBytes(der).toByteString().base64()
        request.header("Content-Digest", contentDigest)
            .header("Signature-Input", "dpc=$params")
            .header("Signature", "dpc=:$signature:")
    }

    /** Signs a bodyless HTTPS GET request using the canonical RFC 9421 GET profile. */
    fun signGet(request: Request.Builder, url: HttpUrl) {
        signGetHeaders(url).forEach { (name, value) -> request.header(name, value) }
    }

    /** Produces RFC 9421 GET signature headers for HttpURLConnection-based streaming transfers. */
    fun signGetHeaders(url: HttpUrl): Map<String, String> {
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
            url.query == null && url.fragment == null && url.encodedPath.matches(unescapedPath)) {
            "Invalid signed reporting endpoint"
        }
        val host = if (':' in url.host) "[${url.host}]" else url.host
        val authority = if (url.port == 443) host else "$host:${url.port}"
        val created = System.currentTimeMillis() / 1000
        val nonce = ByteArray(16).also(random::nextBytes).toByteString().base64Url().trimEnd('=')
        val components = """("@method" "@authority" "@path" "@query")"""
        val params = "$components;created=$created;expires=${created + 60};nonce=\"$nonce\";keyid=\"$keyId\""
        val base = """
            "@method": GET
            "@authority": $authority
            "@path": ${url.encodedPath}
            "@query": ?
            "@signature-params": $params
        """.trimIndent()
        val der = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(base.toByteArray(Charsets.UTF_8))
            sign()
        }
        val signature = p256SignatureBytes(der).toByteString().base64()
        return mapOf(
            "Signature-Input" to "dpc=$params",
            "Signature" to "dpc=:$signature:",
        )
    }

    companion object {
        const val CONTENT_TYPE = "application/json"
        private val random = SecureRandom()
        private val unescapedPath = Regex("/[A-Za-z0-9._~/-]*")
    }
}

/** JCA emits two DER integers; RFC 9421 requires the fixed-width r || s encoding. */
internal fun p256SignatureBytes(der: ByteArray): ByteArray {
    fun invalid(): Nothing = error("Invalid P-256 signature encoding")
    if (der.size !in 8..72 || der[0] != 0x30.toByte() || der[1].toInt() != der.size - 2) invalid()
    val encoded = ByteArray(64)
    var index = 2
    for (offset in listOf(0, 32)) {
        if (index + 2 >= der.size || der[index++] != 0x02.toByte()) invalid()
        val length = der[index++].toInt()
        if (length !in 1..33 || index + length > der.size || der[index] < 0) invalid()
        val end = index + length
        if (length > 1 && der[index] == 0.toByte()) {
            if (der[index + 1] >= 0) invalid()
            index++
        }
        val width = end - index
        if (width > 32) invalid()
        der.copyInto(encoded, offset + 32 - width, index, end)
        index = end
    }
    if (index != der.size) invalid()
    return encoded
}
