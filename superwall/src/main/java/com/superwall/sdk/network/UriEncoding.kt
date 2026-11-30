package com.superwall.sdk.network

import java.net.URLEncoder

/**
 * The entitlements path for a user or device ID, percent-encoded: the server decodes the path, so
 * an ID containing `%`, `/`, `?`, `#` or a space was read as a different user (or not routed at
 * all). Encoded, the server reads exactly the ID, as the purchases and redemptions attached to it
 * use; IDs without those characters are read as before.
 */
internal fun entitlementsPath(userIdOrDeviceId: String) = "users/${encodeUriComponent(userIdOrDeviceId)}/entitlements"

/**
 * Percent-encodes [value] as UTF-8, keeping only RFC 3986's unreserved characters, so it decodes
 * back to exactly [value] whether read as a path segment or a query value. (`URLEncoder` is form
 * encoding, which writes a space as `+`; that's undone here.)
 */
internal fun encodeUriComponent(value: String): String =
    URLEncoder
        .encode(value, Charsets.UTF_8.name())
        .replace("+", "%20")
        .replace("*", "%2A")
        .replace("%7E", "~")
