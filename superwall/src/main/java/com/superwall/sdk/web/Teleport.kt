package com.superwall.sdk.web

import com.superwall.sdk.models.customer.CustomerInfo
import com.superwall.sdk.models.internal.RedemptionResult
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
) {
    fun hasExpired(now: Long): Boolean = now - openedAt >= TIME_LIMIT_MS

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
