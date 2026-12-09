package com.superwall.sdk.paywall.view

import TemplateLogic
import android.app.Activity
import android.view.View
import android.view.ViewGroup
import com.superwall.sdk.And
import com.superwall.sdk.Given
import com.superwall.sdk.Then
import com.superwall.sdk.When
import com.superwall.sdk.analytics.internal.TrackingResult
import com.superwall.sdk.config.options.SuperwallOptions
import com.superwall.sdk.delegate.SuperwallDelegateAdapter
import com.superwall.sdk.game.GameControllerEvent
import com.superwall.sdk.models.config.ComputedPropertyRequest
import com.superwall.sdk.models.events.EventData
import com.superwall.sdk.models.paywall.Paywall
import com.superwall.sdk.models.product.ProductVariable
import com.superwall.sdk.network.device.DeviceHelper
import com.superwall.sdk.network.device.InterfaceStyle
import com.superwall.sdk.paywall.view.delegate.PaywallLoadingState
import com.superwall.sdk.paywall.view.delegate.PaywallViewEventCallback
import com.superwall.sdk.paywall.view.webview.PaywallUIDelegate
import com.superwall.sdk.paywall.view.webview.PaywallWebUI
import com.superwall.sdk.paywall.view.webview.SendPaywallMessages
import com.superwall.sdk.paywall.view.webview.messaging.PaywallMessage
import com.superwall.sdk.paywall.view.webview.messaging.PaywallMessageHandler
import com.superwall.sdk.paywall.view.webview.messaging.PaywallWebEvent
import com.superwall.sdk.paywall.view.webview.templating.models.JsonVariables
import com.superwall.sdk.paywall.view.webview.templating.models.Variables
import com.superwall.sdk.permissions.PermissionStatus
import com.superwall.sdk.permissions.PermissionType
import com.superwall.sdk.permissions.UserPermissions
import com.superwall.sdk.storage.LocalStorage
import com.superwall.sdk.web.WebPaywallRedeemer
import io.mockk.Runs
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.timeout
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PaywallViewTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var paywallView: PaywallView
    private lateinit var fakeWebUI: FakePaywallWebUI
    private lateinit var sendMessages: RecordingSendMessages
    private lateinit var delegateAdapter: SuperwallDelegateAdapter
    private lateinit var messageHandler: PaywallMessageHandler
    private lateinit var factory: PaywallView.Factory
    private lateinit var deviceHelper: DeviceHelper
    private lateinit var storage: LocalStorage

    private lateinit var redeemer: WebPaywallRedeemer

    @Before
    fun setUp() {
        val paywall = Paywall.stub()
        val state = PaywallViewState(paywall = paywall, locale = "en-US")
        val controller = PaywallView.PaywallController(state)

        messageHandler = mockk(relaxed = true)
        fakeWebUI = FakePaywallWebUI(messageHandler)
        sendMessages = RecordingSendMessages()
        redeemer = mockk(relaxed = true)

        factory = mockk(relaxed = true)
        delegateAdapter = mockk(relaxed = true)

        val trackingResult = mockk<TrackingResult>(relaxed = true)
        val options = SuperwallOptions()

        every { factory.makeSuperwallOptions() } returns options
        every { factory.delegate() } returns delegateAdapter
        every { factory.updatePaywallInfo(any()) } just Runs
        every { factory.getCurrentUserAttributes() } returns emptyMap()
        coEvery { factory.track(any()) } returns Result.success(trackingResult)
        coEvery { factory.internallyGetPresentationResult(any(), any()) } just Runs
        coEvery { factory.storePresentationObject(any(), any(), any()) } just Runs

        deviceHelper = mockk(relaxed = true)
        storage = mockk(relaxed = true)

        paywallView =
            PaywallView(
                context = context,
                eventCallback = null,
                callback = null,
                deviceHelper = deviceHelper,
                factory = factory,
                storage = storage,
                webView = fakeWebUI,
                cache = null,
                controller = controller,
                sendMessages = sendMessages,
                redeemer = redeemer,
            )
    }

    private fun viewWithBackgrounds(): PaywallView {
        val paywall = Paywall.stub().copy(backgroundColorHex = "#faf4ed", darkBackgroundColorHex = "#0e0e0e")
        return PaywallView(
            context = context,
            eventCallback = null,
            callback = null,
            deviceHelper = deviceHelper,
            factory = factory,
            storage = storage,
            webView = fakeWebUI,
            cache = null,
            controller = PaywallView.PaywallController(PaywallViewState(paywall = paywall, locale = "en-US")),
            sendMessages = sendMessages,
            redeemer = redeemer,
        )
    }

    private val lightBackground = android.graphics.Color.parseColor("#faf4ed")
    private val darkBackground = android.graphics.Color.parseColor("#0e0e0e")

    @Test
    fun webPurchaseLoading_putsTheSpinnerUpAndTakesItDown() {
        Given("a paywall that is ready") {
            paywallView.updateState(PaywallViewState.Updates.SetLoadingState(PaywallLoadingState.Ready))
            idleMainLooper()
            val readyBefore = fakeWebUI.readyCount

            When("a web purchase is redeemed") {
                paywallView.setWebPurchaseLoading(true)
                val whileRedeeming = paywallView.loadingState
                paywallView.setWebPurchaseLoading(false)
                idleMainLooper()

                Then("the spinner is up meanwhile, and the page is told it's ready again after") {
                    assertEquals(PaywallLoadingState.LoadingPurchase, whileRedeeming)
                    assertEquals(PaywallLoadingState.Ready, paywallView.loadingState)
                    assertEquals(readyBefore + 1, fakeWebUI.readyCount)
                }
            }
        }
    }

    @Test
    fun webPurchaseLoading_leavesAPageThatStartedLoadingAgainAlone() {
        Given("a paywall behind the purchase spinner while a web purchase is redeemed") {
            paywallView.updateState(PaywallViewState.Updates.SetLoadingState(PaywallLoadingState.Ready))
            paywallView.setWebPurchaseLoading(true)
            idleMainLooper()
            val readyBefore = fakeWebUI.readyCount

            When("its page starts loading again before the redemption is over") {
                paywallView.updateState(PaywallViewState.Updates.SetLoadingState(PaywallLoadingState.LoadingURL))
                paywallView.setWebPurchaseLoading(false)
                idleMainLooper()

                Then("the paywall is still loading, and its page isn't told it's ready") {
                    assertEquals(PaywallLoadingState.LoadingURL, paywallView.loadingState)
                    assertEquals(readyBefore, fakeWebUI.readyCount)
                }
            }
        }
    }

    @Test
    fun webPurchaseLoading_doesNotCoverAPageThatIsStillLoading() {
        Given("a paywall whose page is loading") {
            paywallView.updateState(PaywallViewState.Updates.SetLoadingState(PaywallLoadingState.LoadingURL))

            When("a web purchase starts being redeemed, then finishes") {
                paywallView.setWebPurchaseLoading(true)
                val whileRedeeming = paywallView.loadingState
                paywallView.setWebPurchaseLoading(false)

                Then("its loading state is its own throughout") {
                    assertEquals(PaywallLoadingState.LoadingURL, whileRedeeming)
                    assertEquals(PaywallLoadingState.LoadingURL, paywallView.loadingState)
                }
            }
        }
    }

    @Test
    fun backgroundColor_followsDarkInterfaceStyleOverride_whenSystemIsLight() {
        Given("the system in light mode and the interface style overridden to dark") {
            every { deviceHelper.interfaceStyleOverride } returns InterfaceStyle.DARK

            Then("the paywall uses its dark background") {
                assertEquals(darkBackground, viewWithBackgrounds().backgroundColor)
            }
        }
    }

    @Test
    @Config(sdk = [33], qualifiers = "night")
    fun backgroundColor_followsLightInterfaceStyleOverride_whenSystemIsDark() {
        Given("the system in dark mode and the interface style overridden to light") {
            every { deviceHelper.interfaceStyleOverride } returns InterfaceStyle.LIGHT

            Then("the paywall uses its light background") {
                assertEquals(lightBackground, viewWithBackgrounds().backgroundColor)
            }
        }
    }

    @Test
    @Config(sdk = [33], qualifiers = "night")
    fun backgroundColor_followsSystem_whenNoInterfaceStyleOverride() {
        Given("the system in dark mode and no interface style override") {
            every { deviceHelper.interfaceStyleOverride } returns null

            Then("the paywall uses its dark background") {
                assertEquals(darkBackground, viewWithBackgrounds().backgroundColor)
            }
        }
    }

    @Test
    fun attaching_repaintsBackground_whenInterfaceStyleChangedAfterCreation() {
        Given("a paywall view created before the interface style was overridden to dark") {
            every { deviceHelper.interfaceStyleOverride } returns null
            val view = viewWithBackgrounds()
            assertEquals(lightBackground, (view.background as android.graphics.drawable.ColorDrawable).color)
            every { deviceHelper.interfaceStyleOverride } returns InterfaceStyle.DARK

            When("the view is attached to a window") {
                val activity =
                    org.robolectric.Robolectric
                        .buildActivity(Activity::class.java)
                        .setup()
                        .get()
                activity.setContentView(view)

                Then("its own background is the dark one") {
                    assertEquals(darkBackground, (view.background as android.graphics.drawable.ColorDrawable).color)
                }
            }
        }
    }

    @Test
    fun handle_delegatesToInjectedSender() {
        Given("a PaywallView with a recording SendPaywallMessages") {
            val message = PaywallMessage.PaywallOpen

            When("handle is invoked") {
                paywallView.handle(message)

                Then("the message is forwarded to the injected sender") {
                    assertEquals(listOf(message), sendMessages.messages)
                }
            }
        }
    }

    @Test
    fun onThemeChanged_requestsTemplateRefresh() {
        Given("a PaywallView") {
            every { messageHandler.handle(any()) } just Runs

            When("onThemeChanged is called") {
                paywallView.onThemeChanged()

                Then("it asks the message handler for template refresh") {
                    verify(exactly = 1) {
                        messageHandler.handle(
                            withArg { handled ->
                                assertTrue(handled is PaywallMessage.TemplateParamsAndUserAttributes)
                            },
                        )
                    }
                }
            }
        }
    }

    @Test
    fun loadWebView_invokesSetupAndUpdatesLoadingState() {
        Given("loadWebView is triggered") {
            val latch = CountDownLatch(1)
            fakeWebUI.setupLatch = latch

            When("loadWebView is executed") {
                paywallView.loadWebView()

                Then("the WebUI is configured with the paywall URL and state updates") {
                    assertTrue(latch.await(3, TimeUnit.SECONDS))
                    assertEquals(
                        paywallView.state.paywall.url,
                        fakeWebUI.lastSetupUrl,
                    )
                    assertTrue(waitUntil { paywallView.state.loadingState is PaywallLoadingState.LoadingURL })
                }
            }
        }
    }

    @Test
    fun scroll_helpers_delegateToWebView() {
        Given("a PaywallView") {
            When("scrollBy/scrollTo are invoked") {
                paywallView.scrollBy(42)
                paywallView.scrollTo(84)

                Then("they delegate to the web component") {
                    assertEquals(0 to 42, fakeWebUI.lastScrollBy)
                    assertEquals(0 to 84, fakeWebUI.lastScrollTo)
                }
            }
        }
    }

    @Test
    fun gameControllerEventOccured_evaluatesJavascriptBridge() {
        Given("a game controller event") {
            val event =
                GameControllerEvent(
                    controllerElement = "button_a",
                    value = 1.0,
                    x = 0.0,
                    y = 0.0,
                    directional = false,
                )

            When("the event is forwarded to the paywall") {
                paywallView.gameControllerEventOccured(event)

                Then("the WebUI receives the encoded payload") {
                    val expectedPayload =
                        Json {
                            encodeDefaults = true
                            namingStrategy = JsonNamingStrategy.SnakeCase
                        }.encodeToString(GameControllerEvent.serializer(), event)
                    assertEquals(
                        listOf("window.paywall.accept([$expectedPayload])"),
                        fakeWebUI.evaluateCalls,
                    )
                }
            }
        }
    }

    @Test
    fun backButtonPressed_forwardsToMessageHandler() {
        Given("a paywall presented with the system back button pressed") {
            every { messageHandler.handle(any()) } just Runs

            When("the press is forwarded to the paywall") {
                paywallView.backButtonPressed()

                Then("the message handler receives BackButtonPressed") {
                    verify(exactly = 1) { messageHandler.handle(PaywallMessage.BackButtonPressed) }
                }
            }
        }
    }

    @Test
    fun destroyWebview_forwardsCall() {
        Given("a PaywallView") {
            When("destroyWebview is called") {
                paywallView.destroyWebview()

                Then("the web component is told to clean itself up") {
                    assertTrue(fakeWebUI.destroyed)
                }
            }
        }
    }

    @Test
    fun cleanup_removesChildrenAndClearsScrollListener() {
        Given("a PaywallView with children") {
            val child = View(context)
            paywallView.addView(child)
            fakeWebUI.onScrollChangeListener =
                object : PaywallWebUI.OnScrollChangeListener {
                    override fun onScrollChanged(
                        currentHorizontalScroll: Int,
                        currentVerticalScroll: Int,
                        oldHorizontalScroll: Int,
                        oldcurrentVerticalScroll: Int,
                    ) {
                    }
                }

            When("cleanup is invoked") {
                paywallView.cleanup()

                Then("children are cleared and listener removed") {
                    assertEquals(0, paywallView.childCount)
                    assertNull(fakeWebUI.onScrollChangeListener)
                }
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun handler_dispatches_template_message_to_webview() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val scope = CoroutineScope(dispatcher + Job())
            mockkObject(TemplateLogic)

            try {
                Given("a handler harness with template stubbing") {
                    coEvery {
                        TemplateLogic.getBase64EncodedTemplates(
                            any(),
                            any(),
                            any(),
                            any(),
                            any(),
                        )
                    } returns "encoded-templates"

                    val harness = buildHandlerHarness(scope)

                    When("the template params message is delivered") {
                        harness.handler.handle(PaywallMessage.TemplateParamsAndUserAttributes)
                        advanceUntilIdle()
                    }

                    Then("the template payload is pushed to the web UI") {
                        assertTrue(harness.webUI.evaluateCalls.any { it.contains("encoded-templates") })
                        coVerify(exactly = 1) {
                            TemplateLogic.getBase64EncodedTemplates(any(), any(), any(), any(), any())
                        }
                    }
                }
            } finally {
                unmockkObject(TemplateLogic)
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun handler_onReady_setsVersion_and_flushesQueuedMessages() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val scope = CoroutineScope(dispatcher + Job())
            mockkObject(TemplateLogic)
            try {
                Given("a harness with a queued paywall open event") {
                    coEvery {
                        TemplateLogic.getBase64EncodedTemplates(
                            any(),
                            any(),
                            any(),
                            any(),
                            any(),
                        )
                    } returns "encoded-templates"

                    val harness = buildHandlerHarness(scope)
                    harness.handler.handle(PaywallMessage.PaywallOpen)
                    advanceUntilIdle()
                    assertTrue(harness.webUI.evaluateCalls.none { it.contains("paywall_open") })

                    val version = "3.2.1"

                    When("the web view reports it is ready") {
                        harness.handler.handle(PaywallMessage.OnReady(version))
                        advanceUntilIdle()
                    }

                    Then("state is updated and queued messages flush") {
                        val actualVersion = harness.paywallView.state.paywall.paywalljsVersion
                        val actualLoadingState = harness.paywallView.state.loadingState
                        assertEquals(version, actualVersion)
                        assertTrue(actualLoadingState is PaywallLoadingState.Ready)
                        assertTrue(
                            "Expected queued paywall open event to flush, but evaluate calls were ${harness.webUI.evaluateCalls}",
                            harness.webUI.evaluateCalls.any { it.contains("paywall_open") },
                        )
                        coVerify(atLeast = 1) {
                            TemplateLogic.getBase64EncodedTemplates(any(), any(), any(), any(), any())
                        }
                    }
                }
            } finally {
                unmockkObject(TemplateLogic)
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun handler_close_notifies_eventCallback() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val scope = CoroutineScope(dispatcher + Job())

            val capturedEvents = mutableListOf<PaywallWebEvent>()
            val latch = CountDownLatch(1)
            val callback =
                PaywallViewEventCallback { event, _ ->
                    capturedEvents += event
                    latch.countDown()
                }

            val harness = buildHandlerHarness(scope, callback)

            Given("a paywall view with an event callback") {
                harness.handler.handle(PaywallMessage.Close)
                latch.await(500, TimeUnit.MILLISECONDS)

                Then("the close event is delivered") {
                    assertTrue(
                        "Expected Closed event, got $capturedEvents",
                        capturedEvents.contains(PaywallWebEvent.Closed),
                    )
                }
            }
            Dispatchers.resetMain()
        }

    private class RecordingSendMessages : SendPaywallMessages {
        val messages = mutableListOf<PaywallMessage>()

        override fun handle(message: PaywallMessage) {
            messages += message
        }
    }

    private data class HandlerHarness(
        val paywallView: PaywallView,
        val handler: PaywallMessageHandler,
        val webUI: FakePaywallWebUI,
    )

    private fun buildHandlerHarness(
        scope: CoroutineScope,
        eventCallback: PaywallViewEventCallback? = null,
    ): HandlerHarness {
        val options = SuperwallOptions()
        val optionsFactory =
            object : com.superwall.sdk.dependencies.OptionsFactory {
                override fun makeSuperwallOptions(): SuperwallOptions = options
            }

        lateinit var viewRef: PaywallView
        val scopeContext = scope.coroutineContext
        val fakeUserPermissions =
            object : UserPermissions {
                override fun hasPermission(permission: PermissionType): PermissionStatus = PermissionStatus.GRANTED

                override suspend fun requestPermission(
                    activity: Activity,
                    permission: PermissionType,
                ): PermissionStatus = PermissionStatus.GRANTED
            }
        val messageHandler =
            PaywallMessageHandler(
                factory = TestVariablesFactory,
                options = optionsFactory,
                track = { _ -> },
                setAttributes = { _ -> },
                getView = { viewRef },
                mainScope =
                    com.superwall.sdk.misc
                        .MainScope(scopeContext),
                ioScope =
                    object : CoroutineScope {
                        override val coroutineContext = scopeContext
                    },
                json = Json { encodeDefaults = true },
                encodeToB64 = { it },
                userPermissions = fakeUserPermissions,
                getActivity = { null },
                customCallbackRegistry =
                    com.superwall.sdk.paywall.presentation
                        .CustomCallbackRegistry(),
            )

        val state =
            PaywallViewState(
                paywall = Paywall.stub().copy(paywalljsVersion = null),
                locale = "en-US",
            )
        val controller = PaywallView.PaywallController(state)
        val webUI = FakePaywallWebUI(messageHandler)

        val localFactory = mockk<PaywallView.Factory>(relaxed = true)
        val localDelegate = mockk<SuperwallDelegateAdapter>(relaxed = true)
        val localTrackingResult = mockk<TrackingResult>(relaxed = true)

        every { localFactory.makeSuperwallOptions() } returns options
        every { localFactory.delegate() } returns localDelegate
        every { localFactory.updatePaywallInfo(any()) } just Runs
        every { localFactory.getCurrentUserAttributes() } returns emptyMap()
        coEvery { localFactory.track(any()) } returns Result.success(localTrackingResult)
        coEvery { localFactory.internallyGetPresentationResult(any(), any()) } just Runs
        coEvery { localFactory.storePresentationObject(any(), any(), any()) } just Runs

        viewRef =
            PaywallView(
                context = context,
                eventCallback = eventCallback,
                callback = null,
                deviceHelper = deviceHelper,
                factory = localFactory,
                storage = storage,
                webView = webUI,
                cache = null,
                controller = controller,
                sendMessages = messageHandler,
                redeemer = redeemer,
            )
        messageHandler.messageHandler = viewRef

        return HandlerHarness(viewRef, messageHandler, webUI)
    }

    private inner class FakePaywallWebUI(
        override val messageHandler: PaywallMessageHandler,
    ) : PaywallWebUI {
        override fun onPause() = Unit

        override fun onResume() = Unit

        override var delegate: PaywallUIDelegate? = null
        var lastScrollBy: Pair<Int, Int>? = null
        var lastScrollTo: Pair<Int, Int>? = null
        var lastSetupUrl: com.superwall.sdk.models.paywall.PaywallURL? = null
        var lastOnLoadFailed: ((com.superwall.sdk.paywall.view.webview.WebviewError) -> Unit)? = null
        var setupCount = 0
        var destroyed: Boolean = false
        var setupLatch: CountDownLatch? = null
        val evaluateCalls = mutableListOf<String>()
        var readyCount = 0
        private val view = View(context)

        override fun onPaywallReady() {
            readyCount++
        }

        override fun onView(perform: View.() -> Unit) {
            perform(view)
        }

        override fun enableBackgroundRendering() {
        }

        override fun scrollBy(
            x: Int,
            y: Int,
        ) {
            lastScrollBy = x to y
        }

        override fun scrollTo(
            x: Int,
            y: Int,
        ) {
            lastScrollTo = x to y
        }

        override fun setup(
            url: com.superwall.sdk.models.paywall.PaywallURL,
            onRenderCrashed: (Boolean, Int) -> Unit,
            onLoadFailed: (com.superwall.sdk.paywall.view.webview.WebviewError) -> Unit,
        ) {
            lastSetupUrl = url
            lastOnLoadFailed = onLoadFailed
            setupCount++
            setupLatch?.countDown()
        }

        override fun evaluate(
            code: String,
            resultCallback: ((String?) -> Unit)?,
        ) {
            evaluateCalls += code
            resultCallback?.invoke(null)
        }

        override fun destroyView() {
            destroyed = true
        }

        override var onScrollChangeListener: PaywallWebUI.OnScrollChangeListener? = null

        override fun detach(fromView: ViewGroup) {
        }

        override fun attach(toView: ViewGroup) {
        }
    }

    private fun waitUntil(
        timeoutMs: Long = 3_000,
        condition: () -> Boolean,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    // ===== Lifecycle & State Management Tests =====

    @Test
    fun loadWebView_withUnknownState_triggersSetup() {
        Given("a PaywallView with Unknown loading state") {
            val latch = CountDownLatch(1)
            fakeWebUI.setupLatch = latch
            assertEquals(PaywallLoadingState.Unknown, paywallView.state.loadingState)

            When("webview is loaded") {
                paywallView.loadWebView()

                Then("the webview setup is triggered") {
                    assertTrue(latch.await(3, TimeUnit.SECONDS))
                    assertEquals(paywallView.state.paywall.url, fakeWebUI.lastSetupUrl)
                }
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun beforeViewCreated_callsPresentationWillBegin() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                Given("a PaywallView that is ready to present") {
                    clearMocks(delegateAdapter, answers = false)

                    When("beforeViewCreated is called") {
                        paywallView.beforeViewCreated()

                        Then("willPresentPaywall is called on delegate") {
                            verify { delegateAdapter.willPresentPaywall(paywallView.info) }
                        }
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun onViewCreated_updatesStateAndNotifiesDelegate() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                Given("a PaywallView with viewCreatedCompletion") {
                    val completionLatch = CountDownLatch(1)
                    var completionCalled = false

                    paywallView.controller.updateState(
                        PaywallViewState.Updates.SetPresentationConfig(
                            styleOverride = null,
                            completion = { result ->
                                completionCalled = result
                                completionLatch.countDown()
                            },
                        ),
                    )

                    clearMocks(delegateAdapter, answers = false)

                    When("onViewCreated is called") {
                        paywallView.onViewCreated()
                        advanceUntilIdle()

                        Then("completion is invoked and state is updated") {
                            assertTrue(completionLatch.await(3, TimeUnit.SECONDS))
                            assertTrue(completionCalled)
                            assertTrue(paywallView.state.isPresented)
                            assertTrue(paywallView.state.presentationDidFinishPrepare)
                            verify { delegateAdapter.didPresentPaywall(paywallView.info) }
                        }
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun onViewCreated_flushesPendingMessages() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                Given("a PaywallView waiting for presentation completion") {
                    clearMocks(messageHandler, answers = false)

                    When("onViewCreated is invoked") {
                        paywallView.onViewCreated()
                        advanceUntilIdle()

                        Then("pending webview messages are flushed once") {
                            verify(exactly = 1) { messageHandler.flushPendingMessages() }
                        }
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun beforeOnDestroy_callsWillDismissDelegate() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                Given("a PaywallView") {
                    clearMocks(delegateAdapter, answers = false)

                    When("beforeOnDestroy is called for a finishing teardown") {
                        paywallView.beforeOnDestroy(forceCleanup = true)

                        Then("willDismissPaywall is called") {
                            verify { delegateAdapter.willDismissPaywall(paywallView.info) }
                        }
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun destroyed_cleansUpAndNotifiesDelegate() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val scope = CoroutineScope(dispatcher + Job())
            try {
                Given("a PaywallView with a state publisher") {
                    clearMocks(delegateAdapter, answers = false)

                    val statePublisher = MutableSharedFlow<com.superwall.sdk.paywall.presentation.internal.state.PaywallState>()
                    val emittedStates = mutableListOf<com.superwall.sdk.paywall.presentation.internal.state.PaywallState>()

                    scope.launch {
                        statePublisher.collect { emittedStates.add(it) }
                    }

                    paywallView.controller.updateState(
                        PaywallViewState.Updates.SetRequest(
                            req = mockk(relaxed = true),
                            publisher = statePublisher,
                            occurrence = null,
                            experiment = null,
                        ),
                    )

                    When("destroyed is called for a finishing teardown") {
                        paywallView.destroyed(forceCleanup = true)
                        advanceUntilIdle()

                        Then("state is cleaned up and delegate notified") {
                            val capturedInfo = slot<com.superwall.sdk.paywall.presentation.PaywallInfo>()
                            verify { delegateAdapter.didDismissPaywall(capture(capturedInfo)) }
                            assertFalse(paywallView.state.isPresented)
                        }
                    }
                }
            } finally {
                scope.cancel()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun destroyed_tellsThePageThePaywallClosed() {
        Given("a paywall on screen") {
            When("it is torn down after a dismissal") {
                runBlocking { paywallView.destroyed(forceCleanup = true) }

                Then("the page is told paywall_close, as it is told paywall_open") {
                    verify(timeout = 5_000) { messageHandler.handle(PaywallMessage.PaywallClose) }
                }
            }
        }
    }

    private fun makePaywallView(
        cache: com.superwall.sdk.paywall.manager.PaywallViewCache?,
        paywall: Paywall = Paywall.stub(),
    ): PaywallView {
        val state = PaywallViewState(paywall = paywall, locale = "en-US")
        val controller = PaywallView.PaywallController(state)
        return PaywallView(
            context = context,
            eventCallback = null,
            callback = null,
            deviceHelper = deviceHelper,
            factory = factory,
            storage = storage,
            webView = fakeWebUI,
            cache = cache,
            controller = controller,
            sendMessages = sendMessages,
            redeemer = redeemer,
        )
    }

    /**
     * Presents [view] in a real [SuperwallPaywallActivity], driven by Robolectric up to resumed.
     * The publisher buffers, so the teardown's Dismissed emit never suspends.
     */
    private fun presentInActivity(
        view: PaywallView,
        statePublisher: MutableSharedFlow<com.superwall.sdk.paywall.presentation.internal.state.PaywallState>,
    ): org.robolectric.android.controller.ActivityController<SuperwallPaywallActivity> {
        view.controller.updateState(
            PaywallViewState.Updates.SetRequest(
                req = mockk(relaxed = true),
                publisher = statePublisher,
                occurrence = null,
                experiment = null,
            ),
        )
        view.controller.updateState(PaywallViewState.Updates.SetPresentedAndFinished)
        val container =
            mockk<com.superwall.sdk.dependencies.DependencyContainer>(relaxed = true) {
                every { makeViewRegistry().retrieveView("paywall-key") } returns view
            }
        com.superwall.sdk.dependencies.SuperwallGraph.attach(container)
        val intent =
            android.content.Intent(context, SuperwallPaywallActivity::class.java)
                .putExtra("viewKey", "paywall-key")
        val activityController =
            org.robolectric.Robolectric.buildActivity(SuperwallPaywallActivity::class.java, intent)
        activityController.get().setTheme(androidx.appcompat.R.style.Theme_AppCompat)
        activityController.create().start().resume()
        idleMainLooper()
        return activityController
    }

    private fun idleMainLooper() {
        org.robolectric.Shadows
            .shadowOf(android.os.Looper.getMainLooper())
            .idle()
    }

    private fun dismissedStates(
        publisher: MutableSharedFlow<com.superwall.sdk.paywall.presentation.internal.state.PaywallState>,
    ) = publisher.replayCache.filterIsInstance<com.superwall.sdk.paywall.presentation.internal.state.PaywallState.Dismissed>()

    @Test
    fun activityFinishedWhileStopped_runsFinishingTeardown_andClearsActiveKey() {
        Given("a paywall presented in SuperwallPaywallActivity that was backgrounded (non-finishing stop)") {
            clearMocks(delegateAdapter, answers = false)
            val cache = mockk<com.superwall.sdk.paywall.manager.PaywallViewCache>(relaxed = true)
            val view = makePaywallView(cache)
            val statePublisher =
                MutableSharedFlow<com.superwall.sdk.paywall.presentation.internal.state.PaywallState>(
                    replay = 1,
                    extraBufferCapacity = 8,
                )
            val trackedEvents =
                java.util.Collections.synchronizedList(
                    mutableListOf<com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent>(),
                )
            val backgroundCloseLatch = CountDownLatch(1)
            captureTrackedEvents(trackedEvents, backgroundCloseLatch)
            val activityController = presentInActivity(view, statePublisher)
            try {
                activityController.pause().stop()
                idleMainLooper()
                verify(exactly = 0) { cache.activePaywallVcKey = null }
                assertTrue("Expected paywall_close on the background stop", backgroundCloseLatch.await(2, TimeUnit.SECONDS))

                When("the system finishes the stopped activity, so it only gets onDestroy") {
                    activityController.get().finish()
                    activityController.destroy()
                    idleMainLooper()

                    Then("the paywall is dismissed and no longer the active paywall") {
                        verify { cache.activePaywallVcKey = null }
                        verify(exactly = 1) { delegateAdapter.willDismissPaywall(any()) }
                        verify(exactly = 1) { delegateAdapter.didDismissPaywall(any()) }
                        assertEquals(1, dismissedStates(statePublisher).size)
                        assertFalse(view.state.isPresented)
                    }

                    And("paywall_close is tracked only once, when the paywall left the screen") {
                        // Give a second close, tracked on the IO scope, time to show up.
                        Thread.sleep(500)
                        assertEquals(
                            "Expected one PaywallClose, got $trackedEvents",
                            1,
                            trackedEvents.toList().count {
                                it is com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent.PaywallClose
                            },
                        )
                    }
                }
            } finally {
                com.superwall.sdk.dependencies.SuperwallGraph
                    .detach(com.superwall.sdk.dependencies.SuperwallGraph.container)
            }
        }
    }

    @Test
    fun appTakesOverViewWhileOldActivityFinishes_oldTeardownLeavesTheAppsPresentationAlone() {
        Given("a paywall presented by the SDK in SuperwallPaywallActivity") {
            clearMocks(delegateAdapter, answers = false)
            val cache = mockk<com.superwall.sdk.paywall.manager.PaywallViewCache>(relaxed = true)
            val view = makePaywallView(cache)
            val sdkPublisher =
                MutableSharedFlow<com.superwall.sdk.paywall.presentation.internal.state.PaywallState>(
                    replay = 1,
                    extraBufferCapacity = 8,
                )
            val activityController = presentInActivity(view, sdkPublisher)
            try {
                When("the user closes it, and the app shows the same cached view before the old activity is destroyed") {
                    activityController.get().finish()
                    activityController.pause().stop()
                    idleMainLooper()

                    val (appCallback, appPublisher) = takeOverForTheApp(view)
                    val appContainer = android.widget.FrameLayout(context)
                    appContainer.addView(view)
                    view.controller.updateState(PaywallViewState.Updates.SetPresentedAndFinished)

                    activityController.destroy()
                    idleMainLooper()

                    Then("the app's paywall stays on screen, presented, with its callback") {
                        assertEquals(appContainer, view.parent)
                        assertEquals(appCallback, view.callback)
                        assertTrue(view.state.isPresented)
                        assertTrue(dismissedStates(appPublisher).isEmpty())
                    }
                }
            } finally {
                com.superwall.sdk.dependencies.SuperwallGraph
                    .detach(com.superwall.sdk.dependencies.SuperwallGraph.container)
            }
        }
    }

    /** What getPaywall() does on a cache hit, before the app adds the view to its own layout. */
    private fun takeOverForTheApp(
        view: PaywallView,
    ): Pair<
        com.superwall.sdk.paywall.view.delegate.PaywallViewDelegateAdapter,
        MutableSharedFlow<com.superwall.sdk.paywall.presentation.internal.state.PaywallState>,
    > {
        val appCallback = mockk<com.superwall.sdk.paywall.view.delegate.PaywallViewDelegateAdapter>(relaxed = true)
        val appPublisher =
            MutableSharedFlow<com.superwall.sdk.paywall.presentation.internal.state.PaywallState>(
                replay = 1,
                extraBufferCapacity = 8,
            )
        view.callback = appCallback
        view.updateState(
            PaywallViewState.Updates.SetRequest(
                req = mockk(relaxed = true),
                publisher = appPublisher,
                occurrence = null,
                experiment = null,
            ),
        )
        view.resetTransientPresentationState()
        view.prepareToDisplay()
        return appCallback to appPublisher
    }

    @Test
    fun appTakesOverViewButHasNotAttachedItYet_oldTeardownLeavesItAlone() {
        Given("a paywall presented by the SDK in SuperwallPaywallActivity") {
            clearMocks(delegateAdapter, answers = false)
            val cache = mockk<com.superwall.sdk.paywall.manager.PaywallViewCache>(relaxed = true)
            val view = makePaywallView(cache)
            val sdkPublisher =
                MutableSharedFlow<com.superwall.sdk.paywall.presentation.internal.state.PaywallState>(
                    replay = 1,
                    extraBufferCapacity = 8,
                )
            val activityController = presentInActivity(view, sdkPublisher)
            try {
                When("the app takes the view over, and the old activity is destroyed before the app has attached it") {
                    activityController.get().finish()
                    activityController.pause().stop()
                    idleMainLooper()

                    val (appCallback, appPublisher) = takeOverForTheApp(view)
                    // Stands in for the web view, which this test's view doesn't add.
                    view.addView(android.view.View(context))
                    val childCount = view.childCount
                    assertEquals(null, view.parent)

                    activityController.destroy()
                    idleMainLooper()

                    Then("the view keeps its callback and children, and lets go of the old activity") {
                        assertEquals(appCallback, view.callback)
                        assertTrue(childCount > 0)
                        assertEquals(childCount, view.childCount)
                        assertTrue(dismissedStates(appPublisher).isEmpty())
                        assertEquals(null, view.encapsulatingActivity)
                    }
                }
            } finally {
                com.superwall.sdk.dependencies.SuperwallGraph
                    .detach(com.superwall.sdk.dependencies.SuperwallGraph.container)
            }
        }
    }

    @Test
    fun appTakesOverViewBeforeOldActivityStops_oldTeardownDoesNotDismissIt() {
        Given("a paywall presented by the SDK in SuperwallPaywallActivity") {
            clearMocks(delegateAdapter, answers = false)
            val cache = mockk<com.superwall.sdk.paywall.manager.PaywallViewCache>(relaxed = true)
            val view = makePaywallView(cache)
            val sdkPublisher =
                MutableSharedFlow<com.superwall.sdk.paywall.presentation.internal.state.PaywallState>(
                    replay = 1,
                    extraBufferCapacity = 8,
                )
            val activityController = presentInActivity(view, sdkPublisher)
            try {
                When("the app takes the view over as soon as the old activity finishes") {
                    activityController.get().finish()
                    val (appCallback, appPublisher) = takeOverForTheApp(view)
                    view.controller.updateState(PaywallViewState.Updates.SetPresentedAndFinished)

                    activityController.pause().stop().destroy()
                    idleMainLooper()

                    Then("the app's presentation isn't dismissed or told it finished") {
                        assertEquals(appCallback, view.callback)
                        assertTrue(view.state.isPresented)
                        assertTrue(dismissedStates(appPublisher).isEmpty())
                        coVerify(exactly = 0) { appCallback.onFinished(any(), any(), any()) }
                    }
                }
            } finally {
                com.superwall.sdk.dependencies.SuperwallGraph
                    .detach(com.superwall.sdk.dependencies.SuperwallGraph.container)
            }
        }
    }

    @Test
    fun activityDestroyed_withoutTakeover_stillCleansUpItsView() {
        Given("a paywall presented by the SDK in SuperwallPaywallActivity, with a callback") {
            clearMocks(delegateAdapter, answers = false)
            val cache = mockk<com.superwall.sdk.paywall.manager.PaywallViewCache>(relaxed = true)
            val view = makePaywallView(cache)
            val statePublisher =
                MutableSharedFlow<com.superwall.sdk.paywall.presentation.internal.state.PaywallState>(
                    replay = 1,
                    extraBufferCapacity = 8,
                )
            val activityController = presentInActivity(view, statePublisher)
            view.callback = mockk(relaxed = true)
            try {
                When("the activity finishes and is destroyed") {
                    activityController.get().finish()
                    activityController.pause().stop().destroy()
                    idleMainLooper()

                    Then("its view is cleaned up") {
                        assertEquals(null, view.callback)
                        assertEquals(null, view.parent)
                    }
                }
            } finally {
                com.superwall.sdk.dependencies.SuperwallGraph
                    .detach(com.superwall.sdk.dependencies.SuperwallGraph.container)
            }
        }
    }

    @Test
    fun activityFinishedWhileVisible_runsFinishingTeardownOnce() {
        Given("a paywall presented in SuperwallPaywallActivity") {
            clearMocks(delegateAdapter, answers = false)
            val cache = mockk<com.superwall.sdk.paywall.manager.PaywallViewCache>(relaxed = true)
            val view = makePaywallView(cache)
            val statePublisher =
                MutableSharedFlow<com.superwall.sdk.paywall.presentation.internal.state.PaywallState>(
                    replay = 1,
                    extraBufferCapacity = 8,
                )
            val activityController = presentInActivity(view, statePublisher)
            try {
                When("the visible activity finishes and goes through pause, stop and destroy") {
                    activityController.get().finish()
                    activityController.pause().stop().destroy()
                    idleMainLooper()

                    Then("the finishing teardown runs once") {
                        verify { cache.activePaywallVcKey = null }
                        verify(exactly = 1) { delegateAdapter.didDismissPaywall(any()) }
                    }
                }
            } finally {
                com.superwall.sdk.dependencies.SuperwallGraph
                    .detach(com.superwall.sdk.dependencies.SuperwallGraph.container)
            }
        }
    }

    private fun captureTrackedEvents(
        into: MutableList<com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent>,
        closeLatch: CountDownLatch,
        openLatch: CountDownLatch? = null,
    ) {
        val trackingResult = mockk<TrackingResult>(relaxed = true)
        coEvery { factory.track(any()) } answers {
            val event = firstArg<com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent>()
            into.add(event)
            if (event is com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent.PaywallClose) {
                closeLatch.countDown()
            }
            if (event is com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent.PaywallOpen) {
                openLatch?.countDown()
            }
            Result.success(trackingResult)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun destroyed_onNonFinishingBackgroundStop_tracksCloseButDoesNotRunDismissTeardown() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val scope = CoroutineScope(dispatcher + Job())
            try {
                Given("a presented PaywallView, not browser-presented, with no dismiss initiated") {
                    clearMocks(delegateAdapter, answers = false)
                    val cache = mockk<com.superwall.sdk.paywall.manager.PaywallViewCache>(relaxed = true)
                    val view = makePaywallView(cache)

                    val trackedEvents =
                        java.util.Collections.synchronizedList(
                            mutableListOf<com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent>(),
                        )
                    val closeLatch = CountDownLatch(1)
                    captureTrackedEvents(trackedEvents, closeLatch)

                    val statePublisher =
                        MutableSharedFlow<com.superwall.sdk.paywall.presentation.internal.state.PaywallState>(
                            replay = 1,
                            extraBufferCapacity = 8,
                        )
                    val dismissedStates =
                        mutableListOf<com.superwall.sdk.paywall.presentation.internal.state.PaywallState.Dismissed>()
                    scope.launch {
                        statePublisher.collect {
                            if (it is com.superwall.sdk.paywall.presentation.internal.state.PaywallState.Dismissed) {
                                dismissedStates.add(it)
                            }
                        }
                    }

                    view.controller.updateState(
                        PaywallViewState.Updates.SetRequest(
                            req = mockk(relaxed = true),
                            publisher = statePublisher,
                            occurrence = null,
                            experiment = null,
                        ),
                    )
                    view.controller.updateState(PaywallViewState.Updates.SetPresentedAndFinished)
                    assertTrue("Precondition: paywall presented", view.state.isPresented)
                    assertFalse("Precondition: no browser view open", view.state.isBrowserViewPresented)

                    When("the Activity is stopped WITHOUT finishing: destroyed(forceCleanup = false)") {
                        view.destroyed(forceCleanup = false)
                        advanceUntilIdle()

                        Then("paywall_close is tracked but no dismissal teardown runs") {
                            assertTrue(
                                "Expected a PaywallClose on a non-finishing background stop",
                                closeLatch.await(2, TimeUnit.SECONDS),
                            )
                            view.destroyed(forceCleanup = false)
                            advanceUntilIdle()
                            assertEquals(
                                "Expected exactly one PaywallClose tracked, got $trackedEvents",
                                1,
                                trackedEvents.toList().count {
                                    it is com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent.PaywallClose
                                },
                            )
                            verify(exactly = 0) { delegateAdapter.didDismissPaywall(any()) }
                            assertTrue("Expected no Dismissed state emitted", dismissedStates.isEmpty())
                            assertTrue("Paywall should remain presented", view.state.isPresented)
                            verify(exactly = 0) { cache.activePaywallVcKey = null }
                        }
                    }
                }
            } finally {
                scope.cancel()
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun onViewCreated_afterBackgroundStop_tracksPaywallOpenAgain() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                Given("a presented PaywallView that was backgrounded (non-finishing stop)") {
                    clearMocks(delegateAdapter, answers = false)
                    val view = makePaywallView(cache = null)

                    val trackedEvents =
                        java.util.Collections.synchronizedList(
                            mutableListOf<com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent>(),
                        )
                    val closeLatch = CountDownLatch(1)
                    val openLatch = CountDownLatch(1)
                    captureTrackedEvents(trackedEvents, closeLatch, openLatch)

                    view.controller.updateState(PaywallViewState.Updates.SetPresentedAndFinished)

                    view.destroyed(forceCleanup = false)
                    assertTrue(
                        "Precondition: PaywallClose tracked on background",
                        closeLatch.await(2, TimeUnit.SECONDS),
                    )
                    assertTrue("Precondition: flagged as closed for background", view.state.closedForBackground)

                    When("the Activity resumes: onViewCreated()") {
                        view.onViewCreated()
                        advanceUntilIdle()

                        Then("paywall_open is tracked again without re-running the presentation flow") {
                            assertTrue(
                                "Expected a PaywallOpen on foreground after a background close",
                                openLatch.await(2, TimeUnit.SECONDS),
                            )
                            assertFalse("Background-close flag should be cleared", view.state.closedForBackground)
                            verify(exactly = 0) { delegateAdapter.didPresentPaywall(any()) }
                        }
                    }

                    When("the Activity resumes again with no background close in between") {
                        val openCountAfterFirstResume =
                            trackedEvents.toList().count {
                                it is com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent.PaywallOpen
                            }
                        view.onViewCreated()
                        advanceUntilIdle()

                        Then("no additional paywall_open is tracked") {
                            Thread.sleep(300)
                            assertEquals(
                                "Expected no extra PaywallOpen on a plain resume, got $trackedEvents",
                                openCountAfterFirstResume,
                                trackedEvents.toList().count {
                                    it is com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent.PaywallOpen
                                },
                            )
                        }
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun resetTransientPresentationState_clearsStalePurchaseSpinnerAndPrepareFlag_soRepresentReWires() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                Given("a cached view left with stale transient state after a non-finishing stop mid-purchase") {
                    val view = makePaywallView(cache = null)
                    // A finished presentation whose purchase spinner never got torn down (#431):
                    view.controller.updateState(PaywallViewState.Updates.SetPresentedAndFinished)
                    view.controller.updateState(
                        PaywallViewState.Updates.SetLoadingState(PaywallLoadingState.LoadingPurchase),
                    )
                    assertTrue(
                        "Precondition: stale LoadingPurchase spinner",
                        view.state.loadingState is PaywallLoadingState.LoadingPurchase,
                    )
                    assertTrue(
                        "Precondition: stale presentationDidFinishPrepare",
                        view.state.presentationDidFinishPrepare,
                    )

                    When("the cached view is re-presented (PaywallManager resets transient state on cache-hit)") {
                        view.resetTransientPresentationState()
                        advanceUntilIdle()

                        Then("the spinner is cleared and onViewCreated() will re-wire instead of early-returning") {
                            assertTrue(
                                "Stale purchase spinner should be reset to Ready",
                                view.state.loadingState is PaywallLoadingState.Ready,
                            )
                            assertFalse(
                                "presentationDidFinishPrepare must be reset so onViewCreated() re-wires",
                                view.state.presentationDidFinishPrepare,
                            )
                            assertTrue(
                                "presentationWillPrepare must be re-armed for the new presentation",
                                view.state.presentationWillPrepare,
                            )
                        }
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun destroyed_whenFinishingAfterDismiss_emitsTerminalPaywallCloseWithReason_andClearsActiveKey() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val scope = CoroutineScope(dispatcher + Job())
            try {
                Given("a presented PaywallView with a dismiss initiated (SystemLogic / Purchased)") {
                    clearMocks(delegateAdapter, answers = false)
                    val cache = mockk<com.superwall.sdk.paywall.manager.PaywallViewCache>(relaxed = true)
                    val view = makePaywallView(cache)

                    val trackedEvents =
                        java.util.Collections.synchronizedList(
                            mutableListOf<com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent>(),
                        )
                    val closeLatch = CountDownLatch(1)
                    captureTrackedEvents(trackedEvents, closeLatch)

                    val statePublisher =
                        MutableSharedFlow<com.superwall.sdk.paywall.presentation.internal.state.PaywallState>(
                            replay = 1,
                            extraBufferCapacity = 8,
                        )
                    val dismissedStates =
                        mutableListOf<com.superwall.sdk.paywall.presentation.internal.state.PaywallState.Dismissed>()
                    scope.launch {
                        statePublisher.collect {
                            if (it is com.superwall.sdk.paywall.presentation.internal.state.PaywallState.Dismissed) {
                                dismissedStates.add(it)
                            }
                        }
                    }

                    view.controller.updateState(
                        PaywallViewState.Updates.SetRequest(
                            req = mockk(relaxed = true),
                            publisher = statePublisher,
                            occurrence = null,
                            experiment = null,
                        ),
                    )
                    view.controller.updateState(PaywallViewState.Updates.SetPresentedAndFinished)
                    view.controller.updateState(
                        PaywallViewState.Updates.InitiateDismiss(
                            result =
                                com.superwall.sdk.paywall.presentation.internal.state
                                    .PaywallResult.Purchased("com.test.product"),
                            closeReason = com.superwall.sdk.paywall.presentation.PaywallCloseReason.SystemLogic,
                            completion = null,
                        ),
                    )

                    When("the Activity finishes: destroyed(forceCleanup = true)") {
                        view.destroyed(forceCleanup = true)
                        advanceUntilIdle()
                        assertTrue(
                            "Expected a terminal PaywallClose on a finishing teardown",
                            closeLatch.await(2, TimeUnit.SECONDS),
                        )

                        Then("the full teardown runs and the close carries the SystemLogic reason") {
                            val closeEvent =
                                trackedEvents.toList().filterIsInstance<
                                    com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent.PaywallClose,
                                >().firstOrNull()
                            assertNotNull("Expected PaywallClose on finishing teardown", closeEvent)
                            assertTrue(
                                "Expected PaywallClose(closeReason = SystemLogic), got ${closeEvent!!.paywallInfo.closeReason}",
                                closeEvent.paywallInfo.closeReason is
                                    com.superwall.sdk.paywall.presentation.PaywallCloseReason.SystemLogic,
                            )
                            verify { delegateAdapter.didDismissPaywall(any()) }
                            assertTrue("Expected Dismissed state emitted", dismissedStates.isNotEmpty())
                            assertTrue(
                                "Expected Dismissed to carry the Purchased result",
                                dismissedStates.last().paywallResult is
                                    com.superwall.sdk.paywall.presentation.internal.state.PaywallResult.Purchased,
                            )
                            assertFalse("Presentation state should be cleared on finish", view.state.isPresented)
                            verify { cache.activePaywallVcKey = null }
                        }
                    }
                }
            } finally {
                scope.cancel()
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun beforeOnDestroy_onNonFinishingBackgroundStop_doesNotCallWillDismiss() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                Given("a presented PaywallView, not browser-presented") {
                    clearMocks(delegateAdapter, answers = false)
                    val view = makePaywallView(cache = null)
                    view.controller.updateState(PaywallViewState.Updates.SetPresentedAndFinished)

                    When("the Activity pauses WITHOUT finishing: beforeOnDestroy(forceCleanup = false)") {
                        view.beforeOnDestroy(forceCleanup = false)

                        Then("willDismissPaywall is NOT called") {
                            verify(exactly = 0) { delegateAdapter.willDismissPaywall(any()) }
                        }
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun stateListener_triggersLoadingStateChange() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                Given("a PaywallView with state listener started") {
                    var loadingStateChangeCalled = false
                    val originalLoadingStateDidChange = paywallView::loadingStateDidChange

                    // Mock the loadingStateDidChange by updating state
                    val initialState = paywallView.state.loadingState

                    When("loading state changes") {
                        paywallView.controller.updateState(
                            PaywallViewState.Updates.SetLoadingState(PaywallLoadingState.Ready),
                        )
                        advanceUntilIdle()

                        Then("the loading state is updated") {
                            assertTrue(paywallView.state.loadingState is PaywallLoadingState.Ready)
                            assertTrue(paywallView.state.loadingState != initialState)
                        }
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    // ===== Loading State Changes Tests =====

    @Test
    fun loadingStateChange_toLoadingURL_showsShimmer() {
        Given("a PaywallView that is presented") {
            paywallView.controller.updateState(PaywallViewState.Updates.SetPresentedAndFinished)

            When("loading state changes to LoadingURL") {
                paywallView.controller.updateState(
                    PaywallViewState.Updates.SetLoadingState(PaywallLoadingState.LoadingURL),
                )
                paywallView.loadingStateDidChange()

                Then("state reflects LoadingURL") {
                    assertTrue(paywallView.state.loadingState is PaywallLoadingState.LoadingURL)
                }
            }
        }
    }

    @Test
    fun loadingStateChange_toLoadingPurchase_shouldTriggerLoadingView() {
        Given("a PaywallView that is presented") {
            paywallView.controller.updateState(PaywallViewState.Updates.SetPresentedAndFinished)

            When("loading state changes to LoadingPurchase") {
                paywallView.controller.updateState(
                    PaywallViewState.Updates.SetLoadingState(PaywallLoadingState.LoadingPurchase),
                )
                paywallView.loadingStateDidChange()

                Then("state reflects LoadingPurchase") {
                    assertTrue(paywallView.state.loadingState is PaywallLoadingState.LoadingPurchase)
                }
            }
        }
    }

    @Test
    fun loadingStateChange_toManualLoading_shouldTriggerLoadingView() {
        Given("a PaywallView that is presented") {
            paywallView.controller.updateState(PaywallViewState.Updates.SetPresentedAndFinished)

            When("loading state changes to ManualLoading") {
                paywallView.controller.updateState(
                    PaywallViewState.Updates.SetLoadingState(PaywallLoadingState.ManualLoading),
                )
                paywallView.loadingStateDidChange()

                Then("state reflects ManualLoading") {
                    assertTrue(paywallView.state.loadingState is PaywallLoadingState.ManualLoading)
                }
            }
        }
    }

    @Test
    fun loadingStateChange_toReady_hidesLoadingAndShimmer() {
        Given("a PaywallView that is presented and loading") {
            paywallView.controller.updateState(PaywallViewState.Updates.SetPresentedAndFinished)
            paywallView.controller.updateState(
                PaywallViewState.Updates.SetLoadingState(PaywallLoadingState.LoadingPurchase),
            )

            When("loading state changes to Ready") {
                paywallView.controller.updateState(
                    PaywallViewState.Updates.SetLoadingState(PaywallLoadingState.Ready),
                )
                paywallView.loadingStateDidChange()

                Then("state reflects Ready") {
                    assertTrue(paywallView.state.loadingState is PaywallLoadingState.Ready)
                }
            }
        }
    }

    @Test
    fun toggleSpinner_hidesSpinner_whenCurrentlyLoading() {
        Given("a PaywallView in LoadingPurchase state") {
            paywallView.controller.updateState(
                PaywallViewState.Updates.SetLoadingState(PaywallLoadingState.LoadingPurchase),
            )

            When("toggleSpinner is called with hidden=true") {
                paywallView.controller.updateState(
                    PaywallViewState.Updates.ToggleSpinner(hidden = true),
                )

                Then("state changes to Ready") {
                    assertTrue(paywallView.state.loadingState is PaywallLoadingState.Ready)
                }
            }
        }
    }

    @Test
    fun toggleSpinner_showsSpinner_whenCurrentlyReady() {
        Given("a PaywallView in Ready state") {
            paywallView.controller.updateState(
                PaywallViewState.Updates.SetLoadingState(PaywallLoadingState.Ready),
            )

            When("toggleSpinner is called with hidden=false") {
                paywallView.controller.updateState(
                    PaywallViewState.Updates.ToggleSpinner(hidden = false),
                )

                Then("state changes to ManualLoading") {
                    assertTrue(paywallView.state.loadingState is PaywallLoadingState.ManualLoading)
                }
            }
        }
    }

    @Test
    fun toggleSpinner_noOp_whenHidingAndNotLoading() {
        Given("a PaywallView in Ready state") {
            paywallView.controller.updateState(
                PaywallViewState.Updates.SetLoadingState(PaywallLoadingState.Ready),
            )

            When("toggleSpinner is called with hidden=true") {
                paywallView.controller.updateState(
                    PaywallViewState.Updates.ToggleSpinner(hidden = true),
                )

                Then("state remains Ready") {
                    assertTrue(paywallView.state.loadingState is PaywallLoadingState.Ready)
                }
            }
        }
    }

    // ===== Timeout Flow Tests =====

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun timeout_doesNotFire_whenReadyArrivesBeforeDeadline() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                Given("a PaywallController starting in Unknown state") {
                    val state = PaywallViewState(paywall = Paywall.stub(), locale = "en-US")
                    val controller = PaywallView.PaywallController(state)
                    var timeoutFired = false
                    var readyReceived = false

                    When("Ready arrives before the timeout") {
                        val job =
                            launch {
                                controller.currentState
                                    .filter { it.loadingState == PaywallLoadingState.Ready }
                                    .map { Result.success(it.loadingState) }
                                    .timeout(5.seconds)
                                    .catch { err ->
                                        emit(Result.failure(err))
                                    }.first()
                                    .onSuccess {
                                        readyReceived = true
                                    }.onFailure {
                                        timeoutFired = true
                                    }
                            }

                        // Set Ready before timeout
                        controller.updateState(
                            PaywallViewState.Updates.SetLoadingState(PaywallLoadingState.Ready),
                        )
                        advanceUntilIdle()
                        job.join()

                        Then("Ready is received and timeout does not fire") {
                            assertTrue("Expected Ready to be received", readyReceived)
                            assertFalse("Expected timeout NOT to fire", timeoutFired)
                        }
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun timeout_fires_whenReadyDoesNotArrive() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                Given("a PaywallController that stays in Unknown state") {
                    val state = PaywallViewState(paywall = Paywall.stub(), locale = "en-US")
                    val controller = PaywallView.PaywallController(state)
                    var timeoutFired = false
                    var readyReceived = false

                    When("the timeout elapses without Ready") {
                        val job =
                            launch {
                                controller.currentState
                                    .filter { it.loadingState == PaywallLoadingState.Ready }
                                    .map { Result.success(it.loadingState) }
                                    .timeout(1.seconds)
                                    .catch { err ->
                                        emit(Result.failure(err))
                                    }.first()
                                    .onSuccess {
                                        readyReceived = true
                                    }.onFailure {
                                        timeoutFired = true
                                    }
                            }

                        advanceUntilIdle()
                        job.join()

                        Then("timeout fires and no Ready is received") {
                            assertTrue("Expected timeout to fire", timeoutFired)
                            assertFalse("Expected Ready NOT to be received", readyReceived)
                        }
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun timeout_doesNotThrow_noSuchElementException() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                Given("a PaywallController that stays in Unknown state") {
                    val state = PaywallViewState(paywall = Paywall.stub(), locale = "en-US")
                    val controller = PaywallView.PaywallController(state)
                    var caughtException: Throwable? = null

                    When("the timeout elapses") {
                        val job =
                            launch {
                                try {
                                    controller.currentState
                                        .filter { it.loadingState == PaywallLoadingState.Ready }
                                        .map { Result.success(it.loadingState) }
                                        .timeout(1.seconds)
                                        .catch { err ->
                                            emit(Result.failure(err))
                                        }.first()
                                } catch (e: Throwable) {
                                    caughtException = e
                                }
                            }

                        advanceUntilIdle()
                        job.join()

                        Then("no NoSuchElementException is thrown") {
                            assertNull(
                                "Expected no exception but got: $caughtException",
                                caughtException,
                            )
                        }
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    private object TestVariablesFactory : com.superwall.sdk.dependencies.VariablesFactory {
        override suspend fun makeJsonVariables(
            products: List<ProductVariable>?,
            computedPropertyRequests: List<ComputedPropertyRequest>,
            event: EventData?,
        ): JsonVariables =
            JsonVariables(
                eventName = "template_variables",
                variables =
                    Variables(
                        user = emptyMap(),
                        device = emptyMap(),
                        params = emptyMap(),
                    ),
            )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun onViewCreated_mintsPresentationIdOnlyForANewPresentation() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                Given("a PaywallView presented once, whose paywall_open consumed the fetch-time id") {
                    clearMocks(delegateAdapter, answers = false)
                    val view = makePaywallView(cache = null, paywall = Paywall.stub().copy(presentationId = "first"))

                    val trackedEvents =
                        java.util.Collections.synchronizedList(
                            mutableListOf<com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent>(),
                        )
                    // Counts down once per paywall_open; the test expects exactly two.
                    val openLatch = CountDownLatch(2)
                    captureTrackedEvents(trackedEvents, CountDownLatch(1), openLatch)

                    view.onViewCreated()
                    advanceUntilIdle()
                    // trackOpen() runs on the real IO scope, so wait for the first open to land.
                    assertTrue("Precondition: first paywall_open tracked", waitUntil { openLatch.count == 1L })
                    assertTrue("Precondition: id consumed by the open", view.state.presentationIdOpened)
                    assertEquals("first", view.state.info.presentationId)

                    When("the Activity resumes the same presentation: onViewCreated() again") {
                        view.onViewCreated()
                        advanceUntilIdle()

                        Then("the id is untouched") {
                            assertEquals("first", view.state.info.presentationId)
                        }
                    }

                    When("a new presentation starts on the cached view (cache-hit reset, then onViewCreated)") {
                        var presentedInfoId: String? = null
                        view.controller.updateState(
                            PaywallViewState.Updates.SetPresentationConfig(null) { presentedInfoId = view.info.presentationId },
                        )
                        view.resetTransientPresentationState()
                        view.onViewCreated()
                        advanceUntilIdle()

                        Then("a new id is minted before the Presented completion and the second open reports it") {
                            val second = view.state.info.presentationId
                            assert(second != "first") { "Expected a new presentation id, got $second" }
                            assertEquals(second, presentedInfoId)
                            assertTrue(
                                "Expected two PaywallOpen events, got $trackedEvents",
                                openLatch.await(2, TimeUnit.SECONDS),
                            )
                        }
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun rePresentingADetachedCachedView_reportsOneNewPresentationIdToWillDidAndOpen() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                Given("an embedded PaywallView presented once and detached without a finishing teardown") {
                    clearMocks(delegateAdapter, answers = false)
                    val view = makePaywallView(cache = null, paywall = Paywall.stub().copy(presentationId = "first"))
                    val willInfos = mutableListOf<com.superwall.sdk.paywall.presentation.PaywallInfo>()
                    val didInfos = mutableListOf<com.superwall.sdk.paywall.presentation.PaywallInfo>()
                    every { delegateAdapter.willPresentPaywall(capture(willInfos)) } just Runs
                    every { delegateAdapter.didPresentPaywall(capture(didInfos)) } just Runs

                    val trackedEvents =
                        java.util.Collections.synchronizedList(
                            mutableListOf<com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent>(),
                        )
                    val openLatch = CountDownLatch(2)
                    captureTrackedEvents(trackedEvents, CountDownLatch(1), openLatch)

                    view.beforeViewCreated()
                    view.onViewCreated()
                    advanceUntilIdle()
                    assertTrue("Precondition: first paywall_open tracked", waitUntil { openLatch.count == 1L })
                    assertEquals("first", willInfos.single().presentationId)
                    assertEquals("first", didInfos.single().presentationId)
                    assertTrue("Precondition: embedded host never tears the view down", view.state.isPresented)

                    When("the host re-embeds it: cache-hit reset, beforeViewCreated(), onViewCreated()") {
                        view.resetTransientPresentationState()
                        view.beforeViewCreated()
                        val idAfterWillPresent = view.state.info.presentationId
                        view.onViewCreated()
                        advanceUntilIdle()
                        assertTrue("Second paywall_open tracked", openLatch.await(2, TimeUnit.SECONDS))

                        Then("willPresentPaywall, didPresentPaywall and paywall_open all carry the same new id") {
                            val second = view.state.info.presentationId
                            assert(second != "first") { "Expected a new presentation id, got $second" }
                            assertEquals(second, idAfterWillPresent)
                            assertEquals(second, willInfos[1].presentationId)
                            assertEquals(second, didInfos[1].presentationId)
                            // Events are still being tracked on other threads. Iterating a
                            // synchronizedList isn't synchronized, but copying it is.
                            val opens =
                                trackedEvents
                                    .toList()
                                    .filterIsInstance<com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent.PaywallOpen>()
                            assertEquals(listOf("first", second), opens.map { it.paywallInfo.presentationId })
                        }
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun handingALiveAttachedViewToANewPresentation_resetsItAndMintsANewId() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                Given("a PaywallView that is presented, attached to a window and mid-purchase") {
                    clearMocks(delegateAdapter, answers = false)
                    val view = makePaywallView(cache = null, paywall = Paywall.stub().copy(presentationId = "live"))
                    val activity =
                        org.robolectric.Robolectric
                            .buildActivity(android.app.Activity::class.java)
                            .setup()
                            .get()
                    activity.setContentView(view)
                    assertTrue("Precondition: attached to a window", view.isAttachedToWindow)
                    val willInfos = mutableListOf<com.superwall.sdk.paywall.presentation.PaywallInfo>()
                    val didInfos = mutableListOf<com.superwall.sdk.paywall.presentation.PaywallInfo>()
                    every { delegateAdapter.willPresentPaywall(capture(willInfos)) } just Runs
                    every { delegateAdapter.didPresentPaywall(capture(didInfos)) } just Runs

                    val trackedEvents =
                        java.util.Collections.synchronizedList(
                            mutableListOf<com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent>(),
                        )
                    val openLatch = CountDownLatch(2)
                    captureTrackedEvents(trackedEvents, CountDownLatch(1), openLatch)

                    view.beforeViewCreated()
                    view.onViewCreated()
                    advanceUntilIdle()
                    assertTrue("Precondition: first paywall_open tracked", waitUntil { openLatch.count == 1L })
                    assertEquals("live", view.state.info.presentationId)
                    view.controller.updateState(PaywallViewState.Updates.SetLoadingState(PaywallLoadingState.LoadingPurchase))

                    When("getPaywall() for this paywall takes it over: cache-hit reset, beforeViewCreated(), onViewCreated()") {
                        view.resetTransientPresentationState()

                        Then("the stale spinner and prepare flag are cleared even though it is still on screen") {
                            assertTrue(view.loadingState is PaywallLoadingState.Ready)
                            assertFalse(view.state.presentationDidFinishPrepare)
                        }

                        view.beforeViewCreated()
                        view.onViewCreated()
                        advanceUntilIdle()
                        assertTrue("Second paywall_open tracked", openLatch.await(2, TimeUnit.SECONDS))

                        Then("it is a new presentation: one new id reported to willPresent, didPresent and paywall_open") {
                            val second = view.state.info.presentationId
                            assert(second != "live") { "Expected a new presentation id, got $second" }
                            assertEquals(second, willInfos[1].presentationId)
                            assertEquals(second, didInfos[1].presentationId)
                            // Events are still being tracked on other threads; copy the list (which
                            // takes its lock) before iterating it.
                            val opens =
                                trackedEvents.toList().filterIsInstance<com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent.PaywallOpen>()
                            assertEquals(listOf("live", second), opens.map { it.paywallInfo.presentationId })
                        }
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    // ===== Webview failure mirrors iOS: a presented paywall is dismissed as WebViewFailedToLoad =====

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun webViewDidFail_whilePresented_dismissesAsDeclinedWithWebViewFailedToLoad() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val scope = CoroutineScope(dispatcher + Job())
            try {
                Given("a presented PaywallView whose webview has run out of load attempts") {
                    clearMocks(delegateAdapter, answers = false)
                    val cache = mockk<com.superwall.sdk.paywall.manager.PaywallViewCache>(relaxed = true)
                    val view = makePaywallView(cache)

                    val trackedEvents =
                        java.util.Collections.synchronizedList(
                            mutableListOf<com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent>(),
                        )
                    val closeLatch = CountDownLatch(1)
                    captureTrackedEvents(trackedEvents, closeLatch)

                    val statePublisher =
                        MutableSharedFlow<com.superwall.sdk.paywall.presentation.internal.state.PaywallState>(
                            replay = 1,
                            extraBufferCapacity = 8,
                        )
                    val dismissedStates =
                        mutableListOf<com.superwall.sdk.paywall.presentation.internal.state.PaywallState.Dismissed>()
                    scope.launch {
                        statePublisher.collect {
                            if (it is com.superwall.sdk.paywall.presentation.internal.state.PaywallState.Dismissed) {
                                dismissedStates.add(it)
                            }
                        }
                    }

                    view.controller.updateState(
                        PaywallViewState.Updates.SetRequest(
                            req = mockk(relaxed = true),
                            publisher = statePublisher,
                            occurrence = null,
                            experiment = null,
                        ),
                    )
                    view.controller.updateState(PaywallViewState.Updates.SetPresentedAndFinished)
                    val setupLatch = CountDownLatch(1)
                    fakeWebUI.setupLatch = setupLatch
                    view.loadWebView()
                    assertTrue(setupLatch.await(3, TimeUnit.SECONDS))
                    val onLoadFailed = fakeWebUI.lastOnLoadFailed
                    assertNotNull("Precondition: loadWebView wires a load-failure callback", onLoadFailed)

                    When("the webview reports that every URL failed") {
                        onLoadFailed!!(
                            com.superwall.sdk.paywall.view.webview.WebviewError.AllUrlsFailed(listOf("https://a")),
                        )
                        advanceUntilIdle()

                        Then("a declined dismissal with WebViewFailedToLoad is initiated and the failure recorded") {
                            assertTrue(
                                view.state.paywallResult is
                                    com.superwall.sdk.paywall.presentation.internal.state.PaywallResult.Declined,
                            )
                            assertTrue(
                                view.state.paywall.closeReason is
                                    com.superwall.sdk.paywall.presentation.PaywallCloseReason.WebViewFailedToLoad,
                            )
                            assertNotNull(view.state.paywall.webviewLoadingInfo.failAt)
                            assertTrue(view.state.webviewFailedToLoad)
                        }
                    }

                    When("the Activity finishes") {
                        view.destroyed(forceCleanup = true)
                        advanceUntilIdle()
                        assertTrue(closeLatch.await(2, TimeUnit.SECONDS))

                        Then("the register handler sees Dismissed(Declined) with the webViewFailedToLoad reason") {
                            assertTrue("Expected Dismissed state emitted", dismissedStates.isNotEmpty())
                            val dismissed = dismissedStates.last()
                            assertTrue(
                                dismissed.paywallResult is
                                    com.superwall.sdk.paywall.presentation.internal.state.PaywallResult.Declined,
                            )
                            assertTrue(
                                dismissed.paywallInfo.closeReason is
                                    com.superwall.sdk.paywall.presentation.PaywallCloseReason.WebViewFailedToLoad,
                            )
                            assertFalse(view.state.isPresented)
                        }
                    }
                }
            } finally {
                scope.cancel()
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun webViewDidFail_whileNotPresented_keepsTheViewAndReloadsOnNextPresentation() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                Given("a PaywallView loading off-screen, e.g. during preload") {
                    val view = makePaywallView(cache = null)
                    val firstLoad = CountDownLatch(1)
                    fakeWebUI.setupLatch = firstLoad
                    view.loadWebView()
                    assertTrue(firstLoad.await(3, TimeUnit.SECONDS))
                    val setupsBefore = fakeWebUI.setupCount
                    val onLoadFailed = fakeWebUI.lastOnLoadFailed!!

                    When("the webview runs out of load attempts") {
                        onLoadFailed(com.superwall.sdk.paywall.view.webview.WebviewError.NoUrls)
                        advanceUntilIdle()

                        Then("nothing is dismissed, the failure is recorded") {
                            assertNull(view.state.paywallResult)
                            assertTrue(view.state.webviewFailedToLoad)
                            assertEquals(setupsBefore, fakeWebUI.setupCount)
                        }
                    }

                    When("the paywall is next presented") {
                        val reload = CountDownLatch(1)
                        fakeWebUI.setupLatch = reload
                        view.beforeViewCreated()
                        advanceUntilIdle()

                        Then("the webview is loaded again and the old failure is cleared") {
                            assertTrue(reload.await(3, TimeUnit.SECONDS))
                            assertEquals(setupsBefore + 1, fakeWebUI.setupCount)
                            assertTrue(waitUntil { !view.state.webviewFailedToLoad })
                        }
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun webViewDidFail_whileActivityIsStarting_dismissesOnceTheViewIsCreated() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            try {
                Given("a presentation whose Activity hasn't been created yet") {
                    val view = makePaywallView(cache = null)
                    view.controller.updateState(
                        PaywallViewState.Updates.SetRequest(
                            req = mockk(relaxed = true),
                            publisher = MutableSharedFlow(replay = 1, extraBufferCapacity = 8),
                            occurrence = null,
                            experiment = null,
                        ),
                    )
                    view.controller.updateState(
                        PaywallViewState.Updates.SetPresentationConfig(styleOverride = null, completion = {}),
                    )
                    val setupLatch = CountDownLatch(1)
                    fakeWebUI.setupLatch = setupLatch
                    view.loadWebView()
                    assertTrue(setupLatch.await(3, TimeUnit.SECONDS))

                    When("the webview fails before the Activity is up") {
                        fakeWebUI.lastOnLoadFailed!!(
                            com.superwall.sdk.paywall.view.webview.WebviewError.MaxAttemptsReached(listOf("https://a")),
                        )
                        advanceUntilIdle()

                        Then("no dismissal runs yet") {
                            assertNull(view.state.paywallResult)
                        }
                    }

                    When("the Activity creates the view") {
                        view.onViewCreated()
                        advanceUntilIdle()

                        Then("the paywall is dismissed as declined with WebViewFailedToLoad") {
                            assertTrue(
                                view.state.paywallResult is
                                    com.superwall.sdk.paywall.presentation.internal.state.PaywallResult.Declined,
                            )
                            assertTrue(
                                view.state.paywall.closeReason is
                                    com.superwall.sdk.paywall.presentation.PaywallCloseReason.WebViewFailedToLoad,
                            )
                        }
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }
}
