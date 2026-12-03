package com.superwall.sdk.paywall.view.webview

import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.superwall.sdk.config.options.PaywallOptions
import io.mockk.mockk
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * `paywall_close` is posted to the page while the paywall is being torn down, so it can reach a
 * webview that was already destroyed, or one whose renderer died and was not replaced. These run on
 * a real WebView to prove that posting to either is harmless.
 */
@RunWith(AndroidJUnit4::class)
class SWWebViewEvaluateAfterTeardownTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun webView(): SWWebView {
        lateinit var view: SWWebView
        instrumentation.runOnMainSync {
            view =
                SWWebView(
                    context = instrumentation.targetContext,
                    messageHandler = mockk(relaxed = true),
                    options = { PaywallOptions() },
                    track = {},
                    currentActivity = { null },
                    localResources = { emptyMap() },
                    deviceLocale = { null },
                    gameControllerEnabled = { false },
                )
        }
        return view
    }

    @Test
    fun evaluatingOnADestroyedWebViewDoesNothing() {
        val view = webView()
        var called = false
        instrumentation.runOnMainSync {
            view.destroyView()
            view.evaluate("window.paywall.accept64('e30=');") { called = true }
        }
        instrumentation.waitForIdleSync()
        assertFalse("A destroyed webview must not be handed the script", called)
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun evaluatingAfterTheRendererDiedDoesNotCrash() {
        val view = webView()
        val loaded = CountDownLatch(1)
        val rendererGone = CountDownLatch(1)
        instrumentation.runOnMainSync {
            view.webViewClient =
                object : WebViewClient() {
                    override fun onPageFinished(
                        view: WebView,
                        url: String,
                    ) {
                        loaded.countDown()
                    }

                    override fun onRenderProcessGone(
                        view: WebView,
                        detail: RenderProcessGoneDetail,
                    ): Boolean {
                        rendererGone.countDown()
                        return true
                    }
                }
            view.loadData("<html><body>paywall</body></html>", "text/html", "utf-8")
        }
        assertTrue("The page should load", loaded.await(20, TimeUnit.SECONDS))

        var terminated = false
        instrumentation.runOnMainSync { terminated = view.webViewRenderProcess?.terminate() == true }
        assertTrue("The renderer should be terminated", terminated)
        assertTrue("The renderer should be reported gone", rendererGone.await(20, TimeUnit.SECONDS))

        // What trackClose does when the paywall is dismissed after its renderer could not be replaced.
        instrumentation.runOnMainSync {
            view.evaluate("window.paywall.accept64('e30=');", null)
            view.evaluate("window.paywall.accept64('e30=');") {}
        }
        instrumentation.waitForIdleSync()

        // And the teardown that follows.
        instrumentation.runOnMainSync {
            view.destroyView()
            view.evaluate("window.paywall.accept64('e30=');", null)
        }
        instrumentation.waitForIdleSync()
    }
}
