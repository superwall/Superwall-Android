package com.superwall.sdk.analytics.internal.trackable

import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * A deep link split into the parts `deepLink_open` reports, read the way iOS's Foundation
 * `URL` and `URLComponents` read them, so audience filters see the same values on both
 * platforms. Unlike `java.net.URI`, it accepts any string: a link with characters a URL
 * can't hold (a space, a non-ASCII letter) is percent-encoded first, as iOS does.
 */
internal class DeepLinkUrl private constructor(
    /** The (possibly percent-encoded) link, like iOS's `absoluteString`. */
    val absoluteString: String,
    private val scheme: String?,
    private val authority: String?,
    private val rawPath: String,
    /** The percent-encoded query, without the `?`. */
    val query: String?,
    /** The percent-encoded fragment, without the `#`. */
    val fragment: String?,
) {
    /** The host without user info, port or IPv6 brackets, percent-decoded. */
    val host: String?
        get() {
            val authority = authority ?: return null
            val hostAndPort = authority.substringAfterLast('@')
            val host =
                if (hostAndPort.startsWith("[")) {
                    hostAndPort.substring(1).substringBefore(']')
                } else {
                    hostAndPort.substringBefore(':')
                }
            return percentDecoded(host)
        }

    /** The percent-decoded path, without a trailing `/` unless the path is just `/`. */
    val path: String
        get() {
            val decoded = percentDecoded(rawPath) ?: rawPath
            return if (decoded.length > 1) decoded.trimEnd('/').ifEmpty { "/" } else decoded
        }

    val lastPathComponent: String
        get() {
            val path = path
            return if (path == "/" || path.isEmpty()) path else path.substringAfterLast('/')
        }

    /** The text after the last `.` of the last path component, or `""` if it has none. */
    val pathExtension: String
        get() {
            val component = lastPathComponent
            val dot = component.lastIndexOf('.')
            if (dot <= 0) return ""
            val extension = component.substring(dot + 1)
            // Foundation's URL.pathExtension is empty when the extension holds a space or a
            // character that changes the direction of text.
            return if (extension.isEmpty() || extension.any { it in INVALID_EXTENSION_CHARACTERS }) "" else extension
        }

    /**
     * The query items, percent-decoded and typed. Items without a name or a value are
     * skipped, and a later item replaces an earlier one with the same name.
     */
    val queryParameters: Map<String, Any>
        get() {
            val query = query ?: return emptyMap()
            val parameters = LinkedHashMap<String, Any>()
            for (item in query.split('&')) {
                val separator = item.indexOf('=')
                if (separator < 0) continue
                val name = percentDecoded(item.substring(0, separator)) ?: continue
                val value = percentDecoded(item.substring(separator + 1)) ?: continue
                if (name.isEmpty() || value.isEmpty()) continue
                parameters[name] = typedQueryValue(value)
            }
            return parameters
        }

    /** A `java.net.URI` for the link, or an empty one if Java can't parse it (e.g. `myapp://`). */
    fun toUri(): URI =
        try {
            URI(absoluteString)
        } catch (e: Exception) {
            try {
                // The multi-argument constructor quotes what it needs to, so it gets the
                // decoded parts. The authority is kept, so the host survives.
                URI(
                    scheme,
                    authority?.let { percentDecoded(it) ?: it },
                    (percentDecoded(rawPath) ?: rawPath).ifEmpty { null },
                    query?.let { percentDecoded(it) ?: it },
                    fragment?.let { percentDecoded(it) ?: it },
                )
            } catch (e: Exception) {
                URI("")
            }
        }

    companion object {
        private val urlPattern =
            // DOT_MATCHES_ALL so a line break in the fragment is encoded like any other character
            // instead of failing the match.
            Regex(
                "^(?:([A-Za-z][A-Za-z0-9+.-]*):)?(?://([^/?#]*))?([^?#]*)(?:\\?([^#]*))?(?:#(.*))?$",
                RegexOption.DOT_MATCHES_ALL,
            )

        private const val UNRESERVED_AND_SUB_DELIMS =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~!$&'()*+,;="

        // The characters each part may hold unencoded (RFC 3986). Brackets are only for an
        // IPv6 host, so Foundation encodes them anywhere else.
        private const val AUTHORITY_ALLOWED = "$UNRESERVED_AND_SUB_DELIMS:@[]"
        private const val PATH_ALLOWED = "$UNRESERVED_AND_SUB_DELIMS:@/"
        private const val QUERY_ALLOWED = "$PATH_ALLOWED?"

        // A space, and the bidirectional marks, embeddings, overrides and isolates.
        private const val INVALID_EXTENSION_CHARACTERS =
            " \u061C\u200E\u200F\u202A\u202B\u202C\u202D\u202E\u2066\u2067\u2068\u2069"

        private val integer = Regex("^[+-]?[0-9]+$")
        private val decimal = Regex("^[+-]?([0-9]+\\.?[0-9]*|\\.[0-9]+)([eE][+-]?[0-9]+)?$")

        fun parse(raw: String): DeepLinkUrl {
            // The pattern matches any string, so split first and encode each part on its own.
            val match = urlPattern.matchEntire(raw)!!

            fun group(
                index: Int,
                allowed: String,
            ) = match.groups[index]?.value?.let { encodedComponent(it, allowed) }
            val scheme = match.groups[1]?.value
            val authority = group(2, AUTHORITY_ALLOWED)
            val path = group(3, PATH_ALLOWED) ?: ""
            val query = group(4, QUERY_ALLOWED)
            val fragment = group(5, QUERY_ALLOWED)
            val absoluteString =
                buildString {
                    scheme?.let { append(it).append(':') }
                    authority?.let { append("//").append(it) }
                    append(path)
                    query?.let { append('?').append(it) }
                    fragment?.let { append('#').append(it) }
                }
            return DeepLinkUrl(absoluteString, scheme, authority, path, query, fragment)
        }

        /**
         * Types a query value the same way on iOS and Android: `true`/`false` in any case, then
         * a whole number, then a plain decimal number (no hex, `inf`, `NaN` or `1f`), else the string.
         * A whole number with too many digits for a `Long`, such as a long id, stays a string: as a
         * `Double` it would lose digits.
         */
        fun typedQueryValue(value: String): Any {
            if (value.equals("true", ignoreCase = true)) return true
            if (value.equals("false", ignoreCase = true)) return false
            if (integer.matches(value)) {
                val long = value.toLongOrNull() ?: return value
                return if (long in Int.MIN_VALUE..Int.MAX_VALUE) long.toInt() else long
            }
            if (decimal.matches(value)) {
                value.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { return it }
            }
            return value
        }

        /**
         * Percent-encodes one part of a link the way Foundation does: a part that holds any
         * character it can't (a space, a bracket outside the host, a non-ASCII letter) or a stray
         * `%` has every such character, and every `%`, encoded. Otherwise it's left as it is.
         */
        private fun encodedComponent(
            component: String,
            allowed: String,
        ): String {
            var needsFullEncoding = false
            var index = 0
            while (index < component.length) {
                val char = component[index]
                when {
                    char.code >= 0x80 -> {
                        needsFullEncoding = true
                    }

                    char == '%' -> {
                        if (index + 2 >= component.length ||
                            !component[index + 1].isHexDigit() ||
                            !component[index + 2].isHexDigit()
                        ) {
                            needsFullEncoding = true
                        }
                    }

                    char !in allowed -> {
                        needsFullEncoding = true
                    }
                }
                index++
            }
            if (!needsFullEncoding) return component
            val out = StringBuilder()
            index = 0
            while (index < component.length) {
                val codePoint = component.codePointAt(index)
                val char = component[index]
                val keep =
                    codePoint < 0x80 && char in allowed
                if (keep) {
                    out.append(char)
                } else {
                    String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8).forEach { byte ->
                        out.append('%').append("%02X".format(byte.toInt() and 0xFF))
                    }
                }
                index += Character.charCount(codePoint)
            }
            return out.toString()
        }

        /** Decodes `%XX` escapes as UTF-8, or returns null when they aren't valid UTF-8. */
        private fun percentDecoded(value: String): String? {
            if ('%' !in value) return value
            val bytes = ByteArrayOutputStream()
            var index = 0
            while (index < value.length) {
                val char = value[index]
                if (char == '%' &&
                    index + 2 < value.length &&
                    value[index + 1].isHexDigit() &&
                    value[index + 2].isHexDigit()
                ) {
                    bytes.write(value.substring(index + 1, index + 3).toInt(16))
                    index += 3
                } else if (char == '%') {
                    return null
                } else {
                    bytes.write(char.toString().toByteArray(Charsets.UTF_8))
                    index++
                }
            }
            return try {
                Charsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes.toByteArray()))
                    .toString()
            } catch (e: CharacterCodingException) {
                null
            }
        }

        private fun Char.isHexDigit() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
    }
}
