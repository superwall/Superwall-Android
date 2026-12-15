package com.superwall.sdk.config

import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.config.options.computedShouldPreload
import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.misc.Either
import com.superwall.sdk.misc.fold
import com.superwall.sdk.misc.onError
import com.superwall.sdk.misc.primitives.Reducer
import com.superwall.sdk.misc.primitives.TypedAction
import com.superwall.sdk.misc.then
import com.superwall.sdk.misc.thenIf
import com.superwall.sdk.models.config.Config
import com.superwall.sdk.models.entitlements.SubscriptionStatus
import com.superwall.sdk.storage.DisableVerboseEvents
import com.superwall.sdk.storage.LatestConfig
import com.superwall.sdk.storage.LatestEnrichment
import com.superwall.sdk.store.testmode.TestModeLogic
import com.superwall.sdk.store.testmode.TestModeReason
import com.superwall.sdk.web.WebPaywallRedeemer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

sealed class ConfigState {
    /**
     * How many times the config request behind this state has been retried: the one in flight
     * while fetching or refreshing, otherwise the last one. Sent as `X-Retry-Count`.
     */
    internal open val requestRetryCount: Int get() = 0

    object None : ConfigState()

    object Retrieving : ConfigState()

    data class Retrying(
        override val requestRetryCount: Int = 1,
        /**
         * The failed fetch that the fetch in flight was started to recover from, if any. A fetch
         * that fails can be retried at once, so [Failed] may be the state only for a moment: this
         * keeps the failure readable for a `register` that was waiting when it happened.
         */
        internal val after: Failed? = null,
    ) : ConfigState()

    data class Retrieved(
        val config: Config,
        /** A refresh of [config] is in flight: another would race it and could apply the older answer last. */
        internal val refreshing: Boolean = false,
        /** A refresh asked for while one was in flight, run once it ends: null if none, else its `force`. */
        internal val queuedRefresh: Boolean? = null,
        override val requestRetryCount: Int = 0,
    ) : ConfigState()

    data class Failed(
        val throwable: Throwable,
        /** How many fetches in a row have failed. Not the retries within one request. */
        val retryCount: Int = 0,
        override val requestRetryCount: Int = 0,
    ) : ConfigState()

    internal sealed class Updates(
        override val reduce: (ConfigState) -> ConfigState,
    ) : Reducer<ConfigState> {
        /** A fetch is starting. One that follows a failed fetch is a retry of it, and carries it. */
        object SetRetrieving : Updates({
            if (it is Failed) Retrying(requestRetryCount = 0, after = it) else Retrieving
        })

        /**
         * The config request in flight is being retried. Counted only while fetching or
         * refreshing: a request that lost the cached path's deadline can still retry after the
         * saved config is in use, and must not take it away.
         */
        object CountRetry : Updates({
            when (it) {
                is Retrieving -> Retrying(1)
                is Retrying -> it.copy(requestRetryCount = it.requestRetryCount + 1)
                is Retrieved -> if (it.refreshing) it.copy(requestRetryCount = it.requestRetryCount + 1) else it
                else -> it
            }
        })

        data class SetRetrieved(val config: Config) : Updates({
            Retrieved(config, requestRetryCount = it.requestRetryCount)
        })

        data class SetFailed(
            val error: Throwable,
            val retryCount: Int = 0,
        ) : Updates({ Failed(error, retryCount, requestRetryCount = it.requestRetryCount) })

        data class Set(val state: ConfigState) : Updates({ state })

        object StartRefresh : Updates({ (it as? Retrieved)?.copy(refreshing = true, requestRetryCount = 0) ?: it })

        data class QueueRefresh(val force: Boolean) : Updates({
            (it as? Retrieved)?.copy(queuedRefresh = (it.queuedRefresh ?: false) || force) ?: it
        })

        object EndRefresh : Updates({ (it as? Retrieved)?.copy(refreshing = false, queuedRefresh = null) ?: it })
    }

    internal sealed class Actions(
        override val execute: suspend ConfigContext.() -> Unit,
    ) : TypedAction<ConfigContext> {
        object FetchConfig : Actions(exec@{
            val current = state.value
            if (current is Retrieving || current is Retrying) return@exec

            // Capture before transitioning out of Failed; Retrieved resets the lineage.
            val priorRetries = (current as? Failed)?.retryCount ?: 0

            update(Updates.SetRetrieving)
            fetchConfig(priorRetries)
        })

        /**
         * Fetches again only if [failure] is still the state when this runs. Several of these
         * can be queued for one failure before the first one runs (a return to the foreground,
         * a `register`, each read of [ConfigManager.config]): the first one fetches, and the rest
         * find its config, or its newer failure, and must not fetch again.
         */
        data class RetryFailedFetch(val failure: Failed) : Actions({
            if (state.value == failure) immediate(FetchConfig)
        })

        data class HandleFetchFailure(
            val error: Throwable,
            val priorRetries: Int,
            val isConfigFromCache: Boolean,
        ) : Actions({
            error.printStackTrace()
            val newRetries = priorRetries + 1
            update(Updates.SetFailed(error, retryCount = newRetries))
            val failure = state.value as? Failed
            if (failure != null && !isConfigFromCache && newRetries <= 1) {
                effect(RetryFailedFetch(failure))
            }
            track(InternalSuperwallEvent.ConfigFail(error.message ?: "Unknown error"))
            Logger.debug(
                logLevel = LogLevel.error,
                scope = LogScope.superwallCore,
                message = "Failed to Fetch Configuration",
                error = error,
            )
        })

        data class RefreshConfig(val force: Boolean = false) : Actions(exec@{
            val oldConfig = state.value.getConfig() ?: return@exec
            if (!force && !oldConfig.featureFlags.enableConfigRefresh) return@exec

            scope.launch { deviceHelper.getEnrichment(0, 1.seconds) }

            // One refresh at a time: a second one finishing first would have its newer config
            // replaced by this one's. One asked for meanwhile runs once this one ends.
            if ((state.value as? Retrieved)?.refreshing == true) {
                update(Updates.QueueRefresh(force))
                return@exec
            }
            update(Updates.StartRefresh)

            // The request runs outside the actor: with retries it can take minutes, and the
            // actions queued after it (test mode, assignments, preloads) must not wait for it.
            sideEffect {
                // Until the new config is applied, not just fetched: a refresh queued meanwhile
                // would otherwise fetch again from the config this one is about to replace.
                var handedOver = false
                try {
                    val startTime = System.currentTimeMillis()
                    network
                        .getConfig {
                            update(Updates.CountRetry)
                            awaitUtilNetwork()
                        }.fold(
                            onSuccess = { newConfig ->
                                effect(
                                    ApplyRefreshedConfig(
                                        newConfig,
                                        fetchDuration = System.currentTimeMillis() - startTime,
                                    ),
                                )
                                handedOver = true
                            },
                            onFailure = { e ->
                                Logger.debug(
                                    logLevel = LogLevel.warn,
                                    scope = LogScope.superwallCore,
                                    message = "Failed to refresh configuration.",
                                    info = null,
                                    error = e,
                                )
                            },
                        )
                } finally {
                    // On the actor, like the success path: that keeps ending a refresh in order
                    // with a refresh asked for meanwhile, which queues itself there.
                    if (!handedOver) effect(EndRefresh)
                }
            }
        })

        object EndRefresh : Actions({ endRefresh(queued = (state.value as? Retrieved)?.queuedRefresh) })

        data class ApplyRefreshedConfig(
            val newConfig: Config,
            val fetchDuration: Long,
        ) : Actions({
            // Before SetRetrieved replaces the state, and with it the refresh asked for meanwhile.
            val queued = (state.value as? Retrieved)?.queuedRefresh
            val retryCount = state.value.requestRetryCount
            try {
                Either
                    .Success<Config, Throwable>(newConfig)
                    .then { newConfig ->
                        val previous = state.value.getConfig()
                        if (previous != null) {
                            val changedPaywalls = PaywallPreload.changedPaywallIds(previous, newConfig)
                            if (changedPaywalls.isNotEmpty()) {
                                paywallManager.resetPaywallRequestCache(changedPaywalls)
                                paywallPreload.invalidatePreloadFingerprint()
                            }
                            paywallPreload.removeUnusedPaywallVCsFromCache(previous, newConfig)
                        }
                        newConfig
                    }.then { newConfig ->
                        immediate(ApplyConfig(newConfig))
                        update(Updates.SetRetrieved(newConfig))
                        track(
                            InternalSuperwallEvent.ConfigRefresh(
                                isCached = false,
                                buildId = newConfig.buildId,
                                fetchDuration = fetchDuration,
                                retryCount = retryCount,
                            ),
                        )
                        newConfig
                    }.fold(
                        onSuccess = { effect(PreloadIfEnabled) },
                        onFailure = { e ->
                            Logger.debug(
                                logLevel = LogLevel.warn,
                                scope = LogScope.superwallCore,
                                message = "Failed to apply the refreshed configuration.",
                                info = null,
                                error = e,
                            )
                        },
                    )
            } finally {
                endRefresh(queued)
            }
        })

        data class ApplyConfig(val config: Config) : Actions({
            storage.write(DisableVerboseEvents, config.featureFlags.disableVerboseEvents)
            setTriggers(ConfigLogic.getTriggersByEventName(config.triggers))
            deviceHelper.startIpCollectionIfEnabled(config)
            assignments.choosePaywallVariants(config.triggers)

            // Replaces the mapping, so products and entitlements removed from the dashboard
            // don't linger from earlier configs.
            entitlements.setEntitlementsByProductId(ConfigLogic.extractAllEntitlementsByProductId(config))

            val manager = testMode
            val wasTestMode = manager?.isTestMode == true
            manager?.evaluateTestMode(
                config = config,
                bundleId = deviceHelper.bundleId,
                appUserId = identityManager?.invoke()?.appUserId,
                aliasId = identityManager?.invoke()?.aliasId,
                testModeBehavior = options.testModeBehavior,
            )
            val testModeJustActivated = !wasTestMode && manager?.isTestMode == true

            if (manager?.isTestMode == true) {
                if (testModeJustActivated) {
                    val defaultStatus = manager.buildSubscriptionStatus()
                    manager.setOverriddenSubscriptionStatus(defaultStatus)
                    entitlements.setSubscriptionStatus(defaultStatus)
                }
                scope.launch { manager.activate(config, testModeJustActivated) }
            } else {
                if (wasTestMode) {
                    manager?.clearTestModeState()
                    setSubscriptionStatus?.invoke(SubscriptionStatus.Inactive)
                }
                scope.launch {
                    storeManager.loadPurchasedProducts(entitlements.entitlementsByProductId)
                }
            }
            // Every config is saved, last, so that one this SDK failed to apply isn't: the next
            // launch may start from it, and must not start from an older one. A config that put
            // this launch in test mode isn't saved, and the one saved before it is deleted, as on
            // iOS: starting the next launch from it would show real products until the refresh
            // turned test mode back on.
            if (manager?.testModeReason.comesFromConfig) {
                delete(LatestConfig)
            } else {
                storage.write(LatestConfig, config)
            }
        })

        data class ReevaluateTestMode(
            val config: Config,
            val appUserId: String?,
            val aliasId: String?,
        ) : Actions(exec@{
            val manager = testMode ?: return@exec
            val wasTestMode = manager.isTestMode
            manager.evaluateTestMode(
                config = config,
                bundleId = deviceHelper.bundleId,
                appUserId = appUserId ?: identityManager?.invoke()?.appUserId,
                aliasId = aliasId ?: identityManager?.invoke()?.aliasId,
                testModeBehavior = options.testModeBehavior,
            )
            val isNowTestMode = manager.isTestMode
            if (wasTestMode && !isNowTestMode) {
                manager.clearTestModeState()
                setSubscriptionStatus?.invoke(SubscriptionStatus.Inactive)
            } else if (!wasTestMode && isNowTestMode) {
                scope.launch { manager.activate(config, justActivated = true) }
            }
        })

        object PreloadIfEnabled : Actions(exec@{
            if (!options.computedShouldPreload(deviceHelper.deviceTier)) return@exec
            val config = state.value.getConfig() ?: return@exec
            paywallPreload.preloadAllPaywalls(
                config,
                context,
                fingerprint = deviceHelper.preloadFingerprint(),
            )
        })

        object PreloadAll : Actions(exec@{
            val config = state.value.getConfig() ?: return@exec
            paywallPreload.preloadAllPaywalls(config, context)
        })

        data class PreloadByNames(
            val eventNames: Set<String>,
        ) : Actions(exec@{
            val config = state.value.getConfig() ?: return@exec
            paywallPreload.preloadPaywallsByNames(config, eventNames)
        })

        object GetAssignments : Actions(exec@{
            val config = state.value.getConfig() ?: return@exec
            config.triggers.takeUnless { it.isEmpty() }?.let { triggers ->
                try {
                    assignments
                        .getAssignments(triggers)
                        .then {
                            // The preload fingerprint carries no assignment state, so a
                            // fresh server assignment must invalidate it for the preload
                            // pass to run; already-cached paywalls are skipped there.
                            paywallPreload.invalidatePreloadFingerprint()
                            effect(PreloadIfEnabled)
                        }
                        .onError { err ->
                            Logger.debug(
                                logLevel = LogLevel.error,
                                scope = LogScope.configManager,
                                message = "Error retrieving assignments.",
                                error = err,
                            )
                        }
                } catch (e: Throwable) {
                    e.printStackTrace()
                    Logger.debug(
                        logLevel = LogLevel.error,
                        scope = LogScope.configManager,
                        message = "Error retrieving assignments.",
                        error = e,
                    )
                }
            }
        })
    }
}

internal fun ConfigState.getConfig(): Config? =
    when (this) {
        is ConfigState.Retrieved -> config
        else -> null
    }

/** Ends the refresh in flight, and starts the one asked for meanwhile ([queued]: its `force`), if any. */
private fun ConfigContext.endRefresh(queued: Boolean?) {
    update(ConfigState.Updates.EndRefresh)
    queued?.let { force -> effect(ConfigState.Actions.RefreshConfig(force = force)) }
}

/**
 * The config the previous launch saved, unless it would put this launch in test mode. Test
 * mode is only entered from a config fetched during the current launch, as on iOS, so a saved
 * config that turned it on is deleted.
 */
private fun ConfigContext.cachedConfigForLaunch(): Config? {
    val cached = storage.read(LatestConfig) ?: return null
    val manager = testMode
    if (manager != null) {
        val reason =
            TestModeLogic.evaluate(
                config = cached,
                bundleId = deviceHelper.bundleId,
                appUserId = identityManager?.invoke()?.appUserId,
                aliasId = identityManager?.invoke()?.aliasId,
                behavior = options.testModeBehavior,
                isTestEnvironment = manager.isTestEnvironment,
            )
        if (reason.comesFromConfig) {
            delete(LatestConfig)
            return null
        }
    }
    return cached
}

/** Whether test mode was turned on by the config, rather than by `SuperwallOptions`. */
internal val TestModeReason?.comesFromConfig: Boolean
    get() = this is TestModeReason.ConfigMatch || this is TestModeReason.ApplicationIdMismatch

/**
 * Fetches the config and applies it, with the state already set to [ConfigState.Retrieving].
 * [priorRetries] is how many fetches in a row have failed before this one.
 */
private suspend fun ConfigContext.fetchConfig(priorRetries: Int) {
    val oldConfig = cachedConfigForLaunch()
    val status = entitlements.status.value
    val cacheLimit =
        if (status is SubscriptionStatus.Active) 500.milliseconds else 1.seconds

    // A subscriber with a saved config starts from it at once and refreshes it in the
    // background, whatever its enableConfigRefresh flag.
    val startsFromSavedConfig = oldConfig != null && status is SubscriptionStatus.Active

    var isConfigFromCache = false
    var isEnrichmentFromCache = false
    var configDuration = 0L

    val configDeferred =
        scope.async {
            val start = System.currentTimeMillis()
            (
                if (startsFromSavedConfig) {
                    isConfigFromCache = true
                    Either.Success(oldConfig!!)
                } else if (oldConfig?.featureFlags?.enableConfigRefresh == true) {
                    // Race the request against the deadline, and cancel it when the deadline
                    // wins: cancelling disconnects the connection (RequestExecutor), so a
                    // server that never answers doesn't hold this up.
                    val call =
                        scope.async {
                            network.getConfig {
                                update(ConfigState.Updates.CountRetry)
                                awaitUtilNetwork()
                            }
                        }
                    val result =
                        try {
                            withTimeoutOrNull(cacheLimit) { call.await() }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            e.printStackTrace()
                            null
                        } finally {
                            if (!call.isCompleted) call.cancel()
                        }
                    if (result is Either.Success) {
                        result
                    } else {
                        isConfigFromCache = true
                        Either.Success(oldConfig)
                    }
                } else {
                    network.getConfig {
                        update(ConfigState.Updates.CountRetry)
                        awaitUtilNetwork()
                    }
                }
            ).also {
                configDuration = System.currentTimeMillis() - start
            }
        }

    val enrichmentDeferred =
        scope.async {
            val cached = storage.read(LatestEnrichment)
            if (startsFromSavedConfig && cached != null) {
                // Nothing to wait for: the saved enrichment is used now, and a fresh
                // one is fetched in the background below.
                deviceHelper.setEnrichment(cached)
                isEnrichmentFromCache = true
                Either.Success(cached)
            } else if (startsFromSavedConfig || oldConfig?.featureFlags?.enableConfigRefresh == true) {
                val res =
                    deviceHelper
                        .getEnrichment(0, cacheLimit)
                        .then { storage.write(LatestEnrichment, it) }
                if (res.getSuccess() == null) {
                    cached?.let {
                        deviceHelper.setEnrichment(cached)
                        isEnrichmentFromCache = true
                        Either.Success(it)
                    } ?: res
                } else {
                    res
                }
            } else {
                deviceHelper.getEnrichment(0, 1.seconds)
            }
        }

    @Suppress("UNCHECKED_CAST")
    val configResult = configDeferred.await() as Either<Config, Throwable>

    configResult
        .then { config ->
            // A subscriber's saved config is tracked when its refresh lands.
            if (!startsFromSavedConfig) {
                // Tracked in order, before device_attributes and the config being applied, as on iOS.
                tracker(
                    InternalSuperwallEvent.ConfigRefresh(
                        isCached = isConfigFromCache,
                        buildId = config.buildId,
                        fetchDuration = configDuration,
                        retryCount = state.value.requestRetryCount,
                    ),
                )
            }
        }.then {
            // The device template reads enrichment as it is at that moment, and a fresh install
            // has none saved, so the in-flight enrichment gets a bounded window to land before
            // device attributes are read, as on iOS. Read any earlier and device_attributes
            // goes out without demandScore and the rest on a first launch. This is the only
            // enrichment wait before Retrieved, so Retrieved still waits 1s at most for it.
            // await() is idempotent; the retry launch below reuses it.
            withTimeoutOrNull(1.seconds) { enrichmentDeferred.await() }
            // Only with a config: device attributes carry what it enriches them with.
            tracker(InternalSuperwallEvent.DeviceAttributes(factory.makeSessionDeviceAttributes()))
        }.then { config -> immediate(ConfigState.Actions.ApplyConfig(config)) }
        .then { config ->
            update(ConfigState.Updates.SetRetrieved(config))
        }.thenIf(testMode?.isTestMode != true) {
                sideEffect {
                    webPaywallRedeemer().redeem(WebPaywallRedeemer.RedeemType.Existing)
                }
        }.then { config ->
            if (testMode?.isTestMode != true &&
                options.computedShouldPreload(deviceHelper.deviceTier)
            ) {
                // Pure cache warm — StoreManager caches products and fetches
                // per-paywall on demand, so this must not gate Retrieved.
                val productIds = config.paywalls.flatMap { it.productIds }.toSet()
                scope.launch {
                    try {
                        storeManager.products(productIds)
                    } catch (e: Throwable) {
                        Logger.debug(
                            logLevel = LogLevel.error,
                            scope = LogScope.productsManager,
                            message = "Failed to preload products",
                            error = e,
                        )
                    }
                }
            }
        }.then {
            scope.launch {
                val enrichmentResult = enrichmentDeferred.await()
                if (isEnrichmentFromCache || enrichmentResult.getThrowable() != null) {
                    deviceHelper.getEnrichment(6, 1.seconds)
                }
            }
        }.fold(
            onSuccess = {
                // Preload before refresh — cached boot serves cached paywalls fast.
                effect(ConfigState.Actions.PreloadIfEnabled)
                if (isConfigFromCache) {
                    // The refresh skips the flag check for a subscriber's saved config.
                    effect(ConfigState.Actions.RefreshConfig(force = startsFromSavedConfig))
                }
            },
            onFailure = { e ->
                immediate(ConfigState.Actions.HandleFetchFailure(e, priorRetries, isConfigFromCache))
            },
        )
}
