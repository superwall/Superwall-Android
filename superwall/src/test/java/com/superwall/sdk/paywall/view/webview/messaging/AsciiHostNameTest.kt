package com.superwall.sdk.paywall.view.webview.messaging

import android.icu.text.IDNA
import com.superwall.sdk.Given
import com.superwall.sdk.Then
import com.superwall.sdk.When
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * [asciiHostName] on a platform that has ICU's UTS #46 (API 24 and up), next to the mapping used
 * without it. `PaywallBridgeIosParityTest` runs on the plain JVM, where only the second is used.
 */
@RunWith(RobolectricTestRunner::class)
class AsciiHostNameTest {
    // Expected values are what a WHATWG URL parser (UTS #46, non-transitional) gives.
    private val cases =
        listOf(
            "faß.de" to "xn--fa-hia.de",
            "Faß.DE" to "xn--fa-hia.de",
            "βόλος.gr" to "xn--nxasmm1c.gr",
            "ΒΌΛΟΣ.gr" to "xn--nxasmq6b.gr",
            "Bücher.de" to "xn--bcher-kva.de",
            "例え。jp" to "xn--r8jz45g.jp",
            "İß.de" to "xn--i-qfa96n.de",
            "Ｆａß.de" to "xn--fa-hia.de",
            "㎏ß.de" to "xn--kg-hia.de",
            "fa­ß.de" to "xn--fa-hia.de",
            "fa​ß.de" to "xn--fa-hia.de",
            "fa️ß.de" to "xn--fa-hia.de",
            "نامه‌ای.com" to "xn--mgba3gch31f060k.com",
        )

    @Test
    fun `the platform's UTS 46 converts internationalized hosts`() {
        Given("a platform whose ICU converts host names") {
            val info = IDNA.Info()
            val direct =
                IDNA
                    .getUTS46Instance(IDNA.NONTRANSITIONAL_TO_ASCII or IDNA.NONTRANSITIONAL_TO_UNICODE)
                    .nameToASCII("faß.de", StringBuilder(), info)
                    .toString()
            assertEquals("ICU's UTS #46 isn't working in this test environment", "xn--fa-hia.de", direct)

            When("hosts are converted") {
                val converted = cases.map { it.first to asciiHostName(it.first) }

                Then("each keeps the domain it names") {
                    assertEquals(cases, converted)
                }
            }
        }
    }

    @Test
    fun `the mapping used without the platform's UTS 46 gives the same hosts`() {
        Given("the same hosts") {
            When("they are converted without ICU") {
                val converted = cases.map { it.first to mappedAsciiHostName(it.first) }

                Then("each keeps the domain it names") {
                    assertEquals(cases, converted)
                }
            }
        }
    }
}
