package com.superwall.sdk.web

import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.misc.Either
import com.superwall.sdk.misc.primitives.Reducer
import com.superwall.sdk.misc.primitives.SequentialActor
import com.superwall.sdk.misc.primitives.StateActor
import com.superwall.sdk.misc.primitives.StoreContext
import com.superwall.sdk.misc.primitives.TypedAction
import com.superwall.sdk.network.NetworkError
import com.superwall.sdk.storage.PendingTeleportStorage
import com.superwall.sdk.storage.Storage
import com.superwall.sdk.web.WebPaywallRedeemer.CheckoutRedemption
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What [TeleportManager] knows about the teleport left open, besides the teleport itself, which
 * is in storage ([PendingTeleportStorage]) so that it outlives the process and goes with a reset.
 *
 * Every change to the stored teleport is an action on the manager's serial queue, so opening a
 * teleport can't fall between another one's read and delete.
 */
internal data class TeleportState(
    /** Teleports whose page is still there to report how they went. */
    val withPage: Set<String> = emptySet(),
    /**
     * The checks reading a teleport's status while they run, by teleport. One teleport is read
     * by one check at a time, but a check of an older teleport doesn't hold up a newer one's.
     */
    val recoveries: Map<String, Any> = emptyMap(),
) {
    internal sealed class Updates(
        override val reduce: (TeleportState) -> TeleportState,
    ) : Reducer<TeleportState> {
        /** The page that opened [teleportId] is there to report how it goes. */
        data class PageHolds(
            val teleportId: String,
        ) : Updates({ it.copy(withPage = it.withPage + teleportId) })

        /** The page that opened [teleportId] won't report on it, or already has. */
        data class PageLeft(
            val teleportId: String,
        ) : Updates({ it.copy(withPage = it.withPage - teleportId) })

        /** The check [claim] of [teleportId] starts, unless one of it is running. */
        class RecoveryStarted(
            val teleportId: String,
            val claim: Any,
        ) : Updates({
                if (teleportId in it.recoveries) it else it.copy(recoveries = it.recoveries + (teleportId to claim))
            })

        /** The check [claim] of [teleportId] is over. Another check's claim is left alone. */
        class RecoveryEnded(
            val teleportId: String,
            val claim: Any,
        ) : Updates({
                if (it.recoveries[teleportId] === claim) it.copy(recoveries = it.recoveries - teleportId) else it
            })
    }

    internal sealed class Actions(
        override val execute: suspend TeleportContext.() -> Unit,
    ) : TypedAction<TeleportContext> {
        /**
         * The page opened [teleport] in the browser: it replaces the one stored. Dropped if its
         * owner is no longer the user, since a reset may have cleared storage after it was opened.
         */
        data class Open(
            val teleport: PendingTeleport,
        ) : Actions({
                if (teleport.belongsTo(currentUser())) {
                    update(Updates.PageHolds(teleport.teleportId))
                    storage.write(PendingTeleportStorage, teleport)
                }
            })

        /** Forgets the stored teleport, but only if it's [teleportId], so a newer one stays. */
        data class Forget(
            val teleportId: String,
        ) : Actions({
                update(Updates.PageLeft(teleportId))
                if (storage.read(PendingTeleportStorage)?.teleportId == teleportId) {
                    storage.delete(PendingTeleportStorage)
                }
            })

        /** The page of [teleportId] is gone. If it's still the one stored, a check looks at it now. */
        data class PageWentAway(
            val teleportId: String,
        ) : Actions({
                update(Updates.PageLeft(teleportId))
                if (storage.read(PendingTeleportStorage)?.teleportId == teleportId) {
                    sideEffect { recover() }
                }
            })

        /**
         * Completes [claimed] with the stored teleport when the check [claim] is to read its
         * status, or with null: there is none, it's past its time limit or another user's (and
         * forgotten), its page is still on screen to finish it, or another check is already
         * reading it.
         */
        class ClaimRecovery(
            val claim: Any,
            val claimed: CompletableDeferred<PendingTeleport?>,
        ) : Actions({
                val teleport = storage.read(PendingTeleportStorage)
                val granted =
                    when {
                        teleport == null -> null

                        teleport.hasExpired(currentTimeMillis()) || !teleport.belongsTo(currentUser()) -> {
                            update(Updates.PageLeft(teleport.teleportId))
                            storage.delete(PendingTeleportStorage)
                            null
                        }

                        teleport.teleportId in state.value.withPage && isPaywallPresented() -> null

                        teleport.teleportId in state.value.recoveries -> null

                        else -> {
                            update(Updates.RecoveryStarted(teleport.teleportId, claim))
                            teleport
                        }
                    }
                claimed.complete(granted)
            })
    }
}

/** What [TeleportState.Actions] work with. */
internal interface TeleportContext : StoreContext<TeleportState, TeleportContext> {
    val storage: Storage

    fun currentTimeMillis(): Long

    /** Who the user is now. */
    fun currentUser(): RedemptionUser

    suspend fun isPaywallPresented(): Boolean

    suspend fun recover(): Boolean
}

/**
 * Finishes the purchases of teleports: web flows, such as a paywall's checkout page, that a
 * paywall opened in the browser.
 *
 * While the paywall that teleported is on screen, its page checks the teleport and reports the
 * paid checkout ([checkoutCompleted]), which is redeemed here. The teleport is also saved when
 * it opens, because the page isn't always there to report: Android can end the app's process
 * while the user is in the browser, and a return link can close the paywall on its way back
 * (an activity declared `singleTask` clears the activities above it). [recover] then reads the
 * teleport's status itself, on a return link, when the app comes to the foreground and when the
 * page goes away.
 *
 * Its state is on a [SequentialActor]: see [TeleportState].
 */
internal class TeleportManager(
    override val storage: Storage,
    override val scope: CoroutineScope,
    private val teleportStatus: suspend (teleportId: String) -> Either<TeleportStatusResponse, NetworkError>,
    private val checkoutStatus: suspend (checkoutId: String) -> Either<CheckoutStatusResponse, NetworkError>,
    private val redeemCheckout: suspend (PaidCheckout) -> CheckoutRedemption,
    private val paywallPresented: suspend () -> Boolean,
    private val user: () -> RedemptionUser,
    private val now: () -> Long = { System.currentTimeMillis() },
    /**
     * How long to wait before each further look at a teleport whose checkout was started but
     * isn't paid yet: the backend marks it paid seconds after the payment itself.
     */
    private val claimedRecheckDelaysMs: List<Long> = listOf(2_000L, 5_000L, 10_000L),
    override val actor: StateActor<TeleportContext, TeleportState> = SequentialActor(TeleportState(), scope),
) : TeleportContext {
    override fun currentTimeMillis(): Long = now()

    override fun currentUser(): RedemptionUser = user()

    override suspend fun isPaywallPresented(): Boolean = paywallPresented()

    /**
     * The paywall page opened [teleport] in the browser. Kept until the page settles it or a
     * check reads how it went, for the user who is current now. Nothing is blocked by it.
     */
    fun teleportOpened(teleport: PendingTeleport) = effect(TeleportState.Actions.Open(teleport.ownedBy(currentUser())))

    /**
     * The paywall that opened the teleport was dismissed, or its page loaded again, so the page
     * may not report how the teleport went. The check takes over and looks now: the user may
     * already be back.
     */
    fun pageWentAway(teleportId: String) = effect(TeleportState.Actions.PageWentAway(teleportId))

    /**
     * The page found the checkout its teleport led to paid. [teleportId] is the teleport it
     * last opened, if it still holds one, and [target] the presentation the page is in, where
     * the purchase finishes. The teleport is forgotten once the checkout is redeemed; if that
     * can't be finished now, it's left for [recover] to try again.
     */
    fun checkoutCompleted(
        teleportId: String?,
        checkoutContextId: String,
        productId: String,
        shouldDismiss: Boolean?,
        target: WebPurchaseTarget,
    ) {
        val completion =
            if (productId.isEmpty()) {
                WebPurchaseCompletion.Restore
            } else {
                WebPurchaseCompletion.Purchase(productId = productId, shouldDismiss = shouldDismiss ?: true)
            }
        // Redeemed for whoever is the user as the page reports it, not when the server answers.
        val checkout = PaidCheckout(checkoutContextId, completion, target, requestedFor = currentUser())
        scope.launch {
            when (redeemCheckout(checkout)) {
                CheckoutRedemption.Redeemed,
                CheckoutRedemption.Settled,
                -> teleportId?.let { effect(TeleportState.Actions.Forget(it)) }

                // The page has stopped checking, so the teleport is no longer its to finish.
                CheckoutRedemption.Unfinished -> teleportId?.let { update(TeleportState.Updates.PageLeft(it)) }
            }
        }
    }

    /** The page gave up on its teleport: the user cancelled it, or it expired unpaid. */
    fun checkoutAbandoned(teleportId: String?) {
        teleportId?.let { effect(TeleportState.Actions.Forget(it)) }
    }

    /**
     * Reads the status of the teleport left open, if there is one. A paid teleport is finished
     * as its page would have: the checkout is redeemed and the purchase completes in the paywall
     * that opened it, if that is the one presented. It's kept until then, so a redemption that
     * fails is tried again. A teleport whose checkout was started asks the checkout itself, as
     * the page does, and looks again a few times. One that's unpaid but still open is kept for
     * the next check until its time limit; `expired` or an unknown status forgets it, and a
     * failed request keeps it.
     *
     * The teleport belongs to the user who was current when the check started. If a reset or
     * another user replaces them while a request is out, the answer is dropped.
     *
     * @return `true` if the teleport was paid and its checkout redeemed.
     */
    override suspend fun recover(): Boolean {
        // Read before the teleport is, so a reset in between shows as a change of user.
        val requestedFor = currentUser()
        val claim = Any()
        var claimedId: String? = null
        try {
            val claimed = CompletableDeferred<PendingTeleport?>()
            immediate(TeleportState.Actions.ClaimRecovery(claim, claimed))
            val teleport = claimed.await() ?: return false
            claimedId = teleport.teleportId
            for (wait in listOf(0L) + claimedRecheckDelaysMs) {
                delay(wait)
                // The page settled it, a newer teleport replaced it, or the user changed, while this waited.
                if (!isStillOpen(teleport, requestedFor)) return false
                when (val reading = read(teleport)) {
                    is Reading.Paid -> {
                        // The same may have happened while the status was read.
                        if (!isStillOpen(teleport, requestedFor)) return false
                        val redemption =
                            redeemCheckout(
                                PaidCheckout(reading.checkoutContextId, reading.completion, teleport.target, requestedFor),
                            )
                        if (redemption != CheckoutRedemption.Unfinished) {
                            immediate(TeleportState.Actions.Forget(teleport.teleportId))
                        }
                        return redemption == CheckoutRedemption.Redeemed
                    }

                    Reading.CheckoutStarted -> continue

                    Reading.Kept -> return false

                    Reading.Over -> {
                        immediate(TeleportState.Actions.Forget(teleport.teleportId))
                        return false
                    }
                }
            }
            return false
        } finally {
            claimedId?.let { update(TeleportState.Updates.RecoveryEnded(it, claim)) }
        }
    }

    private fun isStillOpen(
        teleport: PendingTeleport,
        requestedFor: RedemptionUser,
    ): Boolean =
        requestedFor.isStill(currentUser()) &&
            storage.read(PendingTeleportStorage)?.teleportId == teleport.teleportId

    private sealed class Reading {
        /** Paid: the checkout to redeem. The teleport is kept until it is. */
        data class Paid(
            val checkoutContextId: String,
            val completion: WebPurchaseCompletion,
        ) : Reading()

        /** A checkout was started and isn't paid yet. The teleport is kept and looked at again. */
        object CheckoutStarted : Reading()

        /** Nothing to finish now: still open, or the request failed. */
        object Kept : Reading()

        /** It can no longer be paid: expired, or a status this SDK doesn't know. */
        object Over : Reading()
    }

    private suspend fun read(teleport: PendingTeleport): Reading {
        val status =
            when (val result = teleportStatus(teleport.teleportId)) {
                is Either.Success -> result.value
                is Either.Failure -> return failed("teleport")
            }
        val checkoutContextId = status.checkoutContextId?.takeIf { it.isNotEmpty() }
        var isPaid = status.isCompleted && checkoutContextId != null
        if (!isPaid && status.isClaimed && checkoutContextId != null) {
            isPaid =
                when (val result = checkoutStatus(checkoutContextId)) {
                    is Either.Success -> result.value.isCompleted
                    is Either.Failure -> return failed("checkout of the teleport")
                }
        }
        return when {
            isPaid && checkoutContextId != null ->
                Reading.Paid(checkoutContextId, teleport.completion(status.checkoutProductIdentifier))

            status.isClaimed && checkoutContextId != null -> Reading.CheckoutStarted

            // Not opened yet, or the browser is still on the teleport's page: the user may still pay.
            status.isPending -> Reading.Kept

            else -> Reading.Over
        }
    }

    private fun failed(what: String): Reading {
        Logger.debug(
            logLevel = LogLevel.warn,
            scope = LogScope.webEntitlements,
            message = "Checking the $what left open failed; checking again later",
        )
        return Reading.Kept
    }
}
