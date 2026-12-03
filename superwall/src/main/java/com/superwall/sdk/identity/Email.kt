package com.superwall.sdk.identity

/**
 * A validated email address, as on iOS.
 *
 * The checkout API rejects `context.identity.email` unless it is a valid email address or `null`,
 * so an app that sets a placeholder like `"none"` would break the Stripe checkout flow.
 */
@JvmInline
internal value class Email private constructor(
    val rawValue: String,
) {
    companion object {
        // The pattern the checkout API expects. `matches` needs the whole string to match, so a
        // trailing newline is rejected as iOS's `\z` does.
        private val regex = Regex("[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}")

        /** Returns `null` when [rawValue] is not a syntactically valid email address. */
        fun from(rawValue: String): Email? = if (regex.matches(rawValue)) Email(rawValue) else null
    }
}
