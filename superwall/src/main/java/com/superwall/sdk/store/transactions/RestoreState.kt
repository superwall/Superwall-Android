package com.superwall.sdk.store.transactions

import com.superwall.sdk.R
import com.superwall.sdk.billing.PurchaseOwner
import com.superwall.sdk.config.options.localized
import com.superwall.sdk.delegate.RestorationResult
import com.superwall.sdk.misc.AlertControllerFactory.AlertProps
import com.superwall.sdk.misc.launchWithTracking
import com.superwall.sdk.misc.primitives.Reducer
import com.superwall.sdk.misc.primitives.TypedAction
import com.superwall.sdk.models.entitlements.SubscriptionStatus
import com.superwall.sdk.paywall.presentation.PaywallInfo
import com.superwall.sdk.paywall.presentation.internal.state.PaywallResult
import com.superwall.sdk.paywall.view.PaywallView
import com.superwall.sdk.paywall.view.PaywallViewState
import com.superwall.sdk.paywall.view.delegate.PaywallLoadingState
import com.superwall.sdk.paywall.view.webview.messaging.PaywallMessage
import com.superwall.sdk.store.abstractions.product.StoreProduct
import com.superwall.sdk.store.transactions.TransactionManager.PurchaseSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeoutOrNull

// Each primary read has up to 5s to connect, three 10s attempts and 3s of backoff.
// Give verification and the subsequent product reload one shared budget.
private const val AUTOMATIC_RESTORE_TIMEOUT_MS = 80_000L

/**
 * Where restores stand, owned by [RestoreFlow].
 *
 * [RestoreFlow] reserves a single request before it starts a restore.
 */
internal sealed class RestoreState {
    /** No restore is running. */
    object Idle : RestoreState()

    class Reservation(
        val owner: PurchaseOwner,
        val automatic: Boolean,
    ) {
        val finished = CompletableDeferred<Unit>()
        val superseded = CompletableDeferred<Unit>()
    }

    enum class Phase { Starting, Verifying, Settling }

    data class Restoring(
        val reservation: Reservation,
        val phase: Phase = Phase.Starting,
        val previous: Deferred<Unit>? = null,
    ) : RestoreState()

    val isRestoring: Boolean
        get() = this is Restoring

    internal sealed class Updates(
        override val reduce: (RestoreState) -> RestoreState,
    ) : Reducer<RestoreState> {
        class Reserve(
            request: Reservation,
            previous: Reservation?,
        ) : Updates({ state ->
                if ((state as? Restoring)?.reservation === previous) {
                    Restoring(request, previous = previous?.finished)
                } else {
                    state
                }
            })

        class Advance(
            request: Reservation,
            phase: Phase,
        ) : Updates({ state ->
                if (state is Restoring && state.reservation === request && phase > state.phase) {
                    state.copy(phase = phase, previous = null)
                } else {
                    state
                }
            })

        class Release(
            request: Reservation,
        ) : Updates({ state ->
                if (state is Restoring && state.reservation === request) Idle else state
            })
    }

    internal sealed class Actions(
        override val execute: suspend RestoreContext.() -> Unit,
    ) : TypedAction<RestoreContext> {
        class Reserve(
            request: Reservation,
            caller: Job,
        ) : Actions(
                exec@{
                    if (!caller.isActive) return@exec
                    val active = state.value as? Restoring
                    val previous = active?.reservation
                    if (previous != null) {
                        // External UI, startup and settlement cannot be interrupted by re-entry.
                        if (!request.automatic || active.phase != Phase.Verifying || previous.owner == request.owner) return@exec
                        if (request.owner != dependencies.purchaseOwner()) return@exec
                    }
                    update(Updates.Reserve(request, previous))
                    previous?.superseded?.complete(Unit)
                },
            )

        class Verifying(
            request: Reservation,
        ) : Actions({
                update(Updates.Advance(request, Phase.Verifying))
            })

        class SettleIfCurrent(
            request: Reservation,
        ) : Actions({
                update(Updates.Advance(request, Phase.Settling))
            })

        class Release(
            request: Reservation,
        ) : Actions({
                val active = state.value as? Restoring
                val previous = active?.takeIf { it.reservation === request }?.previous
                if (previous != null && !previous.isCompleted) {
                    // A cancelled handoff must not let another restore overtake the old page events.
                    previous.invokeOnCompletion { effect(Release(request)) }
                } else {
                    update(Updates.Release(request))
                    request.finished.complete(Unit)
                }
            })

        /**
         * A restore asked for by the app, a paywall or the Customer Center: test mode, or the
         * purchase controller's restore followed by what its [RestoreOutcome] calls for.
         * Reports success only when the original session still has access.
         */
        data class Restore(
            val paywallView: PaywallView?,
            val presentsFailureAlert: Boolean,
            val result: CompletableDeferred<RestorationResult>,
            val reservation: Reservation,
        ) : Actions(
                exec@{
                    transactionLog(message = "Attempting Restore")

                    // Test mode intercept: simulate restore without real billing
                    val testMode = dependencies.testMode
                    val testHandler = dependencies.testModeTransactionHandler
                    if (testMode?.isTestMode == true && testHandler != null) {
                        val restored = testHandler.handleRestore()
                        if (restored is RestorationResult.Restored) {
                            dependencies.setSubscriptionStatus?.invoke(testMode.buildSubscriptionStatus())
                        }
                        result.complete(restored)
                        return@exec
                    }

                    val paywallInfo = paywallView?.state?.info ?: PaywallInfo.empty()
                    paywallView?.updateState(PaywallViewState.Updates.SetLoadingState(PaywallLoadingState.LoadingPurchase))
                    dependencies.track(TransactionAnalytics.restoreStart(paywallInfo))
                    paywallView?.handle(PaywallMessage.RestoreStart)
                    val owner = reservation.owner

                    suspend fun restoreAndReload(): RestorationResult {
                        if (owner != dependencies.purchaseOwner()) {
                            return RestorationResult.Failed(IllegalStateException("Restore account changed"))
                        }
                        val answer = dependencies.purchaseController.restorePurchases()
                        if (owner == dependencies.purchaseOwner()) {
                            dependencies.storeManager.loadPurchasedProducts(dependencies.allEntitlementsByProductId())
                        }
                        return answer
                    }

                    val restorationResult =
                        if (!reservation.automatic) {
                            restoreAndReload()
                        } else {
                            withTimeoutOrNull(AUTOMATIC_RESTORE_TIMEOUT_MS) {
                                verify(reservation) { restoreAndReload() }
                            } ?: RestorationResult.Failed(IllegalStateException("Restore timed out"))
                        }
                    // Both the controller and product reload suspend. Never settle against a new session.
                    immediate(SettleIfCurrent(reservation))
                    val current = (state.value as? Restoring)?.reservation
                    if (current !== reservation || reservation.superseded.isCompleted || owner != dependencies.purchaseOwner()) {
                        val message = "Restore account changed"
                        runInline(Settle(RestoreOutcome.Failed(message), paywallView, false))
                        result.complete(RestorationResult.Failed(IllegalStateException(message)))
                        return@exec
                    }
                    val status = dependencies.subscriptionStatus()
                    val webEntitlements = dependencies.webEntitlements()
                    val paywallEntitlementIds =
                        paywallView
                            ?.state
                            ?.paywall
                            ?.productIds
                            ?.flatMap { dependencies.entitlementsById(it) }
                            ?.map { it.id }
                            ?.toSet()
                    val statusEntitlements = (status as? SubscriptionStatus.Active)?.entitlements.orEmpty()
                    val activeEntitlementIds =
                        (statusEntitlements + webEntitlements)
                            .filter { it.isActive }
                            .map { it.id }
                            .toSet()

                    val factory = dependencies.factory
                    val showsWebRestoreAlert = factory.makeSuperwallOptions().paywalls.shouldShowWebRestorationAlert
                    val outcome =
                        RestoreOutcome.of(
                            restorationResult = restorationResult,
                            activeEntitlementIds = activeEntitlementIds,
                            paywallEntitlementIds = paywallEntitlementIds,
                            offersWebRestore = showsWebRestoreAlert && factory.restoreUrl().isNotBlank(),
                        )
                    runInline(Settle(outcome, paywallView, presentsFailureAlert))
                    if (restorationResult is RestorationResult.Restored && outcome !is RestoreOutcome.Restored) {
                        val reason = (outcome as? RestoreOutcome.Failed)?.message ?: "No active purchase covers this paywall"
                        result.complete(RestorationResult.Failed(IllegalStateException(reason)))
                    } else {
                        result.complete(restorationResult)
                    }
                },
            )

        /**
         * Acts on a finished restore, as iOS does: tracks it, tells the paywall, and dismisses,
         * prompts or alerts as [outcome] calls for.
         */
        data class Settle(
            val outcome: RestoreOutcome,
            val paywallView: PaywallView?,
            val presentsFailureAlert: Boolean,
        ) : Actions({
                val paywallInfo = paywallView?.state?.info ?: PaywallInfo.empty()
                when (outcome) {
                    RestoreOutcome.Restored -> {
                        transactionLog(message = "Transactions Restored")
                        dependencies.track(TransactionAnalytics.restoreComplete(paywallInfo))
                        if (paywallView != null) {
                            runInline(Restored(null, PurchaseSource.Internal("", paywallView.state)))
                            paywallView.handle(PaywallMessage.RestoreComplete)
                        } else {
                            runInline(RestoredExternally)
                        }
                    }

                    is RestoreOutcome.MissingWebEntitlements -> {
                        if (paywallView != null) {
                            paywallView.updateState(PaywallViewState.Updates.SetLoadingState(PaywallLoadingState.Ready))
                            runInline(AskToRestoreFromWeb(outcome.hasEntitlements))
                        }
                    }

                    is RestoreOutcome.Failed -> {
                        transactionLog(message = outcome.message)
                        dependencies.track(TransactionAnalytics.restoreFailure(outcome.message, paywallInfo))
                        paywallView?.handle(PaywallMessage.RestoreFailed(outcome.message))
                        if (presentsFailureAlert) runInline(ShowFailureAlert(paywallView))
                    }
                }
            })

        /** A restore the app started outside a paywall went through: tracks it and tells the backend. */
        object RestoredExternally : Actions({
            dependencies.track(
                TransactionAnalytics.restoredExternally(
                    observesPurchases = dependencies.observesPurchases,
                    demand = dependencies.demand(),
                ),
            )
            dependencies.ioScope.launchWithTracking { dependencies.notifyBackendOfReceipts() }
        })

        /**
         * A restore went through: tracks it, dismisses the paywall when the options ask for it
         * and tells the backend about the receipts. [product] is set when a purchase of that
         * product turned out to be a restore (observer mode).
         */
        data class Restored(
            val product: StoreProduct?,
            val source: PurchaseSource,
        ) : Actions({
                val restoreType: RestoreType =
                    if (product != null) {
                        // A product means it came from a purchase of that specific product.
                        RestoreType.ViaPurchase(dependencies.awaitLatestTransaction())
                    } else {
                        RestoreType.ViaRestore
                    }

                dependencies.track(
                    TransactionAnalytics.restored(
                        product = product,
                        restoreType = restoreType,
                        purchaseSource = source,
                        observesPurchases = dependencies.observesPurchases,
                        demand = dependencies.demand(),
                    ),
                )
                if (source is PurchaseSource.Internal) {
                    dependencies.notifyPaywall(source.paywallInfo.cacheKey, PaywallMessage.TransactionRestore)
                }

                if (dependencies.factory
                        .makeSuperwallOptions()
                        .paywalls.automaticallyDismiss &&
                    source is PurchaseSource.Internal
                ) {
                    dependencies.dismiss(source.paywallInfo.cacheKey, PaywallResult.Restored())
                }

                dependencies.ioScope.launchWithTracking { dependencies.notifyBackendOfReceipts() }
            })

        /** The SDK's own alert for a failed restore, on the paywall that started it. */
        data class ShowFailureAlert(
            val paywallView: PaywallView?,
        ) : Actions({
                paywallView?.let { view ->
                    // Defaults are translated to the paywall's locale; custom wording is kept.
                    val alert =
                        dependencies.factory
                            .makeSuperwallOptions()
                            .paywalls.restoreFailed
                            .localized(view.context)
                    view.showAlert(
                        title = alert.title,
                        message = alert.message,
                        closeActionTitle = alert.closeButtonTitle,
                    )
                }
            })

        /** Offers to look for more subscriptions on the web, worded for whether Play restored any. */
        data class AskToRestoreFromWeb(
            val hasEntitlements: Boolean,
        ) : Actions({
                dependencies.showAlert(
                    webRestorePrompt(hasEntitlements, dependencies.localizedString) {
                        dependencies.openRestoreOnWeb()
                    },
                )
            })
    }
}

/** What a finished restore calls for, decided as iOS decides it. */
internal sealed class RestoreOutcome {
    /** The restore went through: the user has an active entitlement, and the paywall's when asked. */
    object Restored : RestoreOutcome()

    /**
     * The restore went through but doesn't cover the paywall's entitlements, which may be on the
     * web: offer to look there. [hasEntitlements] when the restore found any.
     */
    data class MissingWebEntitlements(
        val hasEntitlements: Boolean,
    ) : RestoreOutcome()

    /** Nothing was restored. */
    data class Failed(
        val message: String,
    ) : RestoreOutcome()

    companion object {
        /**
         * @param paywallEntitlementIds the entitlements of the paywall that restored, or `null`
         * outside a paywall. Empty is treated like `null`.
         * @param offersWebRestore web checkout has a restore page and the app shows the web
         * restoration alert.
         */
        fun of(
            restorationResult: RestorationResult,
            activeEntitlementIds: Set<String>,
            paywallEntitlementIds: Set<String>?,
            offersWebRestore: Boolean,
        ): RestoreOutcome {
            val hasRestored = restorationResult is RestorationResult.Restored
            // A paywall offering no entitlements can't be covered, so it gets the plain check below:
            // a restore that leaves nothing active is a failure.
            if (hasRestored && !paywallEntitlementIds.isNullOrEmpty() &&
                !activeEntitlementIds.containsAll(paywallEntitlementIds)
            ) {
                if (offersWebRestore) return MissingWebEntitlements(hasEntitlements = activeEntitlementIds.isNotEmpty())
                if (activeEntitlementIds.isNotEmpty()) return Failed("No active purchase covers this paywall")
            }
            val hasEntitlements = activeEntitlementIds.isNotEmpty()
            if (hasRestored && hasEntitlements) return Restored
            return Failed(TransactionAnalytics.restoreFailureMessage(restorationResult, hasEntitlements))
        }
    }
}

/** The restore-on-web prompt, in the device's language; [hasDeviceEntitlements] when Play already restored something. */
internal fun webRestorePrompt(
    hasDeviceEntitlements: Boolean,
    string: (Int) -> String,
    openRestoreOnWeb: () -> Unit,
) = AlertProps(
    title =
        string(
            if (hasDeviceEntitlements) R.string.superwall_restore_web_has_subs_title else R.string.superwall_restore_web_no_subs_title,
        ),
    message =
        string(
            if (hasDeviceEntitlements) R.string.superwall_restore_web_has_subs_message else R.string.superwall_restore_web_no_subs_message,
        ),
    closeActionTitle = string(R.string.superwall_restore_web_action_cancel),
    actionTitle = string(R.string.superwall_restore_web_action_yes),
    action = { openRestoreOnWeb() },
)
