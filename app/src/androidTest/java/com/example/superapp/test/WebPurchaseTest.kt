package com.example.superapp.test

import android.app.Application
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.platform.app.InstrumentationRegistry.getInstrumentation
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.example.superapp.utils.StripeCheckout
import com.example.superapp.utils.assertContains
import com.example.superapp.utils.awaitEvent
import com.example.superapp.utils.awaitPaywallView
import com.example.superapp.utils.eventNames
import com.superwall.sdk.Superwall
import com.superwall.sdk.analytics.superwall.SuperwallEvent
import com.superwall.sdk.analytics.superwall.SuperwallEventInfo
import com.superwall.sdk.config.options.SuperwallOptions
import com.superwall.sdk.delegate.SuperwallDelegate
import com.superwall.sdk.models.entitlements.SubscriptionStatus
import com.superwall.sdk.paywall.presentation.dismiss
import com.superwall.sdk.paywall.presentation.internal.PaywallPresentationRequestStatus
import com.superwall.sdk.paywall.presentation.register
import com.superwall.superapp.Keys
import com.superwall.superapp.MainActivity
import com.superwall.superapp.test.EventTimeline
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * Buys a subscription on the web from a paywall and checks that the entitlement reaches the app.
 *
 * This is the path where the entitlement comes from Superwall's backend and not from Google
 * Play: the paywall's Stripe product opens Stripe's checkout, the checkout redirects back with a
 * redemption code, and the SDK redeems it.
 *
 * Every run creates a subscription in Stripe's sandbox for a new throwaway customer, so the test
 * only runs when asked to, with the instrumentation argument `webPurchase=true`. It needs a
 * device with a Google account, as the paywall doesn't present without Play billing even though
 * its only product is Stripe's, and Chrome.
 */
@RunWith(AndroidJUnit4::class)
class WebPurchaseTest {
    private val device get() = UiDevice.getInstance(getInstrumentation())
    private val timeline = EventTimeline()

    private companion object {
        const val TAG = "WebPurchaseTest"
    }

    @Before
    fun setup() {
        assumeTrue(
            "Web purchase tests buy a sandbox subscription; pass webPurchase=true to run them",
            InstrumentationRegistry.getArguments().getString("webPurchase") == "true",
        )
        // The web-to-app project: `test_internal` is the paywall with the Stripe product, and
        // `test_web` a paywall for users without the `pro` entitlement.
        Superwall.configure(
            getInstrumentation().targetContext.applicationContext as Application,
            Keys.WEB_2_APP_API_KEY,
            options = SuperwallOptions().apply { paywalls.shouldPreload = false },
        )
        Superwall.instance.delegate =
            object : SuperwallDelegate {
                override fun handleSuperwallEvent(eventInfo: SuperwallEventInfo) = timeline.record(eventInfo)
            }
    }

    @Test
    fun web_purchase_grants_entitlement_and_stops_the_paywall() =
        runBlocking {
            ActivityScenario.launch(MainActivity::class.java)

            // Play billing can take a while to connect on a fresh device, and until the status is
            // known the SDK presents nothing.
            step("waiting for the subscription status")
            withTimeoutOrNull(120.seconds) {
                while (Superwall.instance.subscriptionStatus.value is SubscriptionStatus.Unknown) delay(250)
            } ?: fail("The subscription status stayed unknown for two minutes: Play billing didn't connect")

            // Before the purchase the gated paywall shows.
            step("registering test_web before the purchase")
            Superwall.instance.register(placement = "test_web")
            awaitPaywallView()
            dismissPaywall()

            // Buy from the paywall with the Stripe product.
            step("registering test_internal")
            Superwall.instance.register(placement = "test_internal")
            awaitPaywallView()
            // The button can be drawn before the page is ready to act on it, and a tap then does
            // nothing: tap until the checkout tab is in front.
            var checkoutOpened = false
            for (attempt in 1..5) {
                (device.wait(Until.findObject(By.text("Purchase!!!")), 15_000) ?: fail("no purchase button on the paywall")).click()
                checkoutOpened = device.wait(Until.hasObject(By.pkg("com.android.chrome")), 4_000)
                if (checkoutOpened) break
            }
            if (!checkoutOpened) fail("tapping the purchase button didn't open the checkout")
            step("paying in the checkout")
            StripeCheckout.payWithTestCard()
            step("paid, waiting for the entitlement")

            // The checkout redirects back with a code, which the SDK redeems. The entitlement is
            // set a moment before the status and the events around it, so wait for the state
            // itself and not for an event.
            val entitled =
                withTimeoutOrNull(90.seconds) {
                    while (!(hasPro() && Superwall.instance.subscriptionStatus.value is SubscriptionStatus.Active)) delay(250)
                    true
                }
            if (entitled == null) {
                fail(
                    "the pro entitlement didn't arrive within 90s of paying: status is " +
                        "${Superwall.instance.subscriptionStatus.value::class.simpleName}, " +
                        "entitlements ${Superwall.instance.entitlements.active.map { it.id }}",
                )
            }
            timeline.assertContains<SuperwallEvent.DeepLink>()
            assertTrue("no redemption_complete event. Recorded: ${timeline.eventNames()}", "redemption_complete" in timeline.eventNames())

            // With the entitlement, the gated paywall no longer shows. First get back to the
            // app: the checkout tab is still in front, on its "Redirecting…" page.
            step("entitled, closing the checkout tab")
            StripeCheckout.closeTab()
            val appPackage = getInstrumentation().targetContext.packageName
            if (!device.wait(Until.hasObject(By.pkg(appPackage).depth(0)), 10_000)) fail("the app isn't in front after closing the checkout")
            step("back in the app")
            // The SDK closes the paywall itself once the purchase is redeemed. It used to leave
            // the paywall's activity behind, blank and still counted as presented.
            withTimeoutOrNull(10.seconds) {
                while (Superwall.instance.isPaywallPresented) delay(250)
            } ?: fail("the paywall is still presented after the purchase was redeemed")
            step("registering test_web after the purchase")
            val opensBefore = timeline.eventsOf<SuperwallEvent.PaywallOpen>().size
            val requestsBefore = timeline.eventsOf<SuperwallEvent.PaywallPresentationRequest>().size
            Superwall.instance.register(placement = "test_web")
            timeline.awaitEvent(20.seconds) {
                timeline.eventsOf<SuperwallEvent.PaywallPresentationRequest>().size > requestsBefore ||
                    timeline.eventsOf<SuperwallEvent.PaywallOpen>().size > opensBefore
            }
            assertEquals(
                "a paywall opened for a user with the pro entitlement. ${state()}",
                opensBefore,
                timeline.eventsOf<SuperwallEvent.PaywallOpen>().size,
            )
            val request =
                timeline.eventsOf<SuperwallEvent.PaywallPresentationRequest>().lastOrNull()?.event
                    as? SuperwallEvent.PaywallPresentationRequest
            assertTrue(
                "expected a new request, turned down; the last one is ${request?.status?.status}. ${state()}",
                timeline.eventsOf<SuperwallEvent.PaywallPresentationRequest>().size > requestsBefore &&
                    request?.status == PaywallPresentationRequestStatus.NoPresentation,
            )
        }

    private fun hasPro() = Superwall.instance.entitlements.active.any { it.id == "pro" }

    /** Marks progress in logcat, which is what is left to read when a run times out. */
    private fun step(what: String) {
        Log.i(TAG, "$what | in front: ${device.currentPackageName}, paywall presented: ${Superwall.instance.isPaywallPresented}")
    }

    private suspend fun dismissPaywall() {
        val closesBefore = timeline.eventsOf<SuperwallEvent.PaywallClose>().size
        // dismiss() returns when the paywall has gone. Bound it, so a paywall that won't go
        // fails the test with what was on screen and doesn't hang it.
        withTimeoutOrNull(15.seconds) { Superwall.instance.dismiss() } ?: fail("dismiss() didn't return within 15s")
        timeline.awaitEvent(10.seconds) { timeline.eventsOf<SuperwallEvent.PaywallClose>().size > closesBefore }
            ?: fail("the paywall didn't close")
    }

    private fun fail(what: String): Nothing = throw AssertionError("$what. ${state()}")

    /** What the SDK recorded and what is on screen, for a failure message. */
    private fun state(): String {
        val texts = device.findObjects(By.textStartsWith("")).mapNotNull { it.text }.filter { it.isNotBlank() && "@" !in it }.distinct()
        return "Recorded: ${timeline.eventNames()}. In front: ${device.currentPackageName}, " +
            "paywall presented: ${Superwall.instance.isPaywallPresented}. On screen: ${texts.take(30)}"
    }
}
