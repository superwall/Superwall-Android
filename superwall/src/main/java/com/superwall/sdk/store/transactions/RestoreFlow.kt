package com.superwall.sdk.store.transactions

import com.superwall.sdk.delegate.RestorationResult
import com.superwall.sdk.misc.primitives.SequentialActor
import com.superwall.sdk.misc.primitives.StateActor
import com.superwall.sdk.misc.primitives.TypedAction
import com.superwall.sdk.paywall.view.PaywallView
import com.superwall.sdk.store.abstractions.product.StoreProduct
import com.superwall.sdk.store.transactions.TransactionManager.PurchaseSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

/**
 * Runs restores on an actor holding [RestoreState].
 *
 * A restore waits on the purchase controller, which may show its own UI, so it runs in the
 * caller's coroutine rather than on the actor; only its state changes go through the actor.
 * A second request in the same session returns busy, including controller re-entry. A separate
 * purchase may run while the controller or product reload is suspended.
 */
internal class RestoreFlow(
    override val dependencies: TransactionDependencies,
    override val scope: CoroutineScope = dependencies.ioScope,
    override val actor: StateActor<RestoreContext, RestoreState> =
        SequentialActor(RestoreState.Idle, scope),
) : RestoreContext {
    suspend fun restore(
        paywallView: PaywallView?,
        presentsFailureAlert: Boolean,
    ): RestorationResult {
        val automatic = !dependencies.factory.makeHasExternalPurchaseController() && dependencies.testMode?.isTestMode != true
        val request = RestoreState.Reservation(dependencies.purchaseOwner(), automatic)
        val caller = currentCoroutineContext()
        try {
            immediate(RestoreState.Actions.Reserve(request, caller.job))
            caller.ensureActive()
            val active = state.value as? RestoreState.Restoring
            if (active?.reservation !== request) {
                return RestorationResult.Failed(IllegalStateException("A restore is already in progress."))
            }
            // Let the displaced request finish its page and tracking events before RestoreStart.
            active.previous?.await()
            if (request.owner != dependencies.purchaseOwner()) {
                return RestorationResult.Failed(IllegalStateException("Restore account changed"))
            }
            val result = CompletableDeferred<RestorationResult>()
            runInline(RestoreState.Actions.Restore(paywallView, presentsFailureAlert, result, request))
            return result.await()
        } finally {
            // Cancellation can happen while Reserve is still queued. Release follows it in FIFO order.
            val release = RestoreState.Actions.Release(request)
            if (caller.isActive) immediate(release) else effect(release)
        }
    }

    /** A purchase the SDK observed turned out to restore [product]. */
    suspend fun restored(
        product: StoreProduct?,
        source: PurchaseSource,
    ) = runInline(RestoreState.Actions.Restored(product, source))
}

/**
 * A structured side effect of the caller, off the actor queue. The deadline and caller
 * cancellation cover both the controller and product reload, including their cleanup.
 */
internal suspend fun RestoreContext.verify(
    request: RestoreState.Reservation,
    block: suspend () -> RestorationResult,
): RestorationResult =
    coroutineScope {
        val watcher =
            launch(start = CoroutineStart.UNDISPATCHED) {
                dependencies.awaitPurchaseOwnerChange(request.owner)
                request.superseded.complete(Unit)
            }
        try {
            // Synchronous re-entry from the controller must return busy, never wait on itself.
            val work = async(start = CoroutineStart.UNDISPATCHED) { block() }
            immediate(RestoreState.Actions.Verifying(request))
            select {
                request.superseded.onAwait {
                    work.cancel()
                    RestorationResult.Failed(IllegalStateException("Restore account changed"))
                }
                work.onAwait { it }
            }
        } finally {
            watcher.cancel()
        }
    }

/** Runs [action] in the calling coroutine; its state changes still go through [update]. */
internal suspend fun RestoreContext.runInline(action: TypedAction<RestoreContext>) = action.execute(this)
