package com.example.superapp.test

import android.app.Application
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry.getInstrumentation
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.example.superapp.utils.awaitPaywallView
import com.superwall.sdk.Superwall
import com.superwall.sdk.config.options.SuperwallOptions
import com.superwall.sdk.delegate.SuperwallDelegate
import com.superwall.sdk.analytics.superwall.SuperwallEventInfo
import com.superwall.sdk.models.entitlements.SubscriptionStatus
import com.superwall.sdk.paywall.presentation.dismiss
import com.superwall.sdk.paywall.presentation.register
import com.superwall.superapp.Keys
import com.superwall.superapp.MainActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * TEMPORARY. Looks at what Google Play shows when a paywall's product is tapped, without buying:
 * it logs the paywall, opens the purchase sheet, logs the sheet and backs out.
 */
@RunWith(AndroidJUnit4::class)
class PlayPurchaseProbe {
    private val device get() = UiDevice.getInstance(getInstrumentation())
    private val events = mutableListOf<String>()

    private fun log(what: String) = Log.i("PlayProbe", what.take(3500))

    /** Every node of [pkg] on screen, leaving out anything that could be an account address. */
    private fun dump(
        label: String,
        pkg: String,
    ) {
        device.findObjects(By.pkg(pkg)).forEach { node ->
            runCatching {
                val text = node.text?.takeIf { "@" !in it }
                val desc = node.contentDescription?.takeIf { "@" !in it }
                if (text.isNullOrBlank() && desc.isNullOrBlank() && node.resourceName == null) return@runCatching
                log("$label | ${node.className.substringAfterLast('.')} id=${node.resourceName} click=${node.isClickable} text=$text desc=$desc")
            }
        }
    }

    @Test
    fun look_at_the_play_purchase_sheet() =
        runBlocking {
            Superwall.configure(
                getInstrumentation().targetContext.applicationContext as Application,
                Keys.CONSTANT_API_KEY,
                options =
                    SuperwallOptions().apply {
                        paywalls.shouldPreload = false
                        logging.level = com.superwall.sdk.logger.LogLevel.debug
                    },
            )
            Superwall.instance.delegate =
                object : SuperwallDelegate {
                    override fun handleSuperwallEvent(eventInfo: SuperwallEventInfo) {
                        synchronized(events) { events += eventInfo.event.rawName }
                        if (eventInfo.event.rawName.startsWith("transaction")) {
                            log("event ${eventInfo.event.rawName}: ${eventInfo.params.filterKeys { k -> listOf("message", "error", "product_id", "primary_product_id").any { it in k } }}")
                        }
                    }
                }
            ActivityScenario.launch(MainActivity::class.java)
            withTimeoutOrNull(120.seconds) {
                while (Superwall.instance.subscriptionStatus.value is SubscriptionStatus.Unknown) delay(250)
            }
            log("status=${Superwall.instance.subscriptionStatus.value} entitlements=${Superwall.instance.entitlements.active.map { it.id }}")

            val appPackage = getInstrumentation().targetContext.packageName
            for (placement in listOf("present_data", "non_recurring_product", "subs_baseplan_offer_with_free_trial")) {
                runCatching {
                    log("== $placement")
                    synchronized(events) { events.clear() }
                    Superwall.instance.register(placement = placement)
                    awaitPaywallView(30.seconds)
                    delay(4000)
                    val info = Superwall.instance.latestPaywallInfo
                    log("paywall=${info?.name} id=${info?.identifier} productIds=${info?.productIds} products=${info?.products}")
                    dump("paywall", appPackage)

                    val button =
                        listOf("Purchase Primary", "Continue").firstNotNullOfOrNull { label ->
                            device.findObject(By.pkg(appPackage).text(label)) ?: device.findObject(By.pkg(appPackage).desc(label))
                        }
                    log("button=${button?.let { runCatching { it.text ?: it.contentDescription }.getOrNull() }}")
                    if (button != null) {
                        var opened = false
                        for (attempt in 1..4) {
                            runCatching { button.click() }
                            opened = device.wait(Until.hasObject(By.pkg("com.android.vending")), 6_000)
                            if (opened) break
                        }
                        log("play sheet opened=$opened in front=${device.currentPackageName}")
                        delay(5000)
                        dump("play", "com.android.vending")
                        // Back out without buying.
                        repeat(3) {
                            if (device.hasObject(By.pkg("com.android.vending"))) {
                                device.pressBack()
                                delay(1500)
                            }
                        }
                        log("after back: play showing=${device.hasObject(By.pkg("com.android.vending"))} in front=${device.currentPackageName}")
                    }
                    log("events=${synchronized(events) { events.toList() }}")
                }.onFailure { log("FAILED $placement: $it") }
                withTimeoutOrNull(10.seconds) { Superwall.instance.dismiss() } ?: log("dismiss() didn't return")
                delay(2000)
            }
        }
}
