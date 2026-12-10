package com.superwall.sdk.config

import com.superwall.sdk.Given
import com.superwall.sdk.Then
import com.superwall.sdk.When
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.models.config.Config
import com.superwall.sdk.models.triggers.Experiment
import com.superwall.sdk.models.triggers.Trigger
import com.superwall.sdk.models.triggers.TriggerPreloadBehavior
import com.superwall.sdk.models.triggers.TriggerRule
import com.superwall.sdk.models.paywall.Paywall
import com.superwall.sdk.paywall.manager.PaywallManager
import com.superwall.sdk.paywall.request.ResponseIdentifiers
import com.superwall.sdk.paywall.view.PaywallView
import com.superwall.sdk.paywall.view.PaywallViewState
import com.superwall.sdk.paywall.view.webview.WebviewChecker
import com.superwall.sdk.storage.LocalStorage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PaywallPreloadTest {
    private val testDispatcher = StandardTestDispatcher()

    @After
    fun tearDown() {
        runCatching { unmockkObject(ConfigLogic) }
        runCatching { unmockkStatic("com.superwall.sdk.paywall.view.webview.SWWebViewKt") }
    }

    @Test
    fun `preloadAllPaywalls only schedules one task when already in progress`() =
        runTest(testDispatcher) {
            Given("preloading already running") {
                val factory = mockk<PaywallPreload.Factory>(relaxed = true)
                val storage = mockk<LocalStorage>(relaxed = true)
                val assignments = mockk<Assignments>(relaxed = true)
                val paywallManager = mockk<PaywallManager>(relaxed = true)

                mockkObject(ConfigLogic)
                every { ConfigLogic.filterTriggers(any(), any()) } returns emptySet()
                coEvery {
                    ConfigLogic.getAllActiveTreatmentPaywallIds(any(), any(), any(), any())
                } returns emptySet()

                mockkObject(WebviewChecker)
                every { WebviewChecker.webviewExists } returns true

                val preload =
                    PaywallPreload(
                        factory = factory,
                        scope = IOScope(testDispatcher),
                        storage = storage,
                        assignments = assignments,
                        paywallManager = paywallManager,
                        track = {},
                    )

                val config = Config.stub()
                val context = mockk<android.content.Context>()

                When("preloadAllPaywalls is invoked twice before tasks complete") {
                    // First call schedules the job
                    preload.preloadAllPaywalls(config, context)
                    // Second call should short-circuit because currentPreloadingTask is non-null
                    preload.preloadAllPaywalls(config, context)

                    Then("the factory is invoked only once after execution") {
                        testDispatcher.scheduler.advanceUntilIdle()
                        coVerify(exactly = 1) { factory.provideRuleEvaluator(context) }
                    }
                }
            }
        }

    @Test
    fun `removeUnusedPaywallVCsFromCache clears removed and changed paywalls but not presented`() =
        runTest(testDispatcher) {
            Given("old and new configs with removed and changed paywalls") {
                val factory = mockk<PaywallPreload.Factory>(relaxed = true)
                val storage = mockk<LocalStorage>(relaxed = true)
                val assignments = mockk<Assignments>(relaxed = true)
                val paywallManager = mockk<PaywallManager>(relaxed = true)

                val presentedPaywall = Paywall.stub().copy(identifier = "presented", cacheKey = "presented-ck")
                val presentedView =
                    mockk<PaywallView> {
                        every { state } returns PaywallViewState(presentedPaywall, locale = "en")
                    }
                every { paywallManager.currentView } returns presentedView

                val oldConfig =
                    Config.stub().copy(
                        paywalls =
                            listOf(
                                Paywall.stub().copy(identifier = "keep", cacheKey = "keep-ck"),
                                Paywall.stub().copy(identifier = "remove", cacheKey = "remove-ck"),
                                Paywall.stub().copy(identifier = "changed", cacheKey = "old-ck"),
                                presentedPaywall,
                            ),
                    )
                val newConfig =
                    Config.stub().copy(
                        paywalls =
                            listOf(
                                Paywall.stub().copy(identifier = "keep", cacheKey = "keep-ck"),
                                Paywall.stub().copy(identifier = "changed", cacheKey = "new-ck"),
                                presentedPaywall.copy(cacheKey = "updated-presented-ck"),
                            ),
                    )

                val preload =
                    PaywallPreload(
                        factory = factory,
                        scope = IOScope(testDispatcher),
                        storage = storage,
                        assignments = assignments,
                        paywallManager = paywallManager,
                        track = {},
                    )

                When("removeUnusedPaywallVCsFromCache runs") {
                    preload.removeUnusedPaywallVCsFromCache(oldConfig, newConfig)

                    Then("only removed and changed, non-presented paywalls are cleared from cache") {
                        coVerify { paywallManager.removePaywallView("remove") }
                        coVerify { paywallManager.removePaywallView("changed") }
                        coVerify(exactly = 0) { paywallManager.removePaywallView("keep") }
                        coVerify(exactly = 0) { paywallManager.removePaywallView("presented") }
                    }
                }
            }
        }

    @Test
    fun `changedPaywallIds returns removed and cacheKey-changed identifiers`() {
        Given("old and new configs with removed, changed, unchanged and added paywalls") {
            val oldConfig =
                Config.stub().copy(
                    paywalls =
                        listOf(
                            Paywall.stub().copy(identifier = "keep", cacheKey = "keep-ck"),
                            Paywall.stub().copy(identifier = "remove", cacheKey = "remove-ck"),
                            Paywall.stub().copy(identifier = "changed", cacheKey = "old-ck"),
                        ),
                )
            val newConfig =
                Config.stub().copy(
                    paywalls =
                        listOf(
                            Paywall.stub().copy(identifier = "keep", cacheKey = "keep-ck"),
                            Paywall.stub().copy(identifier = "changed", cacheKey = "new-ck"),
                            Paywall.stub().copy(identifier = "added", cacheKey = "added-ck"),
                        ),
                )

            When("changedPaywallIds is computed") {
                val changed = PaywallPreload.changedPaywallIds(oldConfig, newConfig)

                Then("only removed and cacheKey-changed identifiers are returned") {
                    assertEquals(setOf("remove", "changed"), changed)
                }
            }
        }
    }

    @Test
    fun `invalidatePreloadFingerprint clears lastFingerprint`() {
        Given("a preload with a recorded fingerprint") {
            val preload =
                PaywallPreload(
                    factory = mockk(relaxed = true),
                    scope = IOScope(testDispatcher),
                    storage = mockk(relaxed = true),
                    assignments = mockk(relaxed = true),
                    paywallManager = mockk(relaxed = true),
                    track = {},
                )
            preload.lastFingerprint.set("fingerprint")

            When("invalidatePreloadFingerprint is called") {
                preload.invalidatePreloadFingerprint()

                Then("the fingerprint is cleared") {
                    assertNull(preload.lastFingerprint.get())
                }
            }
        }
    }

    @Test
    fun `preloadAllPaywalls preloads only the prioritized campaign's paywalls in the first batch`() =
        runTest(testDispatcher) {
            Given("a prioritized campaign and another campaign, both with treatment assignments") {
                val factory = mockk<PaywallPreload.Factory>(relaxed = true)
                val storage = mockk<LocalStorage>(relaxed = true)
                val assignments = mockk<Assignments>(relaxed = true)
                val paywallManager = mockk<PaywallManager>(relaxed = true)

                fun trigger(
                    eventName: String,
                    experimentId: String,
                    groupId: String,
                ) = Trigger(
                    eventName = eventName,
                    rules =
                        listOf(
                            TriggerRule.stub().apply {
                                this.experimentId = experimentId
                                this.experimentGroupId = groupId
                            },
                        ),
                )

                fun treatment(paywallId: String) =
                    Experiment.Variant(
                        "variant_$paywallId",
                        Experiment.Variant.VariantType.TREATMENT,
                        paywallId,
                    )

                val config =
                    Config.stub().copy(
                        triggers =
                            setOf(
                                trigger("prioritized_event", "prioritized_exp", "prioritized_campaign"),
                                trigger("other_event", "other_exp", "other_campaign"),
                                trigger("unconfirmed_event", "unconfirmed_exp", "third_campaign"),
                            ),
                        prioritizedCampaignId = "prioritized_campaign",
                    )
                every { storage.getConfirmedAssignments() } returns
                    mapOf(
                        "prioritized_exp" to treatment("prioritized_paywall"),
                        "other_exp" to treatment("other_paywall"),
                    )
                every { assignments.unconfirmedAssignments } returns
                    mapOf("unconfirmed_exp" to treatment("unconfirmed_paywall"))

                mockkObject(WebviewChecker)
                every { WebviewChecker.webviewExists } returns true

                val requestedPaywallIds = mutableListOf<String?>()
                every {
                    factory.makePaywallRequest(any(), any(), any(), any(), any())
                } answers {
                    requestedPaywallIds.add(secondArg<ResponseIdentifiers>().paywallId)
                    mockk(relaxed = true)
                }
                val preloadCounts = mutableListOf<Int>()

                val preload =
                    PaywallPreload(
                        factory = factory,
                        scope = IOScope(testDispatcher),
                        storage = storage,
                        assignments = assignments,
                        paywallManager = paywallManager,
                        track = { event ->
                            if (event is InternalSuperwallEvent.PaywallPreload &&
                                event.state == InternalSuperwallEvent.PaywallPreload.State.Start
                            ) {
                                preloadCounts.add(event.paywallCount)
                            }
                        },
                    )

                When("preloadAllPaywalls runs up to the delay between batches") {
                    preload.preloadAllPaywalls(config, mockk())
                    testDispatcher.scheduler.runCurrent()

                    Then("only the prioritized campaign's paywall is preloaded") {
                        assertEquals(listOf(1), preloadCounts)
                        assertEquals(listOf("prioritized_paywall"), requestedPaywallIds)
                    }
                }

                When("the remaining batch runs after the delay") {
                    testDispatcher.scheduler.advanceUntilIdle()

                    Then("it preloads only the remaining campaigns' paywalls") {
                        assertEquals(listOf(1, 2), preloadCounts)
                        assertEquals(
                            setOf("other_paywall", "unconfirmed_paywall"),
                            requestedPaywallIds.drop(1).toSet(),
                        )
                    }
                }
            }
        }

    @Test
    fun `preloadPaywallsByNames skips NEVER audiences and the paywall on screen`() =
        runTest(testDispatcher) {
            Given("a placement with NEVER, ALWAYS and on-screen paywall audiences") {
                val factory = mockk<PaywallPreload.Factory>(relaxed = true)
                val storage = mockk<LocalStorage>(relaxed = true)
                val assignments = mockk<Assignments>(relaxed = true)
                val paywallManager = mockk<PaywallManager>(relaxed = true)

                fun rule(
                    experimentId: String,
                    behavior: TriggerPreloadBehavior,
                ) = TriggerRule.stub().apply {
                    this.experimentId = experimentId
                    this.experimentGroupId = "campaign"
                    this.preload.behavior = behavior
                }

                fun treatment(paywallId: String) =
                    Experiment.Variant("variant_$paywallId", Experiment.Variant.VariantType.TREATMENT, paywallId)

                val config =
                    Config.stub().copy(
                        triggers =
                            setOf(
                                Trigger(
                                    eventName = "placement",
                                    rules =
                                        listOf(
                                            rule("never_exp", TriggerPreloadBehavior.NEVER),
                                            rule("always_exp", TriggerPreloadBehavior.ALWAYS),
                                            rule("presented_exp", TriggerPreloadBehavior.ALWAYS),
                                        ),
                                ),
                            ),
                    )
                every { storage.getConfirmedAssignments() } returns
                    mapOf(
                        "never_exp" to treatment("never_paywall"),
                        "always_exp" to treatment("always_paywall"),
                        "presented_exp" to treatment("presented_paywall"),
                    )
                every { assignments.unconfirmedAssignments } returns emptyMap()
                val presentedView =
                    mockk<PaywallView> {
                        every { state } returns
                            PaywallViewState(Paywall.stub().copy(identifier = "presented_paywall"), locale = "en")
                    }
                every { paywallManager.currentView } returns presentedView

                mockkObject(WebviewChecker)
                every { WebviewChecker.webviewExists } returns true

                val requestedPaywallIds = mutableListOf<String?>()
                every {
                    factory.makePaywallRequest(any(), any(), any(), any(), any())
                } answers {
                    requestedPaywallIds.add(secondArg<ResponseIdentifiers>().paywallId)
                    mockk(relaxed = true)
                }

                val preload =
                    PaywallPreload(
                        factory = factory,
                        scope = IOScope(testDispatcher),
                        storage = storage,
                        assignments = assignments,
                        paywallManager = paywallManager,
                        track = {},
                        ruleEvaluator = { mockk(relaxed = true) },
                    )

                When("the placement's paywalls are preloaded") {
                    preload.preloadPaywallsByNames(config, setOf("placement"))
                    testDispatcher.scheduler.advanceUntilIdle()

                    Then("only the ALWAYS audience's paywall that isn't on screen is preloaded") {
                        assertEquals(listOf("always_paywall"), requestedPaywallIds)
                    }
                }
            }
        }

    @Test
    fun `preloadAllPaywalls waits for the app's first foreground`() =
        runTest(testDispatcher) {
            Given("a campaign with a treatment assignment, in a process that has had no UI yet") {
                val factory = mockk<PaywallPreload.Factory>(relaxed = true)
                val storage = mockk<LocalStorage>(relaxed = true)
                val assignments = mockk<Assignments>(relaxed = true)
                val paywallManager = mockk<PaywallManager>(relaxed = true)

                val config =
                    Config.stub().copy(
                        triggers =
                            setOf(
                                Trigger(
                                    eventName = "event",
                                    rules =
                                        listOf(
                                            TriggerRule.stub().apply {
                                                this.experimentId = "exp"
                                                this.experimentGroupId = "campaign"
                                            },
                                        ),
                                ),
                            ),
                    )
                every { storage.getConfirmedAssignments() } returns
                    mapOf(
                        "exp" to
                            Experiment.Variant("variant", Experiment.Variant.VariantType.TREATMENT, "paywall"),
                    )

                mockkObject(WebviewChecker)
                every { WebviewChecker.webviewExists } returns true

                val requestedPaywallIds = mutableListOf<String?>()
                every {
                    factory.makePaywallRequest(any(), any(), any(), any(), any())
                } answers {
                    requestedPaywallIds.add(secondArg<ResponseIdentifiers>().paywallId)
                    mockk(relaxed = true)
                }

                val preloadEvents = mutableListOf<InternalSuperwallEvent.PaywallPreload.State>()
                val firstForeground = CompletableDeferred<Unit>()
                val preload =
                    PaywallPreload(
                        factory = factory,
                        scope = IOScope(testDispatcher),
                        storage = storage,
                        assignments = assignments,
                        paywallManager = paywallManager,
                        track = { event ->
                            if (event is InternalSuperwallEvent.PaywallPreload) {
                                preloadEvents.add(event.state)
                            }
                        },
                        awaitFirstForeground = { firstForeground.await() },
                    )

                When("preloadAllPaywalls runs before the app has been in the foreground") {
                    preload.preloadAllPaywalls(config, mockk())
                    testDispatcher.scheduler.advanceUntilIdle()

                    Then("nothing is preloaded") {
                        assertEquals(emptyList<String?>(), requestedPaywallIds)
                        assertEquals(emptyList<InternalSuperwallEvent.PaywallPreload.State>(), preloadEvents)
                    }
                }

                When("the app comes to the foreground") {
                    firstForeground.complete(Unit)
                    testDispatcher.scheduler.advanceUntilIdle()

                    Then("the paywall is preloaded") {
                        assertEquals(listOf<String?>("paywall"), requestedPaywallIds)
                        assertEquals(
                            listOf(
                                InternalSuperwallEvent.PaywallPreload.State.Start,
                                InternalSuperwallEvent.PaywallPreload.State.Complete,
                            ),
                            preloadEvents,
                        )
                    }
                }
            }
        }

    @Test
    fun `a preload that waited for the foreground uses the config applied meanwhile`() =
        runTest(testDispatcher) {
            Given("a preload of the cached config waiting for the app's first foreground") {
                val factory = mockk<PaywallPreload.Factory>(relaxed = true)
                val storage = mockk<LocalStorage>(relaxed = true)
                val assignments = mockk<Assignments>(relaxed = true)
                val paywallManager = mockk<PaywallManager>(relaxed = true)

                fun configWith(experimentId: String) =
                    Config.stub().copy(
                        triggers =
                            setOf(
                                Trigger(
                                    eventName = "event",
                                    rules =
                                        listOf(
                                            TriggerRule.stub().apply {
                                                this.experimentId = experimentId
                                                this.experimentGroupId = "campaign"
                                            },
                                        ),
                                ),
                            ),
                    )
                val cachedConfig = configWith("old_exp")
                val refreshedConfig = configWith("new_exp")
                every { storage.getConfirmedAssignments() } returns
                    mapOf(
                        "old_exp" to
                            Experiment.Variant("old", Experiment.Variant.VariantType.TREATMENT, "old_paywall"),
                        "new_exp" to
                            Experiment.Variant("new", Experiment.Variant.VariantType.TREATMENT, "new_paywall"),
                    )
                every { assignments.unconfirmedAssignments } returns emptyMap()
                every { paywallManager.currentView } returns null

                mockkObject(WebviewChecker)
                every { WebviewChecker.webviewExists } returns true

                val requestedPaywallIds = mutableListOf<String?>()
                every {
                    factory.makePaywallRequest(any(), any(), any(), any(), any())
                } answers {
                    requestedPaywallIds.add(secondArg<ResponseIdentifiers>().paywallId)
                    mockk(relaxed = true)
                }

                var appliedConfig = cachedConfig
                val firstForeground = CompletableDeferred<Unit>()
                val preload =
                    PaywallPreload(
                        factory = factory,
                        scope = IOScope(testDispatcher),
                        storage = storage,
                        assignments = assignments,
                        paywallManager = paywallManager,
                        track = {},
                        awaitFirstForeground = { firstForeground.await() },
                        latestConfig = { appliedConfig },
                    )
                preload.preloadAllPaywalls(cachedConfig, mockk())
                testDispatcher.scheduler.advanceUntilIdle()

                When("a refreshed config is applied, and then the app comes to the foreground") {
                    appliedConfig = refreshedConfig
                    // Dropped: the first preload is still running.
                    preload.preloadAllPaywalls(refreshedConfig, mockk())
                    firstForeground.complete(Unit)
                    testDispatcher.scheduler.advanceUntilIdle()

                    Then("the refreshed config's paywalls are preloaded, not the cached config's") {
                        assertEquals(listOf<String?>("new_paywall"), requestedPaywallIds)
                    }
                }
            }
        }

    @Test
    fun `preloadPaywallsByNames waits for the app's first foreground`() =
        runTest(testDispatcher) {
            Given("a placement with a treatment assignment, in a process that has had no UI yet") {
                val factory = mockk<PaywallPreload.Factory>(relaxed = true)
                val storage = mockk<LocalStorage>(relaxed = true)
                val assignments = mockk<Assignments>(relaxed = true)
                val paywallManager = mockk<PaywallManager>(relaxed = true)

                val config =
                    Config.stub().copy(
                        triggers =
                            setOf(
                                Trigger(
                                    eventName = "placement",
                                    rules =
                                        listOf(
                                            TriggerRule.stub().apply {
                                                this.experimentId = "exp"
                                                this.experimentGroupId = "campaign"
                                            },
                                        ),
                                ),
                            ),
                    )
                every { storage.getConfirmedAssignments() } returns
                    mapOf(
                        "exp" to
                            Experiment.Variant("variant", Experiment.Variant.VariantType.TREATMENT, "paywall"),
                    )
                every { assignments.unconfirmedAssignments } returns emptyMap()
                every { paywallManager.currentView } returns null

                // Asking whether a WebView exists loads the WebView provider on API 23 to 25.
                mockkObject(WebviewChecker)
                every { WebviewChecker.webviewExists } returns true

                val requestedPaywallIds = mutableListOf<String?>()
                every {
                    factory.makePaywallRequest(any(), any(), any(), any(), any())
                } answers {
                    requestedPaywallIds.add(secondArg<ResponseIdentifiers>().paywallId)
                    mockk(relaxed = true)
                }

                val preloadEvents = mutableListOf<InternalSuperwallEvent.PaywallPreload.State>()
                val firstForeground = CompletableDeferred<Unit>()
                val preload =
                    PaywallPreload(
                        factory = factory,
                        scope = IOScope(testDispatcher),
                        storage = storage,
                        assignments = assignments,
                        paywallManager = paywallManager,
                        track = { event ->
                            if (event is InternalSuperwallEvent.PaywallPreload) {
                                preloadEvents.add(event.state)
                            }
                        },
                        awaitFirstForeground = { firstForeground.await() },
                    )

                When("the placement's paywalls are preloaded before the app has been in the foreground") {
                    preload.preloadPaywallsByNames(config, setOf("placement"))
                    testDispatcher.scheduler.advanceUntilIdle()

                    Then("nothing is preloaded or tracked, and the WebView isn't asked for") {
                        assertEquals(emptyList<String?>(), requestedPaywallIds)
                        assertEquals(emptyList<InternalSuperwallEvent.PaywallPreload.State>(), preloadEvents)
                        verify(exactly = 0) { WebviewChecker.webviewExists }
                    }
                }

                When("the app comes to the foreground") {
                    firstForeground.complete(Unit)
                    testDispatcher.scheduler.advanceUntilIdle()

                    Then("the paywall is preloaded") {
                        assertEquals(listOf<String?>("paywall"), requestedPaywallIds)
                        assertEquals(
                            listOf(
                                InternalSuperwallEvent.PaywallPreload.State.Start,
                                InternalSuperwallEvent.PaywallPreload.State.Complete,
                            ),
                            preloadEvents,
                        )
                    }
                }
            }
        }
}
