package com.superwall.sdk.config.options

import com.superwall.sdk.customercenter.CustomerCenterConfiguration
import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.store.testmode.TestModeBehavior
import java.util.*

// Options for configuring Superwall, including paywall presentation and appearance.
//
// Pass an instance of this class to
// ``Superwall/configure(apiKey:purchaseController:options:completion:)-52tke``.
class SuperwallOptions() {
    constructor(definition: SuperwallOptions.() -> Unit) : this() {
        definition()
    }

    // Configures the appearance and behavior of paywalls.
    var paywalls: PaywallOptions = PaywallOptions()

    // Configures the Customer Center presented via `Superwall.instance.presentCustomerCenter()`.
    var customerCenter: CustomerCenterConfiguration = CustomerCenterConfiguration.default

    var shouldObservePurchases = false

    // **WARNING**:  The different network environments that the SDK should use.
    // Only use this enum to set ``SuperwallOptions/networkEnvironment-swift.property``
    // if told so explicitly by the Superwall team.

    open class NetworkEnvironment(
        open val hostDomain: String,
    ) {
        open val baseHost: String
            get() = "api.$hostDomain"

        open val collectorHost: String
            get() = "collector.$hostDomain"

        // Release candidates use the production hosts, as on iOS.
        open val subscriptionHost: String
            get() =
                if (this is Release || this is ReleaseCandidate) {
                    "subscriptions-api.superwall.com"
                } else {
                    "subscriptions-api.superwall.dev"
                }

        open val scheme: String
            get() = "https"

        open val enrichmentHost: String
            get() =
                if (this is Release || this is ReleaseCandidate) {
                    "enrichment-api.superwall.com"
                } else {
                    "enrichment-api.superwall.dev"
                }

        // Install-attribution matching runs on its own host, separate from the
        // subscriptions API. Mirrors `mmpHost` on iOS, where release candidates
        // also use the production host.
        open val mmpHost: String
            get() =
                if (this is Release || this is ReleaseCandidate) {
                    "mmp.superwall.com"
                } else {
                    "mmp.superwall.dev"
                }

        // The host asked to learn the device's public IPv4 address. There's no
        // non-production version, so it's null outside release builds.
        open val ipV4EnrichmentHost: String?
            get() =
                if (this is Release || this is ReleaseCandidate) {
                    "v4.superwall-enrichment.com"
                } else {
                    null
                }

        // The host asked over IPv6 to learn the device's public IPv6 address. It's
        // reachable over both, so the SDK requires IPv6 for the request.
        open val ipV6EnrichmentHost: String?
            get() =
                if (this is Release || this is ReleaseCandidate) {
                    "beacon-v6.superwall.com"
                } else {
                    null
                }

        open val port: Int?
            get() = null

        // Default: Uses the standard latest environment.
        class Release : NetworkEnvironment("superwall.me")

        class ReleaseCandidate : NetworkEnvironment("superwallcanary.com")

        class Developer : NetworkEnvironment("superwall.dev")

        // The optional hosts default to the same `*.superwall.dev` hosts a `Custom`
        // environment used before they could be overridden.
        class Custom
            @JvmOverloads
            constructor(
                override val baseHost: String,
                override val collectorHost: String,
                override val scheme: String,
                override val port: Int?,
                override val subscriptionHost: String = "subscriptions-api.superwall.dev",
                override val enrichmentHost: String = "enrichment-api.superwall.dev",
                override val mmpHost: String = "mmp.superwall.dev",
            ) : NetworkEnvironment(baseHost)
    }

    // **WARNING:**: Determines which network environment your SDK should use.
    // Defaults to `.release`.  You should under no circumstance change this unless you
    // received the go-ahead from the Superwall team.
    var networkEnvironment: NetworkEnvironment = NetworkEnvironment.Release()

    // Controls which events are sent to the Superwall servers.
    //
    // Defaults to [EventTrackingBehavior.ALL]. Set this to [EventTrackingBehavior.SUPERWALL_ONLY]
    // to suppress user-initiated tracking, trigger fires, and user-attribute updates, or to
    // [EventTrackingBehavior.NONE] to stop all event collection (e.g. for GDPR compliance).
    //
    // You can also change this at runtime via [com.superwall.sdk.Superwall.eventTrackingBehavior].
    var eventTrackingBehavior: EventTrackingBehavior = EventTrackingBehavior.ALL

    // The user's consent for how their data is used for advertising, which Superwall
    // passes on with the conversions it uploads to Google Ads and Meta.
    //
    // While `adConsent` is [AdConsent.Unspecified], the default, the SDK uses the consent
    // stored by an IAB TCF consent banner when GDPR applies, and otherwise defaults to
    // granted; apps with users in the EEA, UK or Switzerland that don't use a TCF banner
    // should set an [AdConsent.Custom] from their consent flow. Where the values came from
    // is reported in the `adConsentSource` device attribute (`developer`, `tcf` or `default`).
    //
    // Both are reported as denied while [eventTrackingBehavior] is
    // [EventTrackingBehavior.NONE].
    //
    // You can also change this at runtime via [com.superwall.sdk.Superwall.adConsent].
    var adConsent: AdConsent = AdConsent.Unspecified

    // Whether the app has set [adConsent]. Only then does it take precedence over an IAB TCF
    // consent banner.
    internal val isAdConsentSet: Boolean
        get() = adConsent is AdConsent.Custom

    // Enables the sending of non-Superwall tracked events and properties back to the Superwall servers.
    // Defaults to `true`.
    //
    // **WARNING**: Deprecated. Use [eventTrackingBehavior] instead.
    // Setting this to `false` maps to [EventTrackingBehavior.SUPERWALL_ONLY] unless the current
    // value is already [EventTrackingBehavior.NONE], in which case `NONE` is preserved.
    // Setting it back to `true` maps to [EventTrackingBehavior.ALL].
    @Deprecated(
        "Use eventTrackingBehavior instead.",
        ReplaceWith("eventTrackingBehavior"),
    )
    var isExternalDataCollectionEnabled: Boolean
        get() = eventTrackingBehavior == EventTrackingBehavior.ALL
        set(value) {
            eventTrackingBehavior =
                when {
                    value -> EventTrackingBehavior.ALL
                    eventTrackingBehavior != EventTrackingBehavior.NONE -> EventTrackingBehavior.SUPERWALL_ONLY
                    else -> eventTrackingBehavior
                }
        }

    // Sets the device locale identifier to use when evaluating rules.
    //
    // This defaults to the `autoupdatingCurrent` locale identifier. However, you can set
    // this to any locale identifier to override it. E.g. `en_GB`. This is typically used for testing
    // purposes.
    //
    // You can also preview your paywall in different locales using
    // <doc:InAppPreviews>.
    var localeIdentifier: String? = null

    // Forwards events from the game controller to the paywall. Defaults to `false`.
    //
    // Set this to `true` to forward events from the Game Controller to the Paywall via ``Superwall/gamepadValueChanged(gamepad:element:)``.
    var isGameControllerEnabled: Boolean = false

    // The number of times the SDK retries fetching the Superwall configuration after a
    // network failure before it gives up. Defaults to 6, and can't be negative.
    //
    // Lower it if you want `register`'s `onError` handler to be called sooner when the
    // configuration can't be fetched.
    var maxConfigRetryCount: Int = 6
        set(value) {
            field = value.coerceAtLeast(0)
        }

    // Enables passing identifier to the Play Store as AccountId's. Defaults to `false`.
    var passIdentifiersToPlayStore: Boolean = false

    // Enables experimental device variables. These are subject to change. Defaults to `false`.
    var enableExperimentalDeviceVariables: Boolean = false

    /**
     * Derives `user.seed` from the ID passed to `identify(userId:)`. Defaults to `false`.
     *
     * When `false`, the seed is only derived from the user ID if Superwall has turned this on
     * for your app. Set this before configuring the SDK.
     *
     * ID-derived seeds are numbers from 0 to 99, and the same ID always gets the same seed, on
     * Android and iOS. Anonymous users keep their random seed until identified. Identifying the
     * user who is already identified doesn't change their seed.
     */
    var enableUserIdSeed: Boolean = false

    // Configuration for printing to the console.
    class Logging() {
        constructor(definition: Logging.() -> Unit) : this() {
            definition()
        }

        // Defines the minimum log level to print to the console. Defaults to `warn`.
        var level: LogLevel = LogLevel.warn

        // Defines the scope of logs to print to the console. Defaults to .all.
        var scopes: EnumSet<LogScope> = EnumSet.of(LogScope.all)
    }

    // The log scope and level to print to the console.
    var logging: Logging = Logging()

    var useMockReviews: Boolean = false

    // Controls when test mode activates. Defaults to `AUTOMATIC`.
    var testModeBehavior: TestModeBehavior = TestModeBehavior.AUTOMATIC
}

internal fun SuperwallOptions.NetworkEnvironment.toMap(): Map<String, Any> =
    listOfNotNull(
        "host_domain" to hostDomain,
        "base_host" to baseHost,
        "collector_host" to collectorHost,
        "subscription_host" to subscriptionHost,
        "enrichment_host" to enrichmentHost,
        "mmp_host" to mmpHost,
        "scheme" to scheme,
        port?.let { "port" to it },
    ).toMap()

internal fun SuperwallOptions.Logging.toMap(): Map<String, Any> =
    mapOf(
        "level" to level.toString(),
        "scopes" to scopes.map { it.toString() },
    )

internal fun SuperwallOptions.toMap(): Map<String, Any> =
    listOfNotNull(
        "paywalls" to paywalls.toMap(),
        "network_environment" to networkEnvironment.toMap(),
        "event_tracking_behavior" to eventTrackingBehavior.description,
        // Keep emitting the deprecated `is_external_data_collection_enabled` boolean so
        // backends/dashboards still reading it don't treat opted-out clients as the
        // default. Mirrors the deprecated property (true only for `ALL`).
        "is_external_data_collection_enabled" to (eventTrackingBehavior == EventTrackingBehavior.ALL),
        // Flat keys, like iOS's `adUserDataConsent`, `adPersonalizationConsent` and
        // `isAdConsentSet`, in the snake_case the other Android keys use.
        "ad_user_data_consent" to adConsent.statuses.adUserData.raw,
        "ad_personalization_consent" to adConsent.statuses.adPersonalization.raw,
        "is_ad_consent_set" to isAdConsentSet,
        localeIdentifier?.let { "locale_identifier" to it },
        "is_game_controller_enabled" to isGameControllerEnabled,
        "max_config_retry_count" to maxConfigRetryCount,
        "enable_user_id_seed" to enableUserIdSeed,
        "logging" to logging.toMap(),
        "test_mode_behavior" to testModeBehavior.name,
    ).toMap()
