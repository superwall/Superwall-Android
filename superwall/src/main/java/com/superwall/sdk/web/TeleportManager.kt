package com.superwall.sdk.web

import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.misc.Either
import com.superwall.sdk.network.NetworkError
import com.superwall.sdk.storage.PendingTeleportStorage
import com.superwall.sdk.storage.Storage
import com.superwall.sdk.web.WebPaywallRedeemer.CheckoutRedemption
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentHashMap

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
 */
internal class TeleportManager(
    private val storage: Storage,
    private val scope: CoroutineScope,
    private val teleportStatus: suspend (teleportId: String) -> Either<TeleportStatusResponse, NetworkError>,
    private val checkoutStatus: suspend (checkoutId: String) -> Either<CheckoutStatusResponse, NetworkError>,
    private val redeemCheckout: suspend (checkoutContextId: String, completion: WebPurchaseCompletion) -> CheckoutRedemption,
    private val isPaywallPresented: suspend () -> Boolean,
    private val currentTimeMillis: () -> Long = { System.currentTimeMillis() },
    /**
     * How long to wait before each further look at a teleport whose checkout was started but
     * isn't paid yet: the backend marks it paid seconds after the payment itself.
     */
    private val claimedRecheckDelaysMs: List<Long> = listOf(2_000L, 5_000L, 10_000L),
) {
    // Teleports whose page is still there to report how they went.
    private val teleportsWithPage: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // One recovery check at a time: a second one would only read the same status again.
    private val recoveryMutex = Mutex()

    /**
     * The paywall page opened [teleport] in the browser. Kept until the page settles it or a
     * check reads how it went. Nothing is blocked by it.
     */
    fun teleportOpened(teleport: PendingTeleport) {
        teleportsWithPage += teleport.teleportId
        storage.write(PendingTeleportStorage, teleport)
    }

    /**
     * The paywall that opened the teleport was dismissed, or its page loaded again, so the page
     * may not report how the teleport went. The check takes over and looks now: the user may
     * already be back.
     */
    fun pageWentAway(teleportId: String) {
        teleportsWithPage -= teleportId
        if (storage.read(PendingTeleportStorage)?.teleportId != teleportId) return
        scope.launch { recover() }
    }

    /**
     * The page found the checkout its teleport led to paid. [teleportId] is the teleport it
     * last opened, if it still holds one. The teleport is forgotten once the checkout is
     * redeemed; if that can't be finished now, it's left for [recover] to try again.
     */
    fun checkoutCompleted(
        teleportId: String?,
        checkoutContextId: String,
        productId: String,
        shouldDismiss: Boolean?,
    ) {
        val completion =
            if (productId.isEmpty()) {
                WebPurchaseCompletion.Restore
            } else {
                WebPurchaseCompletion.Purchase(productId = productId, shouldDismiss = shouldDismiss ?: true)
            }
        scope.launch {
            when (redeemCheckout(checkoutContextId, completion)) {
                CheckoutRedemption.Redeemed,
                CheckoutRedemption.Settled,
                -> clear(teleportId)

                // The page has stopped checking, so the teleport is no longer its to finish.
                CheckoutRedemption.Unfinished -> teleportId?.let { teleportsWithPage -= it }
            }
        }
    }

    /** The page gave up on its teleport: the user cancelled it, or it expired unpaid. */
    fun checkoutAbandoned(teleportId: String?) = clear(teleportId)

    /**
     * Reads the status of the teleport left open, if there is one. A paid teleport is finished
     * as its page would have: the checkout is redeemed and the purchase completes in the
     * presented paywall. It's kept until then, so a redemption that fails is tried again. A
     * teleport whose checkout was started asks the checkout itself, as the page does, and looks
     * again a few times. One that's unpaid but still open is kept for the next check until its
     * time limit; `expired` or an unknown status forgets it, and a failed request keeps it.
     *
     * @return `true` if the teleport was paid and its checkout redeemed.
     */
    suspend fun recover(): Boolean {
        val teleport = storage.read(PendingTeleportStorage) ?: return false
        if (teleport.hasExpired(currentTimeMillis())) {
            clear(teleport.teleportId)
            return false
        }
        // The page that opened it is still on screen and finishes it when the user is back.
        if (teleport.teleportId in teleportsWithPage && isPaywallPresented()) return false
        if (!recoveryMutex.tryLock()) return false
        try {
            for (wait in listOf(0L) + claimedRecheckDelaysMs) {
                delay(wait)
                // The page settled it, or a newer teleport replaced it, while this waited.
                if (storage.read(PendingTeleportStorage)?.teleportId != teleport.teleportId) return false
                when (val reading = read(teleport)) {
                    is Reading.Paid -> {
                        val redemption = redeemCheckout(reading.checkoutContextId, reading.completion)
                        if (redemption != CheckoutRedemption.Unfinished) clear(teleport.teleportId)
                        return redemption == CheckoutRedemption.Redeemed
                    }

                    Reading.CheckoutStarted -> continue
                    Reading.Kept -> return false
                }
            }
            return false
        } finally {
            recoveryMutex.unlock()
        }
    }

    private sealed class Reading {
        /** Paid: the checkout to redeem. The teleport is kept until it is. */
        data class Paid(
            val checkoutContextId: String,
            val completion: WebPurchaseCompletion,
        ) : Reading()

        /** A checkout was started and isn't paid yet. The teleport is kept and looked at again. */
        object CheckoutStarted : Reading()

        /** Nothing to finish now: still open, already forgotten, or the request failed. */
        object Kept : Reading()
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

            else -> {
                clear(teleport.teleportId)
                Reading.Kept
            }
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

    /** Forgets the stored teleport, but only if it's this one, so a newer teleport stays. */
    private fun clear(teleportId: String?) {
        teleportId ?: return
        teleportsWithPage -= teleportId
        if (storage.read(PendingTeleportStorage)?.teleportId == teleportId) {
            storage.delete(PendingTeleportStorage)
        }
    }
}
