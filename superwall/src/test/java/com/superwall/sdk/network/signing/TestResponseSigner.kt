package com.superwall.sdk.network.signing

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

/**
 * Signs responses as the backend does (superwall/paywall-next `packages/response-signing`), with
 * a throwaway root and signing key, so tests can sign whatever request a local server receives.
 */
internal class TestResponseSigner(
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    private val root = generate()
    private val signingKey = generate()

    /** The root's 65-byte uncompressed point, to trust it with `ResponseVerifier.TrustedRoot`. */
    val rootPoint: ByteArray = point(root.public as ECPublicKey)

    /** A raw key statement for the signing key, valid from an hour ago for 7 days. */
    private val credential: ByteArray =
        run {
            val notBefore = nowSeconds() - 3600
            val statement =
                ByteArrayOutputStream()
                    .also { bytes ->
                        DataOutputStream(bytes).run {
                            writeByte(1) // version
                            writeByte(1) // ECDSA P-256 / SHA-256
                            write(ResponseVerifier.sha256(rootPoint))
                            writeLong(notBefore)
                            writeLong(notBefore + 7 * 86_400)
                            write(point(signingKey.public as ECPublicKey))
                        }
                    }.toByteArray()
            val rootSignature = sign(root.private, "superwall-signing-key-v1\u0000".toByteArray() + statement)
            statement + byteArrayOf((rootSignature.size shr 8).toByte(), rootSignature.size.toByte()) + rootSignature
        }

    /** The `X-Superwall-Signature` value for [body] answering a request with [context]. */
    fun header(
        context: ResponseVerifier.Context,
        body: ByteArray,
    ): String {
        val signedAt = nowSeconds()
        val message = ResponseVerifier.signedMessage(ResponseVerifier.sha256(credential), signedAt, context, body)
        val signature = sign(signingKey.private, message)
        return "v=1, t=$signedAt, kind=raw, cred=:${StrictBase64.encode(credential)}:, " +
            "sig=:${StrictBase64.encode(signature)}:"
    }

    private companion object {
        fun generate(): KeyPair =
            KeyPairGenerator
                .getInstance("EC")
                .apply { initialize(ECGenParameterSpec("secp256r1")) }
                .generateKeyPair()

        fun sign(
            key: PrivateKey,
            message: ByteArray,
        ): ByteArray =
            Signature.getInstance("SHA256withECDSA").run {
                initSign(key)
                update(message)
                sign()
            }

        fun point(key: ECPublicKey): ByteArray = byteArrayOf(0x04) + fixed32(key.w.affineX) + fixed32(key.w.affineY)

        fun fixed32(value: BigInteger): ByteArray {
            val bytes = value.toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else it }
            return ByteArray(32 - bytes.size) + bytes
        }
    }
}
