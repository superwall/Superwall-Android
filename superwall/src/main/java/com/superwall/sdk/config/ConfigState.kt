package com.superwall.sdk.config

import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.config.options.computedShouldPreload
import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.misc.Either
import com.superwall.sdk.misc.fold
import com.superwall.sdk.misc.into
import com.superwall.sdk.misc.onError
import com.superwall.sdk.misc.primitives.Reducer
import com.superwall.sdk.misc.primitives.TypedAction
import com.superwall.sdk.misc.then
import com.superwall.sdk.misc.thenIf
import com.superwall.sdk.models.config.Config
import com.superwall.sdk.models.entitlements.SubscriptionStatus
import com.superwall.sdk.network.NetworkError
import com.superwall.sdk.storage.DisableVerboseEvents
import com.superwall.sdk.storage.LatestConfig
import com.superwall.sdk.storage.LatestEnrichment
import com.superwall.sdk.store.testmode.TestModeLogic
import com.superwall.sdk.store.testmode.TestModeReason
import com.superwall.sdk.web.WebPaywallRedeemer
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

sealed class ConfigState {
    object None : ConfigState()

    object Retrieving : ConfigState()

    object Retrying : ConfigState()

    data class Retrieved(
        val config: Config,
    ) : ConfigState()

    data class Failed(
        val throwable: Throwable,
        val retryCount: Int = 0,
    ) : ConfigState()

    internal sealed class Updates(
        override val reduce: (ConfigState) -> ConfigState,
    ) : Reducer<ConfigState> {
        object SetRetrieving : Updates({ Retrieving })

        object SetRetrying : Updates({ Retrying })

        data class SetRetrieved(val config: Config) : Updates({ Retrieved(config) })

        data class SetFailed(
            val error: Throwable,
            val retryCount: Int = 0,
        ) : Updates({ Failed(error, retryCount) })

        data class Set(val state: ConfigState) : Updates({ state })
    }

    internal sealed class Actions(
        override val execute: suspend ConfigContext.() -> Unit,
    ) : TypedAction<ConfigContext> {
        object FetchConfig : Actions(exec@{
            val current = state.value
            if (current is Retrieving || current is Retrying) return@exec
            update(Updates.SetRetrieving)
            fetchConfig()
        })

        /**
         * Fetches the config again after a failed fetch. [ConfigManager.fetchConfigurationIfFailed]
         * has already moved the state from [Failed] to [Retrieving], so that a `register` waiting
         * on it waits for this fetch rather than failing straight away.
         */
        object RetryFetchConfig : Actions({ fetchConfig() })

        data class HandleFetchFailure(
            val error: Throwable,
        ) : Actions({
            error.printStackTrace()
            // Nothing fetches again until the app returns to the foreground or `register` is
            // called (see ConfigManager.fetchConfigurationIfFailed), as on iOS.
            update(Updates.SetFailed(error))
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

            configRetryCount.set(0)
            val startTime = System.currentTimeMillis()
            val result =
                network.getConfig {
                    configRetryCount.incrementAndGet()
                    awaitUtilNetwork()
                }

            result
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
                            fetchDuration = System.currentTimeMillis() - startTime,
                            retryCount = configRetryCount.get(),
                        ),
                    )
                    newConfig
                }.fold(
                    onSuccess = { effect(PreloadIfEnabled) },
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
        })

        data class ApplyConfig(val config: Config) : Actions({
            storage.write(DisableVerboseEvents, config.featureFlags.disableVerboseEvents)
            setTriggers(ConfigLogic.getTriggersByEventName(config.triggers))
            deviceHelper.startIpCollectionIfEnabled(config)
            assignments.choosePaywallVariants(config.triggers)

            ConfigLogic.extractEntitlementsByProductId(config.products).let {
                entitlements.addEntitlementsByProductId(it)
            }
            config.productsV3?.let { productsV3 ->
                ConfigLogic.extractEntitlementsByProductIdFromCrossplatform(productsV3).let {
                    entitlements.addEntitlementsByProductId(it)
                }
            }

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

            // Saved whatever its enableConfigRefresh flag says, so the next launch starts from
            // the latest config, as on iOS. A config that put this launch in test mode isn't
            // saved, and the one saved before it is deleted, since starting the next launch
            // from that would show real products until the refresh turned test mode back on.
            if (manager?.testModeReason.comesFromConfig) {
                delete(LatestConfig)
            } else {
                storage.write(LatestConfig, config)
            }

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
 *
 * - With a saved config and an active subscription, the saved config is used straight away and
 *   refreshed in the background, as on iOS, so a subscriber never waits on the network.
 * - With a saved config whose `enableConfigRefresh` flag is on, the request gets one attempt
 *   with a short deadline, and the saved config is used if it fails or runs out of time.
 * - Otherwise the request is retried up to `maxConfigRetryCount` times.
 */
private suspend fun ConfigContext.fetchConfig() {
    val oldConfig = cachedConfigForLaunch()
    val status = entitlements.status.value
    val isSubscribed = status is SubscriptionStatus.Active
    val cacheLimit = if (isSubscribed) 500.milliseconds else 1.seconds
    val usesCachedConfigStraightAway = oldConfig != null && isSubscribed
    val enableConfigRefresh = oldConfig?.featureFlags?.enableConfigRefresh == true

    var isConfigFromCache = false
    var isEnrichmentFromCache = false
    configRetryCount.set(0)
    var configDuration = 0L

    val configDeferred =
        scope.async {
            val start = System.currentTimeMillis()
            when {
                usesCachedConfigStraightAway -> {
                    isConfigFromCache = true
                    Either.Success(oldConfig!!)
                }
                oldConfig != null && enableConfigRefresh ->
                    network
                        .getConfig(maxRetry = 0, timeout = cacheLimit) {}
                        .into {
                            if (it is Either.Failure) {
                                isConfigFromCache = true
                                Either.Success(oldConfig)
                            } else {
                                it
                            }
                        }
                else ->
                    network.getConfig {
                        update(ConfigState.Updates.SetRetrying)
                        configRetryCount.incrementAndGet()
                        awaitUtilNetwork()
                    }
            }.also {
                configDuration = System.currentTimeMillis() - start
            }
        }

    val enrichmentDeferred =
        scope.async {
            val cached = storage.read(LatestEnrichment)
            when {
                // The refresh that follows fetches it.
                usesCachedConfigStraightAway ->
                    cached?.let {
                        deviceHelper.setEnrichment(it)
                        isEnrichmentFromCache = true
                        Either.Success(it)
                    } ?: Either.Failure(NetworkError.Unknown())
                enableConfigRefresh -> {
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
                }
                else -> deviceHelper.getEnrichment(0, 1.seconds)
            }
        }

    val attributesDeferred = scope.async { factory.makeSessionDeviceAttributes() }

    @Suppress("UNCHECKED_CAST")
    val configResult = configDeferred.await() as Either<Config, Throwable>

    configResult
        .then { config ->
            // The background refresh tracks the fetch when the saved config was used
            // straight away, as on iOS.
            if (!usesCachedConfigStraightAway) {
                // Tracked in order, before the config is applied, as on iOS.
                tracker(
                    InternalSuperwallEvent.ConfigRefresh(
                        isCached = isConfigFromCache,
                        buildId = config.buildId,
                        fetchDuration = configDuration,
                        retryCount = configRetryCount.get(),
                    ),
                )
            }
        }.then {
            // Only once a config has arrived: without it the attributes have no geo data.
            val attributes = attributesDeferred.await()
            @Suppress("UNCHECKED_CAST")
            tracker(InternalSuperwallEvent.DeviceAttributes(attributes as HashMap<String, Any>))
        }.then { config -> immediate(ConfigState.Actions.ApplyConfig(config)) }
        .then { config ->
            if (!usesCachedConfigStraightAway) {
                // Fresh installs have no stored enrichment fallback, so give the
                // in-flight enrichment a bounded window to land before publishing
                // Retrieved; await() is idempotent, the retry launch below reuses it.
                withTimeoutOrNull(1.seconds) { enrichmentDeferred.await() }
            }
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
            if (!usesCachedConfigStraightAway) {
                scope.launch {
                    val enrichmentResult = enrichmentDeferred.await()
                    if (isEnrichmentFromCache || enrichmentResult.getThrowable() != null) {
                        deviceHelper.getEnrichment(6, 1.seconds)
                    }
                }
            }
        }.fold(
            onSuccess = {
                // Preload before refresh — cached boot serves cached paywalls fast.
                effect(ConfigState.Actions.PreloadIfEnabled)
                if (usesCachedConfigStraightAway) {
                    // Refreshes whatever the saved config's flag says, as iOS does when it's
                    // handed the config it started from.
                    effect(ConfigState.Actions.RefreshConfig(force = true))
                } else if (isConfigFromCache) {
                    effect(ConfigState.Actions.RefreshConfig())
                }
            },
            onFailure = { e ->
                attributesDeferred.cancel()
                immediate(ConfigState.Actions.HandleFetchFailure(e))
            },
        )
}
