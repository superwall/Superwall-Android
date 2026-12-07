package com.superwall.sdk.paywall.presentation.internal.operators

import com.superwall.sdk.Given
import com.superwall.sdk.Then
import com.superwall.sdk.When
import com.superwall.sdk.analytics.internal.track
import com.superwall.sdk.config.ConfigManager
import com.superwall.sdk.config.ConfigState
import com.superwall.sdk.config.options.SuperwallOptions
import com.superwall.sdk.dependencies.DependencyContainer
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.misc.primitives.SequentialActor
import com.superwall.sdk.models.config.Config
import com.superwall.sdk.models.entitlements.SubscriptionStatus
import com.superwall.sdk.models.events.EventData
import com.superwall.sdk.paywall.presentation.internal.PaywallPresentationError
import com.superwall.sdk.paywall.presentation.internal.PaywallPresentationRequestStatusReason
import com.superwall.sdk.paywall.presentation.internal.PresentationRequest
import com.superwall.sdk.paywall.presentation.internal.PresentationRequestType
import com.superwall.sdk.paywall.presentation.internal.request.PresentationInfo
import com.superwall.sdk.paywall.presentation.internal.state.PaywallState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class WaitForSubsStatusAndConfigTest {
    @After
    fun tearDown() {
        runCatching { unmockkStatic("com.superwall.sdk.analytics.internal.TrackingKt") }
    }

    @Test
    fun `waitForEntitlementsAndConfig returns when entitlements are set and config ready`() =
        runTest {
            Given("ready entitlements and retrieved config") {
                val superwall = mockk<com.superwall.sdk.Superwall>(relaxed = true)
                val dependencyContainer = mockk<DependencyContainer>(relaxed = true)
                every { superwall.dependencyContainer } returns dependencyContainer

                val configState = MutableStateFlow<ConfigState>(ConfigState.Retrieved(Config.stub()))
                every { dependencyContainer.configManager.configState } returns configState

                val identityManager = mockk<com.superwall.sdk.identity.IdentityManager>(relaxed = true)
                coEvery { identityManager.awaitLatestIdentity() } returns mockk(relaxed = true)
                every { dependencyContainer.identityManager } returns identityManager

                val request =
                    PresentationRequest(
                        presentationInfo = PresentationInfo.ExplicitTrigger(EventData.stub()),
                        flags =
                            PresentationRequest.Flags(
                                isDebuggerLaunched = false,
                                entitlements = MutableStateFlow<SubscriptionStatus?>(SubscriptionStatus.Inactive),
                                isPaywallPresented = false,
                                type = PresentationRequestType.Presentation,
                            ),
                    )

                When("waitForEntitlementsAndConfig executes") {
                    waitForEntitlementsAndConfig(request, paywallStatePublisher = null, dependencyContainer = dependencyContainer)

                    Then("it completes without emitting errors") { }
                }
            }
        }

    // -----------------------------------------------------------------------
    // awaitConfigOrThrow: no deadline, fails only on ConfigState.Failed (as on iOS)
    // -----------------------------------------------------------------------

    @Test
    fun `awaitConfigOrThrow returns immediately when state is already Retrieved`() =
        runTest {
            val state = MutableStateFlow<ConfigState>(ConfigState.Retrieved(Config.stub()))
            state.awaitConfigOrThrow()
            assertEquals(0L, currentTime)
        }

    @Test
    fun `awaitConfigOrThrow throws the stored throwable when state is Failed`() =
        runTest {
            val error = RuntimeException("config failed")
            val state = MutableStateFlow<ConfigState>(ConfigState.Failed(error))
            val thrown = assertFailsWith<RuntimeException> { state.awaitConfigOrThrow() }
            assertEquals(error, thrown)
        }

    @Test
    fun `awaitConfigOrThrow has no deadline of its own`() =
        runTest {
            Given("config that only arrives after 13 seconds") {
                val state = MutableStateFlow<ConfigState>(ConfigState.Retrieving)
                launch {
                    delay(13.seconds)
                    state.value = ConfigState.Retrieved(Config.stub())
                }

                When("awaitConfigOrThrow is called") {
                    state.awaitConfigOrThrow()

                    Then("it returns when config arrives") {
                        assertEquals(13_000L, currentTime)
                    }
                }
            }
        }

    // -----------------------------------------------------------------------
    // waitForEntitlementsAndConfig: timing vectors shared with the iOS parity harness
    // (sdks/parity-audit-2026-11-30, presentation wait cases).
    // -----------------------------------------------------------------------

    private class Outcome(
        val reason: String,
        val elapsedMs: Long,
        val errorCode: Int?,
    )

    /**
     * Runs the wait with config retrieved (or failed) after [configAt] and the subscription
     * status set after [statusAt]. A null time means it never happens.
     */
    private fun runWait(
        configAt: kotlin.time.Duration?,
        statusAt: kotlin.time.Duration?,
        configFails: Boolean = false,
    ): Outcome {
        var outcome: Outcome? = null
        runTest {
            val dependencyContainer = mockk<DependencyContainer>(relaxed = true)
            every { dependencyContainer.ioScope() } returns
                com.superwall.sdk.misc
                    .IOScope(coroutineContext)
            mockkStatic("com.superwall.sdk.analytics.internal.TrackingKt")
            coEvery { dependencyContainer.track(any()) } returns Result.success(mockk(relaxed = true))

            val configState = MutableStateFlow<ConfigState>(ConfigState.Retrieving)
            every { dependencyContainer.configManager.configState } returns configState
            val identityManager = mockk<com.superwall.sdk.identity.IdentityManager>(relaxed = true)
            coEvery { identityManager.awaitLatestIdentity() } returns mockk(relaxed = true)
            every { dependencyContainer.identityManager } returns identityManager

            val status = MutableStateFlow<SubscriptionStatus?>(SubscriptionStatus.Unknown)
            val publisher = MutableSharedFlow<PaywallState>(replay = 1)
            val request =
                PresentationRequest(
                    presentationInfo = PresentationInfo.ExplicitTrigger(EventData.stub()),
                    flags =
                        PresentationRequest.Flags(
                            isDebuggerLaunched = false,
                            entitlements = status,
                            isPaywallPresented = false,
                            type = PresentationRequestType.Presentation,
                        ),
                )
            val drivers =
                listOfNotNull(
                    configAt?.let {
                        launch {
                            delay(it)
                            configState.value =
                                if (configFails) {
                                    ConfigState.Failed(IllegalStateException("no config"))
                                } else {
                                    ConfigState.Retrieved(Config.stub())
                                }
                        }
                    },
                    statusAt?.let {
                        launch {
                            delay(it)
                            status.value = SubscriptionStatus.Inactive
                        }
                    },
                )

            val result =
                kotlinx.coroutines.withTimeoutOrNull(60.seconds) {
                    runCatching {
                        waitForEntitlementsAndConfig(request, publisher, dependencyContainer)
                    }
                }
            val code =
                (publisher.replayCache.lastOrNull() as? PaywallState.PresentationError)
                    ?.let { (it.error as? PaywallPresentationError)?.code }
            val reason =
                when {
                    result == null -> "hang"
                    result.isSuccess -> "ok"
                    else -> (result.exceptionOrNull() as PaywallPresentationRequestStatusReason).description
                }
            outcome = Outcome(reason, if (result == null) -1 else currentTime, code)
            drivers.forEach { it.cancel() }
        }
        return outcome!!
    }

    @Test
    fun `the status grace window starts once config is retrieved`() {
        // config at 3s, status at 7s: ok at 7s (Android used to time out at 5s).
        val outcome = runWait(configAt = 3.seconds, statusAt = 7.seconds)
        assertEquals("ok", outcome.reason)
        assertEquals(7_000L, outcome.elapsedMs)
    }

    @Test
    fun `the status times out 5 seconds after config arrives`() {
        val outcome = runWait(configAt = 2.seconds, statusAt = null)
        assertEquals("subscriptionStatus_timeout", outcome.reason)
        assertEquals(7_000L, outcome.elapsedMs)
        assertEquals(105, outcome.errorCode)
    }

    @Test
    fun `failed config fails with no_config at once while the status is unknown`() {
        val immediate = runWait(configAt = 0.seconds, statusAt = null, configFails = true)
        assertEquals("no_config", immediate.reason)
        assertEquals(0L, immediate.elapsedMs)
        assertEquals(104, immediate.errorCode)

        val afterOneSecond = runWait(configAt = 1.seconds, statusAt = null, configFails = true)
        assertEquals("no_config", afterOneSecond.reason)
        assertEquals(1_000L, afterOneSecond.elapsedMs)
    }

    @Test
    fun `config that never arrives fails with no_config at the wait limit`() {
        val outcome = runWait(configAt = null, statusAt = 0.seconds)
        assertEquals("no_config", outcome.reason)
        assertEquals(10_000L, outcome.elapsedMs)
        assertEquals(104, outcome.errorCode)
    }

    @Test
    fun `config arriving just inside the wait limit still presents`() {
        val outcome = runWait(configAt = 9.9.seconds, statusAt = 0.seconds)
        assertEquals("ok", outcome.reason)
        assertEquals(9_900L, outcome.elapsedMs)
    }

    @Test
    fun `config arriving after the wait limit is too late for the request`() {
        val outcome = runWait(configAt = 13.seconds, statusAt = 0.seconds)
        assertEquals("no_config", outcome.reason)
        assertEquals(10_000L, outcome.elapsedMs)
    }

    @Test
    fun `the status window still starts when config arrives late in its own`() {
        // config at 9s, status at 13s: neither window has run out.
        val outcome = runWait(configAt = 9.seconds, statusAt = 13.seconds)
        assertEquals("ok", outcome.reason)
        assertEquals(13_000L, outcome.elapsedMs)
    }

    @Test
    fun `a status set before 5 seconds after config succeeds`() {
        val outcome = runWait(configAt = 0.seconds, statusAt = 4.seconds)
        assertEquals("ok", outcome.reason)
        assertEquals(4_000L, outcome.elapsedMs)
    }

    // -----------------------------------------------------------------------
    // A failed fetch retried at once: ConfigManager's own state, not a stand-in
    // -----------------------------------------------------------------------

    /** A ConfigManager whose actor runs on the test's scheduler; its fetches never run here. */
    private fun TestScope.configManager(initial: ConfigState): ConfigManager =
        ConfigManager(
            context = mockk(relaxed = true),
            storeManager = mockk(relaxed = true),
            entitlements = mockk(relaxed = true),
            storage = mockk(relaxed = true),
            network = mockk(relaxed = true),
            deviceHelper = mockk(relaxed = true),
            options = SuperwallOptions(),
            paywallManager = mockk(relaxed = true),
            webPaywallRedeemer = { mockk(relaxed = true) },
            factory = mockk(relaxed = true),
            assignments = mockk(relaxed = true),
            paywallPreload = mockk(relaxed = true),
            ioScope = IOScope(backgroundScope.coroutineContext),
            tracker = {},
            actor = SequentialActor(initial, backgroundScope),
        )

    /** Starts a register's wait on [manager]'s config, with the status already known. */
    private fun TestScope.startWait(manager: ConfigManager): Deferred<String> {
        val dependencyContainer = mockk<DependencyContainer>(relaxed = true)
        every { dependencyContainer.configManager } returns manager
        val identityManager = mockk<com.superwall.sdk.identity.IdentityManager>(relaxed = true)
        coEvery { identityManager.awaitLatestIdentity() } returns mockk(relaxed = true)
        every { dependencyContainer.identityManager } returns identityManager
        val request =
            PresentationRequest(
                presentationInfo = PresentationInfo.ExplicitTrigger(EventData.stub()),
                flags =
                    PresentationRequest.Flags(
                        isDebuggerLaunched = false,
                        entitlements = MutableStateFlow<SubscriptionStatus?>(SubscriptionStatus.Inactive),
                        isPaywallPresented = false,
                        type = PresentationRequestType.Presentation,
                    ),
            )
        return async {
            try {
                waitForEntitlementsAndConfig(request, paywallStatePublisher = null, dependencyContainer = dependencyContainer)
                "ok"
            } catch (e: PaywallPresentationRequestStatusReason) {
                e.description
            }
        }
    }

    @Test
    fun `a fetch that fails while the register waits ends the wait even when its retry starts at once`() =
        runTest {
            val manager = configManager(ConfigState.Retrieving)
            val wait = startWait(manager)
            runCurrent()
            assertFalse(wait.isCompleted)

            // What HandleFetchFailure does on a first failure: Failed, then the retry's fetch
            // sets Retrieving, both before the waiting register gets to read the state.
            manager.actor.update(ConfigState.Updates.SetFailed(IllegalStateException("offline"), retryCount = 1))
            manager.actor.update(ConfigState.Updates.SetRetrieving)
            runCurrent()

            assertTrue(wait.isCompleted, "the register still waits, through the retry's whole fetch")
            assertEquals("no_config", wait.await())
            assertEquals(0L, currentTime)
        }

    @Test
    fun `a register made while config is failed fetches it again and waits, as on iOS`() =
        runTest {
            val manager = configManager(ConfigState.Failed(IllegalStateException("offline"), retryCount = 1))
            val wait = startWait(manager)
            runCurrent()

            assertFalse(wait.isCompleted, "the register gave up on the failure instead of fetching config again")
            assertFalse(manager.configState.value is ConfigState.Failed, "the failed config wasn't fetched again")

            manager.actor.update(ConfigState.Updates.SetRetrieved(Config.stub()))
            runCurrent()
            assertEquals("ok", wait.await())
        }

    @Test
    fun `a register made while config is failed ends with no_config when the new fetch fails too`() =
        runTest {
            val manager = configManager(ConfigState.Failed(IllegalStateException("offline"), retryCount = 1))
            val wait = startWait(manager)
            runCurrent()
            assertFalse(wait.isCompleted)

            // The new fetch fails, and its own retry starts before the register reads the state.
            manager.actor.update(ConfigState.Updates.SetFailed(IllegalStateException("still offline"), retryCount = 2))
            manager.actor.update(ConfigState.Updates.SetRetrieving)
            runCurrent()

            assertTrue(wait.isCompleted, "the register waits through the next fetch too")
            assertEquals("no_config", wait.await())
        }

    @Test
    fun `a failure from before the register waits for the retry in flight, which brings config`() =
        runTest {
            val manager = configManager(ConfigState.Retrieving)
            // The first fetch failed and its retry started before this register was made.
            manager.actor.update(ConfigState.Updates.SetFailed(IllegalStateException("offline"), retryCount = 1))
            manager.actor.update(ConfigState.Updates.SetRetrieving)

            val wait = startWait(manager)
            runCurrent()
            assertFalse(wait.isCompleted, "a failure from before the wait, with the state no longer Failed, ends nothing")

            manager.actor.update(ConfigState.Updates.SetRetrieved(Config.stub()))
            runCurrent()
            assertEquals("ok", wait.await())
        }

    @Test
    fun `a failure from before the register waits for the retry in flight, which fails`() =
        runTest {
            val manager = configManager(ConfigState.Retrieving)
            manager.actor.update(ConfigState.Updates.SetFailed(IllegalStateException("offline"), retryCount = 1))
            manager.actor.update(ConfigState.Updates.SetRetrieving)

            val wait = startWait(manager)
            runCurrent()
            assertFalse(wait.isCompleted)

            // The retry fails, and something has already started another fetch.
            manager.actor.update(ConfigState.Updates.SetFailed(IllegalStateException("offline"), retryCount = 2))
            manager.actor.update(ConfigState.Updates.SetRetrieving)
            runCurrent()
            assertTrue(wait.isCompleted, "the register still waits, through the next fetch")
            assertEquals("no_config", wait.await())
        }

    @Test
    fun `config that arrives after a counted failure wins, with no yield between`() =
        runTest {
            val manager = configManager(ConfigState.Retrieving)
            val wait = startWait(manager)
            runCurrent()
            assertFalse(wait.isCompleted)

            manager.actor.update(ConfigState.Updates.SetFailed(IllegalStateException("offline"), retryCount = 1))
            manager.actor.update(ConfigState.Updates.SetRetrieving)
            manager.actor.update(ConfigState.Updates.SetRetrieved(Config.stub()))
            runCurrent()

            assertEquals("ok", wait.await())
        }

    @Test
    fun `a cancelled wait stops collecting and later failures do not reach it`() =
        runTest {
            val manager = configManager(ConfigState.Retrieving)
            val wait = startWait(manager)
            runCurrent()
            wait.cancel()
            runCurrent()
            assertTrue(wait.isCancelled)

            manager.actor.update(ConfigState.Updates.SetFailed(IllegalStateException("offline"), retryCount = 1))
            runCurrent()
            assertTrue(manager.configState.value is ConfigState.Failed)
        }

    @Test
    fun `a failure the fetch in flight was already recovering from does not end a wait that began after it`() =
        runTest {
            val earlier = ConfigState.Failed(IllegalStateException("offline"), retryCount = 1)
            val state = MutableStateFlow<ConfigState>(ConfigState.Retrying(requestRetryCount = 0, after = earlier))
            val wait = async { state.awaitConfigOrThrow() }
            runCurrent()
            assertFalse(wait.isCompleted)

            // Retries of that fetch's request keep the failure it follows, and still don't end the wait.
            state.value = ConfigState.Updates.CountRetry.reduce(state.value)
            runCurrent()
            assertFalse(wait.isCompleted)

            state.value = ConfigState.Retrieved(Config.stub())
            wait.await()
        }

    @Test
    fun `a failure missed while its retry started is read from the retry's state`() =
        runTest {
            val state = MutableStateFlow<ConfigState>(ConfigState.Retrieving)
            val wait = async { runCatching { state.awaitConfigOrThrow() } }
            runCurrent()

            // Failed is never seen by the waiter: only the retry that follows it.
            val error = IllegalStateException("offline")
            state.value = ConfigState.Updates.SetRetrieving.reduce(ConfigState.Failed(error, retryCount = 1))
            runCurrent()

            assertTrue(wait.await().exceptionOrNull() === error)
        }

    @Test
    fun `two registers waiting at once both end on one failure`() =
        runTest {
            val manager = configManager(ConfigState.Retrieving)
            val first = startWait(manager)
            val second = startWait(manager)
            runCurrent()
            manager.actor.update(ConfigState.Updates.SetFailed(IllegalStateException("offline"), retryCount = 1))
            manager.actor.update(ConfigState.Updates.SetRetrieving)
            runCurrent()
            assertTrue(first.isCompleted && second.isCompleted, "a register still waits, through the retry's whole fetch")
            assertEquals("no_config", first.await())
            assertEquals("no_config", second.await())
        }
}
