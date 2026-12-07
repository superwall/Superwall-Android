package com.superwall.sdk.web

import com.superwall.sdk.misc.Either
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.models.customer.CustomerInfo
import com.superwall.sdk.models.entitlements.Entitlement
import com.superwall.sdk.models.entitlements.WebEntitlements
import com.superwall.sdk.models.internal.DeviceVendorId
import com.superwall.sdk.models.internal.ErrorInfo
import com.superwall.sdk.models.internal.RedemptionResult
import com.superwall.sdk.models.internal.UserId
import com.superwall.sdk.models.internal.VendorId
import com.superwall.sdk.models.internal.WebRedemptionResponse
import com.superwall.sdk.network.Network
import com.superwall.sdk.paywall.presentation.PaywallInfo
import com.superwall.sdk.storage.LastWebEntitlementsFetchDate
import com.superwall.sdk.storage.LatestRedemptionResponse
import com.superwall.sdk.storage.LatestWebCustomerInfo
import com.superwall.sdk.storage.RedeemedInstallReferrerCode
import com.superwall.sdk.storage.Storage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * What a redeemed code does to the paywall on screen. As on iOS, only a code that restores every
 * entitlement the paywall offers completes the restore (which dismisses the paywall when
 * `automaticallyDismiss` is on); anything else keeps the paywall open.
 */
class WebCodeRedemptionPaywallTest {
    private val pro = Entitlement("pro")
    private val gold = Entitlement("gold")
    private val factory = mockk<WebPaywallRedeemer.Factory>(relaxed = true)
    private val network = mockk<Network>()
    private val storage =
        mockk<Storage>(relaxed = true) {
            every { read(LatestRedemptionResponse) } returns null
            every { read(LatestWebCustomerInfo) } returns null
            every { read(RedeemedInstallReferrerCode) } returns null
            every { read(LastWebEntitlementsFetchDate) } returns null
        }
    private var networkCalls = 0
    private val gate = CompletableDeferred<Unit>()

    private fun given(
        result: RedemptionResult,
        granted: List<Entitlement>,
        paywallOffers: Set<Entitlement>,
    ) {
        every { factory.isWebToAppEnabled() } returns false
        every { factory.getUserId() } returns UserId("u")
        every { factory.getDeviceId() } returns DeviceVendorId(VendorId("v"))
        every { factory.getActiveDeviceEntitlements() } returns emptySet()
        every { factory.getIntegrationProps() } returns emptyMap()
        every { factory.getExternalAccountId() } returns ""
        every { factory.getPaywallInfo() } returns PaywallInfo.empty()
        every { factory.maxAge() } returns 1_000_000L
        every { factory.isPaymentSheetOpen() } returns false
        coEvery { factory.isPaywallVisible() } returns true
        coEvery { factory.receipts() } returns emptyList()
        every { factory.currentPaywallEntitlements() } returns paywallOffers
        coEvery { network.redeemToken(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            networkCalls++
            gate.await()
            Either.Success(
                WebRedemptionResponse(
                    codes = listOf(result),
                    customerInfo =
                        CustomerInfo(
                            subscriptions = emptyList(),
                            nonSubscriptions = emptyList(),
                            entitlements = granted,
                            isPlaceholder = false,
                        ),
                ),
            )
        }
        coEvery { network.webEntitlementsByUserId(any(), any()) } returns Either.Success(WebEntitlements(customerInfo = null))
    }

    private suspend fun TestScope.redeem(
        code: String,
        times: Int = 1,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = IOScope(dispatcher)
        val redeemer =
            WebPaywallRedeemer(mockk(relaxed = true), scope, mockk(), network, storage, mockk(relaxed = true), factory)
                .also { it.pollingContext = dispatcher }
        val jobs = (1..times).map { launch(dispatcher) { redeemer.redeem(WebPaywallRedeemer.RedeemType.Code(code)) } }
        testScheduler.runCurrent()
        gate.complete(Unit)
        jobs.forEach { it.join() }
        scope.cancel()
    }

    @Test
    fun `an invalid code keeps the paywall open and shows the restore failed alert`() =
        runTest {
            given(RedemptionResult.InvalidCode("c1"), granted = emptyList(), paywallOffers = setOf(pro))
            redeem("c1")
            coVerify(exactly = 0) { factory.triggerRestoreInPaywall() }
            verify(exactly = 1) { factory.trackRestorationFailed(any()) }
            verify(exactly = 1) { factory.didRedeemLink(RedemptionResult.InvalidCode("c1")) }
        }

    @Test
    fun `a failed code keeps the paywall open`() =
        runTest {
            val error = RedemptionResult.Error("c2", ErrorInfo("boom"))
            given(error, granted = emptyList(), paywallOffers = setOf(pro))
            redeem("c2")
            coVerify(exactly = 0) { factory.triggerRestoreInPaywall() }
            verify(exactly = 1) { factory.trackRestorationFailed(any()) }
        }

    @Test
    fun `a code granting other entitlements than the paywall offers keeps it open`() =
        runTest {
            given(RedemptionResult.InvalidCode("c3"), granted = listOf(gold), paywallOffers = setOf(pro))
            redeem("c3")
            coVerify(exactly = 0) { factory.triggerRestoreInPaywall() }
            verify(exactly = 1) { factory.trackRestorationFailed(any()) }
        }

    @Test
    fun `a paywall offering no entitlements is neither restored nor alerted`() =
        runTest {
            given(RedemptionResult.InvalidCode("c4"), granted = emptyList(), paywallOffers = emptySet())
            redeem("c4")
            coVerify(exactly = 0) { factory.triggerRestoreInPaywall() }
            verify(exactly = 0) { factory.trackRestorationFailed(any()) }
        }

    @Test
    fun `a code covering the paywall's entitlements completes the restore`() =
        runTest {
            given(RedemptionResult.InvalidCode("c5"), granted = listOf(pro, gold), paywallOffers = setOf(pro))
            redeem("c5")
            coVerify(exactly = 1) { factory.triggerRestoreInPaywall() }
            verify(exactly = 0) { factory.trackRestorationFailed(any()) }
        }

    @Test
    fun `an expired web entitlement doesn't count as restored`() =
        runTest {
            val expiredPro = Entitlement(id = "pro", isActive = false)
            given(RedemptionResult.InvalidCode("c7"), granted = listOf(expiredPro), paywallOffers = setOf(pro, gold))
            every { factory.getActiveDeviceEntitlements() } returns setOf(gold)
            redeem("c7")
            coVerify(exactly = 0) { factory.triggerRestoreInPaywall() }
            verify(exactly = 1) { factory.trackRestorationFailed(any()) }
        }

    @Test
    fun `a second code redemption while one runs on the paywall returns straight away`() =
        runTest {
            given(RedemptionResult.InvalidCode("c6"), granted = emptyList(), paywallOffers = setOf(pro))
            redeem("c6", times = 2)
            assertEquals(1, networkCalls)
            verify(exactly = 1) { factory.didRedeemLink(any()) }
            verify(exactly = 1) { factory.trackRestorationFailed(any()) }
        }
}
