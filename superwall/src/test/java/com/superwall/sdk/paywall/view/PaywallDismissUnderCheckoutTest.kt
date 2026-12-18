package com.superwall.sdk.paywall.view

import android.os.Looper
import androidx.activity.ComponentActivity
import com.superwall.sdk.Given
import com.superwall.sdk.Then
import com.superwall.sdk.When
import com.superwall.sdk.analytics.internal.TrackingResult
import com.superwall.sdk.config.options.SuperwallOptions
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.misc.MainScope
import com.superwall.sdk.models.paywall.Paywall
import com.superwall.sdk.paywall.presentation.internal.state.PaywallResult
import com.superwall.sdk.paywall.presentation.PaywallCloseReason
import com.superwall.sdk.paywall.view.delegate.PaywallViewCallback
import com.superwall.sdk.paywall.view.delegate.PaywallViewDelegateAdapter
import com.superwall.sdk.paywall.view.webview.SendPaywallMessages
import com.superwall.sdk.paywall.view.webview.messaging.PaywallMessage
import com.superwall.sdk.paywall.view.webview.messaging.PaywallMessageHandler
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.lang.ref.WeakReference

/**
 * Dismissing a paywall while its web checkout tab is still open over it, as the SDK does when a
 * web purchase is redeemed. The dismissal used to clean the view up first, which dropped its
 * activity and its callback: the activity never finished and an embedding host was never told.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class PaywallDismissUnderCheckoutTest {
    private lateinit var controller: ActivityController<ComponentActivity>
    private lateinit var activity: ComponentActivity

    private val checkoutUrl = "https://checkout.example.com/session"

    @Before
    fun setUp() {
        // Only created: the checkout launcher has to be registered before the activity starts.
        controller = Robolectric.buildActivity(ComponentActivity::class.java).create()
        activity = controller.get()
    }

    private fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

    private fun paywallView(callback: PaywallViewDelegateAdapter? = null): PaywallView {
        val factory = mockk<PaywallView.Factory>(relaxed = true)
        every { factory.makeSuperwallOptions() } returns SuperwallOptions()
        every { factory.delegate() } returns mockk(relaxed = true)
        every { factory.updatePaywallInfo(any()) } just Runs
        every { factory.getCurrentUserAttributes() } returns emptyMap()
        coEvery { factory.track(any()) } returns Result.success(mockk<TrackingResult>(relaxed = true))

        val messageHandler = mockk<PaywallMessageHandler>(relaxed = true)
        coEvery { messageHandler.getState() } returns emptyMap()

        return PaywallView(
            context = activity,
            eventCallback = null,
            callback = callback,
            deviceHelper = mockk(relaxed = true),
            factory = factory,
            storage = mockk(relaxed = true),
            webView = InWindowPaywallHostTest.FakeWebUI(messageHandler),
            cache = null,
            controller = PaywallView.PaywallController(PaywallViewState(paywall = Paywall.stub(), locale = "en-US")),
            sendMessages =
                object : SendPaywallMessages {
                    override fun handle(message: PaywallMessage) = Unit
                },
            redeemer = mockk(relaxed = true),
            mainScope = MainScope(Dispatchers.Main),
            // Unconfined, so the dismissal runs on the test's thread and not on a pool.
            ioScope = IOScope(Dispatchers.Unconfined),
        )
    }

    /** Shows [view] from the activity and opens web checkout from it. */
    private fun openCheckoutFrom(view: PaywallView) {
        view.encapsulatingActivity = WeakReference(activity)
        view.registerPaymentSheetLauncher(activity, activity)
        controller.start().resume()
        idleMain()
        view.presentPaymentSheet(checkoutUrl)
        idleMain()
    }

    @Test
    fun dismiss_withCheckoutOpen_finishesTheActivity() {
        Given("a paywall in its activity with web checkout open over it") {
            val view = paywallView()
            openCheckoutFrom(view)
            assertEquals(checkoutUrl, shadowOf(activity).nextStartedActivityForResult.intent.dataString)
            assertTrue(view.isPaymentSheetPresented)

            When("the paywall is dismissed, as after a redeemed web purchase") {
                view.dismiss(PaywallResult.Declined(), PaywallCloseReason.SystemLogic)
                idleMain()

                Then("the activity finishes and the sheet no longer counts as open") {
                    assertTrue(activity.isFinishing)
                    assertFalse(view.isPaymentSheetPresented)
                }
            }
        }
    }

    @Test
    fun dismiss_withCheckoutOpen_tellsTheEmbeddingHost() {
        Given("an embedded paywall with web checkout open over it") {
            val finished = mutableListOf<Triple<PaywallView, PaywallResult, Boolean>>()
            // The adapter holds its callback weakly, so keep it here.
            val host =
                object : PaywallViewCallback {
                    override fun onFinished(
                        paywall: PaywallView,
                        result: PaywallResult,
                        shouldDismiss: Boolean,
                    ) {
                        finished += Triple(paywall, result, shouldDismiss)
                    }
                }
            val view = paywallView(PaywallViewDelegateAdapter(host))
            openCheckoutFrom(view)
            assertTrue(view.isPaymentSheetPresented)

            When("the paywall is dismissed") {
                val result = PaywallResult.Declined()
                view.dismiss(result, PaywallCloseReason.SystemLogic)
                idleMain()

                Then("the host is asked to dismiss it, and its activity is left alone") {
                    assertEquals(1, finished.size)
                    assertSame(view, finished.single().first)
                    assertSame(result, finished.single().second)
                    assertTrue(finished.single().third)
                    assertFalse(activity.isFinishing)
                    assertFalse(view.isPaymentSheetPresented)
                }
            }
        }
    }

    @Test
    fun dismiss_withCheckoutOpen_closesTheInWindowHost() {
        Given("a paywall shown in-window with web checkout open over it") {
            controller.start().resume()
            val view = paywallView()
            InWindowPaywallHost.show(activity, view, null).getOrThrow()
            idleMain()
            view.presentPaymentSheet(checkoutUrl)
            idleMain()
            assertTrue(view.isPaymentSheetPresented)

            When("the paywall is dismissed") {
                view.dismiss(PaywallResult.Declined(), PaywallCloseReason.SystemLogic)
                idleMain()

                Then("the host closes and lets go of the view, and the app's activity is left alone") {
                    assertNull(InWindowPaywallHost.current)
                    assertNull(view.inWindowHost)
                    assertFalse(view.isPaymentSheetPresented)
                    assertFalse(activity.isFinishing)
                }
            }
        }
    }

    @After
    fun tearDown() {
        InWindowPaywallHost.current?.close()
        idleMain()
    }
}
