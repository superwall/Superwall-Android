package com.superwall.sdk.network

/**
 * Percent-encodes the parts of a request URL the way iOS's `URLComponents` does, so both SDKs
 * send the same request for the same ids. Ids are inserted into paths and query values as
 * they are, so an id containing `#`, `?`, `%`, a space or a non-ASCII character would
 * otherwise change which resource is requested.
 */
internal object UrlEncoding {
    private const val UNRESERVED =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"

    // RFC 3986 `pchar` plus "/", as in Foundation's `urlPathAllowed`.
    private val pathAllowed = (UNRESERVED + "!$&'()*+,;=:@/").toSet()

    // `urlQueryAllowed` without "&" and "=", which `URLComponents.queryItems` also encodes
    // so that a value can't start another parameter.
    private val queryValueAllowed = (UNRESERVED + "!$'()*+,;:@/?").toSet()

    fun encodePath(path: String): String = encode(path, pathAllowed)

    fun encodeQueryComponent(value: String): String = encode(value, queryValueAllowed)

    fun query(items: List<URLQueryItem>): String =
        items.joinToString("&") { "${encodeQueryComponent(it.name)}=${encodeQueryComponent(it.value)}" }

    /** The full URL for [components], with its path and query values encoded. */
    fun url(components: NetworkRequestData.Components): String {
        val port = components.port?.let { ":$it" } ?: ""
        val query = components.queryItems?.let { "?" + query(it) } ?: ""
        return "${components.scheme}://${components.host}$port${encodePath(components.path)}$query"
    }

    private fun encode(
        value: String,
        allowed: Set<Char>,
    ): String {
        val builder = StringBuilder(value.length)
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val char = (byte.toInt() and 0xFF).toChar()
            if (byte >= 0 && char in allowed) {
                builder.append(char)
            } else {
                builder.append('%')
                builder.append(HEX[(byte.toInt() shr 4) and 0xF])
                builder.append(HEX[byte.toInt() and 0xF])
            }
        }
        return builder.toString()
    }

    private val HEX = "0123456789ABCDEF".toCharArray()
}
