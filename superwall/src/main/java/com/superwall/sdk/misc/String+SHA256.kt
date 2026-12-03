package com.superwall.sdk.misc

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

fun String.sha256(): ByteArray? =
    try {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(this.toByteArray(Charsets.UTF_8))
        digest.digest()
    } catch (e: Throwable) {
        null
    }

fun String.sha256Hex(): String? =
    sha256()?.joinToString(separator = "") { byte ->
        "%02x".format(byte.toInt() and 0xff)
    }

/**
 * Maps the string to a number from 0 to 99 inclusive, from its SHA-256 hash.
 *
 * Matches the iOS SDK, so a user gets the same `seed` on both platforms: the hash is read as four
 * little-endian unsigned 64-bit integers, which are added with wrapping (mod 2^64) before taking
 * the remainder by 100.
 */
fun String.sha256MappedToRange(): Int? {
    val hashBytes = this.sha256() ?: return null
    val buffer = ByteBuffer.wrap(hashBytes).order(ByteOrder.LITTLE_ENDIAN)
    var sum = 0UL
    repeat(hashBytes.size / Long.SIZE_BYTES) {
        sum += buffer.getLong().toULong()
    }
    return (sum % 100UL).toInt()
}
