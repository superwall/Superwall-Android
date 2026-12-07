package com.superwall.sdk.paywall.presentation.internal.operators

import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.config.ConfigState
import com.superwall.sdk.dependencies.DependencyContainer
import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.models.entitlements.SubscriptionStatus
import com.superwall.sdk.paywall.presentation.internal.InternalPresentationLogic
import com.superwall.sdk.paywall.presentation.internal.PaywallPresentationError
import com.superwall.sdk.paywall.presentation.internal.PaywallPresentationRequestStatus
import com.superwall.sdk.paywall.presentation.internal.PaywallPresentationRequestStatusReason
import com.superwall.sdk.paywall.presentation.internal.PresentationRequest
import com.superwall.sdk.paywall.presentation.internal.state.PaywallState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/**
 * Waits for [ConfigState.Retrieved], with no deadline, as on iOS. Throws the stored throwable
 * as soon as the state is [ConfigState.Failed].
 *
 * A failed fetch can be retried at once, so the state can go from [ConfigState.Failed] back to
 * [ConfigState.Retrieving] before this waiter reads it, and then the state flow does not wake it
 * at all. [failures] emits the number of failed fetches, which only grows: once
 * [failureCount] is past [failuresAtStart], a fetch failed while this waited, and it throws
 * [lastFailure] unless the state reads [ConfigState.Retrieved] by then: a config that is here
 * wins. A failure from before the wait began counts only if the state still reads
 * [ConfigState.Failed].
 */
internal suspend fun StateFlow<ConfigState>.awaitConfigOrThrow(
    failures: Flow<Int> = emptyFlow(),
    failureCount: () -> Int = { 0 },
    lastFailure: () -> Throwable? = { null },
    failuresAtStart: Int = failureCount(),
) {
    // The failure is thrown here, not from inside the merged flow, so the caller gets the
    // stored throwable itself.
    var failure: Throwable? = null
    merge(this, failures).first { emitted ->
        // The current state decides first: merge buffers, so the emitted state can be older
        // than the count, and a config that is here wins over a failure before it.
        val current = value
        val state = emitted as? ConfigState
        when {
            current is ConfigState.Retrieved -> {
                true
            }

            state is ConfigState.Failed -> {
                failure = state.throwable
                true
            }

            current is ConfigState.Failed -> {
                failure = current.throwable
                true
            }

            failureCount() > failuresAtStart -> {
                failure = lastFailure() ?: IllegalStateException("The config could not be retrieved.")
                true
            }

            else -> {
                false
            }
        }
    }
    failure?.let { throw it }
}

/**
 * Waits for config, then for the subscription status, then for the identity, as on iOS.
 *
 * Config comes first and has no deadline: entitlements come from config, so the subscription
 * status can't be known before it. Its 5 second grace window only starts once config is here,
 * so it measures the status and not the network time for config.
 */
internal suspend fun waitForEntitlementsAndConfig(
    request: PresentationRequest,
    paywallStatePublisher: MutableSharedFlow<PaywallState>? = null,
    dependencyContainer: DependencyContainer,
) {
    val configManager = dependencyContainer.configManager
    val configState = configManager.configState
    // Read before the retry below is dispatched: it can move the state on from Failed before
    // the wait starts, and then this request would wait through the retry's fetch.
    val failuresAtStart = configManager.configFailureCount()
    val failedAtStart = configState.value as? ConfigState.Failed

    // A failed config is tried again for the next presentation; this one still fails at once.
    configManager.retryIfFailed()

    try {
        if (failedAtStart != null) throw failedAtStart.throwable
        configState.awaitConfigOrThrow(
            failures = configManager.configFailures,
            failureCount = configManager::configFailureCount,
            lastFailure = configManager::lastConfigFailure,
            failuresAtStart = failuresAtStart,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Logger.debug(
            logLevel = LogLevel.info,
            scope = LogScope.paywallPresentation,
            message = "The config could not be retrieved.",
            error = e,
        )
        paywallStatePublisher?.emit(
            PaywallState.PresentationError(
                InternalPresentationLogic.presentationError(
                    domain = PaywallPresentationError.DOMAIN,
                    code = 104,
                    title = "No Config",
                    value = "Trying to present paywall without the Superwall config. Error: ${e.message}",
                ),
            ),
        )
        throw PaywallPresentationRequestStatusReason.NoConfig()
    }

    val hasSubscriptionStatus =
        withTimeoutOrNull(5.seconds) {
            request.flags.entitlements
                .filter { it !is SubscriptionStatus.Unknown }
                .first()
            true
        } ?: false

    if (!hasSubscriptionStatus) {
        dependencyContainer.ioScope().launch {
            val trackedEvent =
                InternalSuperwallEvent.PresentationRequest(
                    eventData = request.presentationInfo.eventData,
                    type = request.flags.type,
                    status = PaywallPresentationRequestStatus.Timeout,
                    statusReason = PaywallPresentationRequestStatusReason.SubscriptionStatusTimeout(),
                    factory = dependencyContainer,
                )
            dependencyContainer.track(trackedEvent)
        }
        Logger.debug(
            logLevel = LogLevel.info,
            scope = LogScope.paywallPresentation,
            message =
                "Timeout: Superwall.instance.entitlement.status has been \"unknown\" for " +
                    "over 5 seconds resulting in a failure.",
        )
        val error =
            InternalPresentationLogic.presentationError(
                domain = PaywallPresentationError.DOMAIN,
                code = 105,
                title = "Timeout",
                value = "The entitlement status failed to change from \"unknown\".",
            )
        paywallStatePublisher?.emit(PaywallState.PresentationError(error))
        throw PaywallPresentationRequestStatusReason.SubscriptionStatusTimeout()
    }

    // Defense in depth: if a Pending identity item (Seed / Assignments / etc.)
    // never resolves — e.g. because an upstream coroutine got orphaned or
    // the underlying flow never emits — don't let paywall presentation hang
    // forever. Falls through after the timeout; the paywall presents with
    // whatever identity state is current.
    val identityResolved =
        withTimeoutOrNull(5.seconds) {
            dependencyContainer.identityManager.awaitLatestIdentity()
        }
    if (identityResolved == null) {
        Logger.debug(
            logLevel = LogLevel.warn,
            scope = LogScope.paywallPresentation,
            message =
                "Timeout: identity did not become ready within 5s. " +
                    "Proceeding with current identity state.",
        )
    }

    val trigger =
        request.presentationInfo.eventName?.let {
            dependencyContainer.configManager.triggersByEventName[it]
        }
    dependencyContainer.mmpAttributionManager.waitForPendingMatch(trigger)
}
