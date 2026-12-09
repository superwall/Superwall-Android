package com.superwall.sdk.paywall.request

import com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent
import com.superwall.sdk.misc.Either
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.models.config.FeatureGatingBehavior
import com.superwall.sdk.models.customer.CustomerInfo
import com.superwall.sdk.models.paywall.Paywall
import com.superwall.sdk.models.product.ProductItem
import com.superwall.sdk.models.triggers.Experiment
import com.superwall.sdk.network.Network
import com.superwall.sdk.network.device.DeviceInfo
import com.superwall.sdk.paywall.presentation.PaywallInfo
import com.superwall.sdk.store.StoreManager
import com.superwall.sdk.store.abstractions.product.StoreProduct
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PaywallRequestManagerTest {
    private lateinit var storeManager: StoreManager
    private lateinit var network: Network
    private lateinit var factory: PaywallRequestManagerDepFactory
    private lateinit var ioScope: IOScope
    private lateinit var requestManager: PaywallRequestManager
    private lateinit var deviceInfo: DeviceInfo
    private val trackedEvents = mutableListOf<TrackableSuperwallEvent>()
    private val globalOverrides = mutableMapOf<String, String>()

    @Before
    fun setup() {
        trackedEvents.clear()
        globalOverrides.clear()

        storeManager = mockk(relaxed = true)
        network = mockk()
        deviceInfo =
            mockk {
                every { locale } returns "en_US"
            }

        factory =
            mockk {
                every { makeDeviceInfo() } returns deviceInfo
                every { makeStaticPaywall(any(), any()) } returns null
                every { activePaywallId() } returns null
                every { currentCustomerInfo() } returns CustomerInfo.empty()
            }

        ioScope = IOScope(Dispatchers.Unconfined)

        requestManager =
            PaywallRequestManager(
                storeManager = storeManager,
                network = network,
                factory = factory,
                ioScope = ioScope,
                track = { trackedEvents.add(it) },
                getGlobalOverrides = { globalOverrides },
                // Unconfined so lifecycle tracks run inline and assertions on
                // trackedEvents don't race the real single-lane IO dispatcher.
                trackScope = IOScope(Dispatchers.Unconfined),
            )
    }

    @Test
    fun test_getPaywall_returnsPaywall_whenNetworkSucceeds() =
        runTest {
            val paywall = Paywall.stub().copy(identifier = "test_paywall")
            val request =
                mockk<PaywallRequest> {
                    every { responseIdentifiers } returns ResponseIdentifiers(paywallId = "test_paywall")
                    every { eventData } returns null
                    every { overrides } returns PaywallRequest.Overrides(products = null, isFreeTrial = null)
                    every { isDebuggerLaunched } returns false
                    every { presentationSourceType } returns null
                }

            coEvery { network.getPaywall(any(), any()) } returns Either.Success(paywall)
            coEvery { storeManager.getProducts(any(), any(), any()) } returns
                mockk {
                    every { productItems } returns emptyList()
                    every { productsByFullId } returns emptyMap()
                    every { this@mockk.paywall } returns null
                }

            val result = requestManager.getPaywall(request)

            assertTrue(result is Either.Success)
            assertNotNull((result as Either.Success).value)
            assertEquals("test_paywall", result.value.identifier)
        }

    @Test
    fun test_getPaywall_appliesFeatureGatingOverride_withoutChangingCachedPaywall() =
        runTest {
            val paywall =
                Paywall.stub().copy(identifier = "test_paywall", featureGating = FeatureGatingBehavior.NonGated)

            fun request(gating: FeatureGatingBehavior?) =
                mockk<PaywallRequest> {
                    every { responseIdentifiers } returns ResponseIdentifiers(paywallId = "test_paywall")
                    every { eventData } returns null
                    every { overrides } returns
                        PaywallRequest.Overrides(products = null, isFreeTrial = null, featureGatingBehavior = gating)
                    every { isDebuggerLaunched } returns false
                    every { presentationSourceType } returns null
                }

            coEvery { network.getPaywall(any(), any()) } returns Either.Success(paywall)
            coEvery { storeManager.getProducts(any(), any(), any()) } returns
                mockk {
                    every { productItems } returns emptyList()
                    every { productsByFullId } returns emptyMap()
                    every { this@mockk.paywall } returns null
                }

            // An implicit trigger replacing a gated paywall forces Gated on a non-gated one.
            val overridden = requestManager.getPaywall(request(FeatureGatingBehavior.Gated))
            // The next ordinary request for it gets its own gating from the cache.
            val plain = requestManager.getPaywall(request(null))

            assertEquals(FeatureGatingBehavior.Gated, (overridden as Either.Success).value.featureGating)
            assertEquals(FeatureGatingBehavior.NonGated, (plain as Either.Success).value.featureGating)
        }

    @Test
    fun test_getPaywall_cachesByRequestHash() =
        runTest {
            val paywall =
                mockk<Paywall>(relaxed = true) {
                    every { identifier } returns "test_paywall"
                    every { responseLoadingInfo } returns
                        mockk(relaxed = true) {
                            every { startAt } returns null
                            every { endAt } returns null
                        }
                    every { productsLoadingInfo } returns mockk(relaxed = true)
                    every { productItems } returns emptyList()
                    every { getInfo(any()) } returns mockk<PaywallInfo>()
                }
            val request =
                mockk<PaywallRequest> {
                    every { responseIdentifiers } returns ResponseIdentifiers(paywallId = "test_paywall")
                    every { eventData } returns null
                    every { overrides } returns PaywallRequest.Overrides(products = null, isFreeTrial = null)
                    every { isDebuggerLaunched } returns false
                    every { presentationSourceType } returns null
                }

            coEvery { network.getPaywall(any(), any()) } returns Either.Success(paywall)
            coEvery { storeManager.getProducts(any(), any(), any()) } returns
                mockk {
                    every { productItems } returns emptyList()
                    every { productsByFullId } returns emptyMap()
                    every { this@mockk.paywall } returns null
                }

            // First call
            val result1 = requestManager.getPaywall(request)
            // Second call should use cache
            val result2 = requestManager.getPaywall(request)

            assertTrue(result1 is Either.Success)
            assertTrue(result2 is Either.Success)
            // Network should only be called once due to caching
            coVerify(exactly = 1) { network.getPaywall(any(), any()) }
        }

    @Test
    fun test_getPaywall_skipsCache_whenDebuggerLaunched() =
        runTest {
            val paywall =
                mockk<Paywall>(relaxed = true) {
                    every { identifier } returns "test_paywall"
                    every { responseLoadingInfo } returns
                        mockk(relaxed = true) {
                            every { startAt } returns null
                            every { endAt } returns null
                        }
                    every { productsLoadingInfo } returns mockk(relaxed = true)
                    every { productItems } returns emptyList()
                    every { getInfo(any()) } returns mockk<PaywallInfo>()
                }
            val request =
                mockk<PaywallRequest> {
                    every { responseIdentifiers } returns ResponseIdentifiers(paywallId = "test_paywall")
                    every { eventData } returns null
                    every { overrides } returns PaywallRequest.Overrides(products = null, isFreeTrial = null)
                    every { isDebuggerLaunched } returns true
                    every { presentationSourceType } returns null
                }

            coEvery { network.getPaywall(any(), any()) } returns Either.Success(paywall)
            coEvery { storeManager.getProducts(any(), any(), any()) } returns
                mockk {
                    every { productItems } returns emptyList()
                    every { productsByFullId } returns emptyMap()
                    every { this@mockk.paywall } returns null
                }

            // First call
            requestManager.getPaywall(request)
            // Second call should NOT use cache
            requestManager.getPaywall(request)

            // Network should be called twice since cache is skipped
            coVerify(exactly = 2) { network.getPaywall(any(), any()) }
        }

    @Test
    fun test_getPaywall_tracksEvents() =
        runTest {
            val paywall =
                mockk<Paywall>(relaxed = true) {
                    every { identifier } returns "test_paywall"
                    every { responseLoadingInfo } returns
                        mockk(relaxed = true) {
                            every { startAt } returns null
                            every { endAt } returns null
                        }
                    every { productsLoadingInfo } returns mockk(relaxed = true)
                    every { productItems } returns emptyList()
                    every { getInfo(any()) } returns mockk<PaywallInfo>()
                }
            val request =
                mockk<PaywallRequest> {
                    every { responseIdentifiers } returns ResponseIdentifiers(paywallId = "test_paywall")
                    every { eventData } returns null
                    every { overrides } returns PaywallRequest.Overrides(products = null, isFreeTrial = null)
                    every { isDebuggerLaunched } returns false
                    every { presentationSourceType } returns null
                }

            coEvery { network.getPaywall(any(), any()) } returns Either.Success(paywall)
            coEvery { storeManager.getProducts(any(), any(), any()) } returns
                mockk {
                    every { productItems } returns emptyList()
                    every { productsByFullId } returns emptyMap()
                    every { this@mockk.paywall } returns null
                }

            requestManager.getPaywall(request)

            // Should track: PaywallLoad.Start, PaywallLoad.Complete, PaywallProductsLoad.Start, PaywallProductsLoad.Complete
            assertTrue(trackedEvents.size >= 2)
        }

    @Test
    fun test_getPaywall_setsExperiment() =
        runTest {
            val experiment =
                Experiment(
                    id = "exp",
                    groupId = "group",
                    variant =
                        Experiment.Variant(
                            id = "variant",
                            type = Experiment.Variant.VariantType.TREATMENT,
                            paywallId = "test_paywall",
                        ),
                )
            val paywall = Paywall.stub().copy(identifier = "test_paywall")
            val request =
                mockk<PaywallRequest> {
                    every { responseIdentifiers } returns ResponseIdentifiers(paywallId = "test_paywall", experiment = experiment)
                    every { eventData } returns null
                    every { overrides } returns PaywallRequest.Overrides(products = null, isFreeTrial = null)
                    every { isDebuggerLaunched } returns false
                    every { presentationSourceType } returns null
                }

            coEvery { network.getPaywall(any(), any()) } returns Either.Success(paywall)
            coEvery { storeManager.getProducts(any(), any(), any()) } returns
                mockk {
                    every { productItems } returns emptyList()
                    every { productsByFullId } returns emptyMap()
                    every { this@mockk.paywall } returns null
                }

            val result = requestManager.getPaywall(request)

            assertTrue(result is Either.Success)
            assertEquals(experiment, (result as Either.Success).value.experiment)
        }

    @Test
    fun test_cachedPaywall_preloadDoesNotClearExperimentFromAssignedPresentation() =
        runTest {
            val experiment =
                Experiment(
                    id = "51732",
                    groupId = "campaign",
                    variant =
                        Experiment.Variant(
                            id = "210107",
                            type = Experiment.Variant.VariantType.TREATMENT,
                            paywallId = "test_paywall",
                        ),
                )
            val paywall = Paywall.stub().copy(identifier = "test_paywall")
            val presentRequest = makeRequest(experiment = experiment)
            val preloadRequest = makeRequest(experiment = null)

            coEvery { network.getPaywall(any(), any()) } returns Either.Success(paywall)
            coEvery { storeManager.getProducts(any(), any(), any()) } returns
                mockk {
                    every { productItems } returns emptyList()
                    every { productsByFullId } returns emptyMap()
                    every { this@mockk.paywall } returns null
                }

            val presentedPaywall = (requestManager.getPaywall(presentRequest) as Either.Success).value

            requestManager.getPaywall(preloadRequest, isPreloading = true)

            val openParams = presentedPaywall.getInfo(presentRequest.eventData).eventParams()
            assertEquals("51732", openParams["experiment_id"])
            assertEquals("210107", openParams["variant_id"])
        }

    @Test
    fun test_getPaywall_setsPresentationSourceType() =
        runTest {
            val sourceType = "implicit"
            val paywall = Paywall.stub().copy(identifier = "test_paywall")
            val request =
                mockk<PaywallRequest> {
                    every { responseIdentifiers } returns ResponseIdentifiers(paywallId = "test_paywall")
                    every { eventData } returns null
                    every { overrides } returns PaywallRequest.Overrides(products = null, isFreeTrial = null)
                    every { isDebuggerLaunched } returns false
                    every { presentationSourceType } returns sourceType
                }

            coEvery { network.getPaywall(any(), any()) } returns Either.Success(paywall)
            coEvery { storeManager.getProducts(any(), any(), any()) } returns
                mockk {
                    every { productItems } returns emptyList()
                    every { productsByFullId } returns emptyMap()
                    every { this@mockk.paywall } returns null
                }

            val result = requestManager.getPaywall(request)

            assertTrue(result is Either.Success)
            assertEquals(sourceType, (result as Either.Success).value.presentationSourceType)
        }

    @Test
    fun test_getPaywall_setsPresentationId() =
        runTest {
            val paywall = Paywall.stub().copy(identifier = "test_paywall")
            val request =
                mockk<PaywallRequest> {
                    every { responseIdentifiers } returns ResponseIdentifiers(paywallId = "test_paywall")
                    every { eventData } returns null
                    every { overrides } returns PaywallRequest.Overrides(products = null, isFreeTrial = null)
                    every { isDebuggerLaunched } returns false
                    every { presentationSourceType } returns null
                }

            coEvery { network.getPaywall(any(), any()) } returns Either.Success(paywall)
            coEvery { storeManager.getProducts(any(), any(), any()) } returns
                mockk {
                    every { productItems } returns emptyList()
                    every { productsByFullId } returns emptyMap()
                    every { this@mockk.paywall } returns null
                }

            val result = requestManager.getPaywall(request)

            assertTrue(result is Either.Success)
            val presentationId = (result as Either.Success).value.presentationId
            assertNotNull(presentationId)
            assertTrue(presentationId!!.isNotBlank())
        }

    @Test
    fun test_getPaywall_generatesNewPresentationId_onEachCall() =
        runTest {
            val paywall = Paywall.stub().copy(identifier = "test_paywall")
            val request =
                mockk<PaywallRequest> {
                    every { responseIdentifiers } returns ResponseIdentifiers(paywallId = "test_paywall")
                    every { eventData } returns null
                    every { overrides } returns PaywallRequest.Overrides(products = null, isFreeTrial = null)
                    every { isDebuggerLaunched } returns false
                    every { presentationSourceType } returns null
                }

            coEvery { network.getPaywall(any(), any()) } returns Either.Success(paywall)
            coEvery { storeManager.getProducts(any(), any(), any()) } returns
                mockk {
                    every { productItems } returns emptyList()
                    every { productsByFullId } returns emptyMap()
                    every { this@mockk.paywall } returns null
                }

            // First call
            val result1 = requestManager.getPaywall(request)
            // Second call hits the request-hash cache, but should still mint a fresh presentation ID
            val result2 = requestManager.getPaywall(request)

            assertTrue(result1 is Either.Success)
            assertTrue(result2 is Either.Success)
            val presentationId1 = (result1 as Either.Success).value.presentationId
            val presentationId2 = (result2 as Either.Success).value.presentationId
            assertNotNull(presentationId1)
            assertNotNull(presentationId2)
            assertTrue(presentationId1 != presentationId2)
            // Network should only be called once due to caching
            coVerify(exactly = 1) { network.getPaywall(any(), any()) }
        }

    @Test
    fun test_resetCache_clearsPaywallCache() =
        runTest {
            val paywall =
                mockk<Paywall>(relaxed = true) {
                    every { identifier } returns "test_paywall"
                    every { responseLoadingInfo } returns
                        mockk(relaxed = true) {
                            every { startAt } returns null
                            every { endAt } returns null
                        }
                    every { productsLoadingInfo } returns mockk(relaxed = true)
                    every { productItems } returns emptyList()
                    every { getInfo(any()) } returns mockk<PaywallInfo>()
                }
            val request =
                mockk<PaywallRequest> {
                    every { responseIdentifiers } returns ResponseIdentifiers(paywallId = "test_paywall")
                    every { eventData } returns null
                    every { overrides } returns PaywallRequest.Overrides(products = null, isFreeTrial = null)
                    every { isDebuggerLaunched } returns false
                    every { presentationSourceType } returns null
                }

            coEvery { network.getPaywall(any(), any()) } returns Either.Success(paywall)
            coEvery { storeManager.getProducts(any(), any(), any()) } returns
                mockk {
                    every { productItems } returns emptyList()
                    every { productsByFullId } returns emptyMap()
                    every { this@mockk.paywall } returns null
                }

            // First call to populate cache
            requestManager.getPaywall(request)
            coVerify(exactly = 1) { network.getPaywall(any(), any()) }

            // Reset cache
            requestManager.resetCache()

            // Second call should hit network again since cache was cleared
            requestManager.getPaywall(request)
            coVerify(exactly = 2) { network.getPaywall(any(), any()) }
        }

    @Test
    fun test_removeCachedPaywalls_removesOnlyMatchingIdentifiers() =
        runTest {
            val paywallOne = Paywall.stub().copy(identifier = "paywall_one")
            val paywallTwo = Paywall.stub().copy(identifier = "paywall_two")
            val requestOne =
                mockk<PaywallRequest> {
                    every { responseIdentifiers } returns ResponseIdentifiers(paywallId = "paywall_one")
                    every { eventData } returns null
                    every { overrides } returns PaywallRequest.Overrides(products = null, isFreeTrial = null)
                    every { isDebuggerLaunched } returns false
                    every { presentationSourceType } returns null
                }
            val requestTwo =
                mockk<PaywallRequest> {
                    every { responseIdentifiers } returns ResponseIdentifiers(paywallId = "paywall_two")
                    every { eventData } returns null
                    every { overrides } returns PaywallRequest.Overrides(products = null, isFreeTrial = null)
                    every { isDebuggerLaunched } returns false
                    every { presentationSourceType } returns null
                }

            coEvery { network.getPaywall("paywall_one", any()) } returns Either.Success(paywallOne)
            coEvery { network.getPaywall("paywall_two", any()) } returns Either.Success(paywallTwo)
            coEvery { storeManager.getProducts(any(), any(), any()) } returns
                mockk {
                    every { productItems } returns emptyList()
                    every { productsByFullId } returns emptyMap()
                    every { this@mockk.paywall } returns null
                }

            // Populate the cache with both paywalls
            requestManager.getPaywall(requestOne)
            requestManager.getPaywall(requestTwo)
            coVerify(exactly = 1) { network.getPaywall("paywall_one", any()) }
            coVerify(exactly = 1) { network.getPaywall("paywall_two", any()) }

            requestManager.removeCachedPaywalls(setOf("paywall_one"))

            // Removed paywall hits the network again, the other stays cached
            requestManager.getPaywall(requestOne)
            requestManager.getPaywall(requestTwo)
            coVerify(exactly = 2) { network.getPaywall("paywall_one", any()) }
            coVerify(exactly = 1) { network.getPaywall("paywall_two", any()) }
        }

    @Test
    fun test_getPaywall_skipsCacheWrite_whenCacheInvalidatedMidFetch() =
        runTest {
            val paywall = Paywall.stub().copy(identifier = "test_paywall")
            val request =
                mockk<PaywallRequest> {
                    every { responseIdentifiers } returns ResponseIdentifiers(paywallId = "test_paywall")
                    every { eventData } returns null
                    every { overrides } returns PaywallRequest.Overrides(products = null, isFreeTrial = null)
                    every { isDebuggerLaunched } returns false
                    every { presentationSourceType } returns null
                }

            var networkCalls = 0
            coEvery { network.getPaywall(any(), any()) } coAnswers {
                networkCalls++
                if (networkCalls == 1) {
                    // Config refresh invalidates the cache while the fetch is in flight
                    requestManager.removeCachedPaywalls(setOf("test_paywall"))
                }
                Either.Success(paywall)
            }
            coEvery { storeManager.getProducts(any(), any(), any()) } returns
                mockk {
                    every { productItems } returns emptyList()
                    every { productsByFullId } returns emptyMap()
                    every { this@mockk.paywall } returns null
                }

            // First call: fetch started before the invalidation, so its (stale)
            // result is still returned but must NOT be written to the cache
            val result1 = requestManager.getPaywall(request)
            assertTrue(result1 is Either.Success)

            // Second call must refetch instead of hitting a stale cache entry
            requestManager.getPaywall(request)
            coVerify(exactly = 2) { network.getPaywall(any(), any()) }
        }

    @Test
    fun test_getPaywall_usesStaticPaywall_whenAvailable() =
        runTest {
            val staticPaywall = Paywall.stub().copy(identifier = "static_paywall")
            val request =
                mockk<PaywallRequest> {
                    every { responseIdentifiers } returns ResponseIdentifiers(paywallId = "static_paywall")
                    every { eventData } returns null
                    every { overrides } returns PaywallRequest.Overrides(products = null, isFreeTrial = null)
                    every { isDebuggerLaunched } returns false
                    every { presentationSourceType } returns null
                }

            every { factory.makeStaticPaywall(any(), any()) } returns staticPaywall
            coEvery { storeManager.getProducts(any(), any(), any()) } returns
                mockk {
                    every { productItems } returns emptyList()
                    every { productsByFullId } returns emptyMap()
                    every { this@mockk.paywall } returns null
                }

            val result = requestManager.getPaywall(request)

            assertTrue(result is Either.Success)
            assertEquals("static_paywall", (result as Either.Success).value.identifier)
            // Network should not be called when static paywall is available
            coVerify(exactly = 0) { network.getPaywall(any(), any()) }
        }

    @Test
    fun test_addProducts_callsStoreManager() =
        runTest {
            val paywall =
                mockk<Paywall>(relaxed = true) {
                    every { productItems = any() } just Runs
                    every { productVariables = any() } just Runs
                    every { isFreeTrialAvailable = any() } just Runs
                    every { productsLoadingInfo } returns mockk(relaxed = true)
                }
            val request =
                mockk<PaywallRequest> {
                    every { overrides } returns PaywallRequest.Overrides(products = null, isFreeTrial = null)
                    every { eventData } returns null
                }

            val productItem =
                mockk<ProductItem> {
                    every { name } returns "primary"
                    every { fullProductId } returns "com.example.product1"
                    every { type } returns mockk<ProductItem.StoreProductType.PlayStore>(relaxed = true)
                }
            val storeProduct = mockk<StoreProduct>(relaxed = true)

            coEvery { storeManager.getProducts(any(), any(), any()) } returns
                mockk {
                    every { productItems } returns listOf(productItem)
                    every { productsByFullId } returns mapOf("com.example.product1" to storeProduct)
                    every { this@mockk.paywall } returns null
                }

            val result = requestManager.addProducts(paywall, request)

            assertNotNull(result)
            coVerify { storeManager.getProducts(any(), paywall, request) }
        }

    @Test
    fun test_cachedPaywall_retriesProducts_whenProductsLoadFailed() =
        runTest {
            val loadingInfo =
                mockk<Paywall.LoadingInfo>(relaxed = true) {
                    every { failAt } returns java.util.Date()
                }
            val paywall =
                mockk<Paywall>(relaxed = true) {
                    every { identifier } returns "test_paywall"
                    every { responseLoadingInfo } returns
                        mockk(relaxed = true) {
                            every { startAt } returns null
                            every { endAt } returns null
                        }
                    every { productsLoadingInfo } returns loadingInfo
                    every { productItems } returns emptyList()
                    every { productIds } returns listOf("product1:basePlan1:sw-auto")
                    every { getInfo(any()) } returns mockk<PaywallInfo>()
                }
            val request =
                mockk<PaywallRequest> {
                    every { responseIdentifiers } returns ResponseIdentifiers(paywallId = "test_paywall")
                    every { eventData } returns null
                    every { overrides } returns PaywallRequest.Overrides(products = null, isFreeTrial = null)
                    every { isDebuggerLaunched } returns false
                    every { presentationSourceType } returns null
                }

            // First call: products fail (empty productsByFullId)
            coEvery { network.getPaywall(any(), any()) } returns Either.Success(paywall)
            coEvery { storeManager.getProducts(any(), any(), any()) } returns
                mockk {
                    every { productItems } returns emptyList()
                    every { productsByFullId } returns emptyMap()
                    every { this@mockk.paywall } returns null
                }

            requestManager.getPaywall(request)

            // Second call should hit cache and retry addProducts because failAt is set
            requestManager.getPaywall(request)

            // Network only called once (cached), but storeManager.getProducts called twice (initial + retry)
            coVerify(exactly = 1) { network.getPaywall(any(), any()) }
            coVerify(exactly = 2) { storeManager.getProducts(any(), any(), any()) }
        }

    @Test
    fun test_cachedPaywall_skipsRetry_whenProductsLoadSucceeded() =
        runTest {
            val paywall =
                mockk<Paywall>(relaxed = true) {
                    every { identifier } returns "test_paywall"
                    every { responseLoadingInfo } returns
                        mockk(relaxed = true) {
                            every { startAt } returns null
                            every { endAt } returns null
                        }
                    every { productsLoadingInfo } returns
                        mockk(relaxed = true) {
                            every { failAt } returns null
                        }
                    every { productItems } returns emptyList()
                    every { productIds } returns listOf("product1:basePlan1:sw-auto")
                    every { getInfo(any()) } returns mockk<PaywallInfo>()
                }
            val request =
                mockk<PaywallRequest> {
                    every { responseIdentifiers } returns ResponseIdentifiers(paywallId = "test_paywall")
                    every { eventData } returns null
                    every { overrides } returns PaywallRequest.Overrides(products = null, isFreeTrial = null)
                    every { isDebuggerLaunched } returns false
                    every { presentationSourceType } returns null
                }

            coEvery { network.getPaywall(any(), any()) } returns Either.Success(paywall)
            coEvery { storeManager.getProducts(any(), any(), any()) } returns
                mockk {
                    every { productItems } returns emptyList()
                    every { productsByFullId } returns mapOf("product1:basePlan1:sw-auto" to mockk())
                    every { this@mockk.paywall } returns null
                }

            // First call populates cache with products
            requestManager.getPaywall(request)
            // Second call should use cache WITHOUT retrying products
            requestManager.getPaywall(request)

            coVerify(exactly = 1) { network.getPaywall(any(), any()) }
            // Only called once during initial fetch, not on cache hit
            coVerify(exactly = 1) { storeManager.getProducts(any(), any(), any()) }
        }

    @Test
    fun test_preloadFailure_thenPresentationRetries() =
        runTest {
            val loadingInfo =
                mockk<Paywall.LoadingInfo>(relaxed = true) {
                    every { failAt } returns java.util.Date()
                }
            val paywall =
                mockk<Paywall>(relaxed = true) {
                    every { identifier } returns "test_paywall"
                    every { responseLoadingInfo } returns
                        mockk(relaxed = true) {
                            every { startAt } returns null
                            every { endAt } returns null
                        }
                    every { productsLoadingInfo } returns loadingInfo
                    every { productItems } returns emptyList()
                    every { productIds } returns listOf("product1:basePlan1:sw-auto")
                    every { getInfo(any()) } returns mockk<PaywallInfo>()
                }

            val preloadRequest =
                mockk<PaywallRequest> {
                    every { responseIdentifiers } returns ResponseIdentifiers(paywallId = "test_paywall")
                    every { eventData } returns null
                    every { overrides } returns PaywallRequest.Overrides(products = null, isFreeTrial = null)
                    every { isDebuggerLaunched } returns false
                    every { presentationSourceType } returns null
                }

            coEvery { network.getPaywall(any(), any()) } returns Either.Success(paywall)
            // Preload: products fail
            coEvery { storeManager.getProducts(any(), any(), any()) } returns
                mockk {
                    every { productItems } returns emptyList()
                    every { productsByFullId } returns emptyMap()
                    every { this@mockk.paywall } returns null
                }

            // Preload call
            requestManager.getPaywall(preloadRequest, isPreloading = true)

            // Presentation call (same paywallId, isPreloading=false) should retry products
            val presentRequest =
                mockk<PaywallRequest> {
                    every { responseIdentifiers } returns ResponseIdentifiers(paywallId = "test_paywall")
                    every { eventData } returns null
                    every { overrides } returns PaywallRequest.Overrides(products = null, isFreeTrial = null)
                    every { isDebuggerLaunched } returns false
                    every { presentationSourceType } returns null
                }

            requestManager.getPaywall(presentRequest, isPreloading = false)

            // Network called once (preload), cache hit on presentation
            coVerify(exactly = 1) { network.getPaywall(any(), any()) }
            // Products fetched twice: preload (fail) + presentation (retry)
            coVerify(exactly = 2) { storeManager.getProducts(any(), any(), any()) }
        }

    @Test
    fun test_cachedPaywall_transientRetryFailure_preservesFailAt() =
        runTest {
            // Use a real LoadingInfo so we can observe failAt mutations
            val loadingInfo = Paywall.LoadingInfo(failAt = java.util.Date())
            val paywall =
                mockk<Paywall>(relaxed = true) {
                    every { identifier } returns "test_paywall"
                    every { responseLoadingInfo } returns
                        mockk(relaxed = true) {
                            every { startAt } returns null
                            every { endAt } returns null
                        }
                    every { productsLoadingInfo } returns loadingInfo
                    every { productItems } returns emptyList()
                    every { productIds } returns listOf("product1:basePlan1:sw-auto")
                    every { getInfo(any()) } returns mockk<PaywallInfo>()
                }
            val request =
                mockk<PaywallRequest> {
                    every { responseIdentifiers } returns ResponseIdentifiers(paywallId = "test_paywall")
                    every { eventData } returns null
                    every { overrides } returns PaywallRequest.Overrides(products = null, isFreeTrial = null)
                    every { isDebuggerLaunched } returns false
                    every { presentationSourceType } returns null
                }

            val emptyProductsResponse =
                mockk<com.superwall.sdk.store.GetProductsResponse> {
                    every { productItems } returns emptyList()
                    every { productsByFullId } returns emptyMap()
                    every { this@mockk.paywall } returns null
                }

            coEvery { network.getPaywall(any(), any()) } returns Either.Success(paywall)

            // First call: initial load. StoreManager sets failAt (simulated via loadingInfo already having failAt set).
            coEvery { storeManager.getProducts(any(), any(), any()) } returns emptyProductsResponse

            requestManager.getPaywall(request)

            // Now simulate the retry where StoreManager hits another transient error
            // and re-sets failAt on the paywall during getProducts
            coEvery { storeManager.getProducts(any(), any(), any()) } answers {
                // Simulate StoreManager setting failAt on transient error
                loadingInfo.failAt = java.util.Date()
                emptyProductsResponse
            }

            // Second call hits cache, sees failAt != null, retries products
            val result = requestManager.getPaywall(request)

            assertTrue(result is Either.Success)
            // failAt should NOT have been cleared since the retry also failed
            assertNotNull(
                "failAt should remain set after a transient retry failure",
                loadingInfo.failAt,
            )

            // Third call should still retry products (failAt is still set)
            var thirdCallRetried = false
            coEvery { storeManager.getProducts(any(), any(), any()) } answers {
                thirdCallRetried = true
                // This time products succeed — don't set failAt
                emptyProductsResponse
            }

            requestManager.getPaywall(request)
            assertTrue("Third call should still retry since failAt was preserved", thirdCallRetried)
        }

    @Test
    fun test_getRawPaywall_success() =
        runTest {
            val paywall =
                mockk<Paywall>(relaxed = true) {
                    every { identifier } returns "test_paywall"
                    every { responseLoadingInfo } returns
                        mockk(relaxed = true) {
                            every { startAt } returns null
                            every { endAt } returns null
                        }
                    every { getInfo(any()) } returns mockk<PaywallInfo>()
                }
            val request =
                mockk<PaywallRequest> {
                    every { responseIdentifiers } returns ResponseIdentifiers(paywallId = "test_paywall")
                    every { eventData } returns null
                    every { isDebuggerLaunched } returns false
                }

            coEvery { network.getPaywall(any(), any()) } returns Either.Success(paywall)

            val result = requestManager.getRawPaywall(request)

            assertTrue(result is Either.Success)
        }

    private fun makeRequest(experiment: Experiment?): PaywallRequest =
        PaywallRequest(
            eventData = null,
            responseIdentifiers = ResponseIdentifiers(paywallId = "test_paywall", experiment = experiment),
            overrides = PaywallRequest.Overrides(products = null, isFreeTrial = null),
            isDebuggerLaunched = false,
            presentationSourceType = null,
            retryCount = 0,
        )
}
