package com.superwall.sdk.identity

import android.net.Uri
import com.superwall.sdk.Superwall
import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.utilities.isoUtcString
import java.net.URI
import java.net.URL
import java.util.Date

fun Superwall.identify(
    userId: String,
    options: IdentityOptions? = null,
) {
    // Call to dependency controller
    dependencyContainer.identityManager.identify(userId, options)
}

// / Sets user attributes for use in paywalls and the Superwall dashboard.
// /
// / If the existing user attributes dictionary already has a value for a given property, the old
// / value is overwritten. Existing properties will not be affected.
// / Useful for analytics and conditional paywall rules you may define in the Superwall Dashboard.
// / They should **not** be used as a source of truth for sensitive information.
// /
// / Here's how you might set user attributes after retrieving your user's data:
// /  ```swift
// /  var attributes: [String: Any] = [
// /   "name": user.name,
// /   "apnsToken": user.apnsTokenString,
// /   "email": user.email,
// /   "username": user.username,
// /   "profilePic": user.profilePicUrl
// /  ]
// /  await Superwall.instance.setUserAttributes(attributes)
// /  ```
// / See [Setting User Attributes](https://docs.superwall.com/docs/setting-user-properties) for more.
// /
// / - Parameter attributes: A `[String: Any?]` dictionary used to describe any custom
// / attributes you'd like to store for the user. Values can be any JSON encodable value (strings,
// / numbers, booleans, lists and maps of them), `Date`s, which are stored as ISO 8601 strings in UTC,
// / and URLs (`java.net.URL`, `java.net.URI`, `android.net.Uri`), which are stored as strings.
// / Other values, and numbers that aren't finite, are dropped.
// / Note: Keys beginning with `$` are reserved for Superwall and will be dropped. An `email` that
// / isn't a valid email address is sent as `null`, which removes it.
fun Superwall.setUserAttributes(attributes: Map<String, Any?>) {
    // Call to dependency controller
    val cleanAttributes = cleanAttributes(attributes)
    dependencyContainer.identityManager.mergeUserAttributes(cleanAttributes)
}

/**
 * The attributes `setUserAttributes` merges, as on iOS: without keys beginning with `$`, which are
 * reserved for Superwall, or values that can't be represented as JSON, and with an invalid
 * `email` replaced by `null`. `Date`s become ISO 8601 strings in UTC and URLs become strings.
 */
fun cleanAttributes(attributes: Map<String, Any?>): Map<String, Any?> {
    val customAttributes = mutableMapOf<String, Any?>()

    for ((key, rawValue) in attributes) {
        if (key.startsWith("$")) {
            // preserve $ for Superwall-only values
            continue
        }
        if (rawValue == null) {
            customAttributes[key] = null
            continue
        }
        val value = rawValue.toAttributeValue()
        if (value == null) {
            Logger.debug(
                logLevel = LogLevel.warn,
                scope = LogScope.identityManager,
                message = "Dropping the user attribute \"$key\": its value can't be represented as JSON.",
            )
            continue
        }
        customAttributes[key] = sanitizeAttribute(key, value)
    }
    return customAttributes.toMap()
}

/** Checks values with server-side schema constraints, as iOS does. */
private fun sanitizeAttribute(
    key: String,
    value: Any,
): Any? {
    if (key != "email" || value !is String) return value
    return Email.from(value)?.rawValue ?: run {
        Logger.debug(
            logLevel = LogLevel.warn,
            scope = LogScope.identityManager,
            message = "Invalid email user attribute — sending null to server",
        )
        null
    }
}

/**
 * [this] as a value that can be stored and sent as JSON, or `null` when it can't be. A `null`
 * inside a list or map is kept. A list or map holding anything else that can't be represented is
 * dropped whole, as iOS does.
 */
private fun Any.toAttributeValue(): Any? =
    when (this) {
        is String, is Boolean -> this
        is Double -> takeIf { it.isFinite() }
        is Float -> takeIf { it.isFinite() }
        is Number -> this
        is Date -> isoUtcString()
        is URL, is URI, is Uri -> toString()
        is List<*> -> map { item -> item?.let { it.toAttributeValue() ?: return null } }
        is Array<*> -> map { item -> item?.let { it.toAttributeValue() ?: return null } }
        is Map<*, *> ->
            entries.associate { (k, item) ->
                k.toString() to item?.let { it.toAttributeValue() ?: return null }
            }
        else -> null
    }
