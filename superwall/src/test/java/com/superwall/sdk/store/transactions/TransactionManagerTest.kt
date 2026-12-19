package com.superwall.sdk.store.transactions

import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.superwall.sdk.models.customer.CustomerInfo
import com.superwall.sdk.And
import com.superwall.sdk.Given
import com.superwall.sdk.Then
import com.superwall.sdk.When
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent
import com.superwall.sdk.billing.BillingError
import com.superwall.sdk.delegate.InternalPurchaseResult
import com.superwall.sdk.delegate.PurchaseResult
import com.superwall.sdk.delegate.RestorationResult
import com.superwall.sdk.delegate.subscription_controller.PurchaseController
import com.superwall.sdk.misc.ActivityProvider
import com.superwall.sdk.misc.AlertControllerFactory
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.models.entitlements.Entitlement
import com.superwall.sdk.models.entitlements.SubscriptionStatus
import com.superwall.sdk.paywall.presentation.internal.state.PaywallResult
import com.superwall.sdk.paywall.view.PaywallView
import com.superwall.sdk.paywall.view.PaywallViewState
import com.superwall.sdk.products.mockProductDetails
import com.superwall.sdk.storage.EventsQueue
import com.superwall.sdk.storage.PurchasingProductdIds
import com.superwall.sdk.storage.Storage
import com.superwall.sdk.store.ProductReplacement
import com.superwall.sdk.store.PurchasingObserverState
import com.superwall.sdk.store.StoreManager
import com.superwall.sdk.store.abstractions.product.RawStoreProduct
import com.superwall.sdk.store.abstractions.product.StoreProduct
import io.mockk.MockKAnnotations
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.impl.annotations.MockK
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Date

class TransactionManagerTest {
    @MockK(relaxed = true)
    private lateinit var storeManager: StoreManager

    @MockK(relaxed = true)
    private lateinit var purchaseController: PurchaseController

    @MockK(relaxed = true)
    private lateinit var eventsQueue: EventsQueue

    @MockK(relaxed = true)
    private lateinit var storage: Storage

    @MockK(relaxed = true)
    private lateinit var activityProvider: ActivityProvider

    @MockK(relaxed = true)
    private lateinit var factory: TransactionManager.Factory

    private lateinit var ioScope: IOScope
    private lateinit var transactionManager: TransactionManager
    private lateinit var productsByFullId: MutableMap<String, StoreProduct>

    private val trackedEvents = mutableListOf<TrackableSuperwallEvent>()
    private val dismissCalls = mutableListOf<Pair<String, PaywallResult>>()
    private val alertCalls = mutableListOf<AlertControllerFactory.AlertProps>()
    private val stateUpdates = mutableListOf<Pair<String, PaywallViewState.Updates>>()
    private val transactionCompleteCalls = mutableListOf<Pair<String, Long?>>()
    private val transactionCompleteTrialFlags = mutableListOf<Boolean>()
    private val transactionCompleteProductIds = mutableListOf<String>()
    private var subscriptionStatusValue: SubscriptionStatus = SubscriptionStatus.Active(setOf(Entitlement("test")))
    private var webEntitlementsValue: Set<Entitlement> = emptySet()
    private val entitlementsMap = mutableMapOf<String, Set<Entitlement>>()
    private var refreshReceiptCalled = false
    private var backendNotifications = 0
    private var showRestoreDialogCalled = false

    @Before
    fun setup() {
        MockKAnnotations.init(this)

        trackedEvents.clear()
        dismissCalls.clear()
        alertCalls.clear()
        stateUpdates.clear()
        transactionCompleteCalls.clear()
        transactionCompleteTrialFlags.clear()
        transactionCompleteProductIds.clear()
        refreshReceiptCalled = false
        backendNotifications = 0
        showRestoreDialogCalled = false
        webEntitlementsValue = emptySet()
        subscriptionStatusValue = SubscriptionStatus.Active(setOf(Entitlement("test")))
        entitlementsMap.clear()

        ioScope = IOScope(Dispatchers.Unconfined)
        productsByFullId = mutableMapOf()

        val billing =
            mockk<com.superwall.sdk.billing.Billing> {
                every { purchaseResults } returns MutableStateFlow(null)
            }

        every { storeManager.billing } returns billing

        every { factory.makeSuperwallOptions() } returns
            mockk(relaxed = true) {
                every { shouldObservePurchases } returns false
            }

        transactionManager =
            TransactionManager(
                TransactionDependencies(
                    storeManager = storeManager,
                    purchaseController = purchaseController,
                    eventsQueue = eventsQueue,
                    storage = storage,
                    activityProvider = activityProvider,
                    factory = factory,
                    ioScope = ioScope,
                    track = { trackedEvents.add(it) },
                    dismiss = { id, result -> dismissCalls.add(id to result) },
                    showAlert = { alertCalls.add(it) },
                    subscriptionStatus = { subscriptionStatusValue },
                    entitlementsById = { entitlementsMap[it] ?: emptySet() },
                    allEntitlementsByProductId = { entitlementsMap },
                    webEntitlements = { webEntitlementsValue },
                    showRestoreDialogForWeb = { showRestoreDialogCalled = true },
                    refreshReceipt = { refreshReceiptCalled = true },
                    updateState = { key, update -> stateUpdates.add(key to update) },
                    notifyOfTransactionComplete = { cacheKey, trialEndDate, id, didStartFreeTrial ->
                        transactionCompleteCalls.add(cacheKey to trialEndDate)
                        transactionCompleteTrialFlags.add(didStartFreeTrial)
                        transactionCompleteProductIds.add(id)
                    },
                    currentCustomerInfo = { CustomerInfo.empty() },
                    notifyBackendOfReceipts = { backendNotifications++ },
                    notifyOfTransactionAbandon = {},
                    testMode = null,
                    testModeTransactionHandler = null,
                    setSubscriptionStatus = null,
                    activeDeviceEntitlements = { emptySet() },
                    openRestoreOnWeb = {},
                    notifyPaywall = { _, _ -> },
                    localizedString = { "string:$it" },
                    purchaseOwner = {
                        com.superwall.sdk.billing
                            .PurchaseOwner("test", "session")
                    },
                    awaitPurchaseOwnerChange = { kotlinx.coroutines.awaitCancellation() },
                ),
            )
    }

    @After
    fun teardown() {
        clearMocks(storeManager, factory, storage, answers = false)
    }

    @Test
    fun updatePaymentQueue_removesTransactionsFromStorage() {
        Given("stored purchasing ids contain completed transactions") {
            every { storage.read(PurchasingProductdIds) } returns setOf("txn1", "txn2", "txn3", "txn4")

            When("the queue is updated with the completed ids") {
                transactionManager.updatePaymentQueue(listOf("txn1", "txn2", "txn3"))

                Then("only remaining transactions are persisted") {
                    verify(exactly = 1) {
                        storage.write(PurchasingProductdIds, setOf("txn4"))
                    }
                }
            }
        }
    }

    @Test
    fun updatePaymentQueue_withEmptyRemovalList_persistsExistingState() {
        Given("storage returns the current purchasing ids") {
            val stored = setOf("txn1", "txn2")
            every { storage.read(PurchasingProductdIds) } returns stored

            When("no transactions are removed") {
                transactionManager.updatePaymentQueue(emptyList())

                Then("the original set is written back unchanged") {
                    verify(exactly = 1) {
                        storage.write(PurchasingProductdIds, stored)
                    }
                }
            }
        }
    }

    @Test
    fun updatePaymentQueue_handlesMissingStorageState() {
        Given("storage has no purchasing ids stored") {
            every { storage.read(PurchasingProductdIds) } returns null

            When("the queue is updated") {
                transactionManager.updatePaymentQueue(listOf("txn1"))

                Then("an empty set is persisted") {
                    verify {
                        storage.write(PurchasingProductdIds, emptySet())
                    }
                }
            }
        }
    }

    @Test
    fun handle_purchased_refreshesReceiptAndTracksEvent() =
        runTest {
            Given("a transaction in progress that completes successfully") {
                val productId = "product1"
                val productDetails = mockProductDetails(productId = productId)
                val storeProduct = mockStoreProduct(productId = productId)
                productsByFullId[productId] = storeProduct
                addTransactionInProgress(productId, productDetails)

                val purchase =
                    mockk<Purchase>(relaxed = true) {
                        every { products } returns listOf(productId)
                    }
                val result = InternalPurchaseResult.Purchased(purchase)
                val state =
                    PurchasingObserverState.PurchaseResult(
                        BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build(),
                        listOf(purchase),
                    )

                When("handle is invoked") {
                    transactionManager.handle(result, state)

                    Then("the receipt is refreshed and a transaction event is tracked") {
                        assertTrue(refreshReceiptCalled)
                        assertTrue(trackedEvents.any { it is InternalSuperwallEvent.Transaction })
                        And("the in-progress transaction is cleared") {
                            assertFalse(hasTransactionInProgress(productId))
                        }
                    }
                }
            }
        }

    @Test
    fun handle_cancelled_tracksAbandonEvent() =
        runTest {
            Given("a pending transaction that gets cancelled") {
                val productId = "product2"
                val productDetails = mockProductDetails(productId = productId)
                val rawProduct = mockk<RawStoreProduct>(relaxed = true)
                mockkObject(RawStoreProduct.Companion)
                try {
                    every { RawStoreProduct.from(productDetails) } returns rawProduct
                    val storeProduct = mockStoreProduct(productId = productId, rawProduct = rawProduct)
                    productsByFullId[productId] = storeProduct
                    addTransactionInProgress(productId, productDetails)

                    val result = InternalPurchaseResult.Cancelled
                    val state =
                        PurchasingObserverState.PurchaseResult(
                            BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.USER_CANCELED).build(),
                            emptyList(),
                        )

                    When("handle processes the cancellation") {
                        transactionManager.handle(result, state)

                        Then("an abandon event is recorded and the transaction is cleared") {
                            val abandonEvents =
                                trackedEvents
                                    .filterIsInstance<InternalSuperwallEvent.Transaction>()
                                    .map { it.state }
                            assertTrue(abandonEvents.any { it is InternalSuperwallEvent.Transaction.State.Abandon })
                            assertFalse(hasTransactionInProgress(productId))
                        }
                    }
                } finally {
                    unmockkObject(RawStoreProduct.Companion)
                }
            }
        }

    @Test
    fun handle_failed_tracksFailureEvent() =
        runTest {
            Given("a transaction that fails with an error") {
                val productId = "product3"
                val productDetails = mockProductDetails(productId = productId)
                val rawProduct = mockk<RawStoreProduct>(relaxed = true)
                mockkObject(RawStoreProduct.Companion)
                try {
                    every { RawStoreProduct.from(productDetails) } returns rawProduct
                    val storeProduct = mockStoreProduct(productId = productId, rawProduct = rawProduct)
                    productsByFullId[productId] = storeProduct
                    addTransactionInProgress(productId, productDetails)

                    val error = Throwable("Payment failed")
                    val result = InternalPurchaseResult.Failed(error)
                    val state = PurchasingObserverState.PurchaseError(productDetails, error)

                    When("handle processes the failure") {
                        transactionManager.handle(result, state)

                        Then("a failure event is recorded") {
                            val failEvents =
                                trackedEvents
                                    .filterIsInstance<InternalSuperwallEvent.Transaction>()
                                    .map { it.state }
                            assertTrue(
                                failEvents.any {
                                    it is InternalSuperwallEvent.Transaction.State.Fail &&
                                        it.error is TransactionError.Failure
                                },
                            )
                        }
                    }
                } finally {
                    unmockkObject(RawStoreProduct.Companion)
                }
            }
        }

    @Test
    fun handle_pending_recordsPendingState() =
        runTest {
            Given("a transaction that becomes pending") {
                val productId = "product4"
                val productDetails = mockProductDetails(productId = productId)
                val storeProduct = mockStoreProduct(productId = productId)
                productsByFullId[productId] = storeProduct
                addTransactionInProgress(productId, productDetails)

                val purchase =
                    mockk<Purchase>(relaxed = true) {
                        every { products } returns listOf(productId)
                    }
                val result = InternalPurchaseResult.Pending
                val state =
                    PurchasingObserverState.PurchaseResult(
                        BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build(),
                        listOf(purchase),
                    )

                When("handle processes the pending state") {
                    transactionManager.handle(result, state)

                    Then("a pending failure event is tracked") {
                        val failEvents =
                            trackedEvents
                                .filterIsInstance<InternalSuperwallEvent.Transaction>()
                                .map { it.state }
                        assertTrue(
                            failEvents.any {
                                it is InternalSuperwallEvent.Transaction.State.Fail &&
                                    it.error is TransactionError.Pending
                            },
                        )
                    }
                }
            }
        }

    @Test
    fun handle_restored_tracksRestoreEvent() =
        runTest {
            Given("a transaction that is restored") {
                val productId = "product5"
                val productDetails = mockProductDetails(productId = productId)
                val storeProduct = mockStoreProduct(productId = productId)
                productsByFullId[productId] = storeProduct
                addTransactionInProgress(productId, productDetails)

                val purchase =
                    mockk<Purchase>(relaxed = true) {
                        every { products } returns listOf(productId)
                    }
                val result = InternalPurchaseResult.Restored
                val state =
                    PurchasingObserverState.PurchaseResult(
                        BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build(),
                        listOf(purchase),
                    )

                When("handle processes the restore result") {
                    transactionManager.handle(result, state)

                    Then("a restore event is recorded") {
                        val restoreEvents =
                            trackedEvents
                                .filterIsInstance<InternalSuperwallEvent.Transaction>()
                                .map { it.state }
                        assertTrue(restoreEvents.any { it is InternalSuperwallEvent.Transaction.State.Restore })
                    }
                }
            }
        }

    @Test
    fun handle_withEmptyTransactions_doesNothing() =
        runTest {
            Given("no transactions are tracked") {
                val result = InternalPurchaseResult.Purchased(mockk(relaxed = true))
                val state =
                    PurchasingObserverState.PurchaseResult(
                        BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build(),
                        emptyList(),
                    )

                When("handle is invoked") {
                    transactionManager.handle(result, state)

                    Then("the receipt is not refreshed") {
                        assertFalse(refreshReceiptCalled)
                    }
                }
            }
        }

    // region app2web restore regression (external purchase controller)

    @Test
    fun tryToRestore_restoredWithWebEntitlementsButInactiveStatus_tracksRestoreComplete() =
        runTest {
            Given(
                "a restore that succeeds while the SDK subscription status is inactive but the user holds web-granted entitlements covering the paywall",
            ) {
                // Reproduces the app2web + external purchase controller bug: a successful web
                // redemption triggers a native restore. The redeemed Stripe entitlement lives in
                // the web entitlements (merged CustomerInfo) but was never written into
                // SubscriptionStatus, so the restore used to be reported as a failure and show the
                // "No Subscription Found" dialog.
                coEvery { purchaseController.restorePurchases() } returns RestorationResult.Restored()
                subscriptionStatusValue = SubscriptionStatus.Inactive
                webEntitlementsValue = setOf(Entitlement("standard"))
                entitlementsMap["price_stripe_standard"] = setOf(Entitlement("standard"))
                every { factory.isWebToAppEnabled() } returns true

                val paywallView =
                    mockk<PaywallView>(relaxed = true) {
                        every { state.paywall.productIds } returns listOf("price_stripe_standard")
                    }

                When("a restore is attempted") {
                    transactionManager.tryToRestorePurchases(paywallView)

                    Then("the restore is reported as complete and not as a failure") {
                        val restoreStates =
                            trackedEvents
                                .filterIsInstance<InternalSuperwallEvent.Restore>()
                                .map { it.state }
                        assertTrue(restoreStates.any { it is InternalSuperwallEvent.Restore.State.Complete })
                        assertFalse(restoreStates.any { it is InternalSuperwallEvent.Restore.State.Failure })
                    }
                }
            }
        }

    @Test
    fun tryToRestore_restoredWithNoEntitlementsAnywhere_tracksRestoreFailure() =
        runTest {
            Given("a restore that succeeds but the user has neither active status nor web entitlements") {
                // Control: guards against over-fixing. A genuine "nothing to restore" must still fail.
                // webToApp disabled so the failure path shows the alert instead of askToRestoreFromWeb
                // (which would touch Superwall.instance).
                coEvery { purchaseController.restorePurchases() } returns RestorationResult.Restored()
                subscriptionStatusValue = SubscriptionStatus.Inactive
                webEntitlementsValue = emptySet()
                every { factory.isWebToAppEnabled() } returns false

                val paywallView =
                    mockk<PaywallView>(relaxed = true) {
                        every { state.paywall.productIds } returns emptyList()
                    }

                When("a restore is attempted") {
                    transactionManager.tryToRestorePurchases(paywallView)

                    Then("the restore is reported as a failure") {
                        val restoreStates =
                            trackedEvents
                                .filterIsInstance<InternalSuperwallEvent.Restore>()
                                .map { it.state }
                        assertTrue(restoreStates.any { it is InternalSuperwallEvent.Restore.State.Failure })
                        assertFalse(restoreStates.any { it is InternalSuperwallEvent.Restore.State.Complete })
                    }
                }
            }
        }

    // endregion

    // region non-Play purchase controller regression (Galaxy Store)

    @Test
    fun purchase_internalWithExternalControllerAndNoPlayResult_completesWithoutHanging() =
        runTest {
            Given("a paywall purchase resolved by an external purchase controller while Google Play never emits a result") {
                // Reproduces the Galaxy Store hang: the customer's PurchaseController completes
                // the purchase outside Google Play, so the SDK's billing client never fires
                // onPurchasesUpdated and getLatestTransaction() used to suspend forever.
                val productId = "product1"
                val rawProduct =
                    mockk<RawStoreProduct>(relaxed = true) {
                        every { fullIdentifier } returns productId
                        every { underlyingProductDetails } returns mockProductDetails(productId)
                        every { hasFreeTrial } returns false
                    }
                val product = mockStoreProduct(productId, rawProduct)
                every { storeManager.getProductFromCache(productId) } returns product
                coEvery {
                    storeManager.purchaseController.purchase(any(), any<StoreProduct>(), any(), any(), any())
                } returns PurchaseResult.Purchased()
                every { factory.makeHasExternalPurchaseController() } returns true
                every { factory.makeTransactionVerifier() } returns
                    mockk {
                        coEvery { getLatestTransaction(any()) } coAnswers { awaitCancellation() }
                    }

                When("the purchase is made from a paywall") {
                    val result =
                        transactionManager.purchase(
                            TransactionManager.PurchaseSource.Internal(
                                productId,
                                mockk(relaxed = true),
                            ),
                        )

                    Then("the purchase resolves and the transaction completes without a Play transaction attached") {
                        assertTrue(result is PurchaseResult.Purchased)
                        val completed =
                            trackedEvents
                                .filterIsInstance<InternalSuperwallEvent.Transaction>()
                                .map { it.state }
                                .filterIsInstance<InternalSuperwallEvent.Transaction.State.Complete>()
                        assertTrue(completed.isNotEmpty())
                        assertTrue(completed.all { it.transaction == null })
                    }
                }
            }
        }

    @Test
    fun purchase_internalWithAutomaticController_usesThePurchaseFromTheResult() =
        runTest {
            Given("the automatic purchase controller returns the store purchase with its result") {
                val productId = "product1"
                val rawProduct =
                    mockk<RawStoreProduct>(relaxed = true) {
                        every { fullIdentifier } returns productId
                        every { underlyingProductDetails } returns mockProductDetails(productId)
                        every { hasFreeTrial } returns false
                    }
                val product = mockStoreProduct(productId, rawProduct)
                val playPurchase =
                    mockk<Purchase>(relaxed = true) {
                        every { products } returns listOf(productId)
                        every { purchaseToken } returns "token"
                    }
                // The wrapper recorded the Play purchase behind the neutral one its flow returned.
                val playPurchases = com.superwall.sdk.billing.google.PlayPurchases()
                val storePurchase = playPurchases.record(listOf(playPurchase)).single()
                val wrapper =
                    mockk<com.superwall.sdk.billing.GoogleBillingWrapper>(relaxed = true) {
                        every { this@mockk.playPurchases } returns playPurchases
                    }
                every { storeManager.billing } returns wrapper
                val transaction = mockk<com.superwall.sdk.store.abstractions.transactions.StoreTransaction>(relaxed = true)
                every { storeManager.getProductFromCache(productId) } returns product
                coEvery {
                    storeManager.purchaseController.purchase(any(), any<StoreProduct>(), any(), any(), any())
                } returns PurchaseResult.Purchased(listOf(storePurchase))
                every { factory.makeHasExternalPurchaseController() } returns false
                coEvery { factory.makeStoreTransaction(playPurchase) } returns transaction
                // The side channel never answers; the purchase must not wait on it.
                val verifier =
                    mockk<com.superwall.sdk.billing.GoogleBillingWrapper> {
                        coEvery { getLatestTransaction(any()) } coAnswers { awaitCancellation() }
                    }
                every { factory.makeTransactionVerifier() } returns verifier

                When("the purchase is made from a paywall") {
                    val result =
                        transactionManager.purchase(
                            TransactionManager.PurchaseSource.Internal(productId, mockk(relaxed = true)),
                        )

                    Then("it completes with the transaction built from the returned purchase") {
                        assertTrue(result is PurchaseResult.Purchased)
                        val completed =
                            trackedEvents
                                .filterIsInstance<InternalSuperwallEvent.Transaction>()
                                .map { it.state }
                                .filterIsInstance<InternalSuperwallEvent.Transaction.State.Complete>()
                        assertEquals(1, completed.size)
                        coVerify(exactly = 0) { verifier.getLatestTransaction(any()) }
                        coVerify { factory.makeStoreTransaction(playPurchase) }
                    }
                }
            }
        }

    @Test
    fun purchase_externalController_recordsTheProductBought() =
        runTest {
            Given("an external purchase controller that completes a purchase") {
                val productId = "sub:monthly:sw-auto"
                val rawProduct =
                    mockk<RawStoreProduct>(relaxed = true) {
                        every { fullIdentifier } returns productId
                        every { underlyingProductDetails } returns mockProductDetails(productId)
                        every { hasFreeTrial } returns false
                    }
                val product = mockStoreProduct(productId, rawProduct)
                coEvery {
                    storeManager.purchaseController.purchase(any(), any<StoreProduct>(), any(), any(), any())
                } returns PurchaseResult.Purchased()
                every { factory.makeHasExternalPurchaseController() } returns true
                every { factory.makeHasInternalPurchaseController() } returns false

                When("the purchase returns straight to the caller") {
                    transactionManager.purchase(TransactionManager.PurchaseSource.ExternalPurchase(product))

                    Then("the product bought is recorded") {
                        coVerify(exactly = 1) { storeManager.recordPurchasedProduct(product, any()) }
                    }
                }
            }
        }

    @Test
    fun purchase_cancelled_recordsNothing() =
        runTest {
            Given("a purchase that gets cancelled") {
                val productId = "sub:monthly:sw-auto"
                val rawProduct =
                    mockk<RawStoreProduct>(relaxed = true) {
                        every { fullIdentifier } returns productId
                        every { underlyingProductDetails } returns mockProductDetails(productId)
                        every { hasFreeTrial } returns false
                    }
                val product = mockStoreProduct(productId, rawProduct)
                coEvery {
                    storeManager.purchaseController.purchase(any(), any<StoreProduct>(), any(), any(), any())
                } returns PurchaseResult.Cancelled()

                When("the purchase finishes") {
                    transactionManager.purchase(TransactionManager.PurchaseSource.ExternalPurchase(product))

                    Then("nothing is recorded") {
                        coVerify(exactly = 0) { storeManager.recordPurchasedProduct(any(), any()) }
                    }
                }
            }
        }

    // endregion

    // region product replacement

    private fun purchaseWithReplacement(
        mode: ProductReplacement.Mode?,
        existingPurchases: List<Purchase>,
        newProductId: String = "annual",
    ): ProductReplacement? {
        val rawProduct =
            mockk<RawStoreProduct>(relaxed = true) {
                every { fullIdentifier } returns newProductId
                every { underlyingProductDetails } returns mockProductDetails(newProductId)
            }
        every { storeManager.getProductFromCache(newProductId) } returns mockStoreProduct(newProductId, rawProduct)
        coEvery { storeManager.billing.querySubscriptionPurchases() } returns Result.success(existingPurchases)
        val replacement = slot<ProductReplacement?>()
        coEvery {
            storeManager.purchaseController.purchase(any(), any<StoreProduct>(), any(), any(), captureNullable(replacement))
        } returns PurchaseResult.Cancelled()

        runTest {
            transactionManager.purchase(
                TransactionManager.PurchaseSource.Internal(newProductId, mockk(relaxed = true), mode),
            )
        }
        return replacement.captured
    }

    private fun mockSubscriptionPurchase(
        productId: String,
        token: String,
        purchaseTime: Long,
        state: Int = Purchase.PurchaseState.PURCHASED,
    ): Purchase =
        mockk {
            every { products } returns listOf(productId)
            every { purchaseToken } returns token
            every { this@mockk.purchaseTime } returns purchaseTime
            every { purchaseState } returns state
            every { orderId } returns "order-$token"
            every { isAutoRenewing } returns true
            every { isAcknowledged } returns true
            every { accountIdentifiers } returns null
        }

    @Test
    fun purchase_withReplacement_replacesLatestSubscriptionSharingAnEntitlement() {
        Given("a user with two active subscriptions that share the new product's entitlement and one that doesn't") {
            entitlementsMap["annual"] = setOf(Entitlement("pro"))
            entitlementsMap["monthly"] = setOf(Entitlement("pro"))
            entitlementsMap["weekly"] = setOf(Entitlement("pro"))
            entitlementsMap["other"] = setOf(Entitlement("other"))
            val purchases =
                listOf(
                    mockSubscriptionPurchase("weekly", "weekly_token", purchaseTime = 1),
                    mockSubscriptionPurchase("monthly", "monthly_token", purchaseTime = 2),
                    mockSubscriptionPurchase("other", "other_token", purchaseTime = 3),
                )

            When("the paywall purchases the annual product with a replacement") {
                val replacement = purchaseWithReplacement(ProductReplacement.Mode.CHARGE_PRORATED, purchases)

                Then("the most recent subscription sharing the entitlement is replaced") {
                    assertEquals(
                        ProductReplacement(ProductReplacement.Mode.CHARGE_PRORATED, "monthly", "monthly_token"),
                        replacement,
                    )
                }
            }
        }
    }

    @Test
    fun purchase_withReplacement_withoutSharedEntitlement_purchasesNormally() {
        Given("a user whose only subscription grants a different entitlement") {
            entitlementsMap["annual"] = setOf(Entitlement("pro"))
            entitlementsMap["other"] = setOf(Entitlement("other"))
            val purchases = listOf(mockSubscriptionPurchase("other", "other_token", purchaseTime = 1))

            When("the paywall purchases the annual product with a replacement") {
                val replacement = purchaseWithReplacement(ProductReplacement.Mode.DEFAULT, purchases)

                Then("no replacement is passed to the purchase controller") {
                    assertNull(replacement)
                }
            }
        }
    }

    @Test
    fun purchase_withReplacement_ignoresPendingSubscriptions() {
        Given("a user whose subscription sharing the entitlement is still pending") {
            entitlementsMap["annual"] = setOf(Entitlement("pro"))
            entitlementsMap["monthly"] = setOf(Entitlement("pro"))
            val purchases =
                listOf(
                    mockSubscriptionPurchase("monthly", "monthly_token", 1, Purchase.PurchaseState.PENDING),
                )

            When("the paywall purchases the annual product with a replacement") {
                val replacement = purchaseWithReplacement(ProductReplacement.Mode.DEFAULT, purchases)

                Then("no replacement is passed to the purchase controller") {
                    assertNull(replacement)
                }
            }
        }
    }

    @Test
    fun purchase_withReplacement_whenSubscriptionQueryFails_doesNotPurchase() {
        Given("a user whose subscriptions Play can't report") {
            entitlementsMap["annual"] = setOf(Entitlement("pro"))
            val rawProduct =
                mockk<RawStoreProduct>(relaxed = true) {
                    every { fullIdentifier } returns "annual"
                    every { underlyingProductDetails } returns mockProductDetails("annual")
                }
            every { storeManager.getProductFromCache("annual") } returns mockStoreProduct("annual", rawProduct)
            coEvery { storeManager.billing.querySubscriptionPurchases() } returns
                Result.failure(BillingError.UnknownError)

            When("the paywall purchases the annual product with a replacement") {
                var result: PurchaseResult? = null
                runTest {
                    result =
                        transactionManager.purchase(
                            TransactionManager.PurchaseSource.Internal(
                                "annual",
                                mockk(relaxed = true),
                                ProductReplacement.Mode.DEFAULT,
                            ),
                        )
                }

                Then("the purchase fails instead of buying a second subscription") {
                    assertTrue(result is PurchaseResult.Failed)
                    val controller = storeManager.purchaseController
                    coVerify(exactly = 0) {
                        controller.purchase(any(), any<StoreProduct>(), any(), any(), any())
                    }
                }
            }
        }
    }

    @Test
    fun purchase_withReplacement_ofOneTimeProduct_purchasesNormally() {
        Given("a one-time product that grants the entitlement of the user's subscription") {
            entitlementsMap["lifetime"] = setOf(Entitlement("pro"))
            entitlementsMap["monthly"] = setOf(Entitlement("pro"))
            val rawProduct =
                mockk<RawStoreProduct>(relaxed = true) {
                    every { fullIdentifier } returns "lifetime"
                    every { underlyingProductDetails } returns mockProductDetails("lifetime")
                }
            val product = mockStoreProduct("lifetime", rawProduct)
            every { product.subscriptionPeriod } returns null
            every { storeManager.getProductFromCache("lifetime") } returns product
            val replacement = slot<ProductReplacement?>()
            coEvery {
                storeManager.purchaseController.purchase(any(), any<StoreProduct>(), any(), any(), captureNullable(replacement))
            } returns PurchaseResult.Cancelled()

            When("the paywall purchases it with a replacement") {
                runTest {
                    transactionManager.purchase(
                        TransactionManager.PurchaseSource.Internal(
                            "lifetime",
                            mockk(relaxed = true),
                            ProductReplacement.Mode.DEFAULT,
                        ),
                    )
                }

                Then("it is a normal purchase and Play isn't asked for subscriptions") {
                    assertNull(replacement.captured)
                    val billing = storeManager.billing
                    coVerify(exactly = 0) { billing.querySubscriptionPurchases() }
                }
            }
        }
    }

    @Test
    fun purchase_withoutReplacementMode_doesNotQuerySubscriptions() {
        Given("a user with a subscription sharing the new product's entitlement") {
            entitlementsMap["annual"] = setOf(Entitlement("pro"))
            entitlementsMap["monthly"] = setOf(Entitlement("pro"))
            val purchases = listOf(mockSubscriptionPurchase("monthly", "monthly_token", purchaseTime = 1))

            When("the paywall purchases the annual product without a replacement") {
                val replacement = purchaseWithReplacement(mode = null, existingPurchases = purchases)

                Then("it is a normal purchase") {
                    assertNull(replacement)
                    val billing = storeManager.billing
                    coVerify(exactly = 0) { billing.querySubscriptionPurchases() }
                }
            }
        }
    }

    // endregion

    // region trial reminder regression (2.7.13: reminder scheduled without a trial)

    @Test
    fun purchase_internalSubscriptionWithoutTrial_doesNotReportTrialStarted() =
        runTest {
            Given("a paywall purchase of a subscription whose selected offer has no free trial") {
                // A user who already consumed their trial is charged immediately. The paywall may
                // still have Trial Reminders configured, so the completion callback must say no
                // trial started, otherwise a "your free trial ends" reminder gets scheduled.
                val productId = "product_no_trial"
                val rawProduct =
                    mockk<RawStoreProduct>(relaxed = true) {
                        every { fullIdentifier } returns productId
                        every { underlyingProductDetails } returns mockProductDetails(productId)
                        every { hasFreeTrial } returns false
                        every { selectedOffer } returns null
                    }
                val product =
                    mockk<StoreProduct>(relaxed = true) {
                        every { fullIdentifier } returns productId
                        every { hasFreeTrial } returns false
                        every { rawStoreProduct } returns rawProduct
                        every { subscriptionPeriod } returns mockk(relaxed = true)
                        // Stale metadata can still carry a trial end date; it must not be used.
                        every { trialPeriodEndDate } returns Date(1_700_000_000_000L)
                    }
                every { storeManager.getProductFromCache(productId) } returns product
                coEvery {
                    storeManager.purchaseController.purchase(any(), any<StoreProduct>(), any(), any(), any())
                } returns PurchaseResult.Purchased()

                When("the purchase completes") {
                    val result =
                        transactionManager.purchase(
                            TransactionManager.PurchaseSource.Internal(
                                productId,
                                mockk(relaxed = true),
                            ),
                        )

                    Then("the transaction completes without a trial having started") {
                        assertTrue(result is PurchaseResult.Purchased)
                        assertEquals(listOf(false), transactionCompleteTrialFlags)
                        assertEquals(1, transactionCompleteCalls.size)
                        assertNull(transactionCompleteCalls.single().second)
                        And("a subscription start rather than a free trial start is tracked") {
                            assertTrue(trackedEvents.any { it is InternalSuperwallEvent.SubscriptionStart })
                            assertFalse(trackedEvents.any { it is InternalSuperwallEvent.FreeTrialStart })
                        }
                    }
                }
            }
        }

    @Test
    fun purchase_internalSubscriptionWithTrial_reportsTrialStartedAndEndDate() =
        runTest {
            Given("a paywall purchase of a subscription whose selected offer includes a free trial") {
                val productId = "product_with_trial"
                val trialEnd = Date(1_800_000_000_000L)
                val rawProduct =
                    mockk<RawStoreProduct>(relaxed = true) {
                        every { fullIdentifier } returns productId
                        every { underlyingProductDetails } returns mockProductDetails(productId)
                        every { hasFreeTrial } returns true
                        every { selectedOffer } returns
                            RawStoreProduct.SelectedOfferDetails.Subscription(mockk(relaxed = true))
                    }
                val product =
                    mockk<StoreProduct>(relaxed = true) {
                        every { fullIdentifier } returns productId
                        every { hasFreeTrial } returns true
                        every { rawStoreProduct } returns rawProduct
                        every { subscriptionPeriod } returns mockk(relaxed = true)
                        every { trialPeriodEndDate } returns trialEnd
                    }
                every { storeManager.getProductFromCache(productId) } returns product
                coEvery {
                    storeManager.purchaseController.purchase(any(), any<StoreProduct>(), any(), any(), any())
                } returns PurchaseResult.Purchased()

                When("the purchase completes") {
                    val result =
                        transactionManager.purchase(
                            TransactionManager.PurchaseSource.Internal(
                                productId,
                                mockk(relaxed = true),
                            ),
                        )

                    Then("the completion callback reports the trial and its end date") {
                        assertTrue(result is PurchaseResult.Purchased)
                        assertEquals(listOf(true), transactionCompleteTrialFlags)
                        assertEquals(trialEnd.time, transactionCompleteCalls.single().second)
                        And("a free trial start is tracked") {
                            assertTrue(trackedEvents.any { it is InternalSuperwallEvent.FreeTrialStart })
                            assertFalse(trackedEvents.any { it is InternalSuperwallEvent.SubscriptionStart })
                        }
                    }
                }
            }
        }

    // endregion

    // region one-time product post-purchase actions

    @Test
    fun purchase_internalOneTimeProduct_notifiesPaywallOfTransactionComplete() =
        runTest {
            Given("a paywall purchase of a one-time product with post-purchase actions") {
                // The paywall sends should_dismiss = false and waits for transaction_complete to
                // run its onPurchase actions, so the paywall must be notified for one-time
                // products too, not only for subscriptions.
                val productId = "lifetime_product"
                val rawProduct =
                    mockk<RawStoreProduct>(relaxed = true) {
                        every { fullIdentifier } returns productId
                        every { underlyingProductDetails } returns mockProductDetails(productId)
                        every { hasFreeTrial } returns false
                        every { selectedOffer } returns null
                    }
                val product =
                    mockk<StoreProduct>(relaxed = true) {
                        every { fullIdentifier } returns productId
                        every { hasFreeTrial } returns false
                        every { rawStoreProduct } returns rawProduct
                        every { subscriptionPeriod } returns null
                        every { trialPeriodEndDate } returns null
                    }
                every { storeManager.getProductFromCache(productId) } returns product
                coEvery {
                    storeManager.purchaseController.purchase(any(), any<StoreProduct>(), any(), any(), any())
                } returns PurchaseResult.Purchased()

                When("the purchase completes without dismissing the paywall") {
                    val result =
                        transactionManager.purchase(
                            TransactionManager.PurchaseSource.Internal(
                                productId,
                                mockk(relaxed = true),
                            ),
                            shouldDismiss = false,
                        )

                    Then("the paywall is notified that the transaction completed") {
                        assertTrue(result is PurchaseResult.Purchased)
                        assertEquals(listOf(productId), transactionCompleteProductIds)
                        assertNull(transactionCompleteCalls.single().second)
                        assertEquals(listOf(false), transactionCompleteTrialFlags)
                        And("a non-recurring purchase is tracked and the paywall is not dismissed") {
                            assertTrue(trackedEvents.any { it is InternalSuperwallEvent.NonRecurringProductPurchase })
                            assertFalse(trackedEvents.any { it is InternalSuperwallEvent.SubscriptionStart })
                            assertFalse(trackedEvents.any { it is InternalSuperwallEvent.FreeTrialStart })
                            assertTrue(dismissCalls.isEmpty())
                        }
                    }
                }
            }
        }

    // region custom store products

    private fun mockCustomProduct(productId: String): StoreProduct =
        mockk(relaxed = true) {
            every { fullIdentifier } returns productId
            every { productIdentifier } returns productId
            every { isCustomProduct } returns true
            every { rawStoreProduct } returns null
            every { subscriptionPeriod } returns null
        }

    private fun customPurchaseReturns(result: PurchaseResult) {
        every { factory.makeHasExternalPurchaseController() } returns true
        coEvery {
            storeManager.purchaseController.purchase(any(), any<StoreProduct>(), any(), any(), any())
        } returns result
    }

    @Test
    fun purchase_customProductFromPaywall_asksTheBackendForEntitlements() =
        runTest {
            Given("a custom product the purchase controller sells through the developer's checkout") {
                val productId = "custom|prod_1"
                every { storeManager.getProductFromCache(productId) } returns mockCustomProduct(productId)
                customPurchaseReturns(PurchaseResult.Purchased())

                When("it is bought from a paywall") {
                    val result =
                        transactionManager.purchase(
                            TransactionManager.PurchaseSource.Internal(productId, mockk(relaxed = true)),
                        )

                    Then("the SDK fetches the entitlements the developer's server reported, once") {
                        assertTrue(result is PurchaseResult.Purchased)
                        assertEquals(1, backendNotifications)
                    }
                    And("it reports the purchase as a CUSTOM transaction") {
                        val complete =
                            trackedEvents
                                .filterIsInstance<InternalSuperwallEvent.Transaction>()
                                .single { it.state is InternalSuperwallEvent.Transaction.State.Complete }
                        assertEquals("CUSTOM", complete.store)
                    }
                }
            }
        }

    @Test
    fun purchase_customProductOutsideAPaywall_asksTheBackendForEntitlements() =
        runTest {
            Given("an app that buys a custom product with Superwall.purchase") {
                val product = mockCustomProduct("custom|prod_1")
                customPurchaseReturns(PurchaseResult.Purchased())
                every { factory.makeHasInternalPurchaseController() } returns false

                When("the purchase controller completes it") {
                    transactionManager.purchase(TransactionManager.PurchaseSource.ExternalPurchase(product))

                    Then("the SDK fetches the entitlements once") {
                        assertEquals(1, backendNotifications)
                    }
                }
            }
        }

    @Test
    fun purchase_customProductCancelled_doesNotAskTheBackend() =
        runTest {
            Given("a custom product purchase the user cancels") {
                val productId = "custom|prod_1"
                every { storeManager.getProductFromCache(productId) } returns mockCustomProduct(productId)
                customPurchaseReturns(PurchaseResult.Cancelled())

                When("it is bought from a paywall") {
                    transactionManager.purchase(
                        TransactionManager.PurchaseSource.Internal(productId, mockk(relaxed = true)),
                    )

                    Then("no entitlements are fetched") {
                        assertEquals(0, backendNotifications)
                    }
                }
            }
        }

    // endregion

    // endregion

    private fun mockStoreProduct(
        productId: String,
        rawProduct: RawStoreProduct? = null,
    ): StoreProduct {
        val underlyingRaw =
            rawProduct
                ?: mockk(relaxed = true) {
                    every { fullIdentifier } returns productId
                    every { productIdentifier } returns productId
                }
        return mockk(relaxed = true) {
            every { fullIdentifier } returns productId
            every { productIdentifier } returns productId
            every { hasFreeTrial } returns false
            every { rawStoreProduct } returns underlyingRaw
        }
    }

    private fun addTransactionInProgress(
        productId: String,
        productDetails: ProductDetails,
    ) = transactionManager.observerModeTracker.begin(ObservedPurchase(productId, productDetails))

    private fun hasTransactionInProgress(productId: String): Boolean =
        transactionManager.observerModeTracker.state.value.observed
            .any { it.productId == productId }
}
