package com.superwall.sdk.web

import com.superwall.sdk.models.customer.CustomerInfo
import com.superwall.sdk.models.internal.RedemptionResult
import com.superwall.sdk.models.internal.UserId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A teleport the paywall opened in the browser: the user left the app to finish a web flow,
 * such as the paywall's checkout page. Kept so its purchase can be finished if the paywall
 * page isn't there to report how it went (the paywall was closed, or the app's process ended).
 */
@Serializable
internal data class PendingTeleport(
    @SerialName("teleportId")
    val teleportId: String,
    /** The product the paywall sent the user to buy. Empty when the page didn't say. */
    @SerialName("productId")
    val productId: String = "",
    /**
     * Whether the paywall dismisses after the purchase. Null when the page didn't say, in
     * which case it does, as paywalls do unless they say otherwise.
     */
    @SerialName("shouldDismiss")
    val shouldDismiss: Boolean? = null,
    @SerialName("openedAt")
    val openedAt: Long,
    /** The identifier of the paywall that opened it, which is the only one its purchase finishes in. */
    @SerialName("paywallIdentifier")
    val paywallIdentifier: String? = null,
    /**
     * The alias of the user who opened it. Null for a teleport stored before owners were, or
     * opened before the user had one: those are taken to be the current user's.
     */
    @SerialName("ownerAliasId")
    val ownerAliasId: String? = null,
    /** The app user ID of the user who opened it, if they were identified. */
    @SerialName("ownerUserId")
    val ownerUserId: String? = null,
) {
    fun hasExpired(now: Long): Boolean = now - openedAt >= TIME_LIMIT_MS

    /** This teleport, opened by [user]. */
    fun ownedBy(user: RedemptionUser): PendingTeleport = copy(ownerAliasId = user.aliasId, ownerUserId = user.userId?.value)

    /**
     * Whether it's still [current]'s to finish: one opened before a reset or by another app
     * user isn't. An anonymous user identified since still counts, as for a redemption.
     */
    fun belongsTo(current: RedemptionUser): Boolean =
        ownerAliasId == null || RedemptionUser(ownerUserId?.let(::UserId), ownerAliasId).isStill(current)

    /**
     * Where its purchase finishes when no page reports it: in the paywall that opened it,
     * which may have been presented again since, and in no other.
     */
    val target: WebPurchaseTarget
        get() = paywallIdentifier?.let { WebPurchaseTarget.Paywall(it) } ?: WebPurchaseTarget.None

    /** How the purchase finishes once the teleport's checkout, selling [checkoutProductId], is redeemed. */
    fun completion(checkoutProductId: String?): WebPurchaseCompletion {
        val productId = checkoutProductId?.takeIf { it.isNotEmpty() } ?: productId
        // A purchase is reported with its product, so without one it finishes as a restore.
        return if (productId.isEmpty()) {
            WebPurchaseCompletion.Restore
        } else {
            WebPurchaseCompletion.Purchase(productId = productId, shouldDismiss = shouldDismiss ?: true)
        }
    }

    companion object {
        /**
         * How long a teleport is worth checking: the paywall page waits as long for a teleport
         * whose checkout was started (twice the teleport's 30 minutes) before it gives up on it.
         */
        const val TIME_LIMIT_MS = 60 * 60 * 1000L
    }
}

/** How a web purchase finishes in the paywall once its code is redeemed. */
internal sealed class WebPurchaseCompletion {
    /**
     * As a redemption link does: the paywall hears `restore_complete` and is dismissed once
     * its entitlements are active.
     */
    object Restore : WebPurchaseCompletion()

    /**
     * Like a Google Play purchase: the paywall hears `transaction_complete`, so the button's
     * after-purchase actions run, and it's dismissed as purchased only when [shouldDismiss].
     */
    data class Purchase(
        val productId: String,
        val shouldDismiss: Boolean,
    ) : WebPurchaseCompletion()
}

/**
 * The paywall a redeemed web purchase finishes in. The purchase is always credited to the
 * account; the paywall only hears of it, and is only dismissed for it, while it is the one on
 * screen, so a paywall presented in its place meanwhile is left alone.
 */
internal sealed class WebPurchaseTarget {
    /** Whichever paywall is on screen: a redemption link isn't tied to one. */
    object Presented : WebPurchaseTarget()

    /** One presentation of a paywall: the one whose page reported the purchase. */
    data class Presentation(
        val presentationId: String,
    ) : WebPurchaseTarget()

    /** Any presentation of one paywall: the one that opened a teleport. */
    data class Paywall(
        val identifier: String,
    ) : WebPurchaseTarget()

    /** No paywall. */
    object None : WebPurchaseTarget()

    /** Whether [paywall], the one on screen, is this target. */
    fun isPaywall(paywall: com.superwall.sdk.models.paywall.Paywall): Boolean =
        when (this) {
            Presented -> true
            None -> false
            is Presentation -> paywall.presentationId == presentationId
            is Paywall -> paywall.identifier == identifier
        }
}

/** What the redeemer does to the paywall a web purchase finishes in, while it is on screen. */
internal interface WebPurchasePaywall {
    /** Whether the paywall on screen is [target]. */
    suspend fun isPresented(target: WebPurchaseTarget): Boolean

    /**
     * Finishes the purchase of [productId] in [target] the way a Google Play purchase finishes:
     * the page hears `transaction_complete`, and the paywall is dismissed as purchased when
     * [shouldDismiss]. Does nothing when [target] isn't the paywall on screen.
     */
    suspend fun completePurchase(
        target: WebPurchaseTarget,
        productId: String,
        shouldDismiss: Boolean,
    )

    /** Puts the purchase spinner up on [target], or takes it down if it's still up. */
    suspend fun setPurchaseLoading(
        target: WebPurchaseTarget,
        isLoading: Boolean,
    )

    /** For a redeemer with no paywalls to finish in. */
    object None : WebPurchasePaywall {
        override suspend fun isPresented(target: WebPurchaseTarget) = false

        override suspend fun completePurchase(
            target: WebPurchaseTarget,
            productId: String,
            shouldDismiss: Boolean,
        ) = Unit

        override suspend fun setPurchaseLoading(
            target: WebPurchaseTarget,
            isLoading: Boolean,
        ) = Unit
    }
}

/** Who a redemption was started for. */
internal data class RedemptionUser(
    val userId: UserId?,
    val aliasId: String?,
    /**
     * How many times the redeemer had cleared a user's access when this was read, or null when
     * not known (an owner read back from storage). A reset clears access before the identity
     * changes, so a count that moved on marks a user who is on their way out.
     */
    val clears: Int? = null,
) {
    /**
     * Whether a redemption started for this user still belongs to [current]. A reset gives a
     * new alias, and a different app user ID is a different user. An anonymous user who has
     * been identified since is the same person, as on iOS. Access cleared since (by a reset or
     * an identify that replaces a user) counts as another user, even before the identity changes.
     */
    fun isStill(current: RedemptionUser): Boolean =
        aliasId == current.aliasId &&
            (userId == null || userId == current.userId) &&
            (clears == null || current.clears == null || clears == current.clears)
}

/** A paid web checkout to redeem. */
internal data class PaidCheckout(
    val checkoutContextId: String,
    val completion: WebPurchaseCompletion,
    val target: WebPurchaseTarget,
    /** Who it's redeemed for. It's dropped if they are no longer the user when it would be. */
    val requestedFor: RedemptionUser,
)

@Serializable
internal data class TeleportStatusRequest(
    @SerialName("teleportId")
    val teleportId: String,
)

/** What the subscriptions API says about a teleport. */
@Serializable
internal data class TeleportStatusResponse(
    /** `pending`, `claimed` (a checkout was started), `completed` (paid) or `expired`. */
    @SerialName("status")
    val status: String,
    /** The paid checkout once `completed`, or the checkout the teleport started. */
    @SerialName("checkoutContextId")
    val checkoutContextId: String? = null,
    /** The product that checkout sells, which may differ from the one the paywall offered. */
    @SerialName("checkoutProductIdentifier")
    val checkoutProductIdentifier: String? = null,
) {
    val isCompleted: Boolean get() = status == "completed"

    /**
     * A checkout was started but the teleport isn't marked paid yet. The backend marks it paid
     * once the checkout page reports back, which can come seconds after the payment itself.
     */
    val isClaimed: Boolean get() = status == "claimed"

    /** Opened but no checkout started yet. The user may still pay. */
    val isPending: Boolean get() = status == "pending"
}

@Serializable
internal data class CheckoutStatusRequest(
    @SerialName("checkoutId")
    val checkoutId: String,
)

/** What the subscriptions API says about a checkout, confirmed with the store. */
@Serializable
internal data class CheckoutStatusResponse(
    /** `pending`, `completed` (paid) or `abandoned`. */
    @SerialName("status")
    val status: String,
) {
    val isCompleted: Boolean get() = status == "completed"
}

@Serializable
internal data class PollRedemptionResultRequest(
    @SerialName("checkoutContextId")
    val checkoutContextId: String,
    @SerialName("deviceId")
    val deviceId: String,
    @SerialName("appUserId")
    val appUserId: String?,
)

/**
 * The redemption of a paid checkout. The server redeems the checkout's code for this device
 * and user itself, so once [codes] has it, the response is what `/redeem` would answer.
 */
@Serializable
internal data class PollRedemptionResultResponse(
    /** `pending` (not redeemed yet), `failed` or `complete`. */
    @SerialName("status")
    val status: String? = null,
    @SerialName("codes")
    val codes: List<RedemptionResult> = emptyList(),
    @SerialName("customerInfo")
    val customerInfo: CustomerInfo? = null,
)
