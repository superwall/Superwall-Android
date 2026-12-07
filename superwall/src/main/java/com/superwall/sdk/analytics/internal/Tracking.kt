package com.superwall.sdk.analytics.internal

import com.superwall.sdk.Superwall
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.analytics.internal.trackable.PrivateSuperwallEvent
import com.superwall.sdk.analytics.internal.trackable.Trackable
import com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent
import com.superwall.sdk.analytics.superwall.SuperwallEventInfo
import com.superwall.sdk.config.ConfigState
import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.misc.toResult
import com.superwall.sdk.models.events.EventData
import com.superwall.sdk.paywall.presentation.dismiss
import com.superwall.sdk.paywall.presentation.dismissForNextPaywall
import com.superwall.sdk.paywall.presentation.get_presentation_result.internallyGetPresentationResult
import com.superwall.sdk.paywall.presentation.internal.PresentationRequestType
import com.superwall.sdk.paywall.presentation.internal.internallyPresent
import com.superwall.sdk.paywall.presentation.internal.operators.logErrors
import com.superwall.sdk.paywall.presentation.internal.operators.waitForEntitlementsAndConfig
import com.superwall.sdk.paywall.presentation.internal.request.PaywallOverrides
import com.superwall.sdk.paywall.presentation.internal.request.PresentationInfo
import com.superwall.sdk.paywall.presentation.internal.state.PaywallState
import com.superwall.sdk.paywall.presentation.result.PresentationResult
import com.superwall.sdk.storage.DisableVerboseEvents
import com.superwall.sdk.utilities.withErrorTracking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.Date

/**
 * Tracks an analytical event by sending it to the server and, for internal Superwall events, the delegate.
 *
 * @param event The event you want to track.
 * @return TrackingResult The result of the tracking operation.
 */
suspend fun Superwall.track(event: Trackable): Result<TrackingResult> {
    return withErrorTracking {
        // Wait for the SDK to be fully initialized
        Superwall.hasInitialized.first()

        // Get parameters to be sent to the delegate and stored in an event.
        // now with Date
        val eventCreatedAt = Date()
        val parameters =
            TrackingLogic.processParameters(
                trackableEvent = event,
                appSessionId = dependencyContainer.appSessionManager.appSession.id,
            )

        // For a trackable superwall event, send params to delegate. The SDK's own
        // diagnostics, such as error_thrown, only go to Superwall's servers.
        if (event is TrackableSuperwallEvent && TrackingLogic.notifiesDelegate(event)) {
            val info =
                SuperwallEventInfo(
                    event = event.superwallPlacement,
                    params = parameters.delegateParams,
                )

            dependencyContainer.delegateAdapter.handleSuperwallEvent(eventInfo = info)
            dependencyContainer.superwallEventBus.emit(info)

            Logger.debug(
                logLevel = LogLevel.debug,
                scope = LogScope.placements,
                message = "Logged Event",
                info = parameters.audienceFilterParams,
            )
        }

        val eventData =
            EventData(
                name = event.rawName,
                parameters = parameters.audienceFilterParams,
                createdAt = eventCreatedAt,
            )

        // If config doesn't exist yet, we rely on previously saved feature flag
        // to determine whether to disable verbose events.
        val existingDisableVerboseEvents =
            dependencyContainer.configManager.config
                ?.featureFlags
                ?.disableVerboseEvents
        val previousDisableVerboseEvents = dependencyContainer.storage.read(DisableVerboseEvents)

        val verboseEvents = existingDisableVerboseEvents ?: previousDisableVerboseEvents

        val isQueued =
            TrackingLogic.isNotDisabledVerboseEvent(
                event = event,
                disableVerboseEvents = verboseEvents,
                isSandbox = dependencyContainer.makeIsSandbox(),
            ) &&
                dependencyContainer.eventsQueue.enqueueAccepted(
                    data = eventData,
                    event = event,
                )
        if (event is InternalSuperwallEvent.DeviceAttributes) {
            reconcileAdConsentAfterPublish(event.deviceAttributes)
        }
        // Private events only go to Superwall's servers, so they aren't stored where
        // audience filters can read them.
        if (event !is PrivateSuperwallEvent) {
            dependencyContainer.storage.coreDataManager.saveEventData(eventData)
        }

        if (event.canImplicitlyTriggerPaywall) {
            handleImplicitTrigger(
                event = event,
                eventData = eventData,
            )
        }

        return@withErrorTracking TrackingResult(
            data = eventData,
            parameters = parameters,
        ).also { it.isQueued = isQueued }
    }.toResult()
}

/**
 * Tracks an analytical event synchronously.
 * Warning: This blocks the calling thread.
 * @param event The event you want to track.
 * @return TrackingResult The result of the tracking operation.
 */
fun Superwall.trackSync(event: Trackable): Result<TrackingResult> =
    runBlocking {
        track(event)
    }

/**
 * Attempts to implicitly trigger a paywall for a given analytical event.
 *
 * @param event The tracked event.
 * @param eventData The event data that could trigger a paywall.
 */

suspend fun Superwall.handleImplicitTrigger(
    event: Trackable,
    eventData: EventData,
) = withContext(Dispatchers.Main) {
    serialTaskManager.addTask {
        internallyHandleImplicitTrigger(event, eventData)
    }
}

private suspend fun Superwall.internallyHandleImplicitTrigger(
    event: Trackable,
    eventData: EventData,
) = withContext(Dispatchers.Main) {
    return@withContext withErrorTracking {
        val presentationInfo = PresentationInfo.ImplicitTrigger(eventData)

        var request =
            dependencyContainer.makePresentationRequest(
                presentationInfo = presentationInfo,
                isPaywallPresented = isPaywallPresented,
                type = PresentationRequestType.Presentation,
            )

        // Only DontTriggerPaywall may short-circuit here: any other outcome must
        // still be re-evaluated after the waits, since fresh config can change
        // the trigger set.
        if (dependencyContainer.configManager.configState.value is ConfigState.Retrieved) {
            val fastPathOutcome =
                TrackingLogic.canTriggerPaywall(
                    event,
                    dependencyContainer.configManager.triggersByEventName.keys
                        .toSet(),
                    paywallView,
                )
            if (fastPathOutcome == TrackingLogic.ImplicitTriggerOutcome.DontTriggerPaywall) {
                return@withErrorTracking
            }
        }

        try {
            waitForEntitlementsAndConfig(request, null, dependencyContainer)
        } catch (e: Throwable) {
            logErrors(request, e)
            return@withErrorTracking
        }

        val outcome =
            TrackingLogic.canTriggerPaywall(
                event,
                dependencyContainer.configManager.triggersByEventName.keys
                    .toSet(),
                paywallView,
            )

        var statePublisher = MutableSharedFlow<PaywallState>()

        when (outcome) {
            TrackingLogic.ImplicitTriggerOutcome.DeepLinkTrigger -> {
                dismiss()
            }

            TrackingLogic.ImplicitTriggerOutcome.ClosePaywallThenTriggerPaywall -> {
                val lastPresentationItems = presentationItems.last ?: return@withErrorTracking
                val presentationResult = internallyGetPresentationResult(event, PresentationRequestType.HandleImplicitTrigger)
                if (presentationResult is PresentationResult.Paywall) {
                    dismissForNextPaywall()
                    // The feature block belongs to the original register call, so the next
                    // paywall keeps the gating of the one it replaces, as on iOS.
                    request.paywallOverrides =
                        PaywallOverrides().apply {
                            featureGatingBehavior = lastPresentationItems.featureGatingBehavior
                        }
                    statePublisher = lastPresentationItems.statePublisher
                } else {
                    return@withErrorTracking
                }
            }

            TrackingLogic.ImplicitTriggerOutcome.TriggerPaywall -> {}
            TrackingLogic.ImplicitTriggerOutcome.DontTriggerPaywall -> {
                return@withErrorTracking
            }

            else -> {}
        }

        request.flags.isPaywallPresented = isPaywallPresented

        internallyPresent(request, statePublisher)
    }
}
