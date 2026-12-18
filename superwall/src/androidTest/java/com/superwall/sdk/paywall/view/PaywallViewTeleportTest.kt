package com.superwall.sdk.paywall.view

import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.superwall.sdk.Superwall
import com.superwall.sdk.config.options.SuperwallOptions
import com.superwall.sdk.models.paywall.Paywall
import com.superwall.sdk.paywall.view.webview.SWWebView
import com.superwall.sdk.web.TeleportScripts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * A teleport against a real paywall view and web view: the page's waiting screen is drawn
 * before the browser opens, the browser still opens when the page doesn't answer, a return
 * link reaches the page, and a paywall torn down meanwhile takes nothing with it.
 *
 * The browser is never really opened: an activity monitor catches the link's intent.
 */
@RunWith(AndroidJUnit4::class)
class PaywallViewTeleportTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val teleportUrl = "https://pay.example.com/sw-teleport/abc"
    private lateinit var browser: Instrumentation.ActivityMonitor
    private lateinit var view: PaywallView

    // A page with the current function names, counting what it is asked.
    private val page =
        """
        window.app = {
          showTeleportWaitingScreen() { window.shown = (window.shown || 0) + 1; },
          handleTeleportReturn(options) { window.returned = JSON.stringify(options); },
        };
        """

    // A page built before the functions were renamed.
    private val legacyPage =
        """
        window.app = {
          showCheckoutWaitingScreen() { window.shown = (window.shown || 0) + 1; },
          hideCheckoutWaitingScreen(options) { window.returned = JSON.stringify(options); },
        };
        """

    // A page that is busy for three seconds when asked to draw its waiting screen.
    private val slowPage =
        """
        window.app = {
          showTeleportWaitingScreen() {
            const until = Date.now() + 3000;
            while (Date.now() < until) {}
            window.shown = 1;
          },
        };
        """

    @Before
    fun setUp() =
        runBlocking {
            val app = instrumentation.targetContext.applicationContext as Application
            if (!Superwall.initialized) {
                Superwall.configure(
                    applicationContext = app,
                    apiKey = "test_api_key",
                    options = SuperwallOptions().apply { paywalls.shouldPreload = false },
                    activityProvider = null,
                )
            }
            browser =
                instrumentation.addMonitor(
                    IntentFilter(Intent.ACTION_VIEW).apply { addDataScheme("https") },
                    null,
                    true,
                )
            view =
                withContext(Dispatchers.Main) {
                    Superwall.instance.dependencyContainer.makePaywallView(
                        paywall = Paywall.stub(),
                        cache = null,
                        delegate = null,
                    )
                }
        }

    @After
    fun tearDown() {
        instrumentation.removeMonitor(browser)
        instrumentation.runOnMainSync { webView.destroyView() }
    }

    private val webView: SWWebView
        get() = view.webView as SWWebView

    @Test
    fun theWaitingScreenIsDrawnBeforeTheBrowserOpens() {
        load(page)

        instrumentation.runOnMainSync { view.presentTeleport(teleportUrl, drawsWaitingScreen = true) }

        awaitBrowser()
        assertEquals("1", evaluate("window.shown"))
        assertEquals(1, browser.hits)
    }

    @Test
    fun aPageWithTheOldNamesDrawsItsWaitingScreenToo() {
        load(legacyPage)

        instrumentation.runOnMainSync { view.presentTeleport(teleportUrl, drawsWaitingScreen = true) }

        awaitBrowser()
        assertEquals("1", evaluate("window.shown"))
    }

    @Test
    fun aTeleportWithoutAWaitingScreenOnlyOpensTheBrowser() {
        load(page)

        instrumentation.runOnMainSync { view.presentTeleport(teleportUrl, drawsWaitingScreen = false) }

        awaitBrowser()
        assertEquals("null", evaluate("window.shown === undefined ? null : window.shown"))
    }

    @Test
    fun theBrowserOpensWithoutWaitingForAPageThatDoesNotAnswer() {
        load(slowPage)
        val started = SystemClock.elapsedRealtime()

        instrumentation.runOnMainSync { view.presentTeleport(teleportUrl, drawsWaitingScreen = true) }

        awaitBrowser()
        val waited = SystemClock.elapsedRealtime() - started
        assertTrue("Opened after ${waited}ms, before the wait was over", waited >= TeleportScripts.DRAW_WAIT_MS)
        assertTrue("Opened after ${waited}ms, once the page had answered", waited < 2_500)
    }

    @Test
    fun aReturnLinkTellsThePageWhy() {
        load(page)

        view.handleTeleportReturn("purchased")
        await("""window.returned === '{"reason":"purchased"}'""")

        view.handleTeleportReturn(null)
        await("window.returned === '{}'")
    }

    @Test
    fun aReturnLinkReachesAPageWithTheOldNames() {
        load(legacyPage)

        view.handleTeleportReturn("closed")

        await("""window.returned === '{"reason":"closed"}'""")
    }

    @Test
    fun aReasonFromTheLinkIsNotRunAsScript() {
        load(page)

        view.handleTeleportReturn("\"}); window.injected = true; ({\"a\":\"")

        await("window.returned !== undefined")
        assertEquals("true", evaluate("window.injected === undefined"))
    }

    @Test
    fun aPaywallTornDownDuringTheWaitIsLeftAlone() {
        load(slowPage)

        instrumentation.runOnMainSync {
            view.presentTeleport(teleportUrl, drawsWaitingScreen = true)
            webView.destroyView()
        }
        // The wait runs out against the destroyed web view, then the link still opens.
        awaitBrowser()

        // Nor does a return link that arrives for it.
        view.handleTeleportReturn("purchased")
        instrumentation.waitForIdleSync()
    }

    private fun load(script: String) {
        instrumentation.runOnMainSync {
            // What loading a paywall does first: it turns JavaScript on.
            webView.prepareWebview()
            webView.loadDataWithBaseURL(
                "https://localhost/",
                "<html><body><script>$script window.pageLoaded = true;</script></body></html>",
                "text/html",
                "UTF-8",
                null,
            )
        }
        await("window.pageLoaded === true")
    }

    private fun awaitBrowser() {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (browser.hits == 0 && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(20)
        }
        assertEquals("The teleport's link should have been opened once", 1, browser.hits)
    }

    private fun evaluate(script: String): String {
        val done = CountDownLatch(1)
        val result = AtomicReference<String>()
        instrumentation.runOnMainSync {
            webView.evaluateJavascript(script) {
                result.set(it)
                done.countDown()
            }
        }
        assertTrue("JavaScript callback timed out", done.await(10, TimeUnit.SECONDS))
        return result.get()
    }

    private fun await(condition: String) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (evaluate(condition) == "true") return
            Thread.sleep(50)
        }
        assertEquals(condition, "true", evaluate(condition))
    }
}
