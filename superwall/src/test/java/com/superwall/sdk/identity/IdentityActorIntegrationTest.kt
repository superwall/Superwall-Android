package com.superwall.sdk.identity

import com.superwall.sdk.Given
import com.superwall.sdk.Then
import com.superwall.sdk.When
import com.superwall.sdk.And
import com.superwall.sdk.SdkContext
import com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent
import com.superwall.sdk.config.options.SuperwallOptions
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.misc.sha256MappedToRange
import com.superwall.sdk.misc.primitives.SequentialActor
import com.superwall.sdk.misc.primitives.StateActor
import com.superwall.sdk.models.config.Config
import com.superwall.sdk.models.config.RawFeatureFlag
import com.superwall.sdk.network.device.DeviceHelper
import com.superwall.sdk.storage.AliasId
import com.superwall.sdk.storage.AppUserId
import com.superwall.sdk.storage.DidTrackFirstSeen
import com.superwall.sdk.storage.Seed
import com.superwall.sdk.storage.SeedAwaitsConfig
import com.superwall.sdk.storage.Storage
import com.superwall.sdk.storage.UserAttributes
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Integration tests using the production [SequentialActor] (mutex-serialized)
 * to verify ordering assumptions that plain StateActor tests miss.
 */
class IdentityActorIntegrationTest {
    private lateinit var storage: Storage
    private lateinit var deviceHelper: DeviceHelper
    private lateinit var sdkContext: SdkContext
    private var resetCalled = false
    private var trackedEvents: MutableList<Any> = mutableListOf()
    private val actors = mutableListOf<SequentialActor<*, *>>()

    // Tests pass `backgroundScope` from runTest so the actor consumer runs
    // on the same TestDispatcher as the test body — no virtual-vs-real-time
    // races between actor work and `withTimeout` / `awaitLatestIdentity`.

    private fun installPrintlnDebug(actor: StateActor<IdentityContext, IdentityState>, name: String) {
        actor.onUpdate { reducer, next ->
            next(reducer)
            println("[$name] update -> $reducer")
        }
        actor.onAction { action, next ->
            println("[$name] action -> $action")
            next()
        }
        actor.onActionExecution { action, next ->
            try {
                next()
            } finally {
                println("[$name] action done -> $action")
            }
        }
    }

    @After
    fun teardown() {
        actors.forEach { it.close() }
        actors.clear()
    }

    @Before
    fun setup() {
        storage = mockk(relaxed = true)
        deviceHelper = mockk(relaxed = true)
        sdkContext = mockk(relaxed = true)
        resetCalled = false
        trackedEvents = mutableListOf()

        every { storage.read(AppUserId) } returns null
        every { storage.read(AliasId) } returns null
        every { storage.read(Seed) } returns null
        every { storage.read(UserAttributes) } returns null
        every { storage.read(DidTrackFirstSeen) } returns null
        every { deviceHelper.appInstalledAtString } returns "2024-01-01"

        // SdkContext mocks — fetchAssignments and awaitConfig return quickly
        coEvery { sdkContext.fetchAssignments() } returns Unit
        coEvery { sdkContext.awaitConfig() } returns null
    }

    private fun createSequentialManager(
        scope: CoroutineScope = CoroutineScope(Dispatchers.IO),
        existingAppUserId: String? = null,
        existingAliasId: String? = null,
        existingSeed: Int? = null,
        installScopedAttributes: Map<String, Any?> = emptyMap(),
    ): IdentityManager {
        existingAppUserId?.let { every { storage.read(AppUserId) } returns it }
        existingAliasId?.let { every { storage.read(AliasId) } returns it }
        existingSeed?.let { every { storage.read(Seed) } returns it }

        val initial = createInitialIdentityState(storage, "2024-01-01")
        val actor = SequentialActor<IdentityContext, IdentityState>(initial, scope)
        actors.add(actor)
        installPrintlnDebug(actor, name = "IdentityTest")
        IdentityPersistenceInterceptor.install(actor, storage)

        return IdentityManager(
            storage = storage,
            options = { SuperwallOptions() },
            ioScope = IOScope(scope.coroutineContext),
            notifyUserChange = {},
            completeReset = { resetCalled = true },
            installScopedAttributes = { installScopedAttributes },
            tracker = { trackedEvents.add(it) },
            webPaywallRedeemer = { mockk(relaxed = true) },
            actor = actor,
            sdkContext = sdkContext,
        )
    }

    // -----------------------------------------------------------------------
    // Serialization: actions don't interleave
    // -----------------------------------------------------------------------

    @Test
    fun `identify followed by mergeAttributes are serialized`() = runTest {
        Given("a fresh manager with SequentialActor") {
            val manager = createSequentialManager(scope = backgroundScope)

            When("identify and mergeAttributes are dispatched back-to-back") {
                manager.identify("user-1")
                manager.mergeUserAttributes(mapOf("key" to "value"))
                manager.awaitLatestIdentity()
            }

            Then("both operations completed — userId is set") {
                assertEquals("user-1", manager.appUserId)
            }
            And("custom attribute was merged") {
                assertTrue(manager.userAttributes.containsKey("key"))
                assertEquals("value", manager.userAttributes["key"])
            }
        }
    }

    @Test
    fun `configure resolves initial Configuration pending item`() = runTest {
        Given("a fresh manager (phase = Pending Configuration)") {
            val manager = createSequentialManager(scope = backgroundScope)
            every { storage.read(DidTrackFirstSeen) } returns true

            assertFalse("should start not ready", manager.actor.state.value.isReady)

            When("configure is dispatched") {
                manager.configure(neverCalledStaticConfig = false)

                manager.hasIdentity.first()
            }

            Then("identity is ready") {
                assertTrue(manager.actor.state.value.isReady)
            }
        }
    }

    @Test
    fun `reset gates identity readiness then restores it`() = runTest {
        Given("a configured ready manager") {
            val manager = createSequentialManager(scope = backgroundScope)
            every { storage.read(DidTrackFirstSeen) } returns true

            // Make it ready first
            manager.configure(neverCalledStaticConfig = false)
            manager.hasIdentity.first()
            assertTrue("should be ready after configure", manager.actor.state.value.isReady)

            When("reset is called") {
                manager.reset()
                // reset() finishes before it returns, as on iOS: readiness is gated only while it runs.
                assertNull(manager.appUserId)
                manager.awaitLatestIdentity()
            }

            Then("completeReset was called") {
                assertTrue(resetCalled)
            }
            And("identity is ready again with fresh state") {
                assertTrue(manager.actor.state.value.isReady)
                assertNull(manager.appUserId)
            }
        }
    }

    @Test
    fun `identify then reset produces clean anonymous state`() = runTest {
        Given("a manager identified as user-1") {
            val manager = createSequentialManager(scope = backgroundScope)
            every { storage.read(DidTrackFirstSeen) } returns true

            manager.configure(neverCalledStaticConfig = false)
            manager.hasIdentity.first()
            manager.identify("user-1")
            manager.awaitLatestIdentity()

            assertEquals("user-1", manager.appUserId)

            When("reset is called") {
                manager.reset()
                // reset() finishes before it returns, as on iOS.
                assertNull(manager.appUserId)
                manager.awaitLatestIdentity()
            }

            Then("appUserId is cleared") {
                assertNull(manager.appUserId)
            }
            And("a new aliasId was generated") {
                assertNotNull(manager.aliasId)
            }
        }
    }

    @Test
    fun `install-scoped attributes survive identifying as a different user`() = runTest {
        Given("a manager identified as user-1 with a resolved MMP match") {
            val manager =
                createSequentialManager(
                    scope = backgroundScope,
                    installScopedAttributes = mapOf("acquisition_source" to "google_ads"),
                )
            every { storage.read(DidTrackFirstSeen) } returns true

            manager.configure(neverCalledStaticConfig = false)
            manager.hasIdentity.first()
            manager.identify("user-1")
            manager.awaitLatestIdentity()

            When("the app identifies as user-2") {
                manager.identify("user-2")
                manager.awaitLatestIdentity()
            }

            Then("user-2 keeps the acquisition attributes") {
                assertEquals("user-2", manager.appUserId)
                assertEquals("google_ads", manager.userAttributes["acquisition_source"])
            }
        }
    }

    @Test
    fun `install-scoped attributes survive a full reset`() = runTest {
        Given("a manager identified as user-1 with a resolved MMP match") {
            val manager =
                createSequentialManager(
                    scope = backgroundScope,
                    installScopedAttributes = mapOf("acquisition_source" to "google_ads"),
                )
            every { storage.read(DidTrackFirstSeen) } returns true

            manager.configure(neverCalledStaticConfig = false)
            manager.hasIdentity.first()
            manager.identify("user-1")
            manager.awaitLatestIdentity()

            When("reset is called") {
                manager.reset()
                manager.awaitLatestIdentity()
            }

            Then("the anonymous user keeps the acquisition attributes") {
                assertNull(manager.appUserId)
                assertEquals("google_ads", manager.userAttributes["acquisition_source"])
            }
        }
    }

    // -----------------------------------------------------------------------
    // Concurrency stress: rapid-fire mutations
    // -----------------------------------------------------------------------

    @Test
    fun `rapid concurrent identifies - last one wins`() = runTest {
        Given("a configured ready manager") {
            val manager = createSequentialManager(scope = backgroundScope)
            every { storage.read(DidTrackFirstSeen) } returns true

            manager.configure(neverCalledStaticConfig = false)
            manager.hasIdentity.first()

            When("multiple identifies are fired concurrently") {
                manager.identify("user-1")
                manager.identify("user-2")
                manager.identify("user-3")
                manager.identify("user-4")
                manager.identify("user-5")

                manager.awaitLatestIdentity()
            }

            Then("the final userId wins") {
                assertEquals("user-5", manager.appUserId)
            }
            And("completeReset was called for user switches") {
                // Each switch from one logged-in user to another triggers completeReset
                assertTrue(resetCalled)
            }
        }
    }

    @Test
    fun `concurrent identifies from different coroutines`() = runTest {
        Given("a configured ready manager") {
            val manager = createSequentialManager(scope = backgroundScope)
            every { storage.read(DidTrackFirstSeen) } returns true

            manager.configure(neverCalledStaticConfig = false)
            manager.hasIdentity.first()

            When("identifies are launched from multiple coroutines simultaneously") {
                val jobs = (1..10).map { i ->
                    launch(Dispatchers.Default) {
                        manager.identify("user-$i")
                    }
                }
                jobs.forEach { it.join() }
                manager.awaitLatestIdentity()
            }

            Then("exactly one userId survives") {
                assertNotNull(manager.appUserId)
                assertTrue(manager.appUserId!!.startsWith("user-"))
            }
            And("identity is consistent") {
                assertEquals(manager.appUserId, manager.userAttributes[Keys.APP_USER_ID])
            }
        }
    }

    @Test
    fun `reset-identify-reset-identify sequence`() = runTest {
        Given("a configured ready manager identified as user-1") {
            var resetCount = 0
            val manager = createSequentialManager(scope = backgroundScope)
            // Override completeReset to count calls
            val actor = manager.actor
            val managerWithCounter = IdentityManager(
                storage = storage,
                options = { SuperwallOptions() },
                ioScope = IOScope(backgroundScope.coroutineContext),
                notifyUserChange = {},
                completeReset = { resetCount++ },
                tracker = { trackedEvents.add(it) },
                webPaywallRedeemer = { mockk(relaxed = true) },
                actor = actor,
                sdkContext = sdkContext,
            )

            every { storage.read(DidTrackFirstSeen) } returns true

            managerWithCounter.configure(neverCalledStaticConfig = false)
            managerWithCounter.hasIdentity.first()
            managerWithCounter.identify("user-1")
            managerWithCounter.awaitLatestIdentity()
            assertEquals("user-1", managerWithCounter.appUserId)

            When("reset/identify/reset/identify is called in sequence") {
                managerWithCounter.reset()
                assertNull(managerWithCounter.appUserId)
                managerWithCounter.awaitLatestIdentity()

                managerWithCounter.identify("user-2")
                managerWithCounter.awaitLatestIdentity()

                managerWithCounter.reset()
                assertNull(managerWithCounter.appUserId)
                managerWithCounter.awaitLatestIdentity()

                managerWithCounter.identify("user-3")
                managerWithCounter.awaitLatestIdentity()
            }

            Then("final state is user-3") {
                assertEquals("user-3", managerWithCounter.appUserId)
            }
            And("identity is ready") {
                assertTrue(managerWithCounter.actor.state.value.isReady)
            }
            And("userAttributes are consistent with final identity") {
                assertEquals("user-3", managerWithCounter.userAttributes[Keys.APP_USER_ID])
            }
            And("completeReset was called for each reset") {
                // 2 explicit resets + user switches during identify
                assertTrue("resetCount should be >= 2, was $resetCount", resetCount >= 2)
            }
        }
    }

    @Test
    fun `rapid reset-identify interleaving from multiple coroutines`() = runTest {
        Given("a configured ready manager") {
            val manager = createSequentialManager(scope = backgroundScope)
            every { storage.read(DidTrackFirstSeen) } returns true

            manager.configure(neverCalledStaticConfig = false)
            manager.hasIdentity.first()

            When("resets and identifies are interleaved from concurrent coroutines") {
                val jobs = (1..5).flatMap { i ->
                    listOf(
                        launch(Dispatchers.Default) {
                            manager.identify("user-$i")
                        },
                        launch(Dispatchers.Default) {
                            manager.reset()
                        },
                    )
                }
                jobs.forEach { it.join() }

                // Final identify to ensure we end in a known state
                manager.identify("final-user")
                manager.awaitLatestIdentity()
            }

            Then("state is consistent with the final identify call") {
                val state = manager.actor.state.value
                assertEquals("final-user", state.appUserId)
                assertEquals("final-user", state.enrichedAttributes[Keys.APP_USER_ID])
            }
            And("no crash or deadlock occurred") {
                // If we got here, the mutex serialization worked correctly
                assertTrue(true)
            }
        }
    }

    // -----------------------------------------------------------------------
    // Reproduce: identify + setUserAttributes + register ordering
    // -----------------------------------------------------------------------

    @Test
    fun `identify then setUserAttributes must be visible before hasIdentity returns`() = runTest {
        Given("a configured manager identified as test1a with first_name = Jack") {
            val manager = createSequentialManager(scope = backgroundScope)
            every { storage.read(DidTrackFirstSeen) } returns true

            manager.configure(neverCalledStaticConfig = false)
            manager.hasIdentity.first()

            manager.identify("test1a")
            manager.mergeUserAttributes(mapOf("first_name" to "Jack"))
            manager.awaitLatestIdentity()

            assertEquals("Jack", manager.userAttributes["first_name"])

            When("identify as test1b then setUserAttributes Kate then wait for hasIdentity") {
                manager.identify("test1b")
                manager.mergeUserAttributes(mapOf("first_name" to "Kate"))
                manager.awaitLatestIdentity()
            }

            Then("first_name is Kate, not Jack or empty") {
                assertEquals("Kate", manager.userAttributes["first_name"])
            }
            And("appUserId is test1b") {
                assertEquals("test1b", manager.appUserId)
            }
        }
    }

    @Test
    fun `rapid identify-setAttribute pairs preserve final attributes`() = runTest {
        Given("a configured ready manager") {
            val manager = createSequentialManager(scope = backgroundScope)
            every { storage.read(DidTrackFirstSeen) } returns true

            manager.configure(neverCalledStaticConfig = false)
            manager.hasIdentity.first()

            When("multiple identify + setAttribute pairs are fired") {
                manager.identify("user-a")
                manager.mergeUserAttributes(mapOf("name" to "Alice"))

                manager.identify("user-b")
                manager.mergeUserAttributes(mapOf("name" to "Bob"))

                manager.identify("user-c")
                manager.mergeUserAttributes(mapOf("name" to "Charlie"))
                manager.awaitLatestIdentity()
            }

            Then("final user is user-c with name Charlie") {
                assertEquals("user-c", manager.appUserId)
                assertEquals("Charlie", manager.userAttributes["name"])
            }
        }
    }

    // -----------------------------------------------------------------------
    // Persistence interceptor under serialization
    // -----------------------------------------------------------------------

    // -----------------------------------------------------------------------
    // Hang theories: prove that an unbounded suspension in a downstream call
    // leaves a Pending item in the identity state forever, which blocks
    // awaitLatestIdentity().
    // -----------------------------------------------------------------------

    /**
     * Theory 3: if `sdkContext.fetchAssignments()` never returns (e.g. it's
     * waiting on `awaitFirstValidConfig()` and config never reaches
     * `Retrieved`), the `try/finally` in `FetchAssignments` never reaches
     * the `finally` block, so `Updates.AssignmentsCompleted` is never
     * dispatched and `Pending.Assignments` remains in the state — blocking
     * `awaitLatestIdentity()` indefinitely.
     */
    @Test
    fun `fetchAssignments hang leaves Pending Assignments and blocks awaitLatestIdentity`() = runTest {
        Given("a configured ready manager where fetchAssignments suspends forever") {
            coEvery { sdkContext.fetchAssignments() } coAnswers { awaitCancellation() }
            coEvery { sdkContext.awaitConfig() } returns null

            val manager = createSequentialManager(scope = backgroundScope)
            every { storage.read(DidTrackFirstSeen) } returns true

            manager.configure(neverCalledStaticConfig = false)
            manager.hasIdentity.first()
            assertTrue("ready before identify", manager.actor.state.value.isReady)

            When("identify is called with restorePaywallAssignments = true") {
                // restorePaywallAssignments=true adds Pending.Assignments to the
                // state in Updates.Identify, and FetchAssignments is dispatched
                // (here as `immediate`) — but its suspend never returns.
                manager.identify(
                    "user-1",
                    IdentityOptions(restorePaywallAssignments = true),
                )

                val result =
                    withTimeoutOrNull(10.seconds) {
                        manager.awaitLatestIdentity()
                    }

                Then("awaitLatestIdentity does not return within the timeout") {
                    assertNull("expected hang, got: $result", result)
                }
                And("Pending.Assignments is still in the state") {
                    val pending = manager.actor.state.value.pending
                    assertTrue(
                        "expected Pending.Assignments, was: $pending",
                        pending.contains(IdentityState.Pending.Assignments),
                    )
                }
            }
        }
    }

    /**
     * Theory 4: `ResolveSeed` calls `sdkContext.awaitConfig()` which routes
     * to `awaitFirstValidConfig()` — an unbounded `first()` over a
     * `ConfigState` flow. If config never reaches `Retrieved` (and never
     * throws), the call suspends forever, `Pending.Seed` is never resolved,
     * and `awaitLatestIdentity()` hangs even though `FetchAssignments`
     * itself completes fine.
     */
    @Test
    fun `awaitConfig hang leaves Pending Seed and blocks awaitLatestIdentity`() = runTest {
        Given("a configured ready manager where awaitConfig suspends forever") {
            coEvery { sdkContext.fetchAssignments() } returns Unit
            coEvery { sdkContext.awaitConfig() } coAnswers { awaitCancellation() }

            val manager = createSequentialManager(scope = backgroundScope)
            every { storage.read(DidTrackFirstSeen) } returns true

            manager.configure(neverCalledStaticConfig = false)
            manager.hasIdentity.first()
            assertTrue("ready before identify", manager.actor.state.value.isReady)

            When("identify is called (default options — no restore)") {
                // Default Identify adds Pending.Seed and dispatches
                // effect(ResolveSeed). ResolveSeed will suspend on awaitConfig().
                manager.identify("user-1")

                val result =
                    withTimeoutOrNull(10.seconds) {
                        manager.awaitLatestIdentity()
                    }

                Then("awaitLatestIdentity does not return within the timeout") {
                    assertNull("expected hang, got: $result", result)
                }
                And("Pending.Seed is still in the state") {
                    val pending = manager.actor.state.value.pending
                    assertTrue(
                        "expected Pending.Seed, was: $pending",
                        pending.contains(IdentityState.Pending.Seed),
                    )
                }
            }
        }
    }

    /**
     * Confirms the post-fix Failed path: when `awaitConfig()` throws (which
     * is what `awaitFirstValidConfig()` now does on `ConfigState.Failed`),
     * `ResolveSeed`'s `catch (_: Exception)` updates `SeedSkipped`,
     * `Pending.Seed` resolves, and `awaitLatestIdentity()` returns.
     */
    @Test
    fun `awaitConfig throwing clears Pending Seed and unblocks awaitLatestIdentity`() = runTest {
        Given("a configured ready manager where awaitConfig throws (simulating Failed)") {
            coEvery { sdkContext.fetchAssignments() } returns Unit
            coEvery { sdkContext.awaitConfig() } throws RuntimeException("config failed")

            val manager = createSequentialManager(scope = backgroundScope)
            every { storage.read(DidTrackFirstSeen) } returns true

            manager.configure(neverCalledStaticConfig = false)
            manager.hasIdentity.first()

            When("identify is called") {
                manager.identify("user-1")

                val result =
                    withTimeoutOrNull(5.seconds) {
                        manager.awaitLatestIdentity()
                    }

                Then("awaitLatestIdentity returns (no hang)") {
                    assertNotNull("awaitLatestIdentity should return", result)
                }
                And("Pending.Seed is cleared") {
                    val pending = manager.actor.state.value.pending
                    assertFalse(
                        "Pending.Seed should be resolved, pending = $pending",
                        pending.contains(IdentityState.Pending.Seed),
                    )
                }
                And("identity is Ready") {
                    assertTrue(manager.actor.state.value.isReady)
                }
            }
        }
    }

    @Test
    fun `identity changes made while the config is missing apply without waiting for it`() = runTest {
        Given("a configured manager whose config never arrives") {
            coEvery { sdkContext.fetchAssignments() } coAnswers { awaitCancellation() }
            coEvery { sdkContext.awaitConfig() } coAnswers { awaitCancellation() }

            val manager = createSequentialManager(scope = backgroundScope)
            every { storage.read(DidTrackFirstSeen) } returns true
            manager.configure(neverCalledStaticConfig = false)
            runCurrent()

            When("the app identifies, switches user with restored assignments, sets an attribute and resets") {
                manager.identify("user-1")
                runCurrent()
                manager.identify("user-2", IdentityOptions(restorePaywallAssignments = true))
                runCurrent()
                manager.mergeUserAttributes(mapOf("plan" to "pro"))
                runCurrent()

                Then("the second identify and the attribute have taken effect") {
                    assertEquals("user-2", manager.appUserId)
                    assertEquals("pro", manager.userAttributes["plan"])
                }

                manager.reset()
                runCurrent()

                And("the reset has taken effect") {
                    assertNull(manager.appUserId)
                }
            }
        }
    }

    @Test
    fun `a seed derived for a user who was reset before the config arrived is not given to the new anonymous user`() = runTest {
        Given("a configured manager whose config arrives later, with user id seeds on") {
            val config = CompletableDeferred<Config?>()
            coEvery { sdkContext.awaitConfig() } coAnswers { config.await() }

            val manager = createSequentialManager(scope = backgroundScope)
            every { storage.read(DidTrackFirstSeen) } returns true
            manager.configure(neverCalledStaticConfig = false)
            runCurrent()

            When("the app identifies, resets, and then the config arrives") {
                manager.identify("user-1")
                runCurrent()
                manager.reset()
                runCurrent()
                val anonymousSeed = manager.seed
                trackedEvents.clear()
                config.complete(
                    Config.stub().copy(rawFeatureFlags = listOf(RawFeatureFlag("enable_userid_seed", true))),
                )
                runCurrent()

                Then("the anonymous user keeps their own seed") {
                    assertEquals(anonymousSeed, manager.seed)
                    assertEquals(anonymousSeed, manager.userAttributes[Keys.SEED])
                }
                And("no appUserId attribute is written or tracked for them") {
                    assertFalse(manager.userAttributes.containsKey(Keys.APP_USER_ID))
                    assertTrue(trackedEvents.isEmpty())
                }
                And("the identity is ready") {
                    assertTrue(manager.actor.state.value.isReady)
                }
            }
        }
    }

    @Test
    fun `a seed left waiting by a failed config is derived on the next launch`() = runTest {
        Given("a user identified in a launch whose config failed, with user id seeds on") {
            coEvery { sdkContext.awaitConfig() } returns null
            val firstLaunch = createSequentialManager(scope = backgroundScope)
            every { storage.read(DidTrackFirstSeen) } returns true
            firstLaunch.configure(neverCalledStaticConfig = false)
            firstLaunch.identify("user-1")
            runCurrent()
            assertTrue("first launch ready once the config failed", firstLaunch.actor.state.value.isReady)
            verify { storage.write(SeedAwaitsConfig, true) }
            verify(exactly = 0) { storage.write(SeedAwaitsConfig, false) }

            When("the app launches again and this time the config arrives") {
                val config = CompletableDeferred<Config?>()
                coEvery { sdkContext.awaitConfig() } coAnswers { config.await() }
                every { storage.read(SeedAwaitsConfig) } returns true
                val nextLaunch =
                    createSequentialManager(
                        scope = backgroundScope,
                        existingAppUserId = "user-1",
                        existingAliasId = firstLaunch.aliasId,
                        existingSeed = firstLaunch.seed,
                    )
                nextLaunch.configure(neverCalledStaticConfig = false)
                runCurrent()

                Then("the identity waits for the config") {
                    assertFalse(nextLaunch.actor.state.value.isReady)
                }

                config.complete(
                    Config.stub().copy(rawFeatureFlags = listOf(RawFeatureFlag("enable_userid_seed", true))),
                )
                runCurrent()

                And("the seed is derived from the user id") {
                    assertEquals("user-1".sha256MappedToRange(), nextLaunch.seed)
                    assertTrue(nextLaunch.actor.state.value.isReady)
                }
                And("nothing waits for a config any more") {
                    verify { storage.write(SeedAwaitsConfig, false) }
                }
            }
        }
    }

    @Test
    fun `a reset before configure does not leave the resumed seed waiting forever`() = runTest {
        Given("a launch whose user's seed still waits for a config") {
            val config = CompletableDeferred<Config?>()
            coEvery { sdkContext.awaitConfig() } coAnswers { config.await() }
            every { storage.read(SeedAwaitsConfig) } returns true
            every { storage.read(DidTrackFirstSeen) } returns true
            val manager = createSequentialManager(scope = backgroundScope, existingAppUserId = "user-1")

            When("the app resets before configure has run, and the config then arrives") {
                manager.reset()
                manager.configure(neverCalledStaticConfig = false)
                runCurrent()
                config.complete(Config.stub())
                runCurrent()

                Then("the identity is ready") {
                    assertNull(manager.appUserId)
                    assertTrue(manager.actor.state.value.isReady)
                }
            }
        }
    }

    @Test
    fun `a seed resolution for a replaced user leaves the new user's seed pending`() = runTest {
        Given("a configured manager whose config arrives later, with user id seeds on") {
            val config = CompletableDeferred<Config?>()
            coEvery { sdkContext.awaitConfig() } coAnswers { config.await() }

            val manager = createSequentialManager(scope = backgroundScope)
            every { storage.read(DidTrackFirstSeen) } returns true
            manager.configure(neverCalledStaticConfig = false)
            runCurrent()

            When("the app identifies one user, then another, and the first user's wait ends without a config") {
                manager.identify("user-1")
                runCurrent()
                coEvery { sdkContext.awaitConfig() } coAnswers { awaitCancellation() }
                manager.identify("user-2")
                runCurrent()
                config.complete(null)
                runCurrent()

                Then("the second user still waits for their seed") {
                    assertEquals("user-2", manager.appUserId)
                    assertEquals(
                        IdentityState.Phase.Pending(setOf(IdentityState.Pending.Seed)),
                        manager.actor.state.value.phase,
                    )
                }
            }
        }
    }

    @Test
    fun `persistence interceptor writes only changed fields`() = runTest {
        Given("a fresh manager with SequentialActor") {
            val manager = createSequentialManager(scope = backgroundScope)
            every { storage.read(DidTrackFirstSeen) } returns true

            When("configure is dispatched (only phase changes, no identity fields)") {
                manager.configure(neverCalledStaticConfig = false)
                manager.hasIdentity.first()
            }

            Then("no identity field writes occurred (only phase changed)") {
                // The interceptor should NOT have written AliasId, Seed, etc.
                // because those didn't change — only phase did.
                // (Initial writes happen in createInitialIdentityState, not the interceptor)
                verify(exactly = 0) { storage.write(AppUserId, any<String>()) }
            }
        }
    }

    @Test
    fun `full reset wipes storage before persisting the new identity`() = runTest {
        Given("a configured manager whose completeReset wipes user-scoped storage") {
            val log = mutableListOf<String>()
            every { storage.write(AliasId, any()) } answers { log.add("write:alias") }
            every { storage.write(Seed, any()) } answers { log.add("write:seed") }
            val manager = createSequentialManager(scope = backgroundScope)
            val resettingManager =
                IdentityManager(
                    storage = storage,
                    options = { SuperwallOptions() },
                    ioScope = IOScope(backgroundScope.coroutineContext),
                    notifyUserChange = {},
                    completeReset = { log.add("completeReset") },
                    tracker = { trackedEvents.add(it) },
                    webPaywallRedeemer = { mockk(relaxed = true) },
                    actor = manager.actor,
                    sdkContext = sdkContext,
                )
            every { storage.read(DidTrackFirstSeen) } returns true
            resettingManager.configure(neverCalledStaticConfig = false)
            resettingManager.hasIdentity.first()
            log.clear()

            When("FullReset is dispatched") {
                resettingManager.reset()
                resettingManager.awaitLatestIdentity()
            }

            Then("completeReset runs before the fresh alias and seed are written") {
                val resetIndex = log.indexOf("completeReset")
                assertTrue("completeReset should run, log=$log", resetIndex >= 0)
                assertTrue("alias written after reset, log=$log", log.indexOf("write:alias") > resetIndex)
                assertTrue("seed written after reset, log=$log", log.indexOf("write:seed") > resetIndex)
            }
        }
    }
}
