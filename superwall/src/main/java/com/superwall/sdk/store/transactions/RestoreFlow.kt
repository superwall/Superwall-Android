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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Runs restores on an actor holding [RestoreState].
 *
 * A restore waits on the purchase controller, which may show its own UI, so it runs in the
 * caller's coroutine rather than on the actor; only its state changes go through the actor.
 * Restores run one at a time, in the order they were asked for, as on iOS, so two taps on
 * restore don't run two purchase controller restores and show two alerts. A restore started
 * from inside one, and a restore the app starts outside a paywall with its own purchase
 * controller, run straight away, as either could otherwise wait on itself.
 */
internal class RestoreFlow(
    override val dependencies: TransactionDependencies,
    override val scope: CoroutineScope = dependencies.ioScope,
    override val actor: StateActor<RestoreContext, RestoreState> =
        SequentialActor(RestoreState.Idle, scope),
) : RestoreContext {
    private val queue = Mutex()

    suspend fun restore(
        paywallView: PaywallView?,
        presentsFailureAlert: Boolean,
    ): RestorationResult {
        suspend fun perform(): RestorationResult {
            val result = CompletableDeferred<RestorationResult>()
            runInline(RestoreState.Actions.Restore(paywallView, presentsFailureAlert, result))
            return result.await()
        }
        // As on iOS, an app-started restore with the app's own purchase controller runs straight
        // away: the controller may restore through the SDK from inside a paywall's restore,
        // including from another coroutine (the callback API), which would wait on itself.
        val isFromPurchaseController = paywallView == null && dependencies.factory.makeHasExternalPurchaseController()
        if (isFromPurchaseController || coroutineContext[RunningRestore] != null) return perform()
        return queue.withLock { withContext(RunningRestore()) { perform() } }
    }

    /** Marks a coroutine running a restore, so a restore it starts doesn't wait on the queue. */
    private class RunningRestore : AbstractCoroutineContextElement(RunningRestore) {
        companion object Key : CoroutineContext.Key<RunningRestore>
    }

    /** A purchase the SDK observed turned out to restore [product]. */
    suspend fun restored(
        product: StoreProduct?,
        source: PurchaseSource,
    ) = runInline(RestoreState.Actions.Restored(product, source))
}

/** Runs [action] in the calling coroutine; its state changes still go through [update]. */
internal suspend fun RestoreContext.runInline(action: TypedAction<RestoreContext>) = action.execute(this)
