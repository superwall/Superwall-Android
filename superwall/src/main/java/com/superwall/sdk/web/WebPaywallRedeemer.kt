package com.superwall.sdk.web

import android.content.Context
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent.Redemptions
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent.Redemptions.RedemptionState
import com.superwall.sdk.analytics.internal.trackable.Trackable
import com.superwall.sdk.customer.CustomerInfoManager
import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.misc.Either
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.misc.asEither
import com.superwall.sdk.misc.flatMap
import com.superwall.sdk.misc.fold
import com.superwall.sdk.models.customer.CustomerInfo
import com.superwall.sdk.models.entitlements.Entitlement
import com.superwall.sdk.models.entitlements.Redeemable
import com.superwall.sdk.models.entitlements.SubscriptionStatus
import com.superwall.sdk.models.entitlements.TransactionReceipt
import com.superwall.sdk.models.internal.DeviceVendorId
import com.superwall.sdk.models.internal.ErrorInfo
import com.superwall.sdk.models.internal.RedemptionOwnership
import com.superwall.sdk.models.internal.RedemptionOwnershipType
import com.superwall.sdk.models.internal.RedemptionResult
import com.superwall.sdk.models.internal.RedemptionResult.PaywallInfo.PaywallProduct
import com.superwall.sdk.models.internal.UserId
import com.superwall.sdk.models.internal.WebRedemptionResponse
import com.superwall.sdk.models.paywall.LocalNotification
import com.superwall.sdk.models.paywall.LocalNotificationType
import com.superwall.sdk.network.Network
import com.superwall.sdk.paywall.presentation.PaywallInfo
import com.superwall.sdk.storage.LastWebEntitlementsFetchDate
import com.superwall.sdk.storage.LatestRedemptionResponse
import com.superwall.sdk.storage.LatestWebCustomerInfo
import com.superwall.sdk.storage.RedeemedInstallReferrerCode
import com.superwall.sdk.storage.Storage
import com.superwall.sdk.storage.TrackedWebTrialCodes
import com.superwall.sdk.store.abstractions.product.StoreProduct
import com.superwall.sdk.utilities.withErrorTracking
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlin.coroutines.CoroutineContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.util.concurrent.atomic.AtomicBoolean

internal const val WEB_TRIAL_NOTIFICATION_TIMEOUT_MILLIS = 30_000L

/** How long a paid checkout's redemption is waited for, and how often it's asked about. */
internal const val CHECKOUT_POLL_TIMEOUT_MS = 60_000L
internal const val CHECKOUT_POLL_INTERVAL_MS = 1_000L

@Suppress("EXPOSED_PARAMETER_TYPE")
class WebPaywallRedeemer(
    private val context: Context,
    private val ioScope: IOScope,
    internal val deepLinkReferrer: CheckForReferral,
    private val network: Network,
    private val storage: Storage,
    internal val customerInfoManager: CustomerInfoManager,
    private val factory: Factory,
) {
    interface Factory {
        fun willRedeemLink()

        fun didRedeemLink(redemptionResult: RedemptionResult)

        fun maxAge(): Long

        fun getActiveDeviceEntitlements(): Set<Entitlement>

        fun getUserId(): UserId?

        fun getDeviceId(): DeviceVendorId

        fun getAliasId(): String?

        suspend fun track(event: Trackable)

        fun internallySetSubscriptionStatus(status: SubscriptionStatus)

        fun setWebEntitlements(entitlements: Set<Entitlement>)

        suspend fun isPaywallVisible(): Boolean

        suspend fun triggerRestoreInPaywall()

        fun currentPaywallEntitlements(): Set<Entitlement>

        fun getPaywallInfo(): PaywallInfo

        fun trackRestorationFailed(message: String)

        fun isWebToAppEnabled(): Boolean

        suspend fun receipts(): List<TransactionReceipt>

        fun getExternalAccountId(): String

        fun getIntegrationProps(): Map<String, Any>

        fun isPaymentSheetOpen(): Boolean

        suspend fun scheduleTrialNotifications(notifications: List<LocalNotification>) {}

        fun currentTimeMillis(): Long = System.currentTimeMillis()
    }

    private var pollingJob: Job? = null

    // Polling runs off the scope's own dispatcher; tests replace this to control it.
    internal var pollingContext: CoroutineContext = Dispatchers.IO
    private var redemptionJob: Job? = null
    // Code redemptions launch independently on IOScope; hold this across track() so two
    // overlapping same-code calls cannot both observe an empty set and emit twice.
    private val trialTrackingMutex = Mutex()

    // The poll and a foreground refresh can run at the same time. Held from a fetch until its
    // result is applied, so a response can't be applied after one that was requested later.
    private val refreshMutex = Mutex()

    /** Finishes the purchases of teleports the paywall opened in the browser. */
    internal val teleports: TeleportManager =
        TeleportManager(
            storage = storage,
            scope = ioScope,
            teleportStatus = { network.teleportStatus(it) },
            checkoutStatus = { network.checkoutStatus(it) },
            redeemCheckout = { redeemCheckout(it) },
            paywallPresented = { factory.isPaywallVisible() },
            currentUser = { currentRedemptionUser() },
            now = { factory.currentTimeMillis() },
        )

    /**
     * The paywalls a web purchase finishes in. Set by whoever owns them; kept off [Factory],
     * which is public and can't take new methods.
     */
    internal var purchasePaywall: WebPurchasePaywall = WebPurchasePaywall.None

    private suspend fun track(event: Trackable) = factory.track(event)

    private fun convertToJsonElement(value: Any?): JsonElement? =
        when (value) {
            null -> null
            is String -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is Boolean -> JsonPrimitive(value)
            is Map<*, *> ->
                buildJsonObject {
                    value.forEach { (k, v) ->
                        if (k is String && v != null) {
                            val jsonElement = convertToJsonElement(v)
                            if (jsonElement != null) {
                                put(k, jsonElement)
                            }
                        }
                    }
                }

            is Collection<*> ->
                JsonArray(
                    value.mapNotNull { convertToJsonElement(it) },
                )

            else -> JsonPrimitive(value.toString())
        }

    init {
        ioScope.launch {
            if (factory.isWebToAppEnabled()) {
                checkForRefferal()
            }
        }
    }

    suspend fun checkForRefferal() =
        asEither {
            deepLinkReferrer
                .checkForReferral()
                .fold(
                    onSuccess = { code ->
                        // Play keeps the install referrer for the life of the install, so
                        // only redeem its code on the first launch that reads it.
                        if (storage.read(RedeemedInstallReferrerCode) == code) {
                            return@fold
                        }
                        redeem(RedeemType.Code(code))
                        // Only a redemption the server answered is stored with the code, so a
                        // failed request is retried on the next launch.
                        val redeemed =
                            storage.read(LatestRedemptionResponse)?.allCodes?.any { it.code == code } == true
                        if (redeemed) {
                            storage.write(RedeemedInstallReferrerCode, code)
                        }
                    },
                    onFailure = { throw it },
                )
        }

    sealed interface RedeemType {
        val description: String
        val code: String?

        data class Code(
            override val code: String,
        ) : RedeemType {
            override val description: String = "CODE"
        }

        object Existing : RedeemType {
            override val description: String = "EXISTING_CODES"
            override val code: String? = null
        }

        object IntegrationAttributes : RedeemType {
            override val code: String?
                get() = null
            override val description: String = "INTEGRATION_ATTRIBUTES"
        }
    }

    /**
     * Set while a code redemption runs with a paywall open. A code redemption can dismiss the
     * paywall, so a second one started meanwhile returns straight away, as on iOS.
     */
    private val isRedeemingCodeOnPaywall = AtomicBoolean(false)

    suspend fun redeem(redemption: RedeemType) {
        if (redemption is RedeemType.Code && factory.isPaywallVisible()) {
            if (!isRedeemingCodeOnPaywall.compareAndSet(false, true)) {
                Logger.debug(
                    LogLevel.debug,
                    LogScope.webEntitlements,
                    "Skipping a code redemption while another one is running on the paywall",
                )
                return
            }
            try {
                performRedeem(redemption)
            } finally {
                isRedeemingCodeOnPaywall.set(false)
            }
        } else {
            performRedeem(redemption)
        }
    }

    // A redeem and a checkout redemption can run at the same time, and each stores the codes
    // the server answered with. Held from reading the stored codes until the answer to the
    // request built from them is stored, so an answer can't replace one requested after it
    // (as [refreshMutex] does for fetches). Not held while the redemption finishes in the
    // paywall, which can wait on the user.
    private val redemptionStoreMutex = Mutex()

    /**
     * Whether an identity action that clears the current user's access and replaces them is
     * queued or running (`IdentityState.isReplacingUser`). Set by the dependency container.
     */
    internal var isReplacingUser: () -> Boolean = { false }

    private suspend fun performRedeem(redemption: RedeemType) {
        Logger.debug(
            LogLevel.debug,
            LogScope.webEntitlements,
            "Starting redemption of type ${
                when (redemption) {
                    is RedeemType.Existing -> "Existing"
                    is RedeemType.Code -> "Code: ${redemption.code}"
                    is RedeemType.IntegrationAttributes -> "Integration attributes"
                }
            }",
        )
        val receipts = factory.receipts()
        val integrationProps =
            factory.getIntegrationProps().takeIf { it.isNotEmpty() }?.let { props ->
                props
                    .mapValues { (_, value) -> convertToJsonElement(value) }
                    .filterValues { it != null }
                    .mapValues { (_, value) -> value!! }
            }
        var stored: WebRedemptionResponse? = null
        val result =
            redemptionStoreMutex.withLock {
                // We want to keep track of the codes that have been retrieved by the user
                val latestResponse = storage.read(LatestRedemptionResponse)
                val allCodes = latestResponse?.allCodes?.toMutableList() ?: mutableListOf()
                var isFirstRedemption = true
                if (redemption is RedeemType.Code) {
                    factory.willRedeemLink()

                    if (allCodes.isNotEmpty()) {
                        isFirstRedemption = !allCodes.map { it.code }.contains(redemption.code)
                    }
                    allCodes.add(Redeemable(redemption.code, isFirstRedemption))

                    if (factory.isPaywallVisible() && !factory.isPaymentSheetOpen()) {
                        track(
                            InternalSuperwallEvent.Restore(
                                InternalSuperwallEvent.Restore.State.Start,
                                factory.getPaywallInfo(),
                            ),
                        )
                    }
                }
                track(Redemptions(RedemptionState.Start, redemption))
                val requestedFor = currentRedemptionUser()
                network
                    .redeemToken(
                        allCodes,
                        factory.getUserId(),
                        factory.getAliasId(),
                        factory.getDeviceId(),
                        receipts,
                        factory.getExternalAccountId(),
                        integrationProps,
                    ).also { answer ->
                        val response = (answer as? Either.Success)?.value ?: return@also
                        // A background redeem answers for the user it was sent for. If the user changed
                        // meanwhile (identify or reset), its entitlements aren't theirs, so drop it; the
                        // identity change starts a redeem of its own. A code redemption is kept, since the
                        // code was redeemed regardless.
                        val isStored =
                            if (redemption is RedeemType.Code) {
                                storeRedemption(response)
                                true
                            } else {
                                storeIfStill(response) { it == requestedFor }
                            }
                        if (!isStored) {
                            Logger.debug(
                                logLevel = LogLevel.debug,
                                scope = LogScope.webEntitlements,
                                message = "Dropping a redemption response for a user who is no longer current",
                            )
                            return@also
                        }
                        track(Redemptions(RedemptionState.Complete, redemption))
                        stored = response
                    }
            }
        result.fold(
            onSuccess = {
                stored?.let {
                    finishRedemption(it, redemption, WebPurchaseCompletion.Restore, WebPurchaseTarget.Presented)
                }
            },
            onFailure = {
                track(
                    Redemptions(
                        RedemptionState.Fail,
                        redemption,
                    ),
                )
                if (redemption is RedeemType.Code) {
                    val errorMessage =
                        it.localizedMessage ?: it.message
                            ?: "Redemption failed, error unknown"
                    Logger.debug(
                        logLevel = LogLevel.error,
                        scope = LogScope.webEntitlements,
                        message = "Failed to redeem purchase token",
                        info = mapOf("code" to redemption.code),
                        error = it,
                    )
                    // Notify the delegate that the redemption failed
                    factory.didRedeemLink(
                        RedemptionResult.Error(
                            code = redemption.code ?: "",
                            error =
                                ErrorInfo(
                                    errorMessage,
                                ),
                        ),
                    )
                    if (factory.isPaywallVisible() && !factory.isPaymentSheetOpen()) {
                        factory.trackRestorationFailed(errorMessage)
                    }
                }
            },
        )
        startPolling()
    }

    /**
     * Stores [response] if [belongsTo] the current user, and returns whether it was kept. The
     * caller holds [redemptionStoreMutex].
     *
     * A reset (or an identify that replaces a user) clears access in an identity action and
     * changes the identity later in that same action, and the action shows in
     * [isReplacingUser] from when it's queued until the identity has changed. So the user is
     * looked at again after the store: an answer stored after the reset cleared access then
     * sees the reset or the new user, and takes the access it wrote back out. One stored before
     * the clear is removed by the clear itself. Nothing here locks the identity queue.
     */
    private fun storeIfStill(
        response: WebRedemptionResponse,
        belongsTo: (current: RedemptionUser) -> Boolean,
    ): Boolean {
        fun isCurrent() = !isReplacingUser() && belongsTo(currentRedemptionUser())
        if (!isCurrent()) return false
        storeRedemption(response)
        if (isCurrent()) return true
        clearAccess(RedemptionOwnershipType.AppUser)
        return false
    }

    /**
     * Stores what the server answered and publishes its entitlements and the subscription
     * status. The caller holds [redemptionStoreMutex].
     */
    private fun storeRedemption(response: WebRedemptionResponse) {
        storage.write(LatestRedemptionResponse, response)
        factory.setWebEntitlements(
            response.customerInfo
                ?.entitlements
                ?.filter { it.isActive }
                ?.toSet() ?: emptySet(),
        )
        // Apply access before trial handling can wait for notification permission.
        factory.internallySetSubscriptionStatus(
            SubscriptionStatus.Active(
                response.customerInfo
                    ?.entitlements
                    ?.filter { it.isActive }
                    ?.toSet()
                    .orEmpty() +
                    factory.getActiveDeviceEntitlements(),
            ),
        )
    }

    /**
     * Finishes a stored code [redemption] in [target], while that is the paywall on screen, as
     * [completion] says, and tells the delegate. Other redemptions have nothing to finish.
     */
    private suspend fun finishRedemption(
        response: WebRedemptionResponse,
        redemption: RedeemType,
        completion: WebPurchaseCompletion,
        target: WebPurchaseTarget,
    ) {
        if (redemption !is RedeemType.Code) return
        val codeResult =
            response.codes.firstOrNull { result -> result.code == redemption.code }
                ?: RedemptionResult.Error(redemption.code, ErrorInfo("Redemption failed, code not returned"))
        Logger.debug(
            logLevel = LogLevel.debug,
            scope = LogScope.webEntitlements,
            message = "Entitlement redemption done",
            info = mapOf("code" to redemption.code),
        )
        // Finishing can dismiss the paywall too, so finish trial work first. The paywall on
        // screen is looked at again after it, since trial work can wait on the user.
        handleTrialRedemption(codeResult, target)
        when (completion) {
            is WebPurchaseCompletion.Purchase ->
                if (codeResult is RedemptionResult.Success && !factory.isPaymentSheetOpen()) {
                    purchasePaywall.completePurchase(
                        target = target,
                        productId = completion.productId,
                        shouldDismiss = completion.shouldDismiss,
                    )
                }

            WebPurchaseCompletion.Restore ->
                settleRestoreInPaywall(response.customerInfo?.entitlements.orEmpty(), target)
        }
        // Notify the delegate that the code was redeemed
        factory.didRedeemLink(codeResult)
    }

    /** Whether [target] is the paywall on screen. */
    private suspend fun isOnScreen(target: WebPurchaseTarget): Boolean =
        when (target) {
            WebPurchaseTarget.Presented -> factory.isPaywallVisible()
            WebPurchaseTarget.None -> false
            is WebPurchaseTarget.Presentation, is WebPurchaseTarget.Paywall -> purchasePaywall.isPresented(target)
        }

    /** What became of a paid checkout handed to [redeemCheckout]. */
    internal enum class CheckoutRedemption {
        /** Its code was redeemed, now or by an earlier call. */
        Redeemed,

        /** The server says it can't be redeemed, or was redeemed elsewhere. Not worth trying again. */
        Settled,

        /** Not redeemed yet: the server hadn't finished in time, or a request failed. Worth trying again. */
        Unfinished,
    }

    // Checkouts redeemed in this process, so a second report of one (the page and the recovery
    // check can both find a teleport paid) doesn't finish the purchase twice. Guarded by
    // checkoutMutex.
    private val redeemedCheckouts = mutableSetOf<String>()

    // One checkout is redeemed at a time; a second caller waits and then finds it redeemed.
    private val checkoutMutex = Mutex()

    /**
     * Redeems the paid web [checkout], such as the one a teleport led to. The server redeems its
     * code for this device and user once the purchase is published, which can take a few seconds
     * after payment, so this asks until it has, for up to [CHECKOUT_POLL_TIMEOUT_MS]. The
     * purchase then finishes in the checkout's target paywall as its completion says, behind the
     * purchase spinner while it waits. A paywall presented in the target's place is left alone.
     */
    internal suspend fun redeemCheckout(checkout: PaidCheckout): CheckoutRedemption =
        checkoutMutex.withLock {
            if (checkout.checkoutContextId in redeemedCheckouts) return@withLock CheckoutRedemption.Redeemed
            purchasePaywall.setPurchaseLoading(checkout.target, true)
            try {
                pollCheckoutRedemption(checkout)
            } finally {
                purchasePaywall.setPurchaseLoading(checkout.target, false)
            }
        }

    private suspend fun pollCheckoutRedemption(checkout: PaidCheckout): CheckoutRedemption {
        val requestedFor = checkout.requestedFor
        val startedAt = factory.currentTimeMillis()
        while (true) {
            // Asked for the user the checkout was reported for, and never for whoever came after.
            if (!requestedFor.isStill(currentRedemptionUser())) return droppedForAnotherUser()
            var redeemed: Pair<WebRedemptionResponse, RedeemType.Code>? = null
            val result =
                redemptionStoreMutex.withLock {
                    network
                        .pollRedemptionResult(
                            checkoutContextId = checkout.checkoutContextId,
                            userId = requestedFor.userId,
                            vendorId = factory.getDeviceId(),
                        ).also { answer ->
                            val response = (answer as? Either.Success)?.value ?: return@also
                            val code = response.codes.firstOrNull()?.code ?: return@also
                            val redemption = RedeemType.Code(code)
                            val merged = mergedWithStoredCodes(response)
                            if (!storeIfStill(merged, requestedFor::isStill)) return@also
                            redeemedCheckouts += checkout.checkoutContextId
                            factory.willRedeemLink()
                            redeemed = merged to redemption
                            track(Redemptions(RedemptionState.Start, redemption))
                            track(Redemptions(RedemptionState.Complete, redemption))
                        }
                }
            val response =
                when (result) {
                    is Either.Success -> result.value
                    is Either.Failure -> return CheckoutRedemption.Unfinished
                }
            redeemed?.let { (stored, redemption) ->
                finishRedemption(stored, redemption, checkout.completion, checkout.target)
                startPolling()
                return CheckoutRedemption.Redeemed
            }
            if (!requestedFor.isStill(currentRedemptionUser())) return droppedForAnotherUser()
            when (response.status) {
                "pending" -> {
                    if (factory.currentTimeMillis() - startedAt >= CHECKOUT_POLL_TIMEOUT_MS) {
                        return CheckoutRedemption.Unfinished
                    }
                    delay(CHECKOUT_POLL_INTERVAL_MS)
                }

                // No code and no status says nothing about the checkout: keep it to ask again,
                // as iOS does (`noRedemptionFound`).
                null -> return CheckoutRedemption.Unfinished

                else -> return CheckoutRedemption.Settled
            }
        }
    }

    private fun droppedForAnotherUser(): CheckoutRedemption {
        Logger.debug(
            logLevel = LogLevel.debug,
            scope = LogScope.webEntitlements,
            message = "Dropping a checkout redemption for a user who is no longer current",
        )
        return CheckoutRedemption.Settled
    }

    // The poll answers with this checkout's code alone. The codes redeemed before it are kept,
    // since they are sent with every later redeem and cleared by ownership on a user change.
    private fun mergedWithStoredCodes(response: PollRedemptionResultResponse): WebRedemptionResponse {
        val newCodes = response.codes.map { it.code }.toSet()
        val codes =
            storage
                .read(LatestRedemptionResponse)
                ?.codes
                .orEmpty()
                .filterNot { it.code in newCodes } + response.codes
        return WebRedemptionResponse(
            codes = codes,
            customerInfo = response.customerInfo,
            allCodes = codes.map { Redeemable(it.code, false) },
        )
    }

    private fun currentRedemptionUser() = RedemptionUser(factory.getUserId(), factory.getAliasId())

    private fun currentUser(): Pair<UserId?, String?> = factory.getUserId() to factory.getAliasId()

    /**
     * Tells the open paywall whether a redeemed code restored what it offers, as iOS does. The
     * restore succeeds, and dismisses the paywall when `automaticallyDismiss` is on, only when the
     * paywall offers entitlements and every one of them is now held. A paywall that offers no
     * entitlements hears neither: nothing can be claimed as restored. Any other result keeps the
     * paywall open with the restore-failed alert, so a user who taps an expired or invalid link
     * doesn't lose the paywall they were on.
     */
    private suspend fun settleRestoreInPaywall(
        webEntitlements: List<Entitlement>,
        target: WebPurchaseTarget,
    ) {
        if (!isOnScreen(target) || factory.isPaymentSheetOpen()) return
        val paywallEntitlementIds = factory.currentPaywallEntitlements().map { it.id }.toSet()
        if (paywallEntitlementIds.isEmpty()) return
        // Only active entitlements count: an expired web entitlement restores nothing.
        val heldIds =
            (webEntitlements.filter { it.isActive } + factory.getActiveDeviceEntitlements())
                .map { it.id }
                .toSet()
        if (heldIds.containsAll(paywallEntitlementIds)) {
            factory.triggerRestoreInPaywall()
        } else {
            factory.trackRestorationFailed("Failed to restore subscriptions from the web")
        }
    }

    private suspend fun handleTrialRedemption(
        result: RedemptionResult,
        target: WebPurchaseTarget,
    ) {
        val product = (result as? RedemptionResult.Success)?.redemptionInfo?.paywallInfo?.product ?: return
        if (product.trialPeriodDays <= 0 || !isOnScreen(target)) return
        // Match iOS: eligibility and attribution use the active paywall's presentation snapshot;
        // purchased product details come from the web checkout response.
        val paywallInfo = factory.getPaywallInfo()
        if (!paywallInfo.isFreeTrialAvailable) return

        attemptTrialSideEffect("track web free trial start") {
            trialTrackingMutex.withLock {
                val trackedCodes = storage.read(TrackedWebTrialCodes).orEmpty()
                if (result.code !in trackedCodes) {
                    track(InternalSuperwallEvent.FreeTrialStart(paywallInfo, StoreProduct(RedemptionStoreProduct(product))))
                    storage.write(TrackedWebTrialCodes, trackedCodes + result.code)
                }
            }
        }
        val reminders = trialReminders(paywallInfo, product)
        if (reminders.isEmpty()) return
        attemptTrialSideEffect("schedule web trial notifications") {
            withTimeoutOrNull(WEB_TRIAL_NOTIFICATION_TIMEOUT_MILLIS) {
                factory.scheduleTrialNotifications(reminders)
            }
        }
    }

    private fun trialReminders(
        paywallInfo: PaywallInfo,
        product: PaywallProduct,
    ): List<LocalNotification> =
        paywallInfo.localNotifications.mapNotNull { notification ->
            if (notification.type != LocalNotificationType.TrialStarted) return@mapNotNull null
            webTrialReminderDelay(product, notification.delay, factory.currentTimeMillis())?.let { delay ->
                notification.copy(id = "${paywallInfo.identifier}_${notification.type.raw}", delay = delay)
            }
        }

    private suspend fun attemptTrialSideEffect(
        description: String,
        block: suspend () -> Unit,
    ) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.debug(
                logLevel = LogLevel.error,
                scope = LogScope.webEntitlements,
                message = "Failed to $description",
                error = e,
            )
        }
    }

    suspend fun checkForWebEntitlements(
        userId: UserId?,
        deviceId: DeviceVendorId,
    ): Either<Set<Entitlement>, Throwable> =
        fetchWebCustomerInfo(userId, deviceId).flatMap { withErrorTracking { storeWebCustomerInfo(it) } }

    // Only fetches: the caller decides whether the answer still belongs to the current user
    // before anything is stored.
    private suspend fun fetchWebCustomerInfo(
        userId: UserId?,
        deviceId: DeviceVendorId,
    ): Either<CustomerInfo, Throwable> =
        withErrorTracking {
            val webEntitlementsResult =
                if (userId == null) {
                    network.webEntitlementsByDeviceID(deviceId)
                } else {
                    network.webEntitlementsByUserId(userId, deviceId)
                }
            val webEntitlementsResponse = webEntitlementsResult.getSuccess()

            // Extract CustomerInfo from response or construct from entitlements
            val webCustomerInfo =
                webEntitlementsResponse?.customerInfo ?: run {
                    // Fallback for backward compatibility
                    Logger.debug(
                        logLevel = LogLevel.debug,
                        scope = LogScope.customerInfo,
                        message = "Backend didn't return customerInfo, constructing from entitlements",
                    )
                    CustomerInfo(
                        subscriptions = emptyList(),
                        nonSubscriptions = emptyList(),
                        userId = userId?.value ?: "",
                        entitlements = emptyList(),
                        isPlaceholder = false,
                    )
                }

            Logger.debug(
                logLevel = LogLevel.debug,
                scope = LogScope.customerInfo,
                message =
                    "Fetched web CustomerInfo: ${webCustomerInfo.subscriptions.size} subs, " +
                        "${webCustomerInfo.nonSubscriptions.size} non-subs",
            )

            webCustomerInfo
        }

    private fun storeWebCustomerInfo(webCustomerInfo: CustomerInfo): Set<Entitlement> {
        storage.write(LatestWebCustomerInfo, webCustomerInfo)
        storage.write(LastWebEntitlementsFetchDate, System.currentTimeMillis())
        return webCustomerInfo.entitlements.toSet()
    }

    fun clear(ownership: RedemptionOwnershipType) {
        clearAccess(ownership)
        redemptionJob?.cancel()
        redemptionJob =
            ioScope.launch {
                redeem(RedeemType.Existing)
            }
    }

    private fun clearAccess(ownership: RedemptionOwnershipType) {
        val latestResponse = storage.read(LatestRedemptionResponse)
        // User has not redeemed anything yet
        // Find success codes that belong to the user
        val userCodesToRemove =
            latestResponse
                ?.codes
                ?.filterIsInstance<RedemptionResult.Success>()
                ?.filter {
                    when (ownership) {
                        RedemptionOwnershipType.AppUser -> it.redemptionInfo.ownership is RedemptionOwnership.AppUser
                        RedemptionOwnershipType.Device -> it.redemptionInfo.ownership is RedemptionOwnership.Device
                    }
                }

        // Create a new response with the filtered codes and entitlements
        // (we do not need to check source here as they are all web)

        val withUserCodesRemoved =
            latestResponse?.copy(
                codes = latestResponse.codes.filterNot { it in userCodesToRemove.orEmpty() },
            )

        // Get active entitlements that remain after removing web sources or ones from the web
        if (withUserCodesRemoved != null) {
            storage.write(LatestRedemptionResponse, withUserCodesRemoved)
            factory.setWebEntitlements(
                withUserCodesRemoved.customerInfo
                    ?.entitlements
                    ?.filter { it.isActive }
                    ?.toSet() ?: emptySet(),
            )
        } else {
            factory.setWebEntitlements(emptySet())
        }
        factory.internallySetSubscriptionStatus(
            SubscriptionStatus.Active(
                factory.getActiveDeviceEntitlements(),
            ),
        )
    }

    /**
     * Fetches the customer's web entitlements once, as each poll does, and applies them: the
     * merged customer info and subscription status are updated when they've changed. For when
     * something outside the app, such as a web management page, may have changed them and the
     * next poll is too far off. Makes a network request, so call it off the main thread.
     */
    suspend fun refreshWebEntitlements() = refreshMutex.withLock { fetchAndApplyWebEntitlements() }

    private suspend fun fetchAndApplyWebEntitlements() {
        val requestedFor = currentUser()
        val fetched = fetchWebCustomerInfo(requestedFor.first, factory.getDeviceId())
        // The fetch answers for the user it was sent for. If the user changed meanwhile
        // (identify or reset), these entitlements aren't theirs, so drop them before anything
        // is stored; the identity change starts a redeem and poll of its own.
        if (fetched is Either.Success && currentUser() != requestedFor) {
            Logger.debug(
                logLevel = LogLevel.debug,
                scope = LogScope.webEntitlements,
                message = "Dropping web entitlements fetched for a user who is no longer current",
            )
            return
        }
        fetched
            .flatMap { withErrorTracking { storeWebCustomerInfo(it) } }
            .fold(
                onFailure = {
                    it.printStackTrace()
                },
                onSuccess = { newEntitlements ->
                    Logger.debug(
                        logLevel = LogLevel.debug,
                        scope = LogScope.webEntitlements,
                        message = "Discovered web entitlements",
                        info =
                            mapOf("entitlements" to newEntitlements.map { it.id }.joinToString(",")),
                    )

                    val latestRedeemResponse =
                        storage.read(LatestRedemptionResponse)
                    val existingWebEntitlements =
                        latestRedeemResponse?.customerInfo?.entitlements?.toSet() ?: emptySet()

                    // Update customerInfo with new entitlements if response exists
                    if (latestRedeemResponse != null) {
                        val updatedCustomerInfo =
                            latestRedeemResponse.customerInfo?.copy(
                                entitlements = newEntitlements.toList(),
                            ) ?: CustomerInfo(
                                subscriptions = emptyList(),
                                nonSubscriptions = emptyList(),
                                userId = "",
                                entitlements = newEntitlements.toList(),
                                isPlaceholder = false,
                            )
                        val updatedResponse =
                            latestRedeemResponse.copy(
                                customerInfo = updatedCustomerInfo,
                            )
                        storage.write(
                            LatestRedemptionResponse,
                            updatedResponse,
                        )
                        // Publish only what was persisted, so the cached web
                        // entitlements always match what a cold start restores.
                        factory.setWebEntitlements(
                            newEntitlements.filter { it.isActive }.toSet(),
                        )
                    }

                    // Trigger CustomerInfo merge
                    customerInfoManager.updateMergedCustomerInfo()

                    if (existingWebEntitlements.filter { it.isActive } != newEntitlements.filter { it.isActive }) {
                        factory.internallySetSubscriptionStatus(
                            SubscriptionStatus.Active(
                                newEntitlements.filter { it.isActive }.toSet() + factory.getActiveDeviceEntitlements(),
                            ),
                        )
                    }
                },
            )
    }

    /**
     * Refreshes web entitlements when the last fetch is older than the polling interval. The
     * poll's timer doesn't advance while the device sleeps, so after a long time in the
     * background the next poll can be far later than intended. Does nothing until polling has
     * started, or before the first fetch. A fetch that is already running is waited for, and
     * if it succeeded there is nothing stale left to refresh.
     */
    internal suspend fun refreshWebEntitlementsIfStale() {
        if (pollingJob == null) return
        refreshMutex.withLock {
            val lastFetch = storage.read(LastWebEntitlementsFetchDate) ?: return
            if (factory.currentTimeMillis() - lastFetch >= factory.maxAge()) {
                fetchAndApplyWebEntitlements()
            }
        }
    }

    private fun startPolling(maxAge: Long = factory.maxAge()) {
        pollingJob?.cancel()
        pollingJob =
            (ioScope + pollingContext).launch {
                while (true) {
                    refreshWebEntitlements()
                    delay(maxAge)
                }
            }
    }
}
