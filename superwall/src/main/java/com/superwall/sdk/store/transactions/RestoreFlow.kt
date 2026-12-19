package com.superwall.sdk.store.transactions

import com.superwall.sdk.billing.PurchaseOwner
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
    internal class Reservation(
        val owner: PurchaseOwner,
        val automatic: Boolean,
    ) {
        val finished = CompletableDeferred<Unit>()
        val superseded = CompletableDeferred<Unit>()

        // Re-entry during start, settlement or custom UI must never wait for itself.
        @Volatile
        var verifying = false
            private set

        suspend fun verify(
            awaitChange: suspend (PurchaseOwner) -> Unit,
            block: suspend () -> RestorationResult,
        ): RestorationResult =
            coroutineScope {
                // Both a session change and a competing request can invalidate this work.
                val watcher =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        awaitChange(owner)
                        superseded.complete(Unit)
                    }
                val work = async(start = CoroutineStart.UNDISPATCHED) { block() }
                verifying = true
                try {
                    select {
                        superseded.onAwait {
                            work.cancel()
                            RestorationResult.Failed(IllegalStateException("Restore account changed"))
                        }
                        work.onAwait { it }
                    }
                } finally {
                    verifying = false
                    watcher.cancel()
                }
            }
    }

    private val lock = Any()
    private var active: Reservation? = null

    suspend fun restore(
        paywallView: PaywallView?,
        presentsFailureAlert: Boolean,
    ): RestorationResult {
        // An external controller can own a still-visible UI. Never start a second one.
        val automatic = !dependencies.factory.makeHasExternalPurchaseController() && dependencies.testMode?.isTestMode != true
        val previous: Reservation?
        val current: Reservation
        synchronized(lock) {
            val owner = dependencies.purchaseOwner()
            previous = active
            if (previous != null && (!automatic || !previous.verifying || previous.owner == owner)) {
                return RestorationResult.Failed(IllegalStateException("A restore is already in progress."))
            }
            current = Reservation(owner, automatic)
            active = current
        }
        try {
            // Cancellation can resume the old caller inline. Publish the new slot first.
            if (previous != null) {
                previous.superseded.complete(Unit)
                // Finish the old page and tracker events before sending RestoreStart.
                previous.finished.await()
            }
            val result = CompletableDeferred<RestorationResult>()
            runInline(RestoreState.Actions.Restore(paywallView, presentsFailureAlert, result, current))
            return result.await()
        } finally {
            synchronized(lock) {
                if (active === current) active = null
            }
            current.finished.complete(Unit)
        }
    }

    /** A purchase the SDK observed turned out to restore [product]. */
    suspend fun restored(
        product: StoreProduct?,
        source: PurchaseSource,
    ) = runInline(RestoreState.Actions.Restored(product, source))
}

/** Runs [action] in the calling coroutine; its state changes still go through [update]. */
internal suspend fun RestoreContext.runInline(action: TypedAction<RestoreContext>) = action.execute(this)
