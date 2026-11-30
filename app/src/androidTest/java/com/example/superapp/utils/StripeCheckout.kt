package com.example.superapp.utils

import androidx.test.platform.app.InstrumentationRegistry.getInstrumentation
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until

/**
 * Drives Stripe's hosted checkout page, which a paywall's Stripe product opens in a Chrome
 * custom tab, with Stripe's test card. Only for Stripe's sandbox.
 *
 * The page is Stripe's and changes without notice. What is handled here was learned by running
 * it on the Firebase device:
 * - the page takes around ten seconds to become the real form,
 * - the card fields only exist once "Card" is chosen,
 * - entering a card adds a "save my information with Link" box, ticked, which makes a phone
 *   number mandatory,
 * - the keyboard stays up after the last field and covers the Subscribe button.
 */
object StripeCheckout {
    private const val TEST_CARD = "4242424242424242"
    private val device get() = UiDevice.getInstance(getInstrumentation())

    /** Fills the form and presses Subscribe. Fails with what was on screen if a step can't be done. */
    fun payWithTestCard(email: String = "sw-ci-${System.currentTimeMillis()}@example.com") {
        if (!device.wait(Until.hasObject(By.res("email")), 60_000)) fail("Stripe's checkout didn't load")
        // The email field is there before the rest of the form has settled.
        if (!device.wait(Until.hasObject(By.res("payment-method-label-card")), 30_000)) fail("no Card option")
        fill("email", email)
        device.findObject(By.res("payment-method-label-card")).click()
        fill("cardNumber", TEST_CARD)
        fill("cardExpiry", "1234")
        fill("cardCvc", "123")
        fill("billingName", "Superwall Test")
        // Asked for in the United States, which is where Firebase's devices are.
        if (device.wait(Until.hasObject(By.res("billingPostalCode")), 2_000)) fill("billingPostalCode", "94107")

        closeKeyboard()
        device.wait(Until.findObject(By.res("enableStripePass")), 3_000)?.let { saveWithLink ->
            if (saveWithLink.isChecked) {
                saveWithLink.click()
                device.wait(Until.hasObject(By.res("enableStripePass").checked(false)), 3_000)
            }
        }

        val subscribe = By.clazz("android.widget.Button").text("Subscribe")
        val height = device.displayHeight
        val width = device.displayWidth
        for (i in 0 until 8) {
            val bounds = device.findObject(subscribe)?.visibleBounds
            if (bounds != null && bounds.height() > 40 && bounds.bottom < height - 120) break
            device.swipe(width / 2, height * 6 / 10, width / 2, height * 3 / 10, 25)
            Thread.sleep(900)
        }
        device.findObject(subscribe)?.click() ?: fail("no Subscribe button")
    }

    /** Closes the checkout tab, so the app is in front again. */
    fun closeTab() {
        device.findObject(By.res("com.android.chrome:id/close_button"))?.click()
        device.waitForIdle()
    }

    private fun fill(
        id: String,
        value: String,
    ) {
        val field = device.wait(Until.findObject(By.res(id)), 10_000) ?: fail("no field '$id'")
        field.text = value
        val taken = device.wait(Until.hasObject(By.res(id).textStartsWith(value.take(2))), 3_000)
        if (!taken) fail("field '$id' didn't take its value")
    }

    /**
     * Back closes the keyboard while it is showing. It is only pressed then, because without a
     * keyboard it would leave the checkout.
     */
    private fun closeKeyboard() {
        if (device.executeShellCommand("dumpsys input_method").contains("mInputShown=true")) {
            device.pressBack()
            Thread.sleep(1_500)
        }
    }

    private fun fail(what: String): Nothing {
        val texts = device.findObjects(By.textStartsWith("")).mapNotNull { it.text }.filter { it.isNotBlank() }.distinct()
        // Shown as typed on the page, so leave the test email out of the report.
        throw AssertionError("$what. In front: ${device.currentPackageName}. On screen: ${texts.filterNot { "@" in it }.take(40)}")
    }
}
