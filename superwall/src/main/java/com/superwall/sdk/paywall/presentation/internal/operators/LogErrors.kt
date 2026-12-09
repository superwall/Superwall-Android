package com.superwall.sdk.paywall.presentation.internal.operators

import com.superwall.sdk.Superwall
import com.superwall.sdk.analytics.internal.track
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.paywall.presentation.internal.PaywallPresentationRequestStatus
import com.superwall.sdk.paywall.presentation.internal.PaywallPresentationRequestStatusReason
import com.superwall.sdk.paywall.presentation.internal.PresentationRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal suspend fun Superwall.logErrors(
    request: PresentationRequest,
    error: Throwable,
) {
    // The status timeout was already tracked as a `timeout` presentation request when it
    // happened, so don't track it a second time, as on iOS.
    if (error is PaywallPresentationRequestStatusReason.SubscriptionStatusTimeout) {
        return
    }
    if (error is PaywallPresentationRequestStatusReason) {
        withContext(Dispatchers.IO) {
            launch {
                val trackedEvent =
                    InternalSuperwallEvent.PresentationRequest(
                        eventData = request.presentationInfo.eventData,
                        type = request.flags.type,
                        status = PaywallPresentationRequestStatus.NoPresentation,
                        statusReason = error,
                        factory = dependencyContainer,
                    )
                track(trackedEvent)
            }
        }
    }

    Logger.debug(
        logLevel = LogLevel.info,
        scope = LogScope.paywallPresentation,
        message = "Skipped paywall presentation: ${if (error is PaywallPresentationRequestStatusReason) "${error.description} - ${error.info}" else error.message}, ${error.stackTraceToString()}",
    )
}
