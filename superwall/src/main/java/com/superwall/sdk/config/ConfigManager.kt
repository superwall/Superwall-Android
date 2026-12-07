package com.superwall.sdk.config

import android.content.Context
import com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent
import com.superwall.sdk.config.models.ConfigurationStatus
import com.superwall.sdk.config.options.SuperwallOptions
import com.superwall.sdk.dependencies.DeviceHelperFactory
import com.superwall.sdk.dependencies.DeviceInfoFactory
import com.superwall.sdk.dependencies.HasExternalPurchaseControllerFactory
import com.superwall.sdk.dependencies.RequestFactory
import com.superwall.sdk.dependencies.RuleAttributesFactory
import com.superwall.sdk.dependencies.StoreTransactionFactory
import com.superwall.sdk.identity.IdentityManager
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.misc.awaitFirstValidConfig
import com.superwall.sdk.misc.primitives.StateActor
import com.superwall.sdk.models.config.Config
import com.superwall.sdk.models.entitlements.SubscriptionStatus
import com.superwall.sdk.models.triggers.Experiment
import com.superwall.sdk.models.triggers.ExperimentID
import com.superwall.sdk.models.triggers.Trigger
import com.superwall.sdk.models.triggers.TriggerPreloadBehavior
import com.superwall.sdk.network.SuperwallAPI
import com.superwall.sdk.network.awaitUntilNetworkExists
import com.superwall.sdk.network.device.DeviceHelper
import com.superwall.sdk.paywall.manager.PaywallManager
import com.superwall.sdk.storage.Storage
import com.superwall.sdk.store.Entitlements
import com.superwall.sdk.store.StoreManager
import com.superwall.sdk.store.testmode.TestMode
import com.superwall.sdk.web.WebPaywallRedeemer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.update

open class ConfigManager(
    override val context: Context,
    override val storeManager: StoreManager,
    override val entitlements: Entitlements,
    override val storage: Storage,
    override val network: SuperwallAPI,
    override val deviceHelper: DeviceHelper,
    override var options: SuperwallOptions,
    override val paywallManager: PaywallManager,
    override val webPaywallRedeemer: () -> WebPaywallRedeemer,
    override val factory: Factory,
    override val assignments: Assignments,
    override val paywallPreload: PaywallPreload,
    private val ioScope: IOScope,
    override val tracker: suspend (TrackableSuperwallEvent) -> Unit,
    override val testMode: TestMode? = null,
    override val identityManager: (() -> IdentityManager)? = null,
    override val setSubscriptionStatus: ((SubscriptionStatus) -> Unit)? = null,
    override val awaitUtilNetwork: suspend () -> Unit = {
        context.awaitUntilNetworkExists()
    },
    override val actor: StateActor<ConfigContext, ConfigState>,
) : ConfigContext {
    interface Factory :
        RequestFactory,
        DeviceInfoFactory,
        RuleAttributesFactory,
        DeviceHelperFactory,
        StoreTransactionFactory,
        HasExternalPurchaseControllerFactory

    override val scope: CoroutineScope get() = ioScope

    internal val configState: StateFlow<ConfigState> get() = actor.state

    // How many config fetches have failed, and the last failure. Only grows. A failed fetch can
    // be retried at once (HandleFetchFailure), so configState can move on from Failed before a
    // waiter reads it, and a StateFlow collector that finds the value it last saw (Retrieving)
    // is not woken at all. A waiter watches this count beside the state instead.
    private val failures = MutableStateFlow(0)

    @Volatile
    private var lastFailure: Throwable? = null

    init {
        // Counted after the state changes, so a register that reads the count and then the
        // state when it starts sees Failed (or what came after) once it sees the new count,
        // never the state before.
        actor.onUpdate { reducer, next ->
            if (reducer is ConfigState.Updates.SetFailed) {
                lastFailure = reducer.error
                next(reducer)
                failures.update { it + 1 }
            } else {
                next(reducer)
            }
        }
    }

    /** The number of config fetches that have failed so far, as it changes. */
    internal val configFailures: Flow<Int> get() = failures

    /** The number of config fetches that have failed so far. */
    internal fun configFailureCount(): Int = failures.value

    /** The error of the last config fetch that failed, if any has. */
    internal fun lastConfigFailure(): Throwable? = lastFailure

    /** [configState] as the public [ConfigurationStatus]: configured, failed or still pending. */
    internal val configurationStatus: Flow<ConfigurationStatus>
        get() = configState.map { it.toConfigurationStatus() }.distinctUntilChanged()

    /**
     * The current config, or null while it's being fetched or after the fetch failed. Reading it
     * while the fetch failed starts another one in the background.
     */
    val config: Config?
        get() {
            val current = actor.state.value
            if (current is ConfigState.Failed) {
                effect(ConfigState.Actions.RetryFailedFetch(current))
            }
            return current.getConfig()
        }

    /** How many times the last config request was retried. Sent as `X-Retry-Count`. */
    internal val configRetryCount: Int get() = actor.state.value.requestRetryCount

    val hasConfig: Flow<Config> =
        actor.state
            .mapNotNull { it.getConfig() }
            .take(1)

    private var _triggersByEventName = mutableMapOf<String, Trigger>()
    var triggersByEventName: Map<String, Trigger>
        get() = _triggersByEventName
        set(value) {
            _triggersByEventName = value.toMutableMap()
        }

    override fun setTriggers(triggers: Map<String, Trigger>) {
        triggersByEventName = triggers
    }

    val unconfirmedAssignments: Map<ExperimentID, Experiment.Variant>
        get() = assignments.unconfirmedAssignments

    suspend fun fetchConfiguration() {
        val current = actor.state.value
        if (current is ConfigState.Retrieving || current is ConfigState.Retrying) return
        immediate(ConfigState.Actions.FetchConfig)
    }

    /**
     * Fetches the config again if the last fetch failed, as iOS does. Called when the app
     * returns to the foreground and when `register` needs the config, so a temporary outage at
     * launch doesn't leave the SDK without a config until the app restarts.
     *
     * The retry runs on the actor, and this returns once it has moved the state on from the
     * failure, so a caller can wait on the fetch straight away.
     */
    suspend fun fetchConfigurationIfFailed() {
        val failure = actor.state.value as? ConfigState.Failed ?: return
        immediateUntil(ConfigState.Actions.RetryFailedFetch(failure)) { it != failure }
    }

    // Sync on caller for the mutation; preload follow-up goes through the actor.
    fun reset() {
        // Before looking for a config: the previous user's unconfirmed assignments are saved, and
        // without this the next config would keep them for the new user.
        assignments.reset()
        val config = actor.state.value.getConfig() ?: return
        assignments.choosePaywallVariants(config.triggers)
        effect(ConfigState.Actions.PreloadIfEnabled)
    }

    suspend fun reevaluateTestMode(
        config: Config? = null,
        appUserId: String? = null,
        aliasId: String? = null,
    ) {
        // Resolved in body, not as default param — actor reads in defaults trip MockK.
        val resolvedConfig = config ?: actor.state.value.getConfig() ?: return
        if (testMode == null) return
        immediate(
            ConfigState.Actions.ReevaluateTestMode(
                config = resolvedConfig,
                appUserId = appUserId,
                aliasId = aliasId,
            ),
        )
    }

    suspend fun getAssignments() {
        actor.state.awaitFirstValidConfig()
        immediate(ConfigState.Actions.GetAssignments)
    }

    suspend fun preloadAllPaywalls() {
        actor.state.awaitFirstValidConfig()
        immediate(ConfigState.Actions.PreloadAll)
    }

    /**
     * Re-runs preload if any DeviceHelper field referenced by IF_TRUE rules has
     * changed since the last preload. Cheap no-op when (a) config has no IF_TRUE
     * rule or (b) the fingerprint matches the last dispatched preload.
     *
     * Call this from change-emitting signals (subscription status, configuration
     * change, interface style override, store readiness, review-request increment).
     */
    suspend fun recheckPreloadIfNeeded() {
        val config = actor.state.value.getConfig() ?: return
        val hasIfTrue =
            config.triggers.any { trigger ->
                trigger.rules.any { it.preload.behavior == TriggerPreloadBehavior.IF_TRUE }
            }
        if (!hasIfTrue) return
        // Cheap pre-check; the authoritative dedup + atomic claim lives inside
        // paywallPreload.preloadAllPaywalls so it commits only when a preload
        // actually starts (and rolls back if the run is dropped).
        val fingerprint = deviceHelper.preloadFingerprint()
        if (paywallPreload.lastFingerprint.get() == fingerprint) return
        immediate(ConfigState.Actions.PreloadIfEnabled)
    }

    suspend fun preloadPaywallsByNames(eventNames: Set<String>) {
        actor.state.awaitFirstValidConfig()
        immediate(ConfigState.Actions.PreloadByNames(eventNames))
    }

    internal suspend fun refreshConfiguration(force: Boolean = false) {
        // A config that is still failed is fetched again by a new session too.
        (actor.state.value as? ConfigState.Failed)?.let { failure ->
            immediate(ConfigState.Actions.RetryFailedFetch(failure))
            return
        }
        if (actor.state.value.getConfig() == null) return
        immediate(ConfigState.Actions.RefreshConfig(force = force))
    }

    internal fun applyRetrievedConfigForTesting(config: Config) {
        actor.update(ConfigState.Updates.SetRetrieved(config))
    }

    internal fun setConfigStateForTesting(state: ConfigState) {
        actor.update(ConfigState.Updates.Set(state))
    }
}

/** Maps the internal config state to the public [ConfigurationStatus]. */
internal fun ConfigState.toConfigurationStatus(): ConfigurationStatus =
    when (this) {
        is ConfigState.Retrieved -> ConfigurationStatus.Configured
        is ConfigState.Failed -> ConfigurationStatus.Failed
        else -> ConfigurationStatus.Pending
    }
