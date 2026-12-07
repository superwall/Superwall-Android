package com.superwall.sdk.web

import com.superwall.sdk.Given
import com.superwall.sdk.Then
import com.superwall.sdk.When
import com.superwall.sdk.misc.Either
import com.superwall.sdk.network.NetworkError
import com.superwall.sdk.storage.PendingTeleportStorage
import com.superwall.sdk.storage.Storable
import com.superwall.sdk.storage.Storage
import com.superwall.sdk.web.WebPaywallRedeemer.CheckoutRedemption
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TeleportManagerTest {
    private class MemoryStorage : Storage {
        val values = mutableMapOf<String, Any>()

        @Suppress("UNCHECKED_CAST")
        override fun <T> read(storable: Storable<T>): T? = values[storable.key] as T?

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

    private fun TestScope.manager() =
        TeleportManager(
            storage = storage,
            scope = this,
            teleportStatus = {
                teleportStatusCalls++
                teleportStatuses.removeFirst()
            },
            checkoutStatus = { checkoutStatuses.removeFirst() },
            redeemCheckout = { id, completion ->
                redeemed += Redeemed(id, completion)
                redemption
            },
            isPaywallPresented = { isPaywallPresented },
            currentTimeMillis = { now },
        )

    private fun stored() = storage.read(PendingTeleportStorage)

    @Test
    fun `an opened teleport is saved`() =
        runTest {
            Given("a paywall page opens a teleport") {
                manager().teleportOpened(teleport)

                Then("it is kept for a later check") {
                    assertEquals(teleport, stored())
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
                    assertEquals(teleport, stored())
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
                    manager.checkoutCompleted("tp_1", "cc_1", "pro", shouldDismiss = null)
                    advanceUntilIdle()
                }

                Then("it is redeemed as a purchase that dismisses, and forgotten") {
                    assertEquals(
                        listOf(Redeemed("cc_1", WebPurchaseCompletion.Purchase("pro", shouldDismiss = true))),
                        redeemed,
                    )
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
                    manager.checkoutCompleted("tp_1", "cc_1", "pro", shouldDismiss = true)
                    advanceUntilIdle()
                }

                Then("the teleport is kept, and the next check reads it though the paywall is presented") {
                    assertEquals(teleport, stored())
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
                        assertEquals(teleport, keptAfterOther)
                        assertNull(stored())
                    }
                }
            }
        }
}
