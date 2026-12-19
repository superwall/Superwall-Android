package com.superwall.sdk.store.transactions

import com.superwall.sdk.Given
import com.superwall.sdk.R
import com.superwall.sdk.Then
import com.superwall.sdk.When
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent
import com.superwall.sdk.delegate.RestorationResult
import com.superwall.sdk.delegate.subscription_controller.PurchaseController
import com.superwall.sdk.misc.AlertControllerFactory.AlertProps
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.models.entitlements.Entitlement
import com.superwall.sdk.models.entitlements.SubscriptionStatus
import com.superwall.sdk.paywall.presentation.PaywallInfo
import com.superwall.sdk.paywall.presentation.internal.state.PaywallResult
import com.superwall.sdk.paywall.view.PaywallView
import com.superwall.sdk.paywall.view.PaywallViewState
import com.superwall.sdk.paywall.view.delegate.PaywallLoadingState
import com.superwall.sdk.paywall.view.webview.messaging.PaywallMessage
import com.superwall.sdk.store.transactions.TransactionManager.PurchaseSource
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoreFlowTest {
    private val tracked = mutableListOf<TrackableSuperwallEvent>()
    private val alerts = mutableListOf<AlertProps>()
    private val dismissed = mutableListOf<Pair<String, PaywallResult>>()
    private var status: SubscriptionStatus = SubscriptionStatus.Inactive
    private var web: Set<Entitlement> = emptySet()
    private var device: Set<Entitlement> = emptySet()
    private var webOpened = 0
    private val paywallMessages = mutableListOf<Pair<String, PaywallMessage>>()
    private val purchaseController = mockk<PurchaseController>()
    private val factory =
        mockk<TransactionManager.Factory>(relaxed = true) {
            every { isWebToAppEnabled() } returns false
            every { makeSuperwallOptions().paywalls.automaticallyDismiss } returns true
        }

    private var session = "session"
    private val changes = MutableStateFlow(0)
    private val flow =
        RestoreFlow(
            TransactionDependencies(
                storeManager = mockk(relaxed = true),
                purchaseController = purchaseController,
                eventsQueue = mockk(relaxed = true),
                storage = mockk(relaxed = true),
                activityProvider = mockk(relaxed = true),
                factory = factory,
                ioScope = IOScope(Dispatchers.Unconfined),
                track = { tracked += it },
                dismiss = { key, result -> dismissed += key to result },
                showAlert = { alerts += it },
                subscriptionStatus = { status },
                entitlementsById = { setOf(Entitlement(it)) },
                allEntitlementsByProductId = { emptyMap() },
                webEntitlements = { web },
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
                activeDeviceEntitlements = { device },
                openRestoreOnWeb = { webOpened++ },
                notifyPaywall = { key, message -> paywallMessages += key to message },
                localizedString = { "string:$it" },
                purchaseOwner = {
                    com.superwall.sdk.billing
                        .PurchaseOwner("test", session)
                },
                awaitPurchaseOwnerChange = { changes.first { it > 0 } },
            ),
        )

    private fun paywall(vararg productIds: String) =
        mockk<PaywallView>(relaxed = true) {
            every { state.paywall.productIds } returns productIds.toList()
            every { state.info } returns PaywallInfo.empty()
        }

    private fun restoreEvents() = tracked.filterIsInstance<InternalSuperwallEvent.Restore>().map { it.state }

    @Test
    fun `a restore that covers the paywall completes and dismisses it`() =
        runTest {
            Given("a restore that leaves the user with the paywall's entitlement") {
                coEvery { purchaseController.restorePurchases() } returns RestorationResult.Restored()
                status = SubscriptionStatus.Active(setOf(Entitlement("pro")))
                val view = paywall("pro")

                When("the paywall restores") {
                    val result = flow.restore(view, presentsFailureAlert = true)

                    Then("it tracks start and complete, dismisses the paywall and leaves the flow idle") {
                        assertTrue(result is RestorationResult.Restored)
                        assertTrue(restoreEvents().first() is InternalSuperwallEvent.Restore.State.Start)
                        assertTrue(restoreEvents().any { it is InternalSuperwallEvent.Restore.State.Complete })
                        assertTrue(tracked.any { it is InternalSuperwallEvent.Transaction })
                        assertEquals(1, dismissed.size)
                        assertTrue(dismissed.single().second is PaywallResult.Restored)
                        assertTrue(alerts.isEmpty())
                        assertEquals(RestoreState.Idle, flow.state.value)
                    }
                }
            }
        }

    @Test
    fun `a failed restore without web checkout shows the paywall's failure alert`() =
        runTest {
            Given("a restore that restores nothing, with web checkout off") {
                coEvery { purchaseController.restorePurchases() } returns RestorationResult.Failed(Exception("nope"))
                val view = paywall("pro")

                When("the paywall restores") {
                    flow.restore(view, presentsFailureAlert = true)

                    Then("it tracks the failure and alerts on the paywall, not through the web prompt") {
                        assertTrue(restoreEvents().any { it is InternalSuperwallEvent.Restore.State.Failure })
                        verify { view.showAlert(any(), any(), any(), any(), any(), any()) }
                        assertTrue(alerts.isEmpty())
                        assertTrue(dismissed.isEmpty())
                    }
                }
            }
        }

    private fun offerWebRestore() {
        every { factory.restoreUrl() } returns "https://example.com/restore"
        every { factory.makeSuperwallOptions().paywalls.shouldShowWebRestorationAlert } returns true
    }

    @Test
    fun `a failed restore with web checkout shows the failure alert, not the web prompt`() =
        runTest {
            Given("a restore that fails, with a web restore page") {
                coEvery { purchaseController.restorePurchases() } returns RestorationResult.Failed(null)
                offerWebRestore()
                val view = paywall("pro")

                When("the paywall restores") {
                    flow.restore(view, presentsFailureAlert = true)

                    Then("the paywall hears restore_fail and shows the restore failed alert") {
                        verify { view.handle(match { it is PaywallMessage.RestoreFailed }) }
                        verify { view.showAlert(any(), any(), any(), any(), any(), any()) }
                        assertTrue(alerts.isEmpty())
                        assertEquals(0, webOpened)
                    }
                }
            }
        }

    @Test
    fun `the web prompt needs a restore page and the option`() =
        runTest {
            Given("a restore that leaves the user without the paywall's entitlement, web2app on but no restore page") {
                coEvery { purchaseController.restorePurchases() } returns RestorationResult.Restored()
                every { factory.isWebToAppEnabled() } returns true
                status = SubscriptionStatus.Active(setOf(Entitlement("basic")))
                val view = paywall("pro")

                When("the paywall restores") {
                    flow.restore(view, presentsFailureAlert = true)

                    Then("the unrelated entitlement fails without a web prompt") {
                        assertTrue(alerts.isEmpty())
                        assertTrue(dismissed.isEmpty())
                        assertTrue(restoreEvents().any { it is InternalSuperwallEvent.Restore.State.Failure })
                    }
                }
            }
        }

    @Test
    fun `a paywall restore tells the paywall it started and completed`() =
        runTest {
            Given("a restore that covers the paywall") {
                coEvery { purchaseController.restorePurchases() } returns RestorationResult.Restored()
                status = SubscriptionStatus.Active(setOf(Entitlement("pro")))
                val view = paywall("pro")

                When("the paywall restores") {
                    flow.restore(view, presentsFailureAlert = true)

                    Then("it hears restore_start, transaction_restore and restore_complete") {
                        verify { view.handle(PaywallMessage.RestoreStart) }
                        verify { view.handle(PaywallMessage.RestoreComplete) }
                        assertEquals(listOf(PaywallMessage.TransactionRestore), paywallMessages.map { it.second })
                    }
                }
            }
        }

    @Test
    fun `a restore the app starts tracks transaction_restore when it goes through`() =
        runTest {
            Given("an app-started restore that leaves the user active") {
                coEvery { purchaseController.restorePurchases() } returns RestorationResult.Restored()
                status = SubscriptionStatus.Active(setOf(Entitlement("pro")))

                When("it runs outside a paywall") {
                    flow.restore(null, presentsFailureAlert = true)

                    Then("a restore transaction is tracked") {
                        val transaction = tracked.filterIsInstance<InternalSuperwallEvent.Transaction>().single()
                        assertTrue(transaction.state is InternalSuperwallEvent.Transaction.State.Restore)
                    }
                }
            }
        }

    private fun assertBusy(result: RestorationResult) {
        assertTrue(result is RestorationResult.Failed)
        assertEquals("A restore is already in progress.", (result as RestorationResult.Failed).error?.message)
    }

    @Test
    fun `identity alone stops suspended work and removes the observer`() =
        runTest {
            val stopped = CompletableDeferred<Unit>()
            coEvery { purchaseController.restorePurchases() } coAnswers {
                try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            }
            val old = async(Dispatchers.Unconfined) { flow.restore(null, false) }
            assertEquals(1, changes.subscriptionCount.value)
            session = "new"
            changes.value++
            assertTrue(stopped.isCompleted)
            assertTrue(old.isCompleted)
            assertEquals("Restore account changed", (old.await() as RestorationResult.Failed).error?.message)
            assertEquals(0, changes.subscriptionCount.value)
            assertEquals(RestoreState.Idle, flow.state.value)
        }

    @Test
    fun `a new session cancels automatic work without cancelling its caller or freeing the replacement slot`() =
        runTest {
            val blocked = CompletableDeferred<RestorationResult>()
            val replacement = CompletableDeferred<RestorationResult>()
            val stopped = CompletableDeferred<Unit>()
            coEvery { purchaseController.restorePurchases() } coAnswers {
                if (session == "session") {
                    try {
                        blocked.await()
                    } finally {
                        stopped.complete(Unit)
                    }
                } else {
                    replacement.await()
                }
            }
            val old = async(Dispatchers.Unconfined) { flow.restore(null, false) }
            session = "new"
            val next = async(Dispatchers.Unconfined) { flow.restore(null, false) }
            assertTrue(stopped.isCompleted)
            assertTrue(old.isCompleted)
            assertEquals("Restore account changed", (old.await() as RestorationResult.Failed).error?.message)
            assertBusy(flow.restore(null, false))
            assertEquals(RestoreState.Phase.Verifying, (flow.state.value as RestoreState.Restoring).phase)
            status = SubscriptionStatus.Active(setOf(Entitlement("pro")))
            replacement.complete(RestorationResult.Restored())
            assertTrue(next.await() is RestorationResult.Restored)
            assertEquals(RestoreState.Idle, flow.state.value)
        }

    @Test
    fun `cancelling a replacement still waits for the displaced restore to finish cleanup`() =
        runTest {
            val cleaningUp = CompletableDeferred<Unit>()
            val finishCleanup = CompletableDeferred<Unit>()
            var calls = 0
            coEvery { purchaseController.restorePurchases() } coAnswers {
                if (++calls == 1) {
                    try {
                        kotlinx.coroutines.awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            cleaningUp.complete(Unit)
                            finishCleanup.await()
                        }
                    }
                }
                RestorationResult.Restored()
            }
            val old = async(Dispatchers.Unconfined) { flow.restore(null, false) }
            session = "next"
            val replacement = async(Dispatchers.Unconfined) { flow.restore(null, false) }
            try {
                cleaningUp.await()
                replacement.cancelAndJoin()
                assertBusy(flow.restore(null, false))
                assertEquals(1, calls)
            } finally {
                finishCleanup.complete(Unit)
            }
            assertEquals("Restore account changed", (old.await() as RestorationResult.Failed).error?.message)
            assertEquals(RestoreState.Idle, flow.state.value)
            status = SubscriptionStatus.Active(setOf(Entitlement("pro")))
            assertTrue(flow.restore(null, false) is RestorationResult.Restored)
            assertEquals(2, calls)
        }

    @Test
    fun `a new session cannot start a second external controller UI`() =
        runTest {
            every { factory.makeHasExternalPurchaseController() } returns true
            val gate = CompletableDeferred<RestorationResult>()
            coEvery { purchaseController.restorePurchases() } coAnswers { gate.await() }
            val old = async(Dispatchers.Unconfined) { flow.restore(null, false) }
            session = "new"
            assertEquals(0, changes.subscriptionCount.value)
            changes.value++
            assertBusy(flow.restore(null, false))
            assertFalse(old.isCompleted)
            gate.complete(RestorationResult.Restored())
            assertEquals("Restore account changed", (old.await() as RestorationResult.Failed).error?.message)
            assertEquals(RestoreState.Idle, flow.state.value)
        }

    @Test
    fun `the automatic deadline does not cancel a custom controller`() =
        runTest {
            every { factory.makeHasExternalPurchaseController() } returns true
            status = SubscriptionStatus.Active(setOf(Entitlement("pro")))
            coEvery { purchaseController.restorePurchases() } coAnswers {
                delay(90_000)
                RestorationResult.Restored()
            }
            assertTrue(flow.restore(null, false) is RestorationResult.Restored)
            assertEquals(RestoreState.Idle, flow.state.value)
        }

    @Test
    fun `caller cancellation propagates without reporting a restore timeout`() =
        runTest {
            coEvery { purchaseController.restorePurchases() } coAnswers {
                delay(90_000)
                RestorationResult.Restored()
            }
            val result = withTimeoutOrNull(1_000) { flow.restore(null, false) }
            assertTrue(result == null)
            assertEquals(0, changes.subscriptionCount.value)
            assertEquals(RestoreState.Idle, flow.state.value)
            assertFalse(restoreEvents().any { it is InternalSuperwallEvent.Restore.State.Failure })
        }

    @Test
    fun `cancellation while admission is queued never starts the controller or strands the slot`() =
        runTest {
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            flow.actor.onActionExecution { action, next ->
                if (action is RestoreState.Actions.Reserve) {
                    entered.complete(Unit)
                    gate.await()
                }
                next()
            }
            var calls = 0
            status = SubscriptionStatus.Active(setOf(Entitlement("pro")))
            coEvery { purchaseController.restorePurchases() } coAnswers {
                calls++
                RestorationResult.Restored()
            }
            val first = async(Dispatchers.Unconfined) { flow.restore(null, false) }
            entered.await()
            first.cancelAndJoin()
            gate.complete(Unit)
            assertEquals(0, calls)
            assertTrue(restoreEvents().isEmpty())
            assertEquals(RestoreState.Idle, flow.state.value)
            assertTrue(flow.restore(null, false) is RestorationResult.Restored)
            assertEquals(1, calls)
        }

    @Test
    fun `cancelling an active restore releases the reservation`() =
        runTest {
            val gate = CompletableDeferred<RestorationResult>()
            coEvery { purchaseController.restorePurchases() } coAnswers { gate.await() }
            val first = async(Dispatchers.Unconfined) { flow.restore(null, false) }
            assertBusy(flow.restore(null, false))
            assertEquals(1, restoreEvents().size)
            first.cancelAndJoin()
            assertEquals(RestoreState.Idle, flow.state.value)
            status = SubscriptionStatus.Active(setOf(Entitlement("pro")))
            gate.complete(RestorationResult.Restored())
            assertTrue(flow.restore(null, false) is RestorationResult.Restored)
        }

    @Test
    fun `a second restore returns busy without waiting or running later`() =
        runTest {
            Given("a restore waiting on the purchase controller") {
                val gate = CompletableDeferred<RestorationResult>()
                var calls = 0
                coEvery { purchaseController.restorePurchases() } coAnswers {
                    calls++
                    gate.await()
                }
                val first = async(Dispatchers.Unconfined) { flow.restore(null, presentsFailureAlert = false) }

                When("a second restore is asked for") {
                    val second = async(Dispatchers.Unconfined) { flow.restore(null, presentsFailureAlert = false) }

                    Then("only the first restore reaches the controller") {
                        assertTrue(second.isCompleted)
                        assertBusy(second.await())
                        assertEquals(1, calls)
                        status = SubscriptionStatus.Active(setOf(Entitlement("pro")))
                        gate.complete(RestorationResult.Restored())
                        assertTrue(first.await() is RestorationResult.Restored)
                        assertEquals(1, calls)
                    }
                }
            }
        }

    @Test
    fun `a restore started from inside a restore returns busy`() =
        runTest {
            Given("a purchase controller that restores through the SDK again") {
                status = SubscriptionStatus.Active(setOf(Entitlement("pro")))
                var depth = 0
                coEvery { purchaseController.restorePurchases() } coAnswers {
                    depth++
                    if (depth == 1) assertBusy(flow.restore(null, presentsFailureAlert = false))
                    RestorationResult.Restored()
                }

                When("a restore runs") {
                    val result = flow.restore(null, presentsFailureAlert = false)

                    Then("the first restore finishes without another controller call") {
                        assertTrue(result is RestorationResult.Restored)
                        assertEquals(1, depth)
                    }
                }
            }
        }

    @Test
    fun `a purchase controller restoring through the callback API from inside a paywall restore doesn't deadlock`() =
        runTest {
            Given("an external purchase controller that restores through the SDK from another coroutine") {
                every { factory.makeHasExternalPurchaseController() } returns true
                status = SubscriptionStatus.Active(setOf(Entitlement("pro")))
                var calls = 0
                coEvery { purchaseController.restorePurchases() } coAnswers {
                    calls++
                    if (calls == 1) {
                        // Superwall.restorePurchases(onFinished) launches on its own scope, so the
                        // nested restore doesn't carry the outer one's coroutine context.
                        val nested = CoroutineScope(Dispatchers.Default).async { flow.restore(null, presentsFailureAlert = false) }
                        assertBusy(nested.await())
                    }
                    RestorationResult.Restored()
                }

                When("the paywall restores") {
                    val result =
                        withContext(
                            Dispatchers.Default,
                        ) { withTimeout(10_000) { flow.restore(paywall("pro"), presentsFailureAlert = true) } }

                    Then("the paywall completes and the callback gets busy") {
                        assertTrue(result is RestorationResult.Restored)
                        assertEquals(1, calls)
                    }
                }
            }
        }

    @Test
    fun `a restore missing the paywall's web entitlements asks about the web and resets the paywall`() =
        runTest {
            Given("a restore that leaves the user active but without the paywall's entitlement, web checkout on") {
                coEvery { purchaseController.restorePurchases() } returns RestorationResult.Restored()
                offerWebRestore()
                status = SubscriptionStatus.Active(setOf(Entitlement("basic")))
                device = setOf(Entitlement("basic"))
                val view = paywall("pro")

                When("the paywall restores") {
                    val result = flow.restore(view, presentsFailureAlert = true)

                    Then("the paywall is ready again and the restored-on-Play web prompt shows") {
                        assertTrue(result is RestorationResult.Failed)
                        verify {
                            view.updateState(
                                match { it is PaywallViewState.Updates.SetLoadingState && it.newState is PaywallLoadingState.Ready },
                            )
                        }
                        assertEquals("string:${R.string.superwall_restore_web_has_subs_title}", alerts.single().title)
                        assertFalse(restoreEvents().any { it is InternalSuperwallEvent.Restore.State.Complete })
                    }
                }
            }
        }

    @Test
    fun `a caller with its own UI gets no SDK prompt`() =
        runTest {
            Given("a failed restore with web checkout on") {
                coEvery { purchaseController.restorePurchases() } returns RestorationResult.Failed(null)
                every { factory.isWebToAppEnabled() } returns true

                When("the Customer Center restores without failure alerts") {
                    flow.restore(null, presentsFailureAlert = false)

                    Then("the failure is tracked but nothing is shown") {
                        assertTrue(restoreEvents().any { it is InternalSuperwallEvent.Restore.State.Failure })
                        assertTrue(alerts.isEmpty())
                    }
                }
            }
        }

    @Test
    fun `the state tracks the restore while it runs`() =
        runTest {
            Given("a restore waiting on the purchase controller") {
                val gate = CompletableDeferred<RestorationResult>()
                coEvery { purchaseController.restorePurchases() } coAnswers { gate.await() }
                val running = async(Dispatchers.Unconfined) { flow.restore(null, presentsFailureAlert = false) }

                Then("the flow is restoring until the controller answers") {
                    assertTrue(flow.state.value.isRestoring)
                    gate.complete(RestorationResult.Restored())
                    running.await()
                    assertEquals(RestoreState.Idle, flow.state.value)
                }
            }
        }

    @Test
    fun `an observed purchase that restored tracks a restore without dismissing`() =
        runTest {
            Given("an observer-mode product") {
                val product = mockk<com.superwall.sdk.store.abstractions.product.StoreProduct>(relaxed = true)

                When("its purchase turns out to be a restore") {
                    flow.restored(product, PurchaseSource.ObserverMode(product))

                    Then("a restore transaction is tracked and no paywall is dismissed") {
                        val transaction = tracked.filterIsInstance<InternalSuperwallEvent.Transaction>().single()
                        assertTrue(transaction.state is InternalSuperwallEvent.Transaction.State.Restore)
                        assertTrue(dismissed.isEmpty())
                    }
                }
            }
        }
}
