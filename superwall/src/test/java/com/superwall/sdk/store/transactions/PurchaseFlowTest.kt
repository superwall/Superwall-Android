package com.superwall.sdk.store.transactions

import android.app.Activity
import com.superwall.sdk.And
import com.superwall.sdk.Given
import com.superwall.sdk.R
import com.superwall.sdk.Then
import com.superwall.sdk.When
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent
import com.superwall.sdk.delegate.PurchaseResult
import com.superwall.sdk.misc.AlertControllerFactory
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.misc.primitives.TypedAction
import com.superwall.sdk.paywall.view.PaywallViewState
import com.superwall.sdk.paywall.view.webview.messaging.PaywallMessage
import com.superwall.sdk.storage.PurchasingProductdIds
import com.superwall.sdk.storage.Storage
import com.superwall.sdk.store.StoreManager
import com.superwall.sdk.store.abstractions.product.RawStoreProduct
import com.superwall.sdk.store.abstractions.product.StoreProduct
import com.superwall.sdk.store.transactions.InFlightPurchase.Phase
import com.superwall.sdk.store.transactions.TransactionManager.PurchaseSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PurchaseFlowTest {
    private val storage = mockk<Storage>(relaxed = true)
    private val tracked = mutableListOf<TrackableSuperwallEvent>()
    private val observed = mutableListOf<ObservedPurchase>()
    private val paywallMessages = mutableListOf<PaywallMessage>()
    private val alerts = mutableListOf<AlertControllerFactory.AlertProps>()
    private val factory = mockk<TransactionManager.Factory>(relaxed = true)
    private val owner =
        MutableStateFlow(
            com.superwall.sdk.billing
                .PurchaseOwner("test", "session"),
        )
    private val gate = CompletableDeferred<PurchaseResult>()
    private val product = product("com.app.monthly")

    private val storeManager =
        mockk<StoreManager>(relaxed = true) {
            every { billing } returns mockk(relaxed = true) { every { purchaseResults } returns MutableStateFlow(null) }
            every { getProductFromCache("com.app.monthly") } returns product
            every { getProductFromCache("missing") } returns null
            coEvery { purchaseController.purchase(any(), any<StoreProduct>(), any(), any(), any()) } coAnswers { gate.await() }
        }

    private val flow =
        PurchaseFlow(
            dependencies =
                TransactionDependencies(
                    storeManager = storeManager,
                    purchaseController = mockk(relaxed = true),
                    eventsQueue = mockk(relaxed = true),
                    storage = storage,
                    activityProvider = mockk { every { getCurrentActivity() } returns mockk<Activity>() },
                    factory = factory,
                    ioScope = IOScope(Dispatchers.Unconfined),
                    track = { tracked += it },
                    dismiss = { _, _ -> },
                    showAlert = { alerts += it },
                    subscriptionStatus = { mockk() },
                    entitlementsById = { emptySet() },
                    allEntitlementsByProductId = { emptyMap() },
                    webEntitlements = { emptySet() },
                    currentCustomerInfo = { mockk() },
                    showRestoreDialogForWeb = {},
                    notifyBackendOfReceipts = {},
                    refreshReceipt = {},
                    updateState = { _, _ -> },
                    notifyOfTransactionComplete = { _, _, _, _ -> },
                    notifyOfTransactionAbandon = {},
                    testMode = null,
                    testModeTransactionHandler = null,
                    setSubscriptionStatus = null,
                    activeDeviceEntitlements = { emptySet() },
                    openRestoreOnWeb = {},
                    notifyPaywall = { _, message -> paywallMessages += message },
                    localizedString = { "string:$it" },
                    purchaseOwner = { owner.value },
                    awaitPurchaseOwnerChange = { current -> owner.first { it != current } },
                ),
            onObservedPurchase = { observed += it },
        )

    private fun product(id: String) =
        mockk<StoreProduct>(relaxed = true) {
            every { fullIdentifier } returns id
            every { isCustomProduct } returns false
            every { hasFreeTrial } returns false
            every { rawStoreProduct } returns
                mockk<RawStoreProduct>(relaxed = true) {
                    every { selectedOffer } returns null
                    every { offerId } returns null
                    every { basePlanId } returns null
                }
        }

    private fun paywall(productId: String = "com.app.monthly") =
        PurchaseSource.Internal(productId, mockk<PaywallViewState>(relaxed = true))

    private fun PurchaseFlow.phase() =
        (
            state.value.inFlight.values
                .single() as InFlightPurchase.Purchasing
        ).phase

    @Test
    fun `a delayed sheet callback cannot release a newer purchase of the same product`() =
        runTest {
            val first = async(Dispatchers.Unconfined) { flow.purchase(paywall(), true) }
            val oldId =
                flow.state.value.inFlight.keys
                    .single()
            assertEquals(Phase.SheetOpen, flow.phase())
            first.cancelAndJoin()
            assertEquals(Phase.WaitingForSheet, flow.phase())
            flow.immediate(TransactionState.Actions.Finish(oldId))
            assertEquals(Phase.WaitingForSheet, flow.phase())
            gate.complete(PurchaseResult.Cancelled())
            assertTrue(
                flow.state.value.inFlight
                    .isEmpty(),
            )

            val next = CompletableDeferred<PurchaseResult>()
            coEvery { storeManager.purchaseController.purchase(any(), any<StoreProduct>(), any(), any(), any()) } coAnswers { next.await() }
            val second = async(Dispatchers.Unconfined) { flow.purchase(paywall(), true) }
            flow.immediate(TransactionState.Actions.SheetClosed(oldId))
            flow.immediate(TransactionState.Actions.Finish(oldId))
            assertEquals(Phase.SheetOpen, flow.phase())
            next.complete(PurchaseResult.Cancelled())
            assertEquals(PurchaseResult.Cancelled(), second.await())
            assertTrue(
                flow.state.value.inFlight
                    .isEmpty(),
            )
        }

    @Test
    fun `a switch after the sheet closes but before completion abandons the purchase once`() =
        runTest {
            coEvery { factory.makeTransactionVerifier().getLatestTransaction(any()) } coAnswers { kotlinx.coroutines.awaitCancellation() }
            val caller = async(Dispatchers.Unconfined) { flow.purchase(paywall(), true) }
            gate.complete(PurchaseResult.Purchased())
            assertEquals(Phase.Settling, flow.phase())
            owner.value = owner.value.copy(accountId = "other")
            assertEquals(PurchaseResult.Cancelled(), caller.await())
            val states = tracked.filterIsInstance<InternalSuperwallEvent.Transaction>().map { it.state }
            assertEquals(1, states.count { it is InternalSuperwallEvent.Transaction.State.Abandon })
            assertTrue(states.none { it is InternalSuperwallEvent.Transaction.State.Complete })
            assertTrue(
                flow.state.value.inFlight
                    .isEmpty(),
            )
        }

    @Test
    fun `a switch during completion resets the paywall without abandoning or dismissing it`() =
        runTest {
            coEvery { factory.makeTransactionVerifier().getLatestTransaction(any()) } returns null
            var resets = 0
            val completing =
                PurchaseFlow(
                    flow.dependencies.copy(
                        track = {
                            tracked += it
                            if (it is InternalSuperwallEvent.Transaction && it.state is InternalSuperwallEvent.Transaction.State.Complete) {
                                kotlinx.coroutines.awaitCancellation()
                            }
                        },
                        dismiss = { _, _ -> error("stale dismissal") },
                        notifyOfTransactionAbandon = { error("abandon after completion") },
                        updateState = { _, _ -> resets++ },
                    ),
                    onObservedPurchase = {},
                )
            val caller = async(Dispatchers.Unconfined) { completing.purchase(paywall(), true) }
            gate.complete(PurchaseResult.Purchased())
            assertEquals(Phase.Completing, completing.phase())
            owner.value = owner.value.copy(accountId = "other")
            assertEquals(PurchaseResult.Cancelled(), caller.await())
            val states = tracked.filterIsInstance<InternalSuperwallEvent.Transaction>().map { it.state }
            assertEquals(1, states.count { it is InternalSuperwallEvent.Transaction.State.Complete })
            assertTrue(states.none { it is InternalSuperwallEvent.Transaction.State.Abandon })
            assertEquals(1, resets)
            assertTrue(
                completing.state.value.inFlight
                    .isEmpty(),
            )
        }

    @Test
    fun `a switch cancels the caller but reserves the sheet until its reply`() =
        runTest {
            val caller = async(Dispatchers.Unconfined) { flow.purchase(paywall(), true) }
            assertEquals(1, owner.subscriptionCount.value)
            owner.value =
                com.superwall.sdk.billing
                    .PurchaseOwner("test", "different-alias")
            assertTrue(caller.isCompleted)
            assertEquals(PurchaseResult.Cancelled(), caller.await())
            assertEquals(0, owner.subscriptionCount.value)
            assertTrue(flow.state.value.isPurchasing)
            assertTrue(flow.purchase(paywall(), true) is PurchaseResult.Failed)
            gate.complete(PurchaseResult.Cancelled())
            assertTrue(
                flow.state.value.inFlight
                    .isEmpty(),
            )
            assertEquals(PurchaseResult.Cancelled(), flow.purchase(paywall(), true))
            assertEquals(0, owner.subscriptionCount.value)
        }

    @Test
    fun `cancelling the caller cannot give a second sheet the old callback`() =
        runTest {
            val caller = launch(Dispatchers.Unconfined) { flow.purchase(paywall(), true) }
            caller.cancelAndJoin()
            assertEquals(0, owner.subscriptionCount.value)
            assertTrue(flow.purchase(paywall(), true) is PurchaseResult.Failed)
            gate.complete(PurchaseResult.Cancelled())
            assertTrue(
                flow.state.value.inFlight
                    .isEmpty(),
            )
        }

    @Test
    fun `a switch during admission does not launch a purchase for the new user`() =
        runTest {
            val queue = CompletableDeferred<Unit>()
            flow.effect(
                object : TypedAction<TransactionContext> {
                    override val execute: suspend TransactionContext.() -> Unit = { queue.await() }
                },
            )
            val caller = async(Dispatchers.Unconfined) { flow.purchase(paywall(), true) { error("stale admission") } }
            owner.value =
                com.superwall.sdk.billing
                    .PurchaseOwner("other", "other")
            queue.complete(Unit)
            assertEquals(PurchaseResult.Cancelled(), caller.await())
            assertTrue(
                flow.state.value.inFlight
                    .isEmpty(),
            )
        }

    @Test
    fun `external controller keeps its UI and its callback`() =
        runTest {
            every { factory.makeHasExternalPurchaseController() } returns true
            val caller = async(Dispatchers.Unconfined) { flow.purchase(paywall(), true) }
            assertEquals(0, owner.subscriptionCount.value)
            owner.value =
                com.superwall.sdk.billing
                    .PurchaseOwner("other", "other")
            assertTrue(!caller.isCompleted)
            gate.complete(PurchaseResult.Cancelled())
            assertEquals(PurchaseResult.Cancelled(), caller.await())
        }

    @Test
    fun `a second paywall purchase is turned away while the first runs`() =
        runTest {
            Given("a paywall purchase waiting on the store") {
                var admissions = 0
                val first = async(Dispatchers.Unconfined) { flow.purchase(paywall(), true) { admissions++ } }

                When("the paywall asks to purchase again") {
                    val second = flow.purchase(paywall(), true) { admissions++ }

                    Then("the second is refused without reaching the store or the paywall's loading state") {
                        assertEquals(PurchaseResult.Failed(PurchaseFlow.ALREADY_PURCHASING), second)
                        assertEquals(1, admissions)
                        coVerify(exactly = 1) { storeManager.purchaseController.purchase(any(), any<StoreProduct>(), any(), any(), any()) }
                        assertTrue(flow.state.value.isPurchasingFromPaywall)
                    }

                    And("the first purchase ends") {
                        gate.complete(PurchaseResult.Cancelled())
                        first.await()

                        Then("nothing is in flight and the next paywall purchase is admitted") {
                            assertTrue(flow.state.value.inFlight.isEmpty())
                            flow.purchase(paywall(), true) { admissions++ }
                            assertEquals(2, admissions)
                        }
                    }
                }
            }
        }

    @Test
    fun `a caller cancelled while its admission is queued does not block later purchases`() =
        runTest {
            Given("the purchase queue is busy, so a paywall purchase's admission waits in it") {
                val queueBusy = CompletableDeferred<Unit>()
                flow.effect(
                    object : TypedAction<TransactionContext> {
                        override val execute: suspend TransactionContext.() -> Unit = { queueBusy.await() }
                    },
                )
                val caller = launch(Dispatchers.Unconfined) { flow.purchase(paywall(), true) }

                When("the caller is cancelled before its admission runs, then the queue frees up") {
                    caller.cancelAndJoin()
                    queueBusy.complete(Unit)

                    Then("the attempt the admission reserved is released") {
                        assertTrue(flow.state.value.inFlight.isEmpty())
                    }

                    And("the next paywall purchase is admitted and reaches the store") {
                        var admissions = 0
                        val next = async(Dispatchers.Unconfined) { flow.purchase(paywall(), true) { admissions++ } }
                        assertEquals(1, admissions)
                        gate.complete(PurchaseResult.Cancelled())
                        assertEquals(PurchaseResult.Cancelled(), next.await())
                    }
                }
            }
        }

    @Test
    fun `a public purchase is busy while a paywall purchase is running`() =
        runTest {
            Given("a paywall purchase waiting on the store") {
                val first = async(Dispatchers.Unconfined) { flow.purchase(paywall(), true) }

                When("the app purchases through the SDK at the same time") {
                    val second = async(Dispatchers.Unconfined) { flow.purchase(PurchaseSource.ExternalPurchase(product), true) }

                    Then("the public caller gets busy and only the paywall reaches the store") {
                        assertTrue(second.isCompleted)
                        assertEquals(PurchaseResult.Failed(PurchaseFlow.ALREADY_PURCHASING), second.await())
                        coVerify(exactly = 1) { storeManager.purchaseController.purchase(any(), any<StoreProduct>(), any(), any(), any()) }
                        assertEquals(1, flow.state.value.inFlight.size)
                    }
                    gate.complete(PurchaseResult.Cancelled())
                    assertEquals(PurchaseResult.Cancelled(), first.await())
                }
            }
        }

    @Test
    fun `a purchase that throws is still released`() =
        runTest {
            Given("a store that throws") {
                coEvery {
                    storeManager.purchaseController.purchase(any(), any<StoreProduct>(), any(), any(), any())
                } throws IllegalStateException("boom")

                When("a paywall purchase runs") {
                    val error = runCatching { flow.purchase(paywall(), true) }.exceptionOrNull()

                    Then("the error reaches the caller and nothing stays in flight") {
                        assertEquals("boom", error?.message)
                        assertTrue(flow.state.value.inFlight.isEmpty())
                    }
                }
            }
        }

    @Test
    fun `a paywall product that never loaded fails without reserving a purchase`() =
        runTest {
            Given("a paywall whose product is not cached") {
                var admitted = false

                When("it asks to purchase") {
                    val result = flow.purchase(paywall("missing"), true) { admitted = true }

                    Then("it fails as before, after showing the loading state, and nothing is in flight") {
                        assertEquals(PurchaseResult.Failed("Product not found"), result)
                        assertTrue(admitted)
                        assertTrue(flow.state.value.inFlight.isEmpty())
                    }
                }
            }
        }

    @Test
    fun `a pending purchase stays as pending and tracks the pending event`() =
        runTest {
            Given("a store that holds the purchase for approval") {
                gate.complete(PurchaseResult.Pending())

                When("a paywall purchase runs") {
                    val result = flow.purchase(paywall(), true)

                    Then("it returns pending, keeps the attempt as pending and tracks it") {
                        assertEquals(PurchaseResult.Pending(), result)
                        val entry = flow.state.value.inFlight.values.single()
                        assertTrue(entry is InFlightPurchase.Pending)
                        assertTrue(tracked.any { it is InternalSuperwallEvent.Transaction && it.state is InternalSuperwallEvent.Transaction.State.Fail })
                    }
                }
            }
        }

    @Test
    fun `a pending paywall purchase tells the paywall and shows the localized pending alert`() =
        runTest {
            gate.complete(PurchaseResult.Pending())

            flow.purchase(paywall(), true)

            assertEquals(listOf(PaywallMessage.TransactionStart, PaywallMessage.TransactionFail), paywallMessages)
            assertEquals("string:${R.string.superwall_purchase_pending_title}", alerts.single().title)
            assertEquals("string:${R.string.superwall_purchase_pending_message}", alerts.single().message)
        }

    @Test
    fun `a pending purchase the app started shows the pending alert too`() =
        runTest {
            gate.complete(PurchaseResult.Pending())

            flow.purchase(PurchaseSource.ExternalPurchase(product), true)

            assertTrue(paywallMessages.isEmpty())
            assertEquals("string:${R.string.superwall_purchase_pending_title}", alerts.single().title)
        }

    @Test
    fun `a failed paywall purchase tells the paywall and alerts with a localized title`() =
        runTest {
            every { factory.makeSuperwallOptions().paywalls.shouldShowPurchaseFailureAlert } returns true
            gate.complete(PurchaseResult.Failed("Card declined"))

            flow.purchase(paywall(), true)

            assertEquals(listOf(PaywallMessage.TransactionStart, PaywallMessage.TransactionFail), paywallMessages)
            assertEquals("string:${R.string.superwall_purchase_error_title}", alerts.single().title)
            assertEquals("Card declined", alerts.single().message)
        }

    @Test
    fun `an observed purchase start is handed to the observer-mode tracker`() =
        runTest {
            Given("a purchase the app started itself in observer mode") {
                When("its start is prepared") {
                    flow.prepareToPurchase(product, PurchaseSource.ObserverMode(product))

                    Then("the tracker learns about it") {
                        assertEquals(listOf("com.app.monthly"), observed.map { it.productId })
                    }
                }
            }
        }

    @Test
    fun `clearing purchasing ids persists what remains`() =
        runTest {
            Given("stored purchasing ids") {
                every { storage.read(PurchasingProductdIds) } returns setOf("a", "b", "c")

                When("two finished purchases are cleared") {
                    flow.clearPurchasingIds(listOf("a", "c"))

                    Then("the rest is persisted and kept in state") {
                        verify { storage.write(PurchasingProductdIds, setOf("b")) }
                        assertEquals(setOf("b"), flow.state.value.purchasingProductIds)
                    }
                }
            }
        }
}
