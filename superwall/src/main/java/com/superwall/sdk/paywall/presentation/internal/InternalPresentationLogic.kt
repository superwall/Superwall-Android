package com.superwall.sdk.paywall.presentation.internal

/**
 * An error that stopped a paywall from being presented, as sent to
 * `PaywallPresentationHandler.onError` and in `PaywallState.PresentationError`.
 *
 * It matches the `NSError` the iOS SDK sends: [domain] is always
 * [PaywallPresentationError.DOMAIN] and [code] is one of the codes in the companion object.
 * It extends [RuntimeException] with the same message as before, so existing catch sites and
 * message checks keep working.
 */
class PaywallPresentationError(
    val domain: String,
    val code: Int,
    val title: String,
    val value: String,
) : RuntimeException("$domain: $code, $title - $value") {
    companion object {
        /** The domain of every presentation error, matching iOS. */
        const val DOMAIN = "SWKPresentationError"

        /** The paywall debugger is on screen. */
        const val DEBUGGER_PRESENTED = 101

        /** A paywall is already presented. */
        const val PAYWALL_ALREADY_PRESENTED = 102

        /** There's no Activity to present the paywall on. */
        const val NO_PRESENTER = 103

        /** The Superwall config couldn't be retrieved. */
        const val NO_CONFIG = 104

        /** The subscription status stayed unknown for too long. */
        const val SUBSCRIPTION_STATUS_TIMEOUT = 105

        /** A gated paywall's webview failed to load. */
        const val WEBVIEW_FAILED_TO_LOAD = 106
    }
}

object InternalPresentationLogic {
    fun presentationError(
        domain: String,
        code: Int,
        title: String,
        value: String,
    ): PaywallPresentationError = PaywallPresentationError(domain, code, title, value)

    fun presentationError(
        code: Int,
        title: String,
        value: String,
    ): PaywallPresentationError = PaywallPresentationError(PaywallPresentationError.DOMAIN, code, title, value)
}
