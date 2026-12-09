package com.superwall.sdk.deeplinks

import android.net.Uri
import com.superwall.sdk.Given
import com.superwall.sdk.Then
import com.superwall.sdk.When
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent
import com.superwall.sdk.config.models.ConfigurationStatus
import com.superwall.sdk.debug.DebugManager
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.paywall.presentation.PaywallInfo
import com.superwall.sdk.web.WebPaywallRedeemer
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TeleportReturnLinkTest {
    private val redeemer = mockk<WebPaywallRedeemer>(relaxed = true)
    private val debugManager = mockk<DebugManager>(relaxed = true)
    private val tracked = mutableListOf<TrackableSuperwallEvent>()
    private val returns = mutableListOf<String?>()
    private var paywallInfo: PaywallInfo? = null

    private fun router() =
        DeepLinkRouter(
            redeemer = redeemer,
            ioScope = IOScope(Dispatchers.Unconfined),
            debugManager = debugManager,
            track = { tracked += it },
            configurationState = { flowOf(ConfigurationStatus.Pending) },
            presentedPaywallInfo = { paywallInfo },
            teleportReturned = { returns += it },
        )

    @Test
    fun `return links are recognised by scheme and by app link`() {
        Given("links an app can be opened with") {
            Then("only the Superwall return links are return links") {
                assertTrue(Uri.parse("myapp://superwall/return?reason=purchased").isSuperwallReturnLink)
                assertTrue(Uri.parse("myapp://superwall/return").isSuperwallReturnLink)
                assertTrue(Uri.parse("https://myapp.superwall.link/app-link/superwall/return?reason=closed").isSuperwallReturnLink)

                assertFalse(Uri.parse("myapp://superwall/redeem?code=abc").isSuperwallReturnLink)
                assertFalse(Uri.parse("myapp://superwall/return/more").isSuperwallReturnLink)
                assertFalse(Uri.parse("myapp://other/return").isSuperwallReturnLink)
                assertFalse(Uri.parse("https://example.com/app-link/superwall/return").isSuperwallReturnLink)
                assertFalse(Uri.parse("https://myapp.superwall.link/superwall/return").isSuperwallReturnLink)
                assertFalse(Uri.parse("https://notsuperwall.link/app-link/superwall/return").isSuperwallReturnLink)
            }
        }
    }

    @Test
    fun `a return link says why the user came back`() {
        Given("return links with and without a reason") {
            Then("the reason is read when there is one") {
                assertEquals("purchased", Uri.parse("myapp://superwall/return?reason=purchased").superwallReturnReason)
                assertNull(Uri.parse("myapp://superwall/return").superwallReturnReason)
                // A link that isn't hierarchical has no query to read.
                assertNull(Uri.parse("mailto:someone@example.com").superwallReturnReason)
            }
        }
    }

    @Test
    fun `a return link is a link Superwall handles`() {
        Given("no configured SDK") {
            val result =
                When("the app hands over a return link") {
                    DeepLinkRouter.handleDeepLink(Uri.parse("myapp://superwall/return?reason=closed"))
                }

            Then("it is reported as handled") {
                assertTrue(result.isSuccess)
            }
        }
    }

    @Test
    fun `a return link is tracked as a teleport return and not as a deep link`() {
        Given("a paywall is presented") {
            val info = PaywallInfo.empty()
            paywallInfo = info
            val router = router()

            val result =
                When("the user comes back through a return link") {
                    router.handleDeepLink(Uri.parse("myapp://superwall/return?reason=purchased"))
                }

            Then("the paywall hears of the return and it's tracked with its reason, as nothing else") {
                assertEquals(true, result.getOrNull())
                assertEquals(listOf<String?>("purchased"), returns)
                val event = tracked.single() as InternalSuperwallEvent.TeleportReturn
                assertSame(info, event.paywallInfo)
                assertEquals("purchased", event.reason)
                verify(exactly = 0) { redeemer.deepLinkReferrer }
                verify(exactly = 0) { debugManager.handle(any<Uri>()) }
                coVerify(exactly = 0) { redeemer.redeem(any()) }
            }
        }
    }

    @Test
    fun `a return link with no paywall presented is still tracked`() {
        Given("no paywall is presented") {
            val router = router()

            When("the user comes back through a return link that gives no reason") {
                router.handleDeepLink(Uri.parse("https://myapp.superwall.link/app-link/superwall/return"))
            }

            Then("the return is tracked without paywall info or a reason") {
                assertEquals(listOf<String?>(null), returns)
                val event = tracked.single() as InternalSuperwallEvent.TeleportReturn
                assertNull(event.paywallInfo)
                assertNull(event.reason)
            }
        }
    }
}
