package com.superwall.sdk.config

import android.content.Context
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.dependencies.RequestFactory
import com.superwall.sdk.dependencies.RuleAttributesFactory
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.misc.launchWithTracking
import com.superwall.sdk.models.config.Config
import com.superwall.sdk.models.paywall.CacheKey
import com.superwall.sdk.models.paywall.PaywallIdentifier
import com.superwall.sdk.models.triggers.Trigger
import com.superwall.sdk.paywall.manager.PaywallManager
import com.superwall.sdk.paywall.presentation.rule_logic.expression_evaluator.ExpressionEvaluating
import com.superwall.sdk.paywall.presentation.rule_logic.javascript.RuleEvaluator
import com.superwall.sdk.paywall.request.ResponseIdentifiers
import com.superwall.sdk.paywall.view.webview.WebviewChecker
import com.superwall.sdk.storage.LocalStorage
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicReference

class PaywallPreload
    @JvmOverloads
    constructor(
        val factory: Factory,
        val scope: IOScope,
        val storage: LocalStorage,
        val assignments: Assignments,
        val paywallManager: PaywallManager,
        private val track: suspend (InternalSuperwallEvent) -> Unit,
        /**
         * Evaluates audience filters when preloading by placement name, which has no `Context` to
         * ask [Factory] for an evaluator with. Without one, each audience's preload behavior
         * isn't applied there.
         */
        private val ruleEvaluator: (suspend () -> ExpressionEvaluating)? = null,
        /**
         * Suspends until the app has been in the foreground at least once. Preloading builds
         * WebViews on the main thread, which is wasted in a process started without UI, so it
         * waits for this.
         */
        private val awaitFirstForeground: suspend () -> Unit = {},
        /**
         * The config as it is now. A preload that waited for the foreground uses it in place of
         * the one it was started with, which a refresh may have replaced meanwhile: that
         * refresh's own preload was dropped, as this one was already running.
         */
        private val latestConfig: () -> Config? = { null },
    ) {
    interface Factory :
        RequestFactory,
        RuleAttributesFactory,
        RuleEvaluator.Factory

    private var currentPreloadingTask: Job? = null

    /**
     * Fingerprint of the device/store/subscription state of the most recent
     * preload that actually *started* (i.e. wasn't dropped by the "already
     * running" guard). Compared by ConfigManager.recheckPreloadIfNeeded to
     * decide whether attribute changes warrant a re-preload. Atomic so concurrent
     * rechecks don't both claim the same dispatch slot.
     */
    internal val lastFingerprint: AtomicReference<String?> = AtomicReference(null)

    suspend fun preloadAllPaywalls(
        config: Config,
        context: Context,
        fingerprint: String? = null,
    ) {
        if (fingerprint != null) {
            val previous = lastFingerprint.get()
            // Already preloaded this exact state, or another caller raced ahead.
            if (previous == fingerprint) return
            if (!lastFingerprint.compareAndSet(previous, fingerprint)) return
            // CAS won; if the preload below is dropped, roll back so future
            // rechecks can retry.
            if (currentPreloadingTask != null) {
                lastFingerprint.compareAndSet(fingerprint, previous)
                return
            }
        } else if (currentPreloadingTask != null) {
            return
        }

        currentPreloadingTask =
            scope.launchWithTracking {
                awaitFirstForeground()
                val current = latestConfig() ?: config
                val expressionEvaluator = factory.provideRuleEvaluator(context)
                val triggers =
                    ConfigLogic.filterTriggers(
                        current.triggers,
                        preloadingDisabled = current.preloadingDisabled,
                    )
                val confirmedAssignments = storage.getConfirmedAssignments()

                // If there's a prioritized campaign, preload its paywalls first.
                var remainingTriggers = triggers
                val prioritizedCampaignId = current.prioritizedCampaignId
                if (prioritizedCampaignId != null) {
                    val prioritizedTriggers =
                        triggers.filter { trigger ->
                            trigger.rules.any { it.experimentGroupId == prioritizedCampaignId }
                        }.toSet()
                    if (prioritizedTriggers.isNotEmpty()) {
                        val prioritizedIds =
                            ConfigLogic.getAllActiveTreatmentPaywallIds(
                                triggers = prioritizedTriggers,
                                confirmedAssignments = confirmedAssignments,
                                unconfirmedAssignments = assignments.unconfirmedAssignments,
                                expressionEvaluator = expressionEvaluator,
                            )
                        preloadPaywalls(paywallIdentifiers = withoutPresentedPaywall(prioritizedIds))
                        remainingTriggers = triggers - prioritizedTriggers

                        // Delay before preloading the rest to avoid resource contention.
                        delay(5000)
                    }
                }

                // Then preload all remaining paywalls.
                val paywallIds =
                    ConfigLogic.getAllActiveTreatmentPaywallIds(
                        triggers = remainingTriggers,
                        confirmedAssignments = confirmedAssignments,
                        unconfirmedAssignments = assignments.unconfirmedAssignments,
                        expressionEvaluator = expressionEvaluator,
                    )

                preloadPaywalls(paywallIdentifiers = withoutPresentedPaywall(paywallIds))
                currentPreloadingTask = null
            }
    }

    // Preloads paywalls referenced by the provided triggers, applying each audience's preload
    // behavior as preloadAllPaywalls does.
    suspend fun preloadPaywallsByNames(
        config: Config,
        eventNames: Set<String>,
    ) {
        val triggersToPreload = config.triggers.filter { eventNames.contains(it.eventName) }
        val triggerPaywallIdentifiers =
            getTreatmentPaywallIds(
                config,
                triggersToPreload.toSet(),
            )
        preloadPaywalls(withoutPresentedPaywall(triggerPaywallIdentifiers))
    }

    // The paywall on screen is never preloaded again, which would rebuild its view (as on iOS).
    private fun withoutPresentedPaywall(paywallIds: Set<String>): Set<String> {
        val presented = presentedPaywallId() ?: return paywallIds
        return paywallIds - presented
    }

    private fun presentedPaywallId(): PaywallIdentifier? =
        paywallManager.currentView
            ?.state
            ?.paywall
            ?.identifier

    // Preloads paywalls referenced by triggers. Nothing is tracked, and the WebView isn't asked
    // for, until the app has been in the foreground.
    private fun preloadPaywalls(paywallIdentifiers: Set<String>) {
        val paywallCount = paywallIdentifiers.size
        scope.launchWithTracking {
            awaitFirstForeground()
            track(
                InternalSuperwallEvent.PaywallPreload(
                    state = InternalSuperwallEvent.PaywallPreload.State.Start,
                    paywallCount = paywallCount,
                ),
            )

            if (WebviewChecker.webviewExists) {
                // List to hold all the Deferred objects
                val tasks = mutableListOf<Deferred<Any>>()

                for (identifier in paywallIdentifiers) {
                    val task =
                        async {
                            // Your asynchronous operation
                            val request =
                                factory.makePaywallRequest(
                                    eventData = null,
                                    responseIdentifiers =
                                        ResponseIdentifiers(
                                            paywallId = identifier,
                                            experiment = null,
                                        ),
                                    overrides = null,
                                    isDebuggerLaunched = false,
                                    presentationSourceType = null,
                                )
                            try {
                                paywallManager.getPaywallView(
                                    request = request,
                                    isForPresentation = true,
                                    isPreloading = true,
                                    delegate = null,
                                )
                            } catch (e: Exception) {
                                // Handle exception
                            }
                        }
                    tasks.add(task)
                }
                // Await all tasks
                tasks.awaitAll()
                track(
                    InternalSuperwallEvent.PaywallPreload(
                        state = InternalSuperwallEvent.PaywallPreload.State.Complete,
                        paywallCount = paywallCount,
                    ),
                )
            }
        }
    }

    private suspend fun getTreatmentPaywallIds(
        config: Config,
        triggers: Set<Trigger>,
    ): Set<String> {
        val preloadableTriggers = ConfigLogic.filterTriggers(triggers, config.preloadingDisabled)
        if (preloadableTriggers.isEmpty()) return emptySet()
        val confirmedAssignments = storage.getConfirmedAssignments()
        val expressionEvaluator =
            ruleEvaluator?.invoke()
                ?: return ConfigLogic.getActiveTreatmentPaywallIds(
                    preloadableTriggers,
                    confirmedAssignments,
                    assignments.unconfirmedAssignments,
                )
        return ConfigLogic.getAllActiveTreatmentPaywallIds(
            triggers = preloadableTriggers,
            confirmedAssignments = confirmedAssignments,
            unconfirmedAssignments = assignments.unconfirmedAssignments,
            expressionEvaluator = expressionEvaluator,
        )
    }

    internal fun invalidatePreloadFingerprint() {
        lastFingerprint.set(null)
    }

    internal suspend fun removeUnusedPaywallVCsFromCache(
        oldConfig: Config,
        newConfig: Config,
    ) {
        val presentedPaywallId = presentedPaywallId()

        val toRemove =
            (changedPaywallIds(oldConfig, newConfig) - presentedPaywallId).filterNotNull()
        toRemove.forEach {
            paywallManager.removePaywallView(it)
        }
        if (toRemove.isNotEmpty()) {
            invalidatePreloadFingerprint()
        }
    }

    companion object {
        /**
         * Identifiers of paywalls that were removed in [newConfig] or whose
         * [CacheKey] differs from [oldConfig] — i.e. whose cached content is stale.
         */
        internal fun changedPaywallIds(
            oldConfig: Config,
            newConfig: Config,
        ): Set<PaywallIdentifier> {
            val oldPaywallCacheIds: Map<PaywallIdentifier, CacheKey> =
                oldConfig.paywalls
                    .map { it.identifier to it.cacheKey }
                    .toMap()
            val newPaywallCacheIds: Map<PaywallIdentifier, CacheKey> =
                newConfig.paywalls.map { it.identifier to it.cacheKey }.toMap()

            val removedIds: Set<PaywallIdentifier> =
                (oldPaywallCacheIds.keys - newPaywallCacheIds.keys).toSet()

            return removedIds +
                newConfig.paywalls
                    .filter {
                        val oldCacheKey = oldPaywallCacheIds[it.identifier]
                        val keyChanged = oldCacheKey != newPaywallCacheIds[it.identifier]
                        oldCacheKey != null && keyChanged
                    }.map { it.identifier }
        }
    }
}
