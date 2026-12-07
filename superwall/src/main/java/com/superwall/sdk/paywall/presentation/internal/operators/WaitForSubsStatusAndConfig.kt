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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/**
 * How long a presentation waits for a config that is still being fetched before it fails with
 * error 104. iOS has no such limit, but there a fetch with no network fails within a minute or
 * so; here it can take several, and the request holds the serial queue while it waits.
 */
internal val CONFIG_WAIT_LIMIT = 6.seconds

/**
 * Waits for [ConfigState.Retrieved]. Throws the throwable of a fetch that fails while this
 * waits. It has no deadline of its own: [waitForEntitlementsAndConfig] applies [CONFIG_WAIT_LIMIT].
 *
 * A failed fetch can be retried at once, so [ConfigState.Failed] may be the state only for a
 * moment and a collector can miss it. The retry's state carries the failure it follows
 * ([ConfigState.Retrying.after]), so it is still read here. A failure the fetch in flight was
 * already recovering from when the wait began is not this wait's: that fetch is waited for.
 */
internal suspend fun StateFlow<ConfigState>.awaitConfigOrThrow() {
    val failureBeforeWait = (value as? ConfigState.Retrying)?.after
    first { emitted ->
        // A config that is here wins, even if the state emitted is an older one.
        if (value is ConfigState.Retrieved) return@first true
        when (emitted) {
            is ConfigState.Retrieved -> true
            is ConfigState.Failed -> throw emitted.throwable
            is ConfigState.Retrying -> {
                val failure = emitted.after
                if (failure != null && failure != failureBeforeWait) throw failure.throwable
                false
            }
            else -> false
        }
    }
}

/**
 * Waits for config, then for the subscription status, then for the identity, as on iOS.
 *
 * Config comes first, for at most [CONFIG_WAIT_LIMIT]: entitlements come from config, so the
 * subscription status can't be known before it. Its 5 second grace window only starts once
 * config is here, so it measures the status and not the network time for config.
 */
internal suspend fun waitForEntitlementsAndConfig(
    request: PresentationRequest,
    paywallStatePublisher: MutableSharedFlow<PaywallState>? = null,
    dependencyContainer: DependencyContainer,
) {
    val configManager = dependencyContainer.configManager
    val configState = configManager.configState
    // A config that failed to load is fetched again now, as on iOS, and waited for. This returns
    // once the state has left that failure, so the wait is for the new fetch: if that fails too,
    // the wait ends with 104.
    configManager.fetchConfigurationIfFailed()

    // Null once the config is here; otherwise why it isn't.
    val noConfig: String? =
        try {
            val arrived = withTimeoutOrNull(CONFIG_WAIT_LIMIT) { configState.awaitConfigOrThrow() }
            if (arrived == null) {
                Logger.debug(
                    logLevel = LogLevel.info,
                    scope = LogScope.paywallPresentation,
                    message = "Timeout: The config could not be retrieved in a reasonable time.",
                )
                "Trying to present paywall without the Superwall config."
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Logger.debug(
                logLevel = LogLevel.info,
                scope = LogScope.paywallPresentation,
                message = "The config could not be retrieved.",
                error = e,
            )
            "Trying to present paywall without the Superwall config. Error: ${e.message}"
        }
    if (noConfig != null) {
        paywallStatePublisher?.emit(
            PaywallState.PresentationError(
                InternalPresentationLogic.presentationError(
                    domain = PaywallPresentationError.DOMAIN,
                    code = 104,
                    title = "No Config",
                    value = noConfig,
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
