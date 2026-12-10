package com.superwall.sdk.analytics

import com.superwall.sdk.analytics.internal.track
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent.IntegrationAttributes
import com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.models.attribution.AttributionProvider
import com.superwall.sdk.models.internal.VendorId
import com.superwall.sdk.storage.Storage
import com.superwall.sdk.utilities.withErrorTracking
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.collections.map
import kotlin.collections.plus
import kotlin.collections.toMap
import kotlin.time.Duration.Companion.milliseconds

class AttributionManager(
    val storage: Storage,
    val track: suspend (TrackableSuperwallEvent) -> Unit,
    val ioScope: IOScope = IOScope(),
    val redeemAfterSetting: () -> Unit,
    val vendorId: () -> VendorId,
    val startIpCollection: () -> Unit = {},
    /** The user's current attributes, to tell which identifiers still need syncing. */
    val userAttributes: () -> Map<String, Any> = { emptyMap() },
    val setUserAttributes: (Map<String, Any?>) -> Unit = {},
) {
    /**
     * Backing field for integration identifiers.
     */
    private var _integrationAttributes: Map<AttributionProvider, String> = emptyMap()

    init {
        _integrationAttributes =
            storage.read(com.superwall.sdk.storage.IntegrationAttributes) ?: emptyMap()
    }

    val integrationAttributes: Map<String, String>
        get() =
            getFullAttributionIds()

    var lastIntegrationJob: Job? = null

    /**
     * Providers whose key is a plain word an app may use for an attribute of its own, and which
     * no integration reads from user attributes. `googleAds` is the advertising ID, which
     * integrations read under other names.
     */
    private val keysNotSyncedToUserAttributes =
        setOf(
            AttributionProvider.META,
            AttributionProvider.AMPLITUDE,
            AttributionProvider.MIXPANEL,
            AttributionProvider.GOOGLE_ADS,
            AttributionProvider.CUSTOM,
        ).map { it.rawName }.toSet()

    internal fun getFullAttributionIds() =
        _integrationAttributes
            .map {
                it.key.rawName to it.value
            }.toMap()

    /**
     * Copies the identifiers into user attributes, which is where Superwall's integrations
     * (AppsFlyer, Firebase, Mixpanel and the rest) read them when they forward a purchase.
     * The `integration_attributes` event alone never reaches them.
     *
     * Only what differs from the user's attributes is written, since each write sends a
     * `user_attributes` event and apps set these on every launch. An identifier that was set
     * before and is now left out is cleared, unless the app has since put another value there.
     */
    private fun syncUserAttributes(
        previous: Map<String, String>,
        current: Map<String, String>,
    ) {
        val existing = userAttributes()
        val changes = mutableMapOf<String, Any?>()
        for ((key, value) in current) {
            if (key !in keysNotSyncedToUserAttributes && existing[key] != value) {
                changes[key] = value
            }
        }
        for ((key, value) in previous) {
            if (key !in keysNotSyncedToUserAttributes && key !in current && existing[key] == value) {
                changes[key] = null
            }
        }
        if (changes.isNotEmpty()) {
            setUserAttributes(changes)
        }
    }

    fun setIntegrationAttributes(attributes: Map<AttributionProvider, String>) {
        if (lastIntegrationJob != null) {
            runCatching { lastIntegrationJob?.cancel() }
        }
        lastIntegrationJob =
            ioScope.launch {
                delay(500.milliseconds)
                withErrorTracking {
                    val previous = getFullAttributionIds()
                    _integrationAttributes = attributes

                    val merged = getFullAttributionIds()
                    syncUserAttributes(previous = previous, current = merged)
                    storage.write(
                        com.superwall.sdk.storage.IntegrationAttributes,
                        _integrationAttributes,
                    )
                    if (attributes.containsKey(AttributionProvider.APPSFLYER_ID)) {
                        startIpCollection()
                    }
                    ioScope.launch {
                        track(IntegrationAttributes(merged))
                        redeemAfterSetting()
                    }
                }
            }
    }
}
