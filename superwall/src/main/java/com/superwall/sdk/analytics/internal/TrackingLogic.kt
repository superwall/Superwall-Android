package com.superwall.sdk.analytics.internal

import android.annotation.SuppressLint
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.analytics.internal.trackable.PrivateSuperwallEvent
import com.superwall.sdk.analytics.internal.trackable.Trackable
import com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent
import com.superwall.sdk.analytics.superwall.IsInternalEvent
import com.superwall.sdk.analytics.superwall.SuperwallEvents
import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.models.paywall.PaywallURL
import com.superwall.sdk.paywall.view.PaywallView
import com.superwall.sdk.storage.core_data.convertFromJsonElement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.threeten.bp.LocalDateTime
import org.threeten.bp.ZoneOffset
import com.superwall.sdk.utilities.isoUtcString
import java.net.URI
import java.net.URL
import java.util.*

sealed class TrackingLogic {
    sealed class ImplicitTriggerOutcome {
        object TriggerPaywall : ImplicitTriggerOutcome()

        object DeepLinkTrigger : ImplicitTriggerOutcome()

        object DisallowedEventAsTrigger : ImplicitTriggerOutcome()

        object DontTriggerPaywall : ImplicitTriggerOutcome()

        object ClosePaywallThenTriggerPaywall : ImplicitTriggerOutcome()
    }

    companion object {
        suspend fun processParameters(
            trackableEvent: Trackable,
            appSessionId: String,
        ): TrackingParameters =
            withContext(Dispatchers.IO) {
                val superwallParameters = trackableEvent.getSuperwallParameters().toMutableMap()
                superwallParameters["app_session_id"] = appSessionId

                val dirtyAudienceFilterParams = trackableEvent.audienceFilterParams
                val eventName = trackableEvent.rawName

                val delegateParams: MutableMap<String, Any> = mutableMapOf("is_superwall" to true)

                // Add a special property if it's a superwall event
                val isStandardEvent =
                    trackableEvent is TrackableSuperwallEvent || trackableEvent is PrivateSuperwallEvent

                val audienceFilterParams: MutableMap<String, Any> =
                    mutableMapOf(
                        "\$is_standard_event" to isStandardEvent,
                        "\$event_name" to eventName,
                        "event_name" to eventName,
                    )

                // Filter then assign Superwall parameters
                superwallParameters.forEach { (key, value) ->
                    clean(value)?.let {
                        val keyWithDollar = "$$key"
                        audienceFilterParams[keyWithDollar] = it

                        // no $ for delegate methods
                        delegateParams[key] = it
                    }
                }

                // Filter then assign custom parameters
                dirtyAudienceFilterParams.forEach { (key, value) ->
                    clean(value)?.let {
                        if (key.startsWith("$")) {
                            // Log dropping key due to $ signs not allowed
                        } else {
                            delegateParams[key] = it
                            audienceFilterParams[key] = it
                        }
                    }
                }

                return@withContext TrackingParameters(delegateParams, audienceFilterParams)
            }

        /**
         * Whether the event goes to `SuperwallDelegate.handleSuperwallEvent` and
         * `Superwall.placements`. The SDK's internal diagnostics don't, as on iOS.
         */
        internal fun notifiesDelegate(event: Trackable): Boolean =
            event is TrackableSuperwallEvent && event.superwallPlacement !is IsInternalEvent

        fun isNotDisabledVerboseEvent(
            event: Trackable,
            disableVerboseEvents: Boolean?,
            isSandbox: Boolean,
        ): Boolean {
            val disableVerboseEvents = disableVerboseEvents ?: return true
            if (isSandbox) {
                return true
            }

            if (event is InternalSuperwallEvent.PresentationRequest) {
                return !disableVerboseEvents
            }

            (event as? InternalSuperwallEvent.PaywallLoad)?.let {
                return when (it.state) {
                    is InternalSuperwallEvent.PaywallLoad.State.Start,
                    is InternalSuperwallEvent.PaywallLoad.State.Complete,
                    -> !disableVerboseEvents

                    else -> true
                }
            }

            if (event is InternalSuperwallEvent.ShimmerLoad) {
                return !disableVerboseEvents
            }

            (event as? InternalSuperwallEvent.PaywallProductsLoad)?.let {
                return when (it.state) {
                    is InternalSuperwallEvent.PaywallProductsLoad.State.Start,
                    is InternalSuperwallEvent.PaywallProductsLoad.State.Complete,
                    -> !disableVerboseEvents

                    else -> true
                }
            }

            (event as? InternalSuperwallEvent.PaywallWebviewLoad)?.let {
                return when (it.state) {
                    is InternalSuperwallEvent.PaywallWebviewLoad.State.Start,
                    is InternalSuperwallEvent.PaywallWebviewLoad.State.Complete,
                    -> !disableVerboseEvents

                    else -> true
                }
            }

            return true
        }

        /**
         * Drops values that can't be sent. Also takes out NaN and infinite numbers, at any depth:
         * JSON can't hold them, so one would stop the whole batch of events it's sent with from
         * being encoded.
         */
        private fun clean(input: Any?): Any? = cleanValue(input)?.let { removingNonFiniteNumbers(it) }

        /**
         * Returns [value] without any NaN or infinite numbers, or null if [value] itself is one.
         * A nested map loses the key. A nested list gets a null in the number's place, so the
         * values after it keep their positions.
         */
        internal fun removingNonFiniteNumbers(value: Any): Any? =
            when (value) {
                is Double -> value.takeIf { it.isFinite() }
                is Float -> value.takeIf { it.isFinite() }
                is Map<*, *> ->
                    value.entries
                        .mapNotNull { (key, nested) ->
                            if (nested == null) key to null else removingNonFiniteNumbers(nested)?.let { key to it }
                        }.toMap()
                is List<*> -> value.map { nested -> nested?.let { removingNonFiniteNumbers(it) } }
                else -> value
            }

        @OptIn(ExperimentalSerializationApi::class)
        private fun cleanValue(input: Any?): Any? =
            input?.let { value ->
                when (value) {
                    is List<*> -> null
                    is Map<*, *> -> value
                    is String, is Double, is Float, is Int, is Long, is Boolean -> value
                    is JsonElement -> value.convertFromJsonElement()
                    is Date -> value.isoUtcString()
                    is LocalDateTime -> Date(value.atZone(ZoneOffset.UTC).toInstant().toEpochMilli()).isoUtcString()
                    is URI -> value.toASCIIString()
                    is URL -> value.toUriOrNull()?.toASCIIString() ?: value.toString()
                    else ->
                        javaTimeIsoString(value) ?: try {
                            Json.encodeToString(value)
                            value
                        } catch (e: SerializationException) {
                            when (value) {
                                is PaywallURL -> value.toString()
                                else -> null
                            }
                        }
                }
            }

        /** `java.time` types need API 26, so they're matched by name before the cast. */
        @SuppressLint("NewApi")
        private fun javaTimeIsoString(value: Any): String? {
            val epochMillis =
                when (value::class.java.name) {
                    "java.time.Instant" -> (value as java.time.Instant).toEpochMilli()
                    "java.time.ZonedDateTime" -> (value as java.time.ZonedDateTime).toInstant().toEpochMilli()
                    "java.time.OffsetDateTime" -> (value as java.time.OffsetDateTime).toInstant().toEpochMilli()
                    "java.time.LocalDateTime" ->
                        (value as java.time.LocalDateTime).toInstant(java.time.ZoneOffset.UTC).toEpochMilli()
                    else -> return null
                }
            return Date(epochMillis).isoUtcString()
        }

        private fun URL.toUriOrNull(): URI? =
            try {
                toURI()
            } catch (e: Exception) {
                null
            }

        /**
         * Every event name the SDK can send, on Android or iOS. A placement can't use one, so the
         * same names are rejected on both platforms.
         */
        internal val reservedEventNames: Set<String> =
            SuperwallEvents.values().map { it.rawName }.toSet() +
                setOf(
                    // Events Android sends that aren't in SuperwallEvents.
                    "config_refresh",
                    "device_attributes",
                    "enrichment_start",
                    "enrichment_fail",
                    "enrichment_complete",
                    "identity_alias",
                    "reset",
                    "error_thrown",
                    "cel_expression_result",
                    "notification_token",
                    "notification_open",
                    // Events only iOS sends.
                    "adServicesTokenRequest_start",
                    "adServicesTokenRequest_fail",
                    "adServicesTokenRequest_complete",
                    "networkDecoding_fail",
                    "paywallProductsLoad_missingProducts",
                    "paywallProductsLoad_retry",
                    "paywallWebviewLoad_processTerminated",
                    "stripeCheckout_start",
                    "stripeCheckout_submit",
                    "stripeCheckout_complete",
                    "stripeCheckout_fail",
                    "teleport_open",
                    "teleport_return",
                    "touches_began",
                )

        /**
         * Throws if [event] is the name of an event the SDK sends, which a placement can't use.
         * The error is the one iOS gives, so `register` reports it to the presentation handler.
         */
        @Throws(Exception::class)
        fun checkNotSuperwallEvent(event: String) {
            if (event !in reservedEventNames) return
            val message =
                "\"$event\" is the name of a standard Superwall event, so it can't be " +
                    "used as a placement. Rename your placement."
            Logger.debug(
                logLevel = LogLevel.error,
                scope = LogScope.paywallPresentation,
                message = message,
                info = mapOf("event" to event),
            )
            throw ReservedPlacementNameException(message)
        }

        fun canTriggerPaywall(
            event: Trackable,
            triggers: Set<String>,
            paywallView: PaywallView?,
        ): ImplicitTriggerOutcome {
            if (event is TrackableSuperwallEvent && event.superwallPlacement.rawName == SuperwallEvents.DeepLink.rawName) {
                return ImplicitTriggerOutcome.DeepLinkTrigger
            }

            if (!triggers.contains(event.rawName)) {
                Logger.debug(
                    LogLevel.debug,
                    LogScope.all,
                    "!! canTriggerPaywall: triggers.contains(event.rawName) ${event.rawName} $triggers",
                )
                return ImplicitTriggerOutcome.DontTriggerPaywall
            }

            // Check if we're trying to trigger the same exit offer event again to prevent infinite loops
            // Allow different exit offer events to chain (e.g., transaction_abandon -> paywall_decline)
            val referringEventName = paywallView?.info?.presentedByEventWithName
            if (referringEventName != null && event is TrackableSuperwallEvent) {
                val currentEventName = event.superwallPlacement.backingEvent.rawName
                val exitOfferEvents =
                    setOf(
                        SuperwallEvents.TransactionAbandon.rawName,
                        SuperwallEvents.TransactionFail.rawName,
                        SuperwallEvents.PaywallDecline.rawName,
                        SuperwallEvents.CustomPlacement.rawName,
                    )

                // Only block if the current event matches the referring event (same exit offer type)
                if (exitOfferEvents.contains(referringEventName) && referringEventName == currentEventName) {
                    Logger.debug(
                        LogLevel.debug,
                        LogScope.all,
                        "!! canTriggerPaywall: Blocking duplicate exit offer event: $currentEventName",
                    )
                    return ImplicitTriggerOutcome.DontTriggerPaywall
                }
            }

            if (event is TrackableSuperwallEvent) {
                return when (event.superwallPlacement.backingEvent) {
                    SuperwallEvents.TransactionAbandon,
                    SuperwallEvents.TransactionFail,
                    SuperwallEvents.SurveyResponse,
                    SuperwallEvents.PaywallDecline,
                    SuperwallEvents.CustomPlacement,
                    -> ImplicitTriggerOutcome.ClosePaywallThenTriggerPaywall

                    else -> ImplicitTriggerOutcome.TriggerPaywall
                }
            }

            if (paywallView != null) {
                Logger.debug(
                    LogLevel.debug,
                    LogScope.all,
                    "!! canTriggerPaywall: paywallViewController != null",
                )
                return ImplicitTriggerOutcome.DontTriggerPaywall
            }

            return ImplicitTriggerOutcome.TriggerPaywall
        }
    }
}

/** Thrown when a placement has the name of an event the SDK sends. */
internal class ReservedPlacementNameException(
    message: String,
) : Exception(message)
