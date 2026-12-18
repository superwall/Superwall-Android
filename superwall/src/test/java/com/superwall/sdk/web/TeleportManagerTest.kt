package com.superwall.sdk.web

import com.superwall.sdk.Given
import com.superwall.sdk.Then
import com.superwall.sdk.When
import com.superwall.sdk.misc.Either
import com.superwall.sdk.models.internal.UserId
import com.superwall.sdk.misc.primitives.SequentialActor
import com.superwall.sdk.network.NetworkError
import com.superwall.sdk.storage.PendingTeleportStorage
import com.superwall.sdk.storage.Storable
import com.superwall.sdk.storage.Storage
import com.superwall.sdk.web.WebPaywallRedeemer.CheckoutRedemption
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TeleportManagerTest {
    private class MemoryStorage : Storage {
        val values = mutableMapOf<String, Any>()

        // Runs once, as the next read starts: what another thread might do at that moment.
        var beforeNextRead: (() -> Unit)? = null

        @Suppress("UNCHECKED_CAST")
        override fun <T> read(storable: Storable<T>): T? {
            beforeNextRead?.also { beforeNextRead = null }?.invoke()
            return values[storable.key] as T?
        }

        override fun <T : Any> write(
            storable: Storable<T>,
            data: T,
        ) {
            values[storable.key] = data
        }

        override fun <T : Any> delete(storable: Storable<T>) {
            values.remove(storable.key)
        }

        override fun clean() = values.clear()
    }

    private data class Redeemed(
        val checkoutContextId: String,
        val completion: WebPurchaseCompletion,
    )

    private val storage = MemoryStorage()
    private var now = 1_000_000L
    private var teleportStatuses = ArrayDeque<Either<TeleportStatusResponse, NetworkError>>()
    private var checkoutStatuses = ArrayDeque<Either<CheckoutStatusResponse, NetworkError>>()
    private var redemption = CheckoutRedemption.Redeemed
    private var isPaywallPresented = false
    private val redeemed = mutableListOf<Redeemed>()
    private var teleportStatusCalls = 0

    private val teleport = PendingTeleport(teleportId = "tp_1", productId = "pro", shouldDismiss = false, openedAt = now)

    private fun status(
        status: String,
        checkoutContextId: String? = null,
        product: String? = null,
    ): Either<TeleportStatusResponse, NetworkError> = Either.Success(TeleportStatusResponse(status, checkoutContextId, product))

    private var user = RedemptionUser(userId = null, aliasId = "alias_1")
    private val checkouts = mutableListOf<PaidCheckout>()

    // What happens while a teleport's status is being read, such as a reset.
    private var duringStatusRequest: () -> Unit = {}

    // Status requests that stay out until the test answers them, by teleport.
    private val heldStatuses = mutableMapOf<String, CompletableDeferred<Either<TeleportStatusResponse, NetworkError>>>()

    private fun TestScope.manager(): TeleportManager {
        // The production actor, on a dispatcher that runs each action as it is dispatched.
        val actorScope = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
        return TeleportManager(
            storage = storage,
            scope = this,
            teleportStatus = { teleportId ->
                teleportStatusCalls++
                duringStatusRequest()
                heldStatuses.remove(teleportId)?.await() ?: teleportStatuses.removeFirst()
            },
            checkoutStatus = { checkoutStatuses.removeFirst() },
            redeemCheckout = { checkout ->
                checkouts += checkout
                redeemed += Redeemed(checkout.checkoutContextId, checkout.completion)
                redemption
            },
            paywallPresented = { isPaywallPresented },
            user = { user },
            now = { now },
            actor = SequentialActor(TeleportState(), actorScope),
        )
    }

    private fun stored() = storage.read(PendingTeleportStorage)

    private val pagePresentation = WebPurchaseTarget.Presentation("presentation_1")

    @Test
    fun `an opened teleport is saved`() =
        runTest {
            Given("a paywall page opens a teleport") {
                manager().teleportOpened(teleport)

                Then("it is kept for a later check, as the current user's") {
                    assertEquals(teleport.ownedBy(user), stored())
                    assertEquals("alias_1", stored()?.ownerAliasId)
                }
            }
        }

    @Test
    fun `nothing is checked without a teleport`() =
        runTest {
            Given("no teleport was opened") {
                val recovered = When("a check runs") { manager().recover() }

                Then("no status is read") {
                    assertFalse(recovered)
                    assertEquals(0, teleportStatusCalls)
                }
            }
        }

    @Test
    fun `a paid teleport is redeemed as the purchase of the checkout's product`() =
        runTest {
            Given("a saved teleport whose checkout was paid for another product") {
                storage.write(PendingTeleportStorage, teleport)
                teleportStatuses += status("completed", "cc_1", "pro_annual")

                val recovered = When("a check runs") { manager().recover() }

                Then("its checkout is redeemed and the teleport forgotten") {
                    assertTrue(recovered)
                    assertEquals(
                        listOf(Redeemed("cc_1", WebPurchaseCompletion.Purchase("pro_annual", shouldDismiss = false))),
                        redeemed,
                    )
                    assertNull(stored())
                }
            }
        }

    @Test
    fun `a paid teleport with no product finishes as a restore`() =
        runTest {
            Given("a saved teleport that names no product") {
                storage.write(PendingTeleportStorage, teleport.copy(productId = ""))
                teleportStatuses += status("completed", "cc_1")

                When("a check runs") { manager().recover() }

                Then("it is redeemed as a restore") {
                    assertEquals(listOf(Redeemed("cc_1", WebPurchaseCompletion.Restore)), redeemed)
                }
            }
        }

    @Test
    fun `a paid teleport is kept when its redemption can't be finished`() =
        runTest {
            Given("a paid teleport whose redemption fails") {
                storage.write(PendingTeleportStorage, teleport)
                teleportStatuses += status("completed", "cc_1")
                redemption = CheckoutRedemption.Unfinished

                val recovered = When("a check runs") { manager().recover() }

                Then("it is kept for the next check") {
                    assertFalse(recovered)
                    assertEquals(teleport, stored())
                }
            }
        }

    @Test
    fun `a paid teleport that settles without a redemption is forgotten`() =
        runTest {
            Given("a paid teleport whose redemption settles with nothing to redeem") {
                storage.write(PendingTeleportStorage, teleport)
                teleportStatuses += status("completed", "cc_1")
                redemption = CheckoutRedemption.Settled

                val recovered = When("a check runs") { manager().recover() }

                Then("it is forgotten and not reported as redeemed") {
                    assertFalse(recovered)
                    assertNull(stored())
                }
            }
        }

    @Test
    fun `a claimed teleport asks the checkout itself`() =
        runTest {
            Given("a teleport whose checkout was started and is already paid") {
                storage.write(PendingTeleportStorage, teleport)
                teleportStatuses += status("claimed", "cc_1")
                checkoutStatuses += Either.Success(CheckoutStatusResponse("completed"))

                val recovered = When("a check runs") { manager().recover() }

                Then("the checkout is redeemed with the product the paywall offered") {
                    assertTrue(recovered)
                    assertEquals(
                        listOf(Redeemed("cc_1", WebPurchaseCompletion.Purchase("pro", shouldDismiss = false))),
                        redeemed,
                    )
                }
            }
        }

    @Test
    fun `a claimed teleport that isn't paid yet is looked at again`() =
        runTest {
            Given("a teleport whose checkout is paid a few seconds after the first look") {
                storage.write(PendingTeleportStorage, teleport)
                teleportStatuses += status("claimed", "cc_1")
                checkoutStatuses += Either.Success(CheckoutStatusResponse("pending"))
                teleportStatuses += status("completed", "cc_1")

                val recovered = When("a check runs") { manager().recover() }

                Then("the second look redeems it") {
                    assertTrue(recovered)
                    assertEquals(2, teleportStatusCalls)
                    assertNull(stored())
                }
            }
        }

    @Test
    fun `a claimed teleport that stays unpaid is kept`() =
        runTest {
            Given("a teleport whose checkout stays unpaid") {
                storage.write(PendingTeleportStorage, teleport)
                repeat(4) {
                    teleportStatuses += status("claimed", "cc_1")
                    checkoutStatuses += Either.Success(CheckoutStatusResponse("pending"))
                }

                val recovered = When("a check runs") { manager().recover() }

                Then("it gives up after its rechecks and keeps the teleport") {
                    assertFalse(recovered)
                    assertEquals(4, teleportStatusCalls)
                    assertEquals(teleport, stored())
                    assertTrue(redeemed.isEmpty())
                }
            }
        }

    @Test
    fun `a pending teleport is kept`() =
        runTest {
            Given("a teleport nobody has paid yet") {
                storage.write(PendingTeleportStorage, teleport)
                teleportStatuses += status("pending")

                val recovered = When("a check runs") { manager().recover() }

                Then("it is kept for the next check") {
                    assertFalse(recovered)
                    assertEquals(teleport, stored())
                }
            }
        }

    @Test
    fun `an expired teleport is forgotten`() =
        runTest {
            Given("a teleport the server has expired") {
                storage.write(PendingTeleportStorage, teleport)
                teleportStatuses += status("expired")

                When("a check runs") { manager().recover() }

                Then("it is forgotten") {
                    assertNull(stored())
                }
            }
        }

    @Test
    fun `a failed status request keeps the teleport`() =
        runTest {
            Given("a teleport whose status can't be read") {
                storage.write(PendingTeleportStorage, teleport)
                teleportStatuses += Either.Failure(NetworkError.Unknown())

                val recovered = When("a check runs") { manager().recover() }

                Then("it is kept for the next check") {
                    assertFalse(recovered)
                    assertEquals(teleport, stored())
                }
            }
        }

    @Test
    fun `a teleport past its time limit is forgotten without a request`() =
        runTest {
            Given("a teleport opened an hour ago") {
                storage.write(PendingTeleportStorage, teleport)
                now += PendingTeleport.TIME_LIMIT_MS

                When("a check runs") { manager().recover() }

                Then("it is forgotten and no status is read") {
                    assertNull(stored())
                    assertEquals(0, teleportStatusCalls)
                }
            }
        }

    @Test
    fun `the check leaves a teleport to its page while the paywall is on screen`() =
        runTest {
            Given("a teleport whose paywall is still presented") {
                val manager = manager()
                manager.teleportOpened(teleport)
                isPaywallPresented = true

                val recovered = When("a check runs") { manager.recover() }

                Then("the page is left to finish it") {
                    assertFalse(recovered)
                    assertEquals(0, teleportStatusCalls)
                    assertEquals(teleport.ownedBy(user), stored())
                }
            }
        }

    @Test
    fun `the check takes over when the paywall is no longer on screen`() =
        runTest {
            Given("a teleport whose paywall was closed by the return link") {
                val manager = manager()
                manager.teleportOpened(teleport)
                isPaywallPresented = false
                teleportStatuses += status("completed", "cc_1")

                val recovered = When("a check runs") { manager.recover() }

                Then("the teleport is redeemed") {
                    assertTrue(recovered)
                }
            }
        }

    @Test
    fun `a page that goes away hands its teleport to the check`() =
        runTest {
            Given("a teleport whose page reloads while the paywall stays presented") {
                val manager = manager()
                manager.teleportOpened(teleport)
                isPaywallPresented = true
                teleportStatuses += status("completed", "cc_1")

                When("the page goes away") {
                    manager.pageWentAway(teleport.teleportId)
                    advanceUntilIdle()
                }

                Then("the teleport is checked and redeemed") {
                    assertEquals(1, redeemed.size)
                    assertNull(stored())
                }
            }
        }

    @Test
    fun `a page going away doesn't check a newer teleport`() =
        runTest {
            Given("a newer teleport has replaced the page's one") {
                val manager = manager()
                manager.teleportOpened(teleport)
                manager.teleportOpened(teleport.copy(teleportId = "tp_2"))
                isPaywallPresented = true

                When("the first page goes away") {
                    manager.pageWentAway(teleport.teleportId)
                    advanceUntilIdle()
                }

                Then("nothing is read") {
                    assertEquals(0, teleportStatusCalls)
                }
            }
        }

    @Test
    fun `a checkout the page reports paid is redeemed and its teleport forgotten`() =
        runTest {
            Given("an open teleport") {
                val manager = manager()
                manager.teleportOpened(teleport)

                When("the page reports its checkout paid") {
                    manager.checkoutCompleted("tp_1", "cc_1", "pro", shouldDismiss = null, target = pagePresentation)
                    advanceUntilIdle()
                }

                Then("it is redeemed as a purchase that dismisses, and forgotten") {
                    assertEquals(
                        listOf(Redeemed("cc_1", WebPurchaseCompletion.Purchase("pro", shouldDismiss = true))),
                        redeemed,
                    )
                    assertEquals(pagePresentation, checkouts.single().target)
                    assertEquals(user, checkouts.single().requestedFor)
                    assertNull(stored())
                }
            }
        }

    @Test
    fun `a reported checkout that can't be redeemed is left to the check`() =
        runTest {
            Given("an open teleport whose redemption fails") {
                val manager = manager()
                manager.teleportOpened(teleport)
                isPaywallPresented = true
                redemption = CheckoutRedemption.Unfinished

                When("the page reports its checkout paid") {
                    manager.checkoutCompleted("tp_1", "cc_1", "pro", shouldDismiss = true, target = pagePresentation)
                    advanceUntilIdle()
                }

                Then("the teleport is kept, and the next check reads it though the paywall is presented") {
                    assertEquals(teleport.ownedBy(user), stored())
                    redemption = CheckoutRedemption.Redeemed
                    teleportStatuses += status("completed", "cc_1")
                    assertTrue(manager.recover())
                }
            }
        }

    @Test
    fun `an abandoned teleport is forgotten, but not a newer one`() =
        runTest {
            Given("an open teleport") {
                val manager = manager()
                manager.teleportOpened(teleport)

                When("the page abandons another teleport, then this one") {
                    manager.checkoutAbandoned("tp_0")
                    val keptAfterOther = stored()
                    manager.checkoutAbandoned("tp_1")

                    Then("only its own teleport is forgotten") {
                        assertEquals(teleport.ownedBy(user), keptAfterOther)
                        assertNull(stored())
                    }
                }
            }
        }

    @Test
    fun `a teleport opened while an older one is being forgotten is kept`() =
        runTest {
            Given("an open teleport, and a page that opens a newer one just as the first is read to be forgotten") {
                val manager = manager()
                val newer = teleport.copy(teleportId = "tp_2")
                manager.teleportOpened(teleport)
                storage.beforeNextRead = { manager.teleportOpened(newer) }

                When("the first is abandoned") {
                    manager.checkoutAbandoned("tp_1")
                    advanceUntilIdle()
                }

                Then("the newer teleport is still saved") {
                    assertEquals(newer.ownedBy(user), stored())
                }
            }
        }

    @Test
    fun `a teleport found paid after a reset isn't redeemed for the next user`() =
        runTest {
            Given("a saved teleport, and a reset while its status is read") {
                storage.write(PendingTeleportStorage, teleport)
                teleportStatuses += status("completed", "cc_1")
                duringStatusRequest = {
                    storage.clean()
                    user = RedemptionUser(userId = null, aliasId = "alias_2")
                }

                val recovered = When("a check runs") { manager().recover() }

                Then("nothing is redeemed") {
                    assertFalse(recovered)
                    assertTrue(redeemed.isEmpty())
                }
            }
        }

    @Test
    fun `a teleport found paid after another user took over isn't redeemed for them`() =
        runTest {
            Given("a saved teleport of an identified user, and another user identified while its status is read") {
                user = RedemptionUser(UserId("first"), "alias_1")
                storage.write(PendingTeleportStorage, teleport)
                teleportStatuses += status("completed", "cc_1")
                duringStatusRequest = { user = RedemptionUser(UserId("second"), "alias_1") }

                val recovered = When("a check runs") { manager().recover() }

                Then("nothing is redeemed") {
                    assertFalse(recovered)
                    assertTrue(redeemed.isEmpty())
                }
            }
        }

    @Test
    fun `a recovered teleport is redeemed for the user who had it, in the paywall that opened it`() =
        runTest {
            Given("a saved teleport that a paywall opened") {
                storage.write(PendingTeleportStorage, teleport.copy(paywallIdentifier = "paywall_1"))
                teleportStatuses += status("completed", "cc_1")

                When("a check runs") { manager().recover() }

                Then("its checkout names that user and that paywall") {
                    assertEquals(user, checkouts.single().requestedFor)
                    assertEquals(WebPurchaseTarget.Paywall("paywall_1"), checkouts.single().target)
                }
            }
        }

    @Test
    fun `a teleport that names no paywall finishes in none`() =
        runTest {
            Given("a saved teleport with no paywall") {
                storage.write(PendingTeleportStorage, teleport)
                teleportStatuses += status("completed", "cc_1")

                When("a check runs") { manager().recover() }

                Then("its purchase is only credited to the account") {
                    assertEquals(WebPurchaseTarget.None, checkouts.single().target)
                }
            }
        }

    @Test
    fun `a second check doesn't read a teleport the first is still reading`() =
        runTest {
            Given("a claimed teleport that a check is waiting to look at again") {
                storage.write(PendingTeleportStorage, teleport)
                teleportStatuses += status("claimed", "cc_1")
                checkoutStatuses += Either.Success(CheckoutStatusResponse("pending"))
                val manager = manager()
                val first = async { manager.recover() }
                runCurrent()

                val second = When("another check runs meanwhile") { manager.recover() }

                Then("it leaves the teleport to the first, and can run once that is over") {
                    assertFalse(second)
                    assertEquals(1, teleportStatusCalls)
                    teleportStatuses += status("completed", "cc_1")
                    assertTrue(first.await())
                }
            }
        }

    @Test
    fun `a newer teleport is checked while an older one is still being read`() =
        runTest {
            Given("a check reading a teleport's status, and a newer teleport opened and paid meanwhile") {
                storage.write(PendingTeleportStorage, teleport)
                val olderStatus = CompletableDeferred<Either<TeleportStatusResponse, NetworkError>>()
                heldStatuses["tp_1"] = olderStatus
                val manager = manager()
                val older = async { manager.recover() }
                runCurrent()
                manager.teleportOpened(teleport.copy(teleportId = "tp_2"))
                teleportStatuses += status("completed", "cc_2")

                val newer = When("the newer one's check runs while the older one's request is out") { manager.recover() }

                Then("the newer one is redeemed and forgotten, and the older check drops its answer") {
                    assertTrue(newer)
                    olderStatus.complete(status("completed", "cc_1"))
                    assertFalse(older.await())
                    assertEquals(listOf("cc_2"), redeemed.map { it.checkoutContextId })
                    assertNull(stored())
                }
            }
        }

    @Test
    fun `a check claims each teleport once, and ends only its own claim`() {
        val first = Any()
        val second = Any()
        val other = Any()
        var state = TeleportState()
        state = TeleportState.Updates.RecoveryStarted("tp_1", first).reduce(state)
        state = TeleportState.Updates.RecoveryStarted("tp_1", second).reduce(state)
        state = TeleportState.Updates.RecoveryStarted("tp_2", other).reduce(state)
        assertEquals(mapOf("tp_1" to first, "tp_2" to other), state.recoveries)

        state = TeleportState.Updates.RecoveryEnded("tp_1", second).reduce(state)
        assertEquals(mapOf("tp_1" to first, "tp_2" to other), state.recoveries)
        state = TeleportState.Updates.RecoveryEnded("tp_1", first).reduce(state)
        assertEquals(mapOf("tp_2" to other), state.recoveries)
    }

    @Test
    fun `a teleport opened before a reset isn't saved once the reset has run`() =
        runTest {
            Given("a teleport opened for one user, whose save is still queued when a reset clears storage") {
                val manager = manager()
                val opened = teleport.ownedBy(user)
                storage.clean()
                user = RedemptionUser(userId = null, aliasId = "alias_2")

                When("the save runs") { manager.effect(TeleportState.Actions.Open(opened)) }

                Then("nothing is saved for the next user") {
                    assertNull(stored())
                    teleportStatuses += status("completed", "cc_1")
                    assertFalse(manager.recover())
                    assertTrue(redeemed.isEmpty())
                }
            }
        }

    @Test
    fun `a saved teleport of another user is forgotten, not redeemed`() =
        runTest {
            Given("a saved teleport whose owner is no longer the user") {
                storage.write(PendingTeleportStorage, teleport.ownedBy(RedemptionUser(userId = null, aliasId = "alias_0")))

                val recovered = When("a check runs") { manager().recover() }

                Then("its status isn't read, and it's forgotten") {
                    assertFalse(recovered)
                    assertEquals(0, teleportStatusCalls)
                    assertNull(stored())
                }
            }
        }

    @Test
    fun `a saved teleport of another identified user is forgotten`() =
        runTest {
            Given("a teleport an identified user opened, and another app user ID since") {
                storage.write(PendingTeleportStorage, teleport.ownedBy(RedemptionUser(UserId("first"), "alias_1")))
                user = RedemptionUser(UserId("second"), "alias_1")

                val recovered = When("a check runs") { manager().recover() }

                Then("it's forgotten") {
                    assertFalse(recovered)
                    assertNull(stored())
                }
            }
        }

    @Test
    fun `a teleport opened anonymously is still recovered once the user is identified`() =
        runTest {
            Given("a teleport opened by an anonymous user who has been identified since") {
                storage.write(PendingTeleportStorage, teleport.ownedBy(user))
                user = RedemptionUser(UserId("identified"), "alias_1")
                teleportStatuses += status("completed", "cc_1")

                val recovered = When("a check runs") { manager().recover() }

                Then("it's redeemed") {
                    assertTrue(recovered)
                    assertEquals(listOf("cc_1"), redeemed.map { it.checkoutContextId })
                }
            }
        }

    @Test
    fun `a teleport saved before owners were stored is decoded without one and recovered`() =
        runTest {
            Given("a teleport saved by an earlier release") {
                val saved =
                    Json.decodeFromString(
                        PendingTeleport.serializer(),
                        """{"teleportId":"tp_1","productId":"pro","openedAt":$now}""",
                    )
                storage.write(PendingTeleportStorage, saved)
                teleportStatuses += status("completed", "cc_1")

                val recovered = When("a check runs") { manager().recover() }

                Then("it's taken to be the current user's") {
                    assertNull(saved.ownerAliasId)
                    assertTrue(recovered)
                }
            }
        }
}
