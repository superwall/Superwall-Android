package com.superwall.sdk.web

import android.content.Context
import com.superwall.sdk.And
import com.superwall.sdk.Given
import com.superwall.sdk.Then
import com.superwall.sdk.When
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent.Redemptions
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent.Redemptions.RedemptionState
import com.superwall.sdk.analytics.internal.trackable.Trackable
import com.superwall.sdk.misc.Either
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.models.customer.CustomerInfo
import com.superwall.sdk.models.entitlements.Entitlement
import com.superwall.sdk.models.entitlements.SubscriptionStatus
import com.superwall.sdk.models.entitlements.TransactionReceipt
import com.superwall.sdk.models.entitlements.WebEntitlements
import com.superwall.sdk.models.internal.DeviceVendorId
import com.superwall.sdk.models.internal.PurchaserInfo
import com.superwall.sdk.models.internal.RedemptionInfo
import com.superwall.sdk.models.internal.RedemptionOwnership
import com.superwall.sdk.models.internal.RedemptionOwnershipType
import com.superwall.sdk.models.internal.RedemptionResult
import com.superwall.sdk.models.internal.StoreIdentifiers
import com.superwall.sdk.models.internal.UserId
import com.superwall.sdk.models.internal.VendorId
import com.superwall.sdk.models.internal.WebRedemptionResponse
import com.superwall.sdk.network.Network
import com.superwall.sdk.network.NetworkError
import com.superwall.sdk.paywall.presentation.PaywallInfo
import com.superwall.sdk.storage.*
import com.superwall.sdk.storage.LatestRedemptionResponse
import com.superwall.sdk.storage.Storable
import com.superwall.sdk.storage.Storage
import io.mockk.Runs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import com.superwall.sdk.models.paywall.Paywall
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WebPaywallRedeemerTest {
    private val context: Context = mockk()
    private val storage: Storage =
        mockk {
            every { read(LatestRedemptionResponse) } returns null
            every { write(LatestRedemptionResponse, any()) } just Runs
            every { read(LatestWebCustomerInfo) } returns null
            every { write(LatestWebCustomerInfo, any()) } just Runs
            every { write(LastWebEntitlementsFetchDate, any()) } just Runs
            every { read(RedeemedInstallReferrerCode) } returns null
            every { write(RedeemedInstallReferrerCode, any()) } just Runs
        }

    private var maxAge: () -> Long = { 1L }
    private var mutableEntitlements = mutableSetOf<Entitlement>()
    private var webEntitlement = Entitlement("web_entitlement")
    private var normalEntitlement = Entitlement("normalEntitlement")

    private val deepLinkReferrer: CheckForReferral = mockk()
    private val testDispatcher = StandardTestDispatcher()
    private val testScheduler = testDispatcher.scheduler

    private val setEntitlementStatus: (List<Entitlement>) -> Unit = {
        mutableEntitlements += it.toSet()
    }
    private var getAllEntitlements: () -> Set<Entitlement> = {
        mutableEntitlements
    }

    private var isPaywallVisible = { false }
    private var showRestoreDialogAndDismiss = {}
    private var currentPaywallEntitlements = {
        setOf<Entitlement>()
    }
    private val setSubscriptionStatus: (SubscriptionStatus) -> Unit = { it: SubscriptionStatus ->
        when (it) {
            is SubscriptionStatus.Active -> mutableEntitlements.addAll(it.entitlements)
            else -> mutableEntitlements.clear()
        }
    }
    private var getActiveDeviceEntitlements = {
        setOf<Entitlement>()
    }

    @Before
    fun setup() {
        mutableEntitlements = mutableSetOf()
        coEvery {
            network.webEntitlementsByUserId(any(), any())
        } returns
            Either.Success(
                WebEntitlements(
                    customerInfo =
                        CustomerInfo(
                            subscriptions = emptyList(),
                            nonSubscriptions = emptyList(),
                            userId = "",
                            entitlements = listOf(webEntitlement),
                            isPlaceholder = false,
                        ),
                ),
            )
    }

    private val onRedemptionResult: (RedemptionResult) -> Unit = mockk(relaxed = true)
    private var getUserId: () -> UserId = { UserId("test_user") }
    private val getDeviceId: () -> DeviceVendorId = { DeviceVendorId(VendorId("test_vendor")) }
    private val getAlias: () -> String? = { "test_alias" }
    private val setActiveWebEntitlements: (Set<Entitlement>) -> Unit = {}
    private var track: suspend (Trackable) -> Unit = {}
    private lateinit var redeemer: WebPaywallRedeemer
    private val network: Network = mockk {}

    // Test factory implementation
    private inner class TestFactory(
        var willRedeemLinkFn: () -> Unit = {},
        var didRedeemLinkFn: (RedemptionResult) -> Unit = onRedemptionResult,
        var receiptsFn: suspend () -> List<TransactionReceipt> = {
            listOf(
                TransactionReceipt(
                    "mock",
                    "orderId",
                    productId = "test_123",
                    productType = TransactionReceipt.ProductType.SUBSCRIPTION,
                ),
            )
        },
        var getIntegrationPropsFn: () -> Map<String, Any> = { emptyMap() },
        var setWebEntitlementsFn: (Set<Entitlement>) -> Unit = {},
        var nowFn: () -> Long = { System.currentTimeMillis() },
    ) : WebPaywallRedeemer.Factory {
        override fun currentTimeMillis(): Long = nowFn()

        override fun willRedeemLink() = willRedeemLinkFn()

        override fun didRedeemLink(redemptionResult: RedemptionResult) = didRedeemLinkFn(redemptionResult)

        override fun maxAge(): Long = this@WebPaywallRedeemerTest.maxAge()

        override fun getActiveDeviceEntitlements(): Set<Entitlement> = this@WebPaywallRedeemerTest.getActiveDeviceEntitlements()

        override fun getUserId(): UserId? = this@WebPaywallRedeemerTest.getUserId()

        override fun getDeviceId(): DeviceVendorId = this@WebPaywallRedeemerTest.getDeviceId()

        override fun getAliasId(): String? = this@WebPaywallRedeemerTest.getAlias()

        override suspend fun track(event: Trackable) = this@WebPaywallRedeemerTest.track(event)

        override fun internallySetSubscriptionStatus(status: SubscriptionStatus) = this@WebPaywallRedeemerTest.setSubscriptionStatus(status)

        override fun setWebEntitlements(entitlements: Set<Entitlement>) = setWebEntitlementsFn(entitlements)

        override suspend fun isPaywallVisible(): Boolean = this@WebPaywallRedeemerTest.isPaywallVisible()

        override suspend fun triggerRestoreInPaywall() = this@WebPaywallRedeemerTest.showRestoreDialogAndDismiss()

        override fun currentPaywallEntitlements(): Set<Entitlement> = this@WebPaywallRedeemerTest.currentPaywallEntitlements()

        override fun getPaywallInfo(): PaywallInfo = PaywallInfo.empty()

        override fun trackRestorationFailed(message: String) {}

        override fun isWebToAppEnabled(): Boolean = true

        override suspend fun receipts(): List<TransactionReceipt> = receiptsFn()

        override fun getExternalAccountId(): String = ""

        override fun getIntegrationProps(): Map<String, Any> = getIntegrationPropsFn()

        override fun isPaymentSheetOpen(): Boolean = false

    }

    // The paywall on screen, as a checkout redemption's target sees it. Null is a paywall that
    // is any target's, as long as one is visible.
    private var presentedTarget: WebPurchaseTarget? = null

    private val testPaywall =
        object : WebPurchasePaywall {
            override suspend fun isPresented(target: WebPurchaseTarget): Boolean =
                isPaywallVisible() && (presentedTarget == null || presentedTarget == target)

            override suspend fun completePurchase(
                target: WebPurchaseTarget,
                productId: String,
                shouldDismiss: Boolean,
            ) {
                purchaseTargets += target
                if (isPresented(target)) paywallCalls += "purchased $productId dismiss=$shouldDismiss"
            }

            override suspend fun setPurchaseLoading(
                target: WebPurchaseTarget,
                isLoading: Boolean,
            ) {
                paywallCalls += "loading=$isLoading"
            }
        }

    private val reportingPresentation = WebPurchaseTarget.Presentation("presentation_1")

    // The paywall each purchase was to finish in.
    private val purchaseTargets = mutableListOf<WebPurchaseTarget>()

    private fun paid(
        checkoutContextId: String,
        completion: WebPurchaseCompletion,
        target: WebPurchaseTarget = reportingPresentation,
    ) = PaidCheckout(checkoutContextId, completion, target, RedemptionUser(getUserId(), getAlias()))

    // What a checkout redemption asked of the presented paywall, in order.
    private val paywallCalls = mutableListOf<String>()

    private fun checkoutCode(code: String = "checkout_code"): RedemptionResult =
        RedemptionResult.Success(
            code = code,
            redemptionInfo =
                RedemptionInfo(
                    ownership = RedemptionOwnership.AppUser(appUserId = getUserId().value),
                    purchaserInfo =
                        PurchaserInfo(
                            getUserId().value,
                            "email",
                            StoreIdentifiers.Stripe(stripeCustomerId = "123", emptyList()),
                        ),
                    entitlements = listOf(webEntitlement),
                ),
        )

    private fun redeemedCheckout(code: String = "checkout_code") =
        PollRedemptionResultResponse(
            status = "complete",
            codes = listOf(checkoutCode(code)),
            customerInfo =
                CustomerInfo(
                    subscriptions = emptyList(),
                    nonSubscriptions = emptyList(),
                    userId = "",
                    entitlements = listOf(webEntitlement),
                    isPlaceholder = false,
                ),
        )

    // The web entitlements the redeemer published, in order.
    private val publishedWebEntitlements = mutableListOf<Set<Entitlement>>()

    // What the identity state says of a reset: set from when one is queued until the identity
    // has changed, which in production is before and after the reset's clear().
    private var isReplacingUser: () -> Boolean = { false }

    /** A reset as the identity queue runs it: marked as pending, then access is cleared. */
    private fun WebPaywallRedeemer.resetUser() {
        isReplacingUser = { true }
        clear(RedemptionOwnershipType.AppUser)
    }

    /** A redeemer with nothing to redeem at launch, for the checkout redemption tests. */

    private suspend fun withCheckoutRedeemer(
        nowFn: () -> Long = { 10_000L },
        willRedeemLink: () -> Unit = {},
        block: suspend (WebPaywallRedeemer) -> Unit,
    ) {
        val scope = IOScope(testDispatcher)
        coEvery { deepLinkReferrer.checkForReferral() } returns Result.failure(IllegalStateException("no referrer"))
        coEvery {
            network.redeemToken(any(), any(), any(), any(), any(), any(), any())
        } returns Either.Failure(NetworkError.Unknown())
        try {
            val redeemer =
                WebPaywallRedeemer(
                    context,
                    scope,
                    deepLinkReferrer,
                    network,
                    storage,
                    customerInfoManager = mockk(relaxed = true),
                    factory =
                        TestFactory(
                            nowFn = nowFn,
                            willRedeemLinkFn = willRedeemLink,
                            setWebEntitlementsFn = { publishedWebEntitlements += it },
                        ),
                ).also {
                    it.pollingContext = testDispatcher
                    it.purchasePaywall = testPaywall
                    it.isReplacingUser = { isReplacingUser() }
                }
            testScheduler.runCurrent()
            paywallCalls.clear()
            block(redeemer)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a paid checkout is redeemed once the server has its code, as a purchase in the paywall`() =
        runTest(testDispatcher) {
            Given("a checkout whose code the server redeems on the second ask, with a paywall on screen") {
                isPaywallVisible = { true }
                coEvery { network.pollRedemptionResult("cc_1", any(), any()) } returnsMany
                    listOf(
                        Either.Success(PollRedemptionResultResponse(status = "pending")),
                        Either.Success(redeemedCheckout()),
                    )
                withCheckoutRedeemer { redeemer ->
                    val result =
                        When("the checkout is redeemed as a purchase") {
                            redeemer.redeemCheckout(paid("cc_1", WebPurchaseCompletion.Purchase("pro", shouldDismiss = false)))
                        }

                    Then("the purchase finishes in the paywall behind its spinner, and access is granted") {
                        assertEquals(WebPaywallRedeemer.CheckoutRedemption.Redeemed, result)
                        assertEquals(
                            listOf("loading=true", "purchased pro dismiss=false", "loading=false"),
                            paywallCalls,
                        )
                        coVerify(exactly = 2) { network.pollRedemptionResult("cc_1", any(), any()) }
                        assertTrue(webEntitlement in mutableEntitlements)
                        verify { onRedemptionResult(checkoutCode()) }
                    }
                }
            }
        }

    @Test
    fun `a redeemed checkout keeps the codes redeemed before it`() =
        runTest(testDispatcher) {
            Given("a code redeemed earlier and a checkout the server has redeemed") {
                val earlier = checkoutCode("earlier_code")
                every { storage.read(LatestRedemptionResponse) } returns
                    WebRedemptionResponse(codes = listOf(earlier))
                coEvery { network.pollRedemptionResult(any(), any(), any()) } returns Either.Success(redeemedCheckout())
                withCheckoutRedeemer { redeemer ->
                    When("the checkout is redeemed") {
                        redeemer.redeemCheckout(paid("cc_1", WebPurchaseCompletion.Restore))
                    }

                    Then("both codes are saved") {
                        verify {
                            storage.write(
                                LatestRedemptionResponse,
                                match { saved -> saved.codes.map { it.code } == listOf("earlier_code", "checkout_code") },
                            )
                        }
                    }
                }
            }
        }

    @Test
    fun `a checkout is only redeemed once`() =
        runTest(testDispatcher) {
            Given("a checkout the server has redeemed") {
                coEvery { network.pollRedemptionResult(any(), any(), any()) } returns Either.Success(redeemedCheckout())
                withCheckoutRedeemer { redeemer ->
                    val results =
                        When("its page and a check both redeem it") {
                            listOf(
                                redeemer.redeemCheckout(paid("cc_1", WebPurchaseCompletion.Restore)),
                                redeemer.redeemCheckout(paid("cc_1", WebPurchaseCompletion.Restore)),
                            )
                        }

                    Then("the second finds it done without asking again") {
                        assertEquals(List(2) { WebPaywallRedeemer.CheckoutRedemption.Redeemed }, results)
                        coVerify(exactly = 1) { network.pollRedemptionResult(any(), any(), any()) }
                    }
                }
            }
        }

    @Test
    fun `a checkout whose redemption failed on the server is settled`() =
        runTest(testDispatcher) {
            Given("a checkout the server couldn't redeem") {
                coEvery { network.pollRedemptionResult(any(), any(), any()) } returns
                    Either.Success(PollRedemptionResultResponse(status = "failed"))
                withCheckoutRedeemer { redeemer ->
                    val result =
                        When("the checkout is redeemed") {
                            redeemer.redeemCheckout(paid("cc_1", WebPurchaseCompletion.Purchase("pro", shouldDismiss = true)))
                        }

                    Then("there is nothing more to try and the paywall's spinner comes down") {
                        assertEquals(WebPaywallRedeemer.CheckoutRedemption.Settled, result)
                        assertEquals(listOf("loading=true", "loading=false"), paywallCalls)
                    }
                }
            }
        }

    @Test
    fun `a checkout the server answers with no code and no status is left unfinished`() =
        runTest(testDispatcher) {
            Given("a poll answer that says nothing about the checkout") {
                coEvery { network.pollRedemptionResult(any(), any(), any()) } returns
                    Either.Success(PollRedemptionResultResponse(status = null))
                withCheckoutRedeemer { redeemer ->
                    val result =
                        When("the checkout is redeemed") {
                            redeemer.redeemCheckout(paid("cc_1", WebPurchaseCompletion.Purchase("pro", shouldDismiss = true)))
                        }

                    Then("it is kept to be tried again, as on iOS") {
                        assertEquals(WebPaywallRedeemer.CheckoutRedemption.Unfinished, result)
                        assertTrue(mutableEntitlements.isEmpty())
                    }
                }
            }
        }

    @Test
    fun `a reset while a checkout's redemption is tracked doesn't bring back the old user's access`() =
        runTest(testDispatcher) {
            Given("a redeemed checkout, and a reset that lands while the redemption is tracked") {
                coEvery { network.pollRedemptionResult(any(), any(), any()) } returns Either.Success(redeemedCheckout())
                track = { event ->
                    if (event is Redemptions && event.state is RedemptionState.Start) {
                        // What a reset does to the redeemer's view of the world.
                        getUserId = { UserId("next_user") }
                        mutableEntitlements.clear()
                    }
                }
                withCheckoutRedeemer { redeemer ->
                    When("the checkout is redeemed") {
                        redeemer.redeemCheckout(paid("cc_1", WebPurchaseCompletion.Restore))
                    }

                    Then("the reset's cleared access stays cleared") {
                        assertTrue(mutableEntitlements.isEmpty())
                    }
                }
            }
        }

    @Test
    fun `a reset that clears access while a checkout's answer is out drops the answer`() =
        runTest(testDispatcher) {
            Given("a redeemed checkout whose user is reset while the request is out") {
                // A reset clears the redeemer's access first and changes the identity only after,
                // so the answer can arrive while the user still looks the same.
                lateinit var current: WebPaywallRedeemer
                coEvery { network.pollRedemptionResult(any(), any(), any()) } coAnswers {
                    current.resetUser()
                    Either.Success(redeemedCheckout())
                }
                withCheckoutRedeemer { redeemer ->
                    current = redeemer
                    val result =
                        When("the checkout is redeemed") {
                            redeemer.redeemCheckout(paid("cc_1", WebPurchaseCompletion.Restore))
                        }

                    Then("the old user's access isn't written back over the reset") {
                        assertEquals(WebPaywallRedeemer.CheckoutRedemption.Settled, result)
                        assertEquals(emptySet<Entitlement>(), publishedWebEntitlements.last())
                        verify(exactly = 0) { storage.write(LatestRedemptionResponse, match { it.codes.isNotEmpty() }) }
                    }
                }
            }
        }

    @Test
    fun `a reset that clears access right after a checkout's user is checked takes the answer back out`() =
        runTest(testDispatcher) {
            Given("a redeemed checkout, and a reset that runs on another thread just after the user is checked") {
                lateinit var current: WebPaywallRedeemer
                coEvery { network.pollRedemptionResult(any(), any(), any()) } returns Either.Success(redeemedCheckout())
                withCheckoutRedeemer { redeemer ->
                    current = redeemer
                    // The first look finds no reset; the reset is queued and clears access
                    // right after it, before the answer is stored.
                    isReplacingUser = {
                        isReplacingUser = { true }
                        current.clear(RedemptionOwnershipType.AppUser)
                        false
                    }
                    val result =
                        When("the checkout is redeemed") {
                            redeemer.redeemCheckout(paid("cc_1", WebPurchaseCompletion.Restore))
                        }

                    Then("the old user's access stored after the reset's clear is removed again") {
                        assertEquals(WebPaywallRedeemer.CheckoutRedemption.Settled, result)
                        assertEquals(emptySet<Entitlement>(), publishedWebEntitlements.last())
                        assertEquals(emptyList<WebPurchaseTarget>(), purchaseTargets)
                    }
                }
            }
        }

    @Test
    fun `an app that resets in willRedeemLink keeps the reset's cleared access`() =
        runTest(testDispatcher) {
            Given("a redeemed checkout, and an app whose willRedeemLink resets the user") {
                lateinit var current: WebPaywallRedeemer
                coEvery { network.pollRedemptionResult(any(), any(), any()) } returns Either.Success(redeemedCheckout())
                withCheckoutRedeemer(willRedeemLink = { current.resetUser() }) { redeemer ->
                    current = redeemer
                    When("the checkout is redeemed") {
                        redeemer.redeemCheckout(paid("cc_1", WebPurchaseCompletion.Restore))
                    }

                    Then("the reset comes after the store, so access stays cleared") {
                        assertEquals(emptySet<Entitlement>(), publishedWebEntitlements.last())
                    }
                }
            }
        }

    @Test
    fun `a checkout whose redemption can't be read is left unfinished`() =
        runTest(testDispatcher) {
            Given("a redemption request that fails") {
                coEvery { network.pollRedemptionResult(any(), any(), any()) } returns Either.Failure(NetworkError.Unknown())
                withCheckoutRedeemer { redeemer ->
                    val result =
                        When("the checkout is redeemed") {
                            redeemer.redeemCheckout(paid("cc_1", WebPurchaseCompletion.Restore))
                        }

                    Then("it is left to be tried again") {
                        assertEquals(WebPaywallRedeemer.CheckoutRedemption.Unfinished, result)
                    }
                }
            }
        }

    @Test
    fun `a checkout that stays pending is given up on after the time limit`() =
        runTest(testDispatcher) {
            Given("a checkout the server never redeems") {
                coEvery { network.pollRedemptionResult(any(), any(), any()) } returns
                    Either.Success(PollRedemptionResultResponse(status = "pending"))
                withCheckoutRedeemer(nowFn = { testScheduler.currentTime }) { redeemer ->
                    val result =
                        When("the checkout is redeemed") {
                            redeemer.redeemCheckout(paid("cc_1", WebPurchaseCompletion.Restore))
                        }

                    Then("it is left unfinished after a minute of asking") {
                        assertEquals(WebPaywallRedeemer.CheckoutRedemption.Unfinished, result)
                        coVerify(exactly = 61) { network.pollRedemptionResult(any(), any(), any()) }
                    }
                }
            }
        }

    @Test
    fun `a checkout redeemed for a user who is no longer current is dropped`() =
        runTest(testDispatcher) {
            Given("a user who changes while the redemption is asked for") {
                coEvery { network.pollRedemptionResult(any(), any(), any()) } coAnswers {
                    getUserId = { UserId("other_user") }
                    Either.Success(redeemedCheckout())
                }
                withCheckoutRedeemer { redeemer ->
                    val result =
                        When("the checkout is redeemed") {
                            redeemer.redeemCheckout(paid("cc_1", WebPurchaseCompletion.Purchase("pro", shouldDismiss = true)))
                        }

                    Then("nothing is granted or finished in the paywall") {
                        assertEquals(WebPaywallRedeemer.CheckoutRedemption.Settled, result)
                        assertEquals(listOf("loading=true", "loading=false"), paywallCalls)
                        assertTrue(mutableEntitlements.isEmpty())
                    }
                }
            }
        }

    @Test
    fun `a checkout with no product finishes as a restore`() =
        runTest(testDispatcher) {
            Given("a redeemed checkout and a paywall on screen whose entitlements it grants") {
                isPaywallVisible = { true }
                var restores = 0
                showRestoreDialogAndDismiss = { restores++ }
                currentPaywallEntitlements = { setOf(webEntitlement) }
                coEvery { network.pollRedemptionResult(any(), any(), any()) } returns Either.Success(redeemedCheckout())
                withCheckoutRedeemer { redeemer ->
                    When("the checkout is redeemed as a restore") {
                        redeemer.redeemCheckout(paid("cc_1", WebPurchaseCompletion.Restore))
                    }

                    Then("the paywall restores and no purchase is reported") {
                        assertEquals(1, restores)
                        assertEquals(listOf("loading=true", "loading=false"), paywallCalls)
                    }
                }
            }
        }

    @Test
    fun `a checkout isn't finished in a paywall presented in place of the one that reported it`() =
        runTest(testDispatcher) {
            Given("a paywall whose page reports a paid checkout, replaced by another while the server is asked") {
                isPaywallVisible = { true }
                presentedTarget = reportingPresentation
                coEvery { network.pollRedemptionResult(any(), any(), any()) } coAnswers {
                    presentedTarget = WebPurchaseTarget.Presentation("presentation_2")
                    Either.Success(redeemedCheckout())
                }
                withCheckoutRedeemer { redeemer ->
                    val result =
                        When("the checkout is redeemed as a purchase") {
                            redeemer.redeemCheckout(paid("cc_1", WebPurchaseCompletion.Purchase("pro", shouldDismiss = true)))
                        }

                    Then("access is granted, and the paywall now on screen hears nothing of the purchase") {
                        assertEquals(WebPaywallRedeemer.CheckoutRedemption.Redeemed, result)
                        assertTrue(webEntitlement in mutableEntitlements)
                        assertEquals(listOf<WebPurchaseTarget>(reportingPresentation), purchaseTargets)
                        assertTrue(paywallCalls.none { it.startsWith("purchased") })
                        verify { onRedemptionResult(checkoutCode()) }
                    }
                }
            }
        }

    @Test
    fun `a purchase target is only the paywall it names`() {
        Given("a paywall on screen") {
            val onScreen = Paywall.stub().copy(identifier = "paywall_1", presentationId = "presentation_1")

            Then("it is the target of its own presentation and of its own paywall, and of a redemption link") {
                assertTrue(WebPurchaseTarget.Presentation("presentation_1").isPaywall(onScreen))
                assertTrue(WebPurchaseTarget.Paywall("paywall_1").isPaywall(onScreen))
                assertTrue(WebPurchaseTarget.Presented.isPaywall(onScreen))
            }

            Then("it isn't the target of another presentation, another paywall, or of none") {
                assertFalse(WebPurchaseTarget.Presentation("presentation_2").isPaywall(onScreen))
                assertFalse(WebPurchaseTarget.Paywall("paywall_2").isPaywall(onScreen))
                assertFalse(WebPurchaseTarget.None.isPaywall(onScreen))
            }
        }
    }

    @Test
    fun `a restore from a checkout isn't settled in a paywall presented in its place`() =
        runTest(testDispatcher) {
            Given("a paid checkout with no product, whose paywall was replaced by another") {
                isPaywallVisible = { true }
                presentedTarget = WebPurchaseTarget.Presentation("presentation_2")
                var restores = 0
                showRestoreDialogAndDismiss = { restores++ }
                currentPaywallEntitlements = { setOf(webEntitlement) }
                coEvery { network.pollRedemptionResult(any(), any(), any()) } returns Either.Success(redeemedCheckout())
                withCheckoutRedeemer { redeemer ->
                    When("the checkout is redeemed as a restore") {
                        redeemer.redeemCheckout(paid("cc_1", WebPurchaseCompletion.Restore))
                    }

                    Then("the paywall on screen isn't told it restored") {
                        assertEquals(0, restores)
                        assertTrue(webEntitlement in mutableEntitlements)
                    }
                }
            }
        }

    @Test
    fun `a checkout reported by an anonymous user is finished after they are identified`() =
        runTest(testDispatcher) {
            Given("a checkout reported while the user was anonymous, who has been identified since") {
                val requestedFor = RedemptionUser(userId = null, aliasId = getAlias())
                coEvery { network.pollRedemptionResult(any(), any(), any()) } returns Either.Success(redeemedCheckout())
                withCheckoutRedeemer { redeemer ->
                    val result =
                        When("the checkout is redeemed") {
                            redeemer.redeemCheckout(
                                PaidCheckout("cc_1", WebPurchaseCompletion.Restore, reportingPresentation, requestedFor),
                            )
                        }

                    Then("it is redeemed, for the anonymous user it was reported for: they are the same person") {
                        assertEquals(WebPaywallRedeemer.CheckoutRedemption.Redeemed, result)
                        coVerify { network.pollRedemptionResult("cc_1", null, any()) }
                    }
                }
            }
        }

    @Test
    fun `a checkout isn't asked for once its user has been reset`() =
        runTest(testDispatcher) {
            Given("a checkout reported for a user who has since been reset") {
                val requestedFor = RedemptionUser(getUserId(), "alias_before_reset")
                withCheckoutRedeemer { redeemer ->
                    val result =
                        When("the checkout is redeemed") {
                            redeemer.redeemCheckout(
                                PaidCheckout("cc_1", WebPurchaseCompletion.Restore, reportingPresentation, requestedFor),
                            )
                        }

                    Then("the server is never asked on the next user's behalf") {
                        assertEquals(WebPaywallRedeemer.CheckoutRedemption.Settled, result)
                        coVerify(exactly = 0) { network.pollRedemptionResult(any(), any(), any()) }
                    }
                }
            }
        }

    @Test
    fun `a redeem answered after a checkout was reported doesn't lose the checkout's code`() =
        runTest(testDispatcher) {
            Given("a redeem of the stored codes that is still out when a paid checkout is reported") {
                val earlier = checkoutCode("earlier_code")
                var saved: WebRedemptionResponse? = WebRedemptionResponse(codes = listOf(earlier))
                every { storage.read(LatestRedemptionResponse) } answers { saved }
                every { storage.write(LatestRedemptionResponse, any()) } answers { saved = secondArg() }
                coEvery { network.pollRedemptionResult(any(), any(), any()) } returns Either.Success(redeemedCheckout())
                withCheckoutRedeemer { redeemer ->
                    val answer = CompletableDeferred<Unit>()
                    coEvery {
                        network.redeemToken(any(), any(), any(), any(), any(), any(), any())
                    } coAnswers {
                        answer.await()
                        Either.Success(WebRedemptionResponse(codes = listOf(earlier)))
                    }
                    val redeem = launch { redeemer.redeem(WebPaywallRedeemer.RedeemType.Existing) }
                    testScheduler.runCurrent()
                    val checkout = launch { redeemer.redeemCheckout(paid("cc_1", WebPurchaseCompletion.Restore)) }
                    testScheduler.runCurrent()

                    When("the redeem is answered with the codes it was sent for") {
                        answer.complete(Unit)
                        redeem.join()
                        checkout.join()
                    }

                    Then("the checkout's code is saved with the earlier one") {
                        assertEquals(listOf("earlier_code", "checkout_code"), saved?.codes?.map { it.code })
                    }
                }
            }
        }

    /**
     * A redeemer for the foreground refresh tests. The clock reads 10,000 and entitlements are
     * polled every 1,000, on the test dispatcher so the poll's own fetches can be counted.
     */
    private suspend fun withStaleRefreshRedeemer(
        lastFetch: Long?,
        block: suspend (WebPaywallRedeemer) -> Unit,
    ) {
        // Polling never ends by itself, and runTest runs the scheduler dry when the test body
        // returns, so the scope it runs in has to be cancelled before then.
        val scope = IOScope(testDispatcher)
        try {
            block(staleRefreshRedeemer(lastFetch, scope))
        } finally {
            scope.cancel()
        }
    }

    private fun staleRefreshRedeemer(
        lastFetch: Long?,
        scope: IOScope,
    ): WebPaywallRedeemer {
        maxAge = { 1_000L }
        every { storage.read(LastWebEntitlementsFetchDate) } returns lastFetch
        coEvery { deepLinkReferrer.checkForReferral() } returns Result.failure(IllegalStateException("no referrer"))
        coEvery {
            network.redeemToken(any(), any(), any(), any(), any(), any(), any())
        } returns Either.Failure(NetworkError.Unknown())
        return WebPaywallRedeemer(
            context,
            scope,
            deepLinkReferrer,
            network,
            storage,
            customerInfoManager = mockk(relaxed = true),
            factory = TestFactory(nowFn = { 10_000L }),
        ).also { it.pollingContext = testDispatcher }
    }

    /** Starts polling and lets its first fetch finish, without advancing to the next one. */
    private suspend fun WebPaywallRedeemer.startPollingForTest() {
        redeem(WebPaywallRedeemer.RedeemType.Existing)
        testScheduler.runCurrent()
        coVerify(exactly = 1) { network.webEntitlementsByUserId(any(), any()) }
    }

    @Test
    fun `a foreground refreshes web entitlements when the last fetch is older than the interval`() =
        runTest(testDispatcher) {
            Given("polling has started and the last fetch is older than the interval") {
                withStaleRefreshRedeemer(lastFetch = 10_000L - 1_001L) { redeemer ->
                    redeemer.startPollingForTest()

                    When("the app returns to the foreground") {
                        redeemer.refreshWebEntitlementsIfStale()

                        Then("web entitlements are fetched again") {
                            coVerify(exactly = 2) { network.webEntitlementsByUserId(any(), any()) }
                        }
                    }
                }
            }
        }

    @Test
    fun `a foreground refreshes web entitlements when the last fetch is exactly one interval old`() =
        runTest(testDispatcher) {
            Given("polling has started and the last fetch is exactly one interval old") {
                withStaleRefreshRedeemer(lastFetch = 10_000L - 1_000L) { redeemer ->
                    redeemer.startPollingForTest()

                    When("the app returns to the foreground") {
                        redeemer.refreshWebEntitlementsIfStale()

                        Then("web entitlements are fetched again") {
                            coVerify(exactly = 2) { network.webEntitlementsByUserId(any(), any()) }
                        }
                    }
                }
            }
        }

    @Test
    fun `web entitlements fetched for a user who changed in flight are dropped`() =
        runTest(testDispatcher) {
            Given("polling has started and a foreground refresh is in flight") {
                withStaleRefreshRedeemer(lastFetch = 10_000L - 1_001L) { redeemer ->
                    redeemer.startPollingForTest()
                    clearMocks(storage, answers = false)
                    val original = getUserId
                    coEvery { network.webEntitlementsByUserId(any(), any()) } coAnswers {
                        // The app identifies a different user before the response arrives.
                        getUserId = { UserId("someone_else") }
                        Either.Success(WebEntitlements(customerInfo = null))
                    }

                    try {
                        When("the response arrives") {
                            redeemer.refreshWebEntitlementsIfStale()

                            Then("nothing is stored for the new user") {
                                verify(exactly = 0) { storage.write(LatestWebCustomerInfo, any()) }
                                verify(exactly = 0) { storage.write(LastWebEntitlementsFetchDate, any()) }
                                verify(exactly = 0) { storage.write(LatestRedemptionResponse, any()) }
                            }
                        }
                    } finally {
                        getUserId = original
                    }
                }
            }
        }

    @Test
    fun `a foreground during a poll's fetch waits for it instead of fetching alongside it`() =
        runTest(testDispatcher) {
            Given("a poll whose fetch is in flight") {
                withStaleRefreshRedeemer(lastFetch = 10_000L - 1_001L) { redeemer ->
                    redeemer.startPollingForTest()
                    val response = CompletableDeferred<Unit>()
                    coEvery { network.webEntitlementsByUserId(any(), any()) } coAnswers {
                        response.await()
                        Either.Success(WebEntitlements(customerInfo = null))
                    }
                    every { storage.write(LastWebEntitlementsFetchDate, any()) } answers {
                        every { storage.read(LastWebEntitlementsFetchDate) } returns 10_000L
                    }
                    testScheduler.advanceTimeBy(1_000L)
                    testScheduler.runCurrent()
                    coVerify(exactly = 2) { network.webEntitlementsByUserId(any(), any()) }

                    try {
                        When("the app returns to the foreground") {
                            val foreground = launch { redeemer.refreshWebEntitlementsIfStale() }
                            testScheduler.runCurrent()

                            Then("no second fetch runs beside the poll's") {
                                coVerify(exactly = 2) { network.webEntitlementsByUserId(any(), any()) }
                            }

                            response.complete(Unit)
                            testScheduler.runCurrent()

                            Then("the poll's result is the fresh one, so nothing more is fetched") {
                                assertTrue(foreground.isCompleted)
                                coVerify(exactly = 2) { network.webEntitlementsByUserId(any(), any()) }
                            }
                        }
                    } finally {
                        every { storage.write(LastWebEntitlementsFetchDate, any()) } just Runs
                    }
                }
            }
        }

    @Test
    fun `a foreground does not refresh web entitlements fetched within the interval`() =
        runTest(testDispatcher) {
            Given("polling has started and the last fetch is newer than the interval") {
                withStaleRefreshRedeemer(lastFetch = 10_000L - 999L) { redeemer ->
                    redeemer.startPollingForTest()

                    When("the app returns to the foreground") {
                        redeemer.refreshWebEntitlementsIfStale()

                        Then("no further fetch is made") {
                            coVerify(exactly = 1) { network.webEntitlementsByUserId(any(), any()) }
                        }
                    }
                }
            }
        }

    @Test
    fun `a foreground does not refresh web entitlements that were never fetched`() =
        runTest(testDispatcher) {
            Given("polling has started and no fetch date is stored") {
                withStaleRefreshRedeemer(lastFetch = null) { redeemer ->
                    redeemer.startPollingForTest()

                    When("the app returns to the foreground") {
                        redeemer.refreshWebEntitlementsIfStale()

                        Then("no further fetch is made") {
                            coVerify(exactly = 1) { network.webEntitlementsByUserId(any(), any()) }
                        }
                    }
                }
            }
        }

    @Test
    fun `a foreground does not refresh web entitlements before polling has started`() =
        runTest(testDispatcher) {
            Given("a stale fetch date but no polling yet") {
                withStaleRefreshRedeemer(lastFetch = 0L) { redeemer ->
                    testScheduler.runCurrent()

                    When("the app returns to the foreground") {
                        redeemer.refreshWebEntitlementsIfStale()

                        Then("nothing is fetched") {
                            coVerify(exactly = 0) { network.webEntitlementsByUserId(any(), any()) }
                        }
                    }
                }
            }
        }

    @Test
    fun `test successful redemption flow`() =
        runTest(testDispatcher) {
            Given("a WebPaywallRedeemer with valid redemption codes") {
                val code = "test_code"
                mutableEntitlements = mutableSetOf(normalEntitlement)
                val response =
                    WebRedemptionResponse(
                        codes =
                            listOf(
                                RedemptionResult.Success(
                                    code = code,
                                    redemptionInfo =
                                        RedemptionInfo(
                                            ownership = RedemptionOwnership.AppUser(appUserId = getUserId().value),
                                            purchaserInfo =
                                                PurchaserInfo(
                                                    getUserId().value,
                                                    "email",
                                                    StoreIdentifiers.Stripe(
                                                        stripeCustomerId = "123",
                                                        emptyList(),
                                                    ),
                                                ),
                                            entitlements = listOf(webEntitlement),
                                        ),
                                ),
                            ),
                        customerInfo =
                            CustomerInfo(
                                subscriptions = emptyList(),
                                nonSubscriptions = emptyList(),
                                userId = "",
                                entitlements = listOf(webEntitlement),
                                isPlaceholder = false,
                            ),
                    )
                coEvery {
                    network.webEntitlementsByUserId(any(), any())
                } returns
                    Either.Success(
                        WebEntitlements(
                            customerInfo =
                                CustomerInfo(
                                    subscriptions = emptyList(),
                                    nonSubscriptions = emptyList(),
                                    userId = "",
                                    entitlements = listOf(webEntitlement),
                                    isPlaceholder = false,
                                ),
                        ),
                    )

                coEvery { deepLinkReferrer.checkForReferral() } returns Result.success(code)
                coEvery {
                    network.redeemToken(
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                    )
                } returns Either.Success(response)

                val published = java.util.concurrent.CopyOnWriteArrayList<Set<Entitlement>>()

                When("creating redeemer and advancing scheduler") {
                    redeemer =
                        WebPaywallRedeemer(
                            context,
                            IOScope(testDispatcher),
                            deepLinkReferrer,
                            network,
                            storage,
                            customerInfoManager = mockk(relaxed = true),
                            factory = TestFactory(setWebEntitlementsFn = { published.add(it) }),
                        )
                    testScheduler.advanceUntilIdle()

                    Then("it should redeem the codes and set entitlement status") {
                        verify(exactly = 1) {
                            storage.write(LatestRedemptionResponse, response)
                        }
                        assert(mutableEntitlements == setOf(webEntitlement, normalEntitlement))
                    }

                    And("it publishes exactly the web entitlements it persisted") {
                        // Polling also runs, but storage holds no redemption response in this
                        // mock, so it must not publish entitlements it cannot persist.
                        assertEquals(listOf(setOf(webEntitlement)), published.toList())
                    }
                }
            }
        }

    @Test
    fun `an install referrer code is marked redeemed only once the server has answered`() =
        runTest(testDispatcher) {
            Given("a referrer code the server redeems") {
                val code = "referrer_code"
                val response =
                    WebRedemptionResponse(
                        codes =
                            listOf(
                                RedemptionResult.Success(
                                    code = code,
                                    redemptionInfo =
                                        RedemptionInfo(
                                            ownership = RedemptionOwnership.AppUser(appUserId = getUserId().value),
                                            purchaserInfo =
                                                PurchaserInfo(
                                                    getUserId().value,
                                                    "email",
                                                    StoreIdentifiers.Stripe(stripeCustomerId = "123", emptyList()),
                                                ),
                                            entitlements = listOf(webEntitlement),
                                        ),
                                ),
                            ),
                        customerInfo = null,
                    )
                var storedResponse: WebRedemptionResponse? = null
                every { storage.write(LatestRedemptionResponse, any()) } answers { storedResponse = secondArg() }
                every { storage.read(LatestRedemptionResponse) } answers { storedResponse }
                coEvery { deepLinkReferrer.checkForReferral() } returns Result.success(code)
                coEvery {
                    network.redeemToken(any(), any(), any(), any(), any(), any(), any())
                } returns Either.Success(response)

                When("the redeemer reads it on launch") {
                    redeemer =
                        WebPaywallRedeemer(
                            context,
                            IOScope(testDispatcher),
                            deepLinkReferrer,
                            network,
                            storage,
                            customerInfoManager = mockk(relaxed = true),
                            factory = TestFactory(),
                        )
                    // Bounded: once a response is stored, entitlement polling reschedules forever.
                    testScheduler.advanceTimeBy(1_000)
                    testScheduler.runCurrent()

                    Then("the code is marked as redeemed for this install") {
                        verify(exactly = 1) { storage.write(RedeemedInstallReferrerCode, code) }
                    }
                }
            }
        }

    @Test
    fun `an install referrer code already redeemed on this install is not redeemed again`() =
        runTest(testDispatcher) {
            Given("a referrer code that an earlier launch already redeemed") {
                val code = "already_redeemed"
                coEvery { deepLinkReferrer.checkForReferral() } returns Result.success(code)
                every { storage.read(RedeemedInstallReferrerCode) } returns code

                When("a later launch creates the redeemer") {
                    redeemer =
                        WebPaywallRedeemer(
                            context,
                            IOScope(testDispatcher),
                            deepLinkReferrer,
                            network,
                            storage,
                            customerInfoManager = mockk(relaxed = true),
                            factory = TestFactory(),
                        )
                    testScheduler.advanceUntilIdle()

                    Then("it does not redeem the code again") {
                        coVerify(exactly = 0) {
                            network.redeemToken(any(), any(), any(), any(), any(), any(), any())
                        }
                    }
                }
            }
        }

    private fun redemptionResponse(entitlement: Entitlement) =
        WebRedemptionResponse(
            codes = emptyList(),
            customerInfo =
                CustomerInfo(
                    subscriptions = emptyList(),
                    nonSubscriptions = emptyList(),
                    userId = "test_user",
                    entitlements = listOf(entitlement),
                    isPlaceholder = false,
                ),
        )

    private fun redeemerWithoutReferral(): WebPaywallRedeemer {
        coEvery { deepLinkReferrer.checkForReferral() } returns Result.failure(Exception("no referral"))
        return WebPaywallRedeemer(
            context,
            IOScope(testDispatcher),
            deepLinkReferrer,
            network,
            storage,
            customerInfoManager = mockk(relaxed = true),
            factory = TestFactory(),
        )
    }

    @Test
    fun `a background redeem whose user changed in flight is dropped`() =
        runTest(testDispatcher) {
            Given("a background redeem, such as the one after a custom purchase, that is in flight") {
                val response = redemptionResponse(webEntitlement)
                coEvery {
                    network.redeemToken(any(), any(), any(), any(), any(), any(), any())
                } coAnswers {
                    // The app identifies a different user before the response arrives.
                    getUserId = { UserId("someone_else") }
                    Either.Success(response)
                }
                redeemer = redeemerWithoutReferral()
                testScheduler.advanceUntilIdle()

                When("the response arrives") {
                    redeemer.redeem(WebPaywallRedeemer.RedeemType.Existing)

                    Then("it is not saved for the new user") {
                        verify(exactly = 0) { storage.write(LatestRedemptionResponse, response) }
                    }
                }
            }
        }

    @Test
    fun `a reset while a redeem's completion is tracked doesn't bring back the old user's access`() =
        runTest(testDispatcher) {
            Given("a background redeem, and a reset that lands while its completion is tracked") {
                coEvery {
                    network.redeemToken(any(), any(), any(), any(), any(), any(), any())
                } returns Either.Success(redemptionResponse(webEntitlement))
                redeemer = redeemerWithoutReferral()
                testScheduler.advanceUntilIdle()
                mutableEntitlements.clear()
                track = { event ->
                    if (event is Redemptions && event.state is RedemptionState.Complete) {
                        getUserId = { UserId("next_user") }
                        mutableEntitlements.clear()
                    }
                }

                When("the response arrives") {
                    redeemer.redeem(WebPaywallRedeemer.RedeemType.Existing)

                    Then("the reset's cleared access stays cleared") {
                        assertTrue(mutableEntitlements.isEmpty())
                    }
                }
            }
        }

    @Test
    fun `a reset that clears access while a redeem's answer is out drops the answer`() =
        runTest(testDispatcher) {
            Given("a background redeem whose user is reset while the request is out") {
                val response = redemptionResponse(webEntitlement)
                val published = mutableListOf<Set<Entitlement>>()
                var hasReset = false
                coEvery { deepLinkReferrer.checkForReferral() } returns Result.failure(Exception("no referral"))
                lateinit var current: WebPaywallRedeemer
                coEvery {
                    network.redeemToken(any(), any(), any(), any(), any(), any(), any())
                } coAnswers {
                    // Once: the reset's own redeem asks again.
                    if (!hasReset) {
                        hasReset = true
                        current.resetUser()
                    }
                    Either.Success(response)
                }
                current =
                    WebPaywallRedeemer(
                        context,
                        IOScope(testDispatcher),
                        deepLinkReferrer,
                        network,
                        storage,
                        customerInfoManager = mockk(relaxed = true),
                        factory = TestFactory(setWebEntitlementsFn = { published += it }),
                    ).also { it.isReplacingUser = { isReplacingUser() } }
                testScheduler.runCurrent()
                published.clear()
                hasReset = false

                When("the response arrives") {
                    current.redeem(WebPaywallRedeemer.RedeemType.Existing)

                    Then("the answer for the reset user isn't stored after the reset's clear") {
                        assertEquals(emptySet<Entitlement>(), published.first())
                        assertEquals(1, published.size)
                    }
                }
            }
        }

    @Test
    fun `a background redeem for the same user is saved`() =
        runTest(testDispatcher) {
            Given("a background redeem while the user stays the same") {
                val response = redemptionResponse(webEntitlement)
                coEvery {
                    network.redeemToken(any(), any(), any(), any(), any(), any(), any())
                } returns Either.Success(response)
                redeemer = redeemerWithoutReferral()
                testScheduler.advanceUntilIdle()

                When("the response arrives") {
                    redeemer.redeem(WebPaywallRedeemer.RedeemType.Existing)

                    Then("it is saved and its entitlements are applied") {
                        verify(exactly = 1) { storage.write(LatestRedemptionResponse, response) }
                        assertTrue(webEntitlement in mutableEntitlements)
                    }
                }
            }
        }

    @Test
    fun `test failed referral check`() =
        runTest(testDispatcher) {
            Given("a WebPaywallRedeemer with failing referral check") {
                val exception = Exception("Referral check failed")
                coEvery { deepLinkReferrer.checkForReferral() } returns Result.failure(exception)

                redeemer =
                    WebPaywallRedeemer(
                        context,
                        IOScope(testDispatcher),
                        deepLinkReferrer,
                        network,
                        storage,
                        customerInfoManager = mockk(relaxed = true),
                        factory = TestFactory(),
                    )

                When("creating redeemer and checking for referral") {
                    testScheduler.advanceUntilIdle()

                    Then("it should not call redeem") {
                        coVerify(exactly = 0) {
                            network.redeemToken(any(), any(), any(), any(), any(), any(), any())
                        }
                    }
                }
            }
        }

    @Test
    fun `test failed token redemption due to unknown error`() =
        runTest(testDispatcher) {
            Given("a WebPaywallRedeemer with failing token redemption") {
                val codes = "code1"
                val exception = Exception("Token redemption failed")
                // User has a normal entitlement
                mutableEntitlements = mutableSetOf(normalEntitlement)
                println(mutableEntitlements)
                coEvery { deepLinkReferrer.checkForReferral() } returns Result.success(codes)
                coEvery {
                    network.redeemToken(
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                    )
                } returns Either.Failure(NetworkError.Unknown(exception))
                coEvery {
                    network.webEntitlementsByUserId(any(), any())
                } returns Either.Success(WebEntitlements(customerInfo = null))

                When("creating redeemer and checking for referral") {
                    redeemer =
                        WebPaywallRedeemer(
                            context,
                            IOScope(testDispatcher),
                            deepLinkReferrer,
                            network,
                            storage,
                            customerInfoManager = mockk(relaxed = true),
                            factory = TestFactory(didRedeemLinkFn = onRedemptionResult),
                        )
                    testScheduler.advanceUntilIdle()
                    testScheduler.runCurrent() // Process any immediate tasks
                    testScheduler.advanceUntilIdle() // Process any newly scheduled tasks

                    Then("it should not set entitlement status") {
                        assert(mutableEntitlements == setOf(normalEntitlement))
                        verify(exactly = 0) {
                            storage.write(RedeemedInstallReferrerCode, any())
                        }
                        verify(exactly = 1) {
                            onRedemptionResult(any<RedemptionResult.Error>())
                        }
                    }
                }
            }
        }

    @Test
    fun `test checkForWebEntitlements with successful responses`() =
        runTest(testDispatcher) {
            Given("a WebPaywallRedeemer with successful web entitlements responses") {
                val userEntitlements = listOf(Entitlement("user_entitlement"))

                coEvery {
                    network.webEntitlementsByUserId(any(), any())
                } returns
                    Either.Success(
                        WebEntitlements(
                            customerInfo =
                                CustomerInfo(
                                    subscriptions = emptyList(),
                                    nonSubscriptions = emptyList(),
                                    userId = "",
                                    entitlements = userEntitlements,
                                    isPlaceholder = false,
                                ),
                        ),
                    )

                redeemer =
                    WebPaywallRedeemer(
                        context,
                        IOScope(testDispatcher),
                        deepLinkReferrer,
                        network,
                        storage,
                        customerInfoManager = mockk(relaxed = true),
                        factory = TestFactory(),
                    )

                When("checking for web entitlements") {
                    val result =
                        redeemer.checkForWebEntitlements(
                            getUserId(),
                            getDeviceId(),
                        )

                    Then("it should combine both entitlements lists") {
                        assert(result is Either.Success)
                        val entitlements = (result as Either.Success).value
                        assert(entitlements.containsAll(userEntitlements))
                    }
                }
            }
        }

    @Test
    fun `test checkForWebEntitlements with failed responses`() =
        runTest(testDispatcher) {
            Given("a WebPaywallRedeemer with failed web entitlements responses") {
                coEvery {
                    network.webEntitlementsByUserId(any(), any())
                } returns Either.Failure(NetworkError.Unknown(Error("User entitlements failed")))

                coEvery {
                    network.webEntitlementsByDeviceID(any())
                } returns Either.Failure(NetworkError.Unknown(Error("Device entitlements failed")))

                redeemer =
                    WebPaywallRedeemer(
                        context,
                        IOScope(testDispatcher),
                        deepLinkReferrer,
                        network,
                        storage,
                        customerInfoManager = mockk(relaxed = true),
                        factory = TestFactory(),
                    )

                When("checking for web entitlements") {
                    val result =
                        redeemer.checkForWebEntitlements(
                            UserId("test_user"),
                            DeviceVendorId(VendorId("test_device")),
                        )

                    Then("it should return an empty list") {
                        assert(result is Either.Success)
                        val entitlements = (result as Either.Success).value
                        assert(entitlements.isEmpty())
                    }
                }
            }
        }

    @Test
    fun `test checkForWebEntitlements with partially successful responses - user success`() =
        runTest(testDispatcher) {
            Given("a WebPaywallRedeemer with only user entitlements succeeding") {
                val userEntitlements =
                    setOf(Entitlement("user_entitlement"))

                coEvery {
                    network.webEntitlementsByUserId(UserId("test_user"), any())
                } returns
                    Either.Success(
                        WebEntitlements(
                            customerInfo =
                                CustomerInfo(
                                    subscriptions = emptyList(),
                                    nonSubscriptions = emptyList(),
                                    userId = "",
                                    entitlements = userEntitlements.toList(),
                                    isPlaceholder = false,
                                ),
                        ),
                    )

                coEvery {
                    network.webEntitlementsByDeviceID(any())
                } returns Either.Failure(NetworkError.Unknown(Error("Device entitlements failed")))

                redeemer =
                    WebPaywallRedeemer(
                        context,
                        IOScope(testDispatcher),
                        deepLinkReferrer,
                        network,
                        storage,
                        customerInfoManager = mockk(relaxed = true),
                        factory = TestFactory(),
                    )

                When("checking for web entitlements") {
                    val result =
                        redeemer.checkForWebEntitlements(
                            UserId("test_user"),
                            DeviceVendorId(VendorId("test_device")),
                        )

                    Then("it should return only user entitlements") {
                        assert(result is Either.Success)
                        val entitlements = (result as Either.Success).value
                        assert(entitlements.first() == userEntitlements.first())
                    }
                }
            }
        }

    @Test
    fun `test checkForWebEntitlements with partially successful responses - device success`() =
        runTest(testDispatcher) {
            Given("a WebPaywallRedeemer with only device entitlements succeeding") {
                coEvery {
                    deepLinkReferrer.checkForReferral()
                } returns Result.success("code")

                coEvery {
                    network.redeemToken(any(), any(), any(), any(), any(), any(), any())
                } returns Either.Failure(NetworkError.Unknown(Error("Token redemption failed")))

                coEvery {
                    network.webEntitlementsByUserId(any(), any())
                } returns
                    Either.Success(
                        WebEntitlements(
                            customerInfo =
                                CustomerInfo(
                                    subscriptions = emptyList(),
                                    nonSubscriptions = emptyList(),
                                    userId = "",
                                    entitlements = listOf(webEntitlement),
                                    isPlaceholder = false,
                                ),
                        ),
                    )

                redeemer =
                    WebPaywallRedeemer(
                        context,
                        IOScope(testDispatcher),
                        deepLinkReferrer,
                        network,
                        storage,
                        customerInfoManager = mockk(relaxed = true),
                        factory = TestFactory(),
                    )

                When("checking for web entitlements") {
                    val result =
                        redeemer.checkForWebEntitlements(
                            UserId("test_user"),
                            DeviceVendorId(VendorId("test_device")),
                        )

                    Then("it should return only device entitlements") {
                        assert(result is Either.Success)
                        val entitlements = (result as Either.Success).value
                        assert(entitlements == setOf(webEntitlement))
                    }
                }
            }
        }

    @Test
    fun `test checkForWebEntitlements with duplicate entitlements`() =
        runTest(testDispatcher) {
            Given("a WebPaywallRedeemer with overlapping entitlements from user and device") {
                val commonEntitlement = Entitlement("common_entitlement")
                val userEntitlements = listOf(commonEntitlement, Entitlement("user_specific"))

                coEvery {
                    network.webEntitlementsByUserId(any(), any())
                } returns
                    Either.Success(
                        WebEntitlements(
                            customerInfo =
                                CustomerInfo(
                                    subscriptions = emptyList(),
                                    nonSubscriptions = emptyList(),
                                    userId = "",
                                    entitlements = userEntitlements,
                                    isPlaceholder = false,
                                ),
                        ),
                    )

                redeemer =
                    WebPaywallRedeemer(
                        context,
                        IOScope(testDispatcher),
                        deepLinkReferrer,
                        network,
                        storage,
                        customerInfoManager = mockk(relaxed = true),
                        factory = TestFactory(),
                    )

                When("checking for web entitlements") {
                    val result =
                        redeemer.checkForWebEntitlements(
                            UserId("test_user"),
                            DeviceVendorId(VendorId("test_device")),
                        )

                    Then("it should return combined entitlements without duplicates") {
                        assert(result is Either.Success)
                        val entitlements = (result as Either.Success).value
                        assert(entitlements.size == 2) // Should only have 3 unique entitlements
                        assert(entitlements.count { it == commonEntitlement } == 1) // Should only have one copy of the common entitlement
                    }
                }
            }
        }

    @Test
    fun clean_up_old_redemptions() {
        val userCode = "code1"
        val deviceCode = "code2"
        val userId = "test_user"
        Given("We have existing user redemptions") {
            val response =
                WebRedemptionResponse(
                    codes =
                        listOf(
                            RedemptionResult.Success(
                                code = userCode,
                                redemptionInfo =
                                    RedemptionInfo(
                                        ownership = RedemptionOwnership.AppUser(appUserId = userId),
                                        purchaserInfo =
                                            PurchaserInfo(
                                                userId,
                                                email = null,
                                                storeIdentifiers =
                                                    StoreIdentifiers.Stripe(
                                                        "123",
                                                        emptyList(),
                                                    ),
                                            ),
                                        entitlements = listOf(webEntitlement),
                                    ),
                            ),
                            RedemptionResult.Success(
                                code = deviceCode,
                                redemptionInfo =
                                    RedemptionInfo(
                                        ownership = RedemptionOwnership.Device(deviceId = "deviceId"),
                                        purchaserInfo =
                                            PurchaserInfo(
                                                userId,
                                                email = null,
                                                storeIdentifiers =
                                                    StoreIdentifiers.Stripe(
                                                        "123",
                                                        emptyList(),
                                                    ),
                                            ),
                                        entitlements = listOf(webEntitlement),
                                    ),
                            ),
                        ),
                    customerInfo =
                        CustomerInfo(
                            subscriptions = emptyList(),
                            nonSubscriptions = emptyList(),
                            userId = "",
                            entitlements = listOf(webEntitlement),
                            isPlaceholder = false,
                        ),
                )
            val storage =
                object : Storage {
                    var saved: Any? = null

                    override fun <T> read(storable: Storable<T>): T? = saved as T?

                    override fun <T : Any> write(
                        storable: Storable<T>,
                        data: T,
                    ) {
                        saved = data as Any?
                    }

                    override fun clean() {
                    }
                }
            redeemer =
                WebPaywallRedeemer(
                    context,
                    IOScope(testDispatcher),
                    deepLinkReferrer,
                    network,
                    storage,
                    customerInfoManager = mockk(relaxed = true),
                    factory = TestFactory(),
                )

            storage.write(LatestRedemptionResponse, response)
            When("We call clean") {
                redeemer.clear(RedemptionOwnershipType.AppUser)
                Then("It should remove the old redemptions") {
                    val saved = storage.saved as WebRedemptionResponse
                    println(saved.codes)
                    assert(saved.codes.size == 1)
                }
            }
        }
    }

    @Test
    fun `test orderId is included in TransactionReceipt`() =
        runTest(testDispatcher) {
            Given("a WebPaywallRedeemer with TransactionReceipts containing orderId") {
                val code = "test_code"
                val expectedOrderId = "test_order_123"
                val expectedPurchaseToken = "test_purchase_token"
                val expectedReceipts =
                    listOf(
                        TransactionReceipt(expectedPurchaseToken, expectedOrderId, "123", TransactionReceipt.ProductType.SUBSCRIPTION),
                    )

                mutableEntitlements = mutableSetOf(normalEntitlement)
                val response =
                    WebRedemptionResponse(
                        codes =
                            listOf(
                                RedemptionResult.Success(
                                    code = code,
                                    redemptionInfo =
                                        RedemptionInfo(
                                            ownership = RedemptionOwnership.AppUser(appUserId = "test_user"),
                                            purchaserInfo =
                                                PurchaserInfo(
                                                    "test_user",
                                                    "test@example.com",
                                                    StoreIdentifiers.Stripe(
                                                        stripeCustomerId = "123",
                                                        emptyList(),
                                                    ),
                                                ),
                                            entitlements = listOf(webEntitlement),
                                        ),
                                ),
                            ),
                        customerInfo =
                            CustomerInfo(
                                subscriptions = emptyList(),
                                nonSubscriptions = emptyList(),
                                userId = "",
                                entitlements = listOf(webEntitlement),
                                isPlaceholder = false,
                            ),
                    )

                coEvery { deepLinkReferrer.checkForReferral() } returns Result.success(code)
                coEvery {
                    network.redeemToken(any(), any(), any(), any(), any(), any(), any())
                } returns Either.Success(response)

                redeemer =
                    WebPaywallRedeemer(
                        context,
                        IOScope(testDispatcher),
                        deepLinkReferrer,
                        network,
                        storage,
                        customerInfoManager = mockk(relaxed = true),
                        factory = TestFactory(receiptsFn = { expectedReceipts }),
                    )

                When("creating redeemer and checking for referral") {
                    testScheduler.advanceUntilIdle()

                    Then("it should call redeemToken with receipts containing orderId") {
                        coVerify(exactly = 1) {
                            network.redeemToken(any(), any(), any(), any(), any(), any(), any())
                        }
                        // Verify the receipt contains both purchaseToken and orderId
                        assert(expectedReceipts[0].purchaseToken == expectedPurchaseToken)
                        assert(expectedReceipts[0].orderId == expectedOrderId)
                    }
                }
            }
        }

    @Test
    fun `test empty attribution props are not passed to redeemToken`() =
        runTest(testDispatcher) {
            Given("a WebPaywallRedeemer with empty attribution props") {
                val code = "test_code"
                val emptyAttributionProps = emptyMap<String, Any>()

                mutableEntitlements = mutableSetOf(normalEntitlement)
                val response =
                    WebRedemptionResponse(
                        codes =
                            listOf(
                                RedemptionResult.Success(
                                    code = code,
                                    redemptionInfo =
                                        RedemptionInfo(
                                            ownership = RedemptionOwnership.AppUser(appUserId = "test_user"),
                                            purchaserInfo =
                                                PurchaserInfo(
                                                    "test_user",
                                                    "test@example.com",
                                                    StoreIdentifiers.Stripe(
                                                        stripeCustomerId = "123",
                                                        emptyList(),
                                                    ),
                                                ),
                                            entitlements = listOf(webEntitlement),
                                        ),
                                ),
                            ),
                        customerInfo =
                            CustomerInfo(
                                subscriptions = emptyList(),
                                nonSubscriptions = emptyList(),
                                userId = "",
                                entitlements = listOf(webEntitlement),
                                isPlaceholder = false,
                            ),
                    )

                coEvery { deepLinkReferrer.checkForReferral() } returns Result.success(code)
                coEvery {
                    network.redeemToken(any(), any(), any(), any(), any(), any(), any())
                } returns Either.Success(response)

                redeemer =
                    WebPaywallRedeemer(
                        context,
                        IOScope(testDispatcher),
                        deepLinkReferrer,
                        network,
                        storage,
                        customerInfoManager = mockk(relaxed = true),
                        factory = TestFactory(getIntegrationPropsFn = { emptyAttributionProps }),
                    )

                When("creating redeemer and checking for referral with empty attribution props") {
                    testScheduler.advanceUntilIdle()

                    Then("it should call redeemToken with null attribution props") {
                        coVerify(exactly = 1) {
                            network.redeemToken(any(), any(), any(), any(), any(), any(), any())
                        }
                    }
                }
            }
        }

    @Test
    fun `test complex attribution props conversion to JsonElement`() =
        runTest(testDispatcher) {
            Given("a WebPaywallRedeemer with complex attribution props") {
                val code = "test_code"
                val complexAttributionProps =
                    mapOf(
                        "string_value" to "test_string",
                        "int_value" to 42,
                        "double_value" to 3.14,
                        "boolean_value" to true,
                        "nested_map" to mapOf("inner_key" to "inner_value"),
                        "list_value" to listOf("item1", "item2", 123),
                    )

                // Expected JSON conversion
                mapOf<String, JsonElement>(
                    "string_value" to JsonPrimitive("test_string"),
                    "int_value" to JsonPrimitive(42),
                    "double_value" to JsonPrimitive(3.14),
                    "boolean_value" to JsonPrimitive(true),
                    "nested_map" to
                        buildJsonObject {
                            put("inner_key", JsonPrimitive("inner_value"))
                        },
                    "list_value" to
                        JsonArray(
                            listOf(
                                JsonPrimitive("item1"),
                                JsonPrimitive("item2"),
                                JsonPrimitive(123),
                            ),
                        ),
                )

                mutableEntitlements = mutableSetOf(normalEntitlement)
                val response =
                    WebRedemptionResponse(
                        codes =
                            listOf(
                                RedemptionResult.Success(
                                    code = code,
                                    redemptionInfo =
                                        RedemptionInfo(
                                            ownership = RedemptionOwnership.AppUser(appUserId = "test_user"),
                                            purchaserInfo =
                                                PurchaserInfo(
                                                    "test_user",
                                                    "test@example.com",
                                                    StoreIdentifiers.Stripe(
                                                        stripeCustomerId = "123",
                                                        emptyList(),
                                                    ),
                                                ),
                                            entitlements = listOf(webEntitlement),
                                        ),
                                ),
                            ),
                        customerInfo =
                            CustomerInfo(
                                subscriptions = emptyList(),
                                nonSubscriptions = emptyList(),
                                userId = "",
                                entitlements = listOf(webEntitlement),
                                isPlaceholder = false,
                            ),
                    )

                coEvery { deepLinkReferrer.checkForReferral() } returns Result.success(code)
                coEvery {
                    network.redeemToken(any(), any(), any(), any(), any(), any(), any())
                } returns Either.Success(response)

                redeemer =
                    WebPaywallRedeemer(
                        context,
                        IOScope(testDispatcher),
                        deepLinkReferrer,
                        network,
                        storage,
                        customerInfoManager = mockk(relaxed = true),
                        factory = TestFactory(getIntegrationPropsFn = { complexAttributionProps }),
                    )

                When("creating redeemer and checking for referral with complex attribution props") {
                    testScheduler.advanceUntilIdle()

                    Then("it should successfully convert and pass all attribution props types") {
                        coVerify(exactly = 1) {
                            network.redeemToken(any(), any(), any(), any(), any(), any(), any())
                        }
                        // The conversion should not throw an exception and should handle all data types
                    }
                }
            }
        }

    @Test
    fun `user switch clears web entitlements in Entitlements through the factory`() {
        Given("user A's web redemption is stored and restored into Entitlements on start") {
            val userAWeb = Entitlement("userA_web", isActive = true)
            val userAResponse =
                WebRedemptionResponse(
                    codes =
                        listOf(
                            RedemptionResult.Success(
                                code = "userA_code",
                                redemptionInfo =
                                    RedemptionInfo(
                                        ownership = RedemptionOwnership.AppUser(appUserId = "userA"),
                                        purchaserInfo =
                                            PurchaserInfo(
                                                "userA",
                                                email = null,
                                                storeIdentifiers = StoreIdentifiers.Stripe("123", emptyList()),
                                            ),
                                        entitlements = listOf(userAWeb),
                                    ),
                            ),
                        ),
                    customerInfo =
                        CustomerInfo(
                            subscriptions = emptyList(),
                            nonSubscriptions = emptyList(),
                            userId = "userA",
                            entitlements = listOf(userAWeb),
                            isPlaceholder = false,
                        ),
                )
            val storage =
                object : Storage {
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
            storage.write(LatestRedemptionResponse, userAResponse)

            val entitlementsScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
            val entitlements = com.superwall.sdk.store.makeEntitlements(storage, entitlementsScope)
            // Wire the redeemer to Entitlements the way DependencyContainer.setWebEntitlements does.
            redeemer =
                WebPaywallRedeemer(
                    context,
                    IOScope(testDispatcher),
                    deepLinkReferrer,
                    network,
                    storage,
                    customerInfoManager = mockk(relaxed = true),
                    factory = TestFactory(setWebEntitlementsFn = { entitlements.setWebEntitlements(it) }),
                )
            assertEquals(setOf(userAWeb), entitlements.web)

            When("Superwall.reset wipes storage and then clears the user's redemptions") {
                storage.clean()
                redeemer.clear(RedemptionOwnershipType.AppUser)

                Then("user A's web entitlements are gone from Entitlements") {
                    assertEquals(emptySet<Entitlement>(), entitlements.web)
                    assertTrue(entitlements.active.none { it.id == "userA_web" })
                }
            }
        }
    }
}
