package com.superwall.sdk.network.signing

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * Verifies `X-Superwall-Signature` on SDK responses. The format and the shared test vectors live in
 * superwall/paywall-next `packages/response-signing`; iOS implements the same steps.
 *
 * The response is signed by a short-lived signing key, which an embedded root authorises with a
 * raw key statement (`kind=raw`, the only kind): a fixed layout the root signs directly. There is
 * no X.509 and no intermediate, so there's nothing to parse but that layout.
 */
internal class ResponseVerifier(
    private val roots: List<TrustedRoot>,
) {
    /** Whether any root is embedded. Without one nothing can verify. */
    val hasRoots: Boolean
        get() = roots.isNotEmpty()

    /** A root the SDK trusts: its 97-byte uncompressed P-384 public key (see [ResponseSigningRoots]). */
    class TrustedRoot(
        val publicKey: ByteArray,
    ) {
        internal val keyId: ByteArray = sha256(publicKey)
        internal val javaPublicKey: PublicKey? = p384PublicKey(publicKey)
    }

    enum class Endpoint(
        val wireName: String,
    ) {
        STATIC_CONFIG("static_config"),
        ENTITLEMENTS("entitlements"),

        /** `POST /redeem`: its subject is the request body's hash (see [SignedResponse.forRequestBody]). */
        REDEEM("redeem"),

        /** `POST /checkout/session/poll-redemption-result`, bound like [REDEEM]. */
        POLL_REDEMPTION_RESULT("poll_redemption_result"),
    }

    /**
     * What the response must be about, from the request this SDK sent:
     * - [apiKey]: the public API key the request used.
     * - [subject]: entitlements, the user ID in the path (not URL-encoded); redemption, the
     *   request body's SHA-256 in lowercase hex; empty for config.
     * - [deviceId]: entitlements only, the `deviceId` query value; empty otherwise.
     * - [nonce]: the `X-Superwall-Nonce` the answered attempt sent; empty for config.
     *
     * Callers that enforce must also treat [Result.Unsigned] as a failure and send a fresh nonce
     * with every attempt. Several signature header lines are passed joined by ", ", which HTTP
     * defines as the same value; two complete signatures then repeat members and are malformed.
     */
    data class Context(
        val endpoint: Endpoint,
        val apiKey: String,
        val subject: String,
        val deviceId: String,
        val nonce: String,
    )

    enum class Failure(
        val wireName: String,
    ) {
        MALFORMED_HEADER("malformed_header"),
        UNSUPPORTED_VERSION("unsupported_version"),
        MALFORMED_CREDENTIAL("malformed_credential"),
        UNKNOWN_ROOT("unknown_root"),
        INVALID_CREDENTIAL_SIGNATURE("invalid_credential_signature"),
        CREDENTIAL_NOT_VALID_AT_SIGNING_TIME("credential_not_valid_at_signing_time"),
        SIGNED_IN_FUTURE("signed_in_future"),
        CREDENTIAL_EXPIRED("credential_expired"),
        INVALID_SIGNATURE("invalid_signature"),
    }

    sealed class Result {
        data object Verified : Result()

        data object Unsigned : Result()

        data class Failed(
            val reason: Failure,
        ) : Result()
    }

    private class VerifiedKey(
        val publicKey: PublicKey,
        val notBefore: Long,
        val notAfter: Long,
    )

    private sealed interface CredentialCheck {
        class Accepted(
            val key: VerifiedKey,
        ) : CredentialCheck

        class Rejected(
            val reason: Failure,
        ) : CredentialCheck
    }

    /** Verified credentials, keyed by their SHA-256, so a reused credential is checked once. */
    private val credentialCache =
        object : LinkedHashMap<String, VerifiedKey>(8, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VerifiedKey>?) = size > 8
        }

    /**
     * @param header the response's `X-Superwall-Signature`, or `null`.
     * @param body the response body exactly as received, after decompression.
     * @param nowSeconds the device's current Unix time.
     */
    fun verify(
        header: String?,
        context: Context,
        body: ByteArray,
        nowSeconds: Long,
    ): Result {
        if (header == null) return Result.Unsigned
        val envelope = SignatureEnvelope.parse(header) ?: return Result.Failed(Failure.MALFORMED_HEADER)
        if (envelope.version != SignatureEnvelope.VERSION) {
            return Result.Failed(Failure.UNSUPPORTED_VERSION)
        }

        val credentialHash = sha256(envelope.credential)
        val cacheKey = StrictBase64.encode(credentialHash)
        val key =
            synchronized(credentialCache) { credentialCache[cacheKey] }
                ?: when (val check = verifyRawCredential(envelope.credential)) {
                    is CredentialCheck.Rejected -> return Result.Failed(check.reason)
                    is CredentialCheck.Accepted -> check.key
                }

        if (envelope.signedAt < key.notBefore || envelope.signedAt > key.notAfter) {
            return Result.Failed(Failure.CREDENTIAL_NOT_VALID_AT_SIGNING_TIME)
        }
        if (envelope.signedAt > nowSeconds + CLOCK_TOLERANCE_SECONDS) {
            return Result.Failed(Failure.SIGNED_IN_FUTURE)
        }
        // Bounds what a leaked signing key, or a replayed config, is good for. A subtraction, so a
        // far-future `notAfter` can't overflow.
        if (nowSeconds - CLOCK_TOLERANCE_SECONDS > key.notAfter) {
            return Result.Failed(Failure.CREDENTIAL_EXPIRED)
        }
        // Only cache a credential once it's been used for a valid signing time.
        synchronized(credentialCache) { credentialCache[cacheKey] = key }

        val message = signedMessage(credentialHash, envelope.signedAt, context, body)
        return if (verifyEcdsa(key.publicKey, envelope.signature, message)) {
            Result.Verified
        } else {
            Result.Failed(Failure.INVALID_SIGNATURE)
        }
    }

    // region Raw key statements

    private fun verifyRawCredential(bytes: ByteArray): CredentialCheck {
        // u8 version | u8 alg | [32] rootKeyId | i64 notBefore | i64 notAfter | [97] key
        // u16 sigLen | [sigLen] root signature over KEY_STATEMENT_PREFIX || statement
        if (bytes.size < STATEMENT_LENGTH + 2) return CredentialCheck.Rejected(Failure.MALFORMED_CREDENTIAL)
        if (bytes[0].toInt() != 1 || bytes[1].toInt() != ALGORITHM_P384_SHA384) return CredentialCheck.Rejected(Failure.MALFORMED_CREDENTIAL)
        val buffer = ByteBuffer.wrap(bytes)
        val signatureLength = buffer.getShort(STATEMENT_LENGTH).toInt() and 0xffff
        if (bytes.size != STATEMENT_LENGTH + 2 + signatureLength) return CredentialCheck.Rejected(Failure.MALFORMED_CREDENTIAL)

        val rootKeyId = bytes.copyOfRange(2, 34)
        val root =
            roots.firstOrNull { MessageDigest.isEqual(it.keyId, rootKeyId) }
                ?: return CredentialCheck.Rejected(Failure.UNKNOWN_ROOT)
        val rootKey = root.javaPublicKey ?: return CredentialCheck.Rejected(Failure.UNKNOWN_ROOT)
        val statement = bytes.copyOfRange(0, STATEMENT_LENGTH)
        val rootSignature = bytes.copyOfRange(STATEMENT_LENGTH + 2, bytes.size)
        if (!verifyEcdsa(rootKey, rootSignature, KEY_STATEMENT_PREFIX + statement)) {
            return CredentialCheck.Rejected(Failure.INVALID_CREDENTIAL_SIGNATURE)
        }
        // What the root signed must still make sense: a real validity no longer than the cap, and
        // a signing key that is a point on P-384.
        val notBefore = buffer.getLong(34)
        val notAfter = buffer.getLong(42)
        val lifetime = runCatching { Math.subtractExact(notAfter, notBefore) }.getOrNull()
        if (lifetime == null || lifetime < 0 || lifetime > MAX_SIGNING_KEY_LIFETIME_SECONDS) {
            return CredentialCheck.Rejected(Failure.MALFORMED_CREDENTIAL)
        }
        val signingKey =
            p384PublicKey(bytes.copyOfRange(50, 50 + POINT_LENGTH))
                ?: return CredentialCheck.Rejected(Failure.MALFORMED_CREDENTIAL)
        return CredentialCheck.Accepted(VerifiedKey(signingKey, notBefore, notAfter))
    }

    // endregion

    companion object {
        /**
         * How far the device clock may be from the server's: a signature dated further ahead
         * than this is rejected, and so is any response once the clock is this far past the
         * signing key's expiry. Generous, because device clocks are often wrong; entitlements get
         * their freshness from the nonce, not the clock.
         */
        const val CLOCK_TOLERANCE_SECONDS = 24 * 60 * 60L

        /**
         * The longest validity a key statement may give a signing key (7 days issued, plus a day).
         * Longer ones are refused, so whoever can make the root sign can't mint long-lived keys.
         */
        const val MAX_SIGNING_KEY_LIFETIME_SECONDS = 8 * 24 * 60 * 60L

        /** Length of an uncompressed P-384 point: `0x04`, then 48-byte x and y. */
        private const val POINT_LENGTH = 97

        /** The key statement's algorithm: ECDSA P-384 / SHA-384. */
        private const val ALGORITHM_P384_SHA384 = 2

        private const val STATEMENT_LENGTH = 1 + 1 + 32 + 8 + 8 + POINT_LENGTH

        private val KEY_STATEMENT_PREFIX = "superwall-signing-key-v1\u0000".toByteArray(Charsets.UTF_8)
        private val RESPONSE_PREFIX = "superwall-response-v1\u0000".toByteArray(Charsets.UTF_8)

        /** DER prefix of a P-384 SubjectPublicKeyInfo; the 97-byte uncompressed point follows it. */
        private val P384_SPKI_PREFIX =
            byteArrayOf(
                0x30, 0x76, 0x30, 0x10, 0x06, 0x07, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d,
                0x02, 0x01, 0x06, 0x05, 0x2b, 0x81.toByte(), 0x04, 0x00, 0x22, 0x03, 0x62, 0x00,
            )

        internal fun signedMessage(
            credentialHash: ByteArray,
            signedAt: Long,
            context: Context,
            body: ByteArray,
        ): ByteArray {
            val bytes = ByteArrayOutputStream()
            val out = DataOutputStream(bytes)
            out.write(RESPONSE_PREFIX)
            for (field in listOf(
                credentialHash,
                signedAt.toString().toByteArray(Charsets.UTF_8),
                context.endpoint.wireName.toByteArray(Charsets.UTF_8),
                context.apiKey.toByteArray(Charsets.UTF_8),
                context.subject.toByteArray(Charsets.UTF_8),
                context.deviceId.toByteArray(Charsets.UTF_8),
                context.nonce.toByteArray(Charsets.UTF_8),
                sha256(body),
            )) {
                out.writeInt(field.size)
                out.write(field)
            }
            return bytes.toByteArray()
        }

        private val P384_P =
            BigInteger(
                "fffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffeffffffff0000000000000000ffffffff",
                16,
            )
        private val P384_B =
            BigInteger(
                "b3312fa7e23ee7e4988e056be3f82d19181d9c6efe8141120314088f5013875ac656398d8a2ed19d2a85c8edd3ec2aef",
                16,
            )

        /**
         * Whether `point` is a 97-byte uncompressed point on P-384: y² = x³ − 3x + b (mod p). Checked
         * here because the desktop JDK's `KeyFactory` doesn't check it and Android's does, and
         * every platform must agree.
         */
        internal fun isP384Point(point: ByteArray): Boolean {
            if (point.size != POINT_LENGTH || point[0].toInt() != 0x04) return false
            val x = BigInteger(1, point.copyOfRange(1, 49))
            val y = BigInteger(1, point.copyOfRange(49, POINT_LENGTH))
            if (x >= P384_P || y >= P384_P) return false
            val left = y.multiply(y).mod(P384_P)
            val right = x.pow(3).subtract(x.multiply(BigInteger.valueOf(3))).add(P384_B).mod(P384_P)
            return left == right
        }

        /** The key for a 97-byte uncompressed P-384 point, or `null` for anything else. */
        internal fun p384PublicKey(point: ByteArray): PublicKey? {
            if (!isP384Point(point)) return null
            // `X509EncodedKeySpec` is Java's name for a SubjectPublicKeyInfo; no certificate involved.
            return try {
                KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(P384_SPKI_PREFIX + point))
            } catch (error: GeneralSecurityException) {
                null
            }
        }

        /**
         * ECDSA P-384 / SHA-384 with a DER signature. Malformed input is `false`. The encoding is
         * checked here rather than left to the provider, which differs between JVMs and Android.
         */
        internal fun verifyEcdsa(
            publicKey: PublicKey,
            derSignature: ByteArray,
            message: ByteArray,
        ): Boolean =
            isStrictDerSignature(derSignature) &&
                try {
                    Signature.getInstance("SHA384withECDSA").run {
                        initVerify(publicKey)
                        update(message)
                        verify(derSignature)
                    }
                } catch (error: GeneralSecurityException) {
                    // Includes `SignatureException` for a signature that isn't valid DER.
                    false
                } catch (error: IllegalArgumentException) {
                    false
                }

        /**
         * A DER `SEQUENCE { INTEGER r, INTEGER s }` as the spec requires: minimal lengths, each
         * integer positive and minimal with at most 48 bytes of magnitude, nothing after it.
         */
        internal fun isStrictDerSignature(der: ByteArray): Boolean {
            var offset = 0

            fun readLength(): Int? {
                if (offset >= der.size) return null
                val first = der[offset++].toInt() and 0xff
                if (first < 0x80) return first
                val count = first and 0x7f
                if (count == 0 || count > 2 || offset + count > der.size) return null
                var length = 0
                for (index in 0 until count) {
                    val byte = der[offset++].toInt() and 0xff
                    if (index == 0 && byte == 0) return null
                    length = length * 256 + byte
                }
                return length.takeIf { it >= 0x80 }
            }

            fun readInteger(): Boolean {
                if (offset >= der.size || der[offset++] != 0x02.toByte()) return false
                val length = readLength() ?: return false
                if (length == 0 || offset + length > der.size) return false
                val first = der[offset].toInt() and 0xff
                if ((first and 0x80) != 0) return false
                if (length > 1 && first == 0 && (der[offset + 1].toInt() and 0x80) == 0) return false
                val magnitude = if (first == 0) length - 1 else length
                offset += length
                return magnitude <= 48
            }

            if (der.isEmpty() || der[offset++] != 0x30.toByte()) return false
            val length = readLength() ?: return false
            if (offset + length != der.size) return false
            return readInteger() && readInteger() && offset == der.size
        }

        internal fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    }
}
