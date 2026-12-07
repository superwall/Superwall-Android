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

        fun closePaywallIfExists()

        fun isPaymentSheetOpen(): Boolean

        suspend fun scheduleTrialNotifications(notifications: List<LocalNotification>) {}

        /**
         * Finishes a redeemed web purchase of [productId] in the presented paywall the way a
         * Google Play purchase finishes: the page hears `transaction_complete`, and the paywall
         * is dismissed as purchased when [shouldDismiss].
         */
        suspend fun completeWebPurchaseInPaywall(
            productId: String,
            shouldDismiss: Boolean,
        ) {}

        /** Shows or hides the purchase spinner on the presented paywall, if there is one. */
        suspend fun setPaywallPurchaseLoading(isLoading: Boolean) {}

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
            redeemCheckout = { checkoutContextId, completion -> redeemCheckout(checkoutContextId, completion) },
            isPaywallPresented = { factory.isPaywallVisible() },
            currentTimeMillis = { factory.currentTimeMillis() },
        )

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

    suspend fun redeem(redemption: RedeemType) {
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
        val requestedFor = currentUser()
        network
            .redeemToken(
                allCodes,
                factory.getUserId(),
                factory.getAliasId(),
                factory.getDeviceId(),
                factory.receipts(),
                factory.getExternalAccountId(),
                factory.getIntegrationProps().takeIf { it.isNotEmpty() }?.let { props ->
                    props
                        .mapValues { (_, value) -> convertToJsonElement(value) }
                        .filterValues { it != null }
                        .mapValues { (_, value) -> value!! }
                },
            ).fold(
                onSuccess = {
                    // A background redeem answers for the user it was sent for. If the user changed
                    // meanwhile (identify or reset), its entitlements aren't theirs, so drop it; the
                    // identity change starts a redeem of its own. A code redemption is kept, since the
                    // code was redeemed regardless.
                    if (redemption !is RedeemType.Code && currentUser() != requestedFor) {
                        Logger.debug(
                            logLevel = LogLevel.debug,
                            scope = LogScope.webEntitlements,
                            message = "Dropping a redemption response for a user who is no longer current",
                        )
                        return@fold
                    }
                    applyRedemption(it, redemption, WebPurchaseCompletion.Restore)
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
     * Applies what the server answered for [redemption]: stores it, publishes the entitlements
     * and the subscription status, and, for a code, finishes it in the presented paywall as
     * [completion] says and tells the delegate.
     */
    private suspend fun applyRedemption(
        response: WebRedemptionResponse,
        redemption: RedeemType,
        completion: WebPurchaseCompletion,
    ) {
        storage.write(LatestRedemptionResponse, response)
        factory.setWebEntitlements(
            response.customerInfo
                ?.entitlements
                ?.filter { it.isActive }
                ?.toSet() ?: emptySet(),
        )
        track(
            Redemptions(
                RedemptionState.Complete,
                redemption,
            ),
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
        val codeResult =
            if (redemption is RedeemType.Code) {
                response.codes.firstOrNull { result -> result.code == redemption.code }
                    ?: RedemptionResult.Error(redemption.code, ErrorInfo("Redemption failed, code not returned"))
            } else {
                null
            }
        when (redemption) {
            is RedeemType.Code -> {
                Logger.debug(
                    logLevel = LogLevel.debug,
                    scope = LogScope.webEntitlements,
                    message = "Entitlement redemption done",
                    info =
                        mapOf(
                            "code" to (
                                (redemption as? RedeemType.Code)?.code
                                    ?: ""
                            ),
                        ),
                )

                if (codeResult != null) {
                    // Finishing can dismiss the paywall too, so finish trial work first.
                    handleTrialRedemption(codeResult)
                    if (factory.isPaywallVisible() && !factory.isPaymentSheetOpen()) {
                        when (completion) {
                            is WebPurchaseCompletion.Purchase ->
                                if (codeResult is RedemptionResult.Success) {
                                    factory.completeWebPurchaseInPaywall(
                                        productId = completion.productId,
                                        shouldDismiss = completion.shouldDismiss,
                                    )
                                }

                            WebPurchaseCompletion.Restore ->
                                if (response.customerInfo?.entitlements?.map { it.id }?.containsAll(
                                        factory.currentPaywallEntitlements().map { it.id },
                                    ) ?: false
                                ) {
                                    factory.triggerRestoreInPaywall()
                                } else {
                                    factory.trackRestorationFailed("Failed to restore subscriptions from the web")
                                }
                        }
                    }
                }
            }

            RedeemType.Existing, RedeemType.IntegrationAttributes -> {
                // NO-OP
            }
        }
        if (codeResult != null) {
            // A purchase closes its paywall itself, and only when the paywall asked for it.
            if (completion is WebPurchaseCompletion.Restore) {
                factory.closePaywallIfExists()
            }
            // Notify the delegate that the code was redeemed
            factory.didRedeemLink(codeResult)
        }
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
    // check can both find a teleport paid) doesn't finish the purchase twice.
    private val redeemedCheckouts = mutableSetOf<String>()

    // One checkout is redeemed at a time; a second caller waits and then finds it redeemed.
    private val checkoutMutex = Mutex()

    /**
     * Redeems the paid web checkout [checkoutContextId], such as the one a teleport led to. The
     * server redeems its code for this device and user once the purchase is published, which can
     * take a few seconds after payment, so this asks until it has, for up to
     * [CHECKOUT_POLL_TIMEOUT_MS]. The purchase then finishes in the presented paywall as
     * [completion] says, behind the purchase spinner while it waits.
     */
    internal suspend fun redeemCheckout(
        checkoutContextId: String,
        completion: WebPurchaseCompletion,
    ): CheckoutRedemption =
        checkoutMutex.withLock {
            if (checkoutContextId in redeemedCheckouts) return@withLock CheckoutRedemption.Redeemed
            factory.setPaywallPurchaseLoading(true)
            try {
                pollCheckoutRedemption(checkoutContextId, completion)
            } finally {
                factory.setPaywallPurchaseLoading(false)
            }
        }

    private suspend fun pollCheckoutRedemption(
        checkoutContextId: String,
        completion: WebPurchaseCompletion,
    ): CheckoutRedemption {
        val requestedFor = currentUser()
        val startedAt = factory.currentTimeMillis()
        while (true) {
            val response =
                when (
                    val result =
                        network.pollRedemptionResult(
                            checkoutContextId = checkoutContextId,
                            userId = requestedFor.first,
                            vendorId = factory.getDeviceId(),
                        )
                ) {
                    is Either.Success -> result.value
                    is Either.Failure -> return CheckoutRedemption.Unfinished
                }
            // The answer is for the user the poll was started for.
            if (currentUser() != requestedFor) {
                Logger.debug(
                    logLevel = LogLevel.debug,
                    scope = LogScope.webEntitlements,
                    message = "Dropping a checkout redemption for a user who is no longer current",
                )
                return CheckoutRedemption.Settled
            }
            val code = response.codes.firstOrNull()?.code
            if (code != null) {
                redeemedCheckouts += checkoutContextId
                val redemption = RedeemType.Code(code)
                factory.willRedeemLink()
                track(Redemptions(RedemptionState.Start, redemption))
                applyRedemption(mergedWithStoredCodes(response), redemption, completion)
                startPolling()
                return CheckoutRedemption.Redeemed
            }
            when (response.status) {
                "pending" -> {
                    if (factory.currentTimeMillis() - startedAt >= CHECKOUT_POLL_TIMEOUT_MS) {
                        return CheckoutRedemption.Unfinished
                    }
                    delay(CHECKOUT_POLL_INTERVAL_MS)
                }

                else -> return CheckoutRedemption.Settled
            }
        }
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

    private fun currentUser(): Pair<UserId?, String?> = factory.getUserId() to factory.getAliasId()

    private suspend fun handleTrialRedemption(result: RedemptionResult) {
        val product = (result as? RedemptionResult.Success)?.redemptionInfo?.paywallInfo?.product ?: return
        if (product.trialPeriodDays <= 0 || !factory.isPaywallVisible()) return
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
        redemptionJob?.cancel()
        redemptionJob =
            ioScope.launch {
                redeem(RedeemType.Existing)
            }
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
