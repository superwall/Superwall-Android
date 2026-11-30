package com.superwall.sdk.paywall.view

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.superwall.sdk.config.options.SuperwallOptions
import com.superwall.sdk.delegate.SuperwallDelegateAdapter
import com.superwall.sdk.dependencies.DependencyContainer
import com.superwall.sdk.dependencies.SuperwallGraph
import com.superwall.sdk.models.paywall.Paywall
import com.superwall.sdk.models.paywall.PaywallPresentationStyle
import com.superwall.sdk.network.JsonFactory
import com.superwall.sdk.network.device.DeviceHelper
import com.superwall.sdk.network.device.InterfaceStyle
import com.superwall.sdk.paywall.manager.PaywallViewRegistry
import com.superwall.sdk.paywall.view.delegate.PaywallLoadingState
import com.superwall.sdk.paywall.view.webview.PaywallWebUI
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Exercises the real activity and WebView against device-delivered insets, without backend data. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class PaywallActivityInsetsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private var activity: SuperwallPaywallActivity? = null
    private var container: DependencyContainer? = null
    private lateinit var webView: WebView
    private lateinit var paywallView: PaywallView

    @After
    fun tearDown() {
        finishActivity()
        instrumentation.runOnMainSync {
            if (::webView.isInitialized) {
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.destroy()
            }
        }
        SuperwallGraph.detach(container)
    }

    @Test
    fun modalContentStaysInsideSystemBarsWhenRotated() = exercise(PaywallPresentationStyle.Modal, "modal")

    @Test
    fun drawerContentStaysInsideSystemBarsWhenRotated() =
        exercise(PaywallPresentationStyle.Drawer(height = 70.0, cornerRadius = 16.0), "drawer")

    @Test
    fun fullscreenContentStaysInsideSystemBarsWhenRotated() = exercise(PaywallPresentationStyle.Fullscreen, "fullscreen")

    @Test
    fun popupContentStaysInsideSystemBarsWhenRotated() =
        exercise(PaywallPresentationStyle.Popup(height = 80.0, width = 90.0, cornerRadius = 16.0), "popup")

    @Test
    fun cachedWebViewDropsFullscreenMarginsWhenReusedInModal() {
        launch(PaywallPresentationStyle.Fullscreen, "reuse")
        instrumentation.runOnMainSync {
            ViewCompat.dispatchApplyWindowInsets(
                webView,
                WindowInsetsCompat
                    .Builder()
                    .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(64, 24, 64, 48))
                    .build(),
            )
            assertEquals(64, (webView.layoutParams as ViewGroup.MarginLayoutParams).leftMargin)
        }
        finishActivity()
        // Teardown detaches the WebView; SWWebView.attach() re-adds it with its layout params kept.
        instrumentation.runOnMainSync {
            (webView.parent as? ViewGroup)?.removeView(webView)
            paywallView.addView(webView)
        }
        start(PaywallPresentationStyle.Modal)
        instrumentation.runOnMainSync {
            val params = webView.layoutParams as ViewGroup.MarginLayoutParams
            assertEquals(0, params.leftMargin)
            assertEquals(0, params.rightMargin)
            assertEquals(0, params.bottomMargin)
        }
    }

    /**
     * The strip the SDK paints behind the navigation bar must use the background for the style
     * set with `Superwall.setInterfaceStyle`, like the page does, not the system's.
     */
    @Test
    fun navigationBarStripFollowsInterfaceStyleOverride() {
        val systemIsDark =
            (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val override = if (systemIsDark) InterfaceStyle.LIGHT else InterfaceStyle.DARK
        val expected = Color.parseColor(if (systemIsDark) LIGHT_BACKGROUND else DARK_BACKGROUND)

        launch(PaywallPresentationStyle.Fullscreen, "interface-style", interfaceStyle = override)
        // The enter animation must finish before the screen is sampled.
        SystemClock.sleep(1_000)

        var bottomInset = 0
        instrumentation.runOnMainSync {
            val decor = activity!!.window.decorView
            bottomInset = ViewCompat.getRootWindowInsets(decor)!!.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            assertEquals(expected, (paywallView.background as ColorDrawable).color)
        }
        assertTrue("The device must have a bottom navigation bar", bottomInset > 0)

        // DIAGNOSTIC (temporary): the strip, a grid of the screen and the window list, for 6 s.
        repeat(12) { i ->
            val shot = instrumentation.uiAutomation.takeScreenshot()!!
            val px = shot.getPixel(4, shot.height - bottomInset / 2)
            android.util.Log.i("InsetsDiag", "sample $i strip=#${Integer.toHexString(px)} size=${shot.width}x${shot.height} inset=$bottomInset")
            if (i == 0 || i == 11) {
                for (row in 0 until 16) {
                    val y = (shot.height - 1) * row / 15
                    val line = (0 until 6).joinToString(" ") { col -> Integer.toHexString(shot.getPixel((shot.width - 1) * col / 5, y)) }
                    android.util.Log.i("InsetsDiag", "grid $i y=$y: $line")
                }
                val fd = instrumentation.uiAutomation.executeShellCommand("dumpsys window windows")
                android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().useLines { lines ->
                    lines
                        .filter { l ->
                            listOf("Window #", "mAttrs=", "im", "mCurrentFocus", "mFocusedApp", "isOnScreen", "mHasSurface", "alpha").any { it in l }
                        }.forEach { android.util.Log.i("InsetsDiag", "win $i: ${it.trim().take(900)}") }
                }
            }
            shot.recycle()
            SystemClock.sleep(500)
        }
        val bitmap = instrumentation.uiAutomation.takeScreenshot()!!
        File(context.getExternalFilesDir(null), "interface-style-${override.rawValue}.png").outputStream().use {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        // Left edge of the strip, clear of the navigation buttons and the gesture handle.
        val pixel = bitmap.getPixel(4, bitmap.height - bottomInset / 2)
        bitmap.recycle()
        assertEquals(
            "navigation bar strip is #${Integer.toHexString(pixel)}, expected #${Integer.toHexString(expected)}",
            expected,
            pixel,
        )
    }

    private fun finishActivity() {
        instrumentation.runOnMainSync { activity?.finish() }
        activity?.let { finishingActivity -> await("activity teardown") { finishingActivity.isDestroyed } }
        activity = null
        instrumentation.waitForIdleSync()
    }

    private fun exercise(
        style: PaywallPresentationStyle,
        name: String,
    ) {
        launch(style, name)
        val orientations =
            listOf(
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT to "portrait",
                ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE to "landscape",
                ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE to "reverse-landscape",
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT to "portrait-restored",
            )
        orientations.forEach { (orientation, label) ->
            instrumentation.runOnMainSync { activity!!.requestedOrientation = orientation }
            await("$name/$label rotation") {
                val rotation = activity!!.display!!.rotation
                when (orientation) {
                    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT -> rotation == android.view.Surface.ROTATION_0
                    ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE -> rotation == android.view.Surface.ROTATION_90
                    else -> rotation == android.view.Surface.ROTATION_270
                }
            }
            // Rotation animation and bottom-sheet expansion must settle before checking geometry.
            SystemClock.sleep(700)
            val file = File(context.getExternalFilesDir(null), "insets-$name-$label.png")
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
                file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
            instrumentation.runOnMainSync {
                val decor = activity!!.window.decorView
                val insets = ViewCompat.getRootWindowInsets(decor)!!.getInsets(WindowInsetsCompat.Type.systemBars())
                val position = IntArray(2)
                webView.getLocationInWindow(position)
                val bounds = Rect(position[0], position[1], position[0] + webView.width, position[1] + webView.height)
                println("INSETS $name/$label bars=$insets webView=$bounds window=${decor.width}x${decor.height}")
                assertTrue("$name/$label left $bounds vs $insets", bounds.left >= insets.left)
                assertTrue("$name/$label right $bounds vs $insets", bounds.right <= decor.width - insets.right)
                // A half-expanded drawer clips the lower part of its full-height WebView.
                if (style !is PaywallPresentationStyle.Drawer) {
                    assertTrue("$name/$label bottom $bounds vs $insets", bounds.bottom <= decor.height - insets.bottom)
                }
                if (label.contains("landscape") && expectedSideBar()) {
                    assertTrue("Three-button mode must exercise a horizontal inset", insets.left > 0 || insets.right > 0)
                }
            }
        }

        if (style !is PaywallPresentationStyle.Popup) assertBothSidesAndReset(style)
    }

    private fun expectedSideBar() = InstrumentationRegistry.getArguments().getString("navigationMode") == "threebutton"

    /** Also cover left-sided OEM navigation bars and repeated inset dispatch without accumulation. */
    private fun assertBothSidesAndReset(style: PaywallPresentationStyle) {
        instrumentation.runOnMainSync {
            val target =
                if (style is PaywallPresentationStyle.Fullscreen) {
                    webView
                } else {
                    activity!!.findViewById<FrameLayout>(com.superwall.sdk.R.id.container)
                }
            val top = if (target === webView) (target.layoutParams as ViewGroup.MarginLayoutParams).topMargin else target.paddingTop
            listOf(Insets.of(64, 24, 0, 0), Insets.of(0, 24, 64, 0), Insets.of(0, 24, 0, 48)).forEach { bars ->
                repeat(2) {
                    ViewCompat.dispatchApplyWindowInsets(
                        target,
                        WindowInsetsCompat
                            .Builder()
                            .setInsets(WindowInsetsCompat.Type.systemBars(), bars)
                            .build(),
                    )
                    if (target === webView) {
                        val params = target.layoutParams as ViewGroup.MarginLayoutParams
                        assertEquals(bars.left, params.leftMargin)
                        assertEquals(bars.right, params.rightMargin)
                        assertEquals(bars.bottom, params.bottomMargin)
                        assertEquals(top, params.topMargin)
                    } else {
                        assertEquals(bars.left, target.paddingLeft)
                        assertEquals(bars.right, target.paddingRight)
                        assertEquals(bars.bottom, target.paddingBottom)
                        assertEquals(top, target.paddingTop)
                    }
                }
            }
        }
    }

    private fun launch(
        style: PaywallPresentationStyle,
        name: String,
        interfaceStyle: InterfaceStyle? = null,
    ) {
        instrumentation.runOnMainSync {
            webView =
                WebView(context).apply {
                    layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    loadDataWithBaseURL(
                        null,
                        """
                        <html><head><meta name="viewport" content="width=device-width, initial-scale=1"></head>
                        <body style="margin:0;background:#edf4ff;font:18px sans-serif">
                        <div style="position:fixed;inset:0;border:5px solid #1565c0;box-sizing:border-box;padding:12px">
                        <h2>$name inset regression</h2><p>Both blue edges must remain clear of system navigation.</p>
                        <button style="position:absolute;bottom:12px;left:12px;right:12px;height:44px">Continue</button>
                        </div></body></html>
                        """.trimIndent(),
                        "text/html",
                        "UTF-8",
                        null,
                    )
                }
            val webUI = mockk<PaywallWebUI>(relaxed = true)
            every { webUI.onView(any()) } answers { firstArg<View.() -> Unit>().invoke(webView) }
            val factory = mockk<PaywallView.Factory>(relaxed = true)
            every { factory.makeSuperwallOptions() } returns SuperwallOptions()
            coEvery { factory.track(any()) } returns Result.success(mockk(relaxed = true))
            val state =
                PaywallViewState(
                    Paywall.stub().copy(backgroundColorHex = LIGHT_BACKGROUND, darkBackgroundColorHex = DARK_BACKGROUND),
                    "en-US",
                    presentationDidFinishPrepare = true,
                    loadingState = PaywallLoadingState.Ready,
                )
            val view =
                PaywallView(
                    context,
                    // Stubbed, not left to the relaxed mock: a relaxed answer would mock the enum.
                    deviceHelper = mockk<DeviceHelper>(relaxed = true) { every { interfaceStyleOverride } returns interfaceStyle },
                    factory = factory,
                    storage = mockk(relaxed = true),
                    webView = webUI,
                    cache = null,
                    controller = PaywallView.PaywallController(state),
                    sendMessages = mockk(relaxed = true),
                    redeemer = mockk(relaxed = true),
                )
            view.addView(webView)
            paywallView = view
            // A relaxed chained registry mock creates a mock android.view.View and
            // instruments every platform View method, making device layout unusably slow.
            val registry =
                object : PaywallViewRegistry {
                    override fun retrieveView(key: String): View = view

                    override fun storeView(
                        key: String,
                        view: View,
                    ) = Unit

                    override fun removeView(key: String) = Unit

                    override fun acquireLoadingView(): PaywallPurchaseLoadingView = error("No loading overlay in this fixture")

                    override fun acquireShimmerView(): PaywallShimmerView = error("No shimmer in this fixture")
                }
            // Not relaxed: this becomes the process-wide graph, so an SDK configured by an earlier
            // test reaches it from background work. Relaxed answers there mock enums and
            // collections, making MockK hook Enum and AbstractCollection for the whole process,
            // which overflows the stack on the next Enum.toString(). Logger reads the last two.
            container =
                mockk<DependencyContainer>().also {
                    every { it.makeViewRegistry() } returns registry
                    every { it.configManager.options } returns SuperwallOptions()
                    every { it.delegateAdapter } returns SuperwallDelegateAdapter()
                    SuperwallGraph.attach(it)
                }
        }
        start(style)
    }

    private fun start(style: PaywallPresentationStyle) {
        val intent =
            Intent(context, SuperwallPaywallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("viewKey", "insets-test")
                .putExtra("presentationStyleKey", style.toIntentString(JsonFactory.JSON_POLYMORPHIC))
        activity = instrumentation.startActivitySync(intent) as SuperwallPaywallActivity
        await("paywall layout") { webView.width > 0 && ViewCompat.getRootWindowInsets(webView) != null }
    }

    private companion object {
        const val LIGHT_BACKGROUND = "#edf4ff"
        const val DARK_BACKGROUND = "#0e0e0e"
    }

    private fun await(
        message: String,
        condition: () -> Boolean,
    ) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        do {
            var ready = false
            instrumentation.runOnMainSync { ready = condition() }
            if (ready) return
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Timed out waiting for $message")
    }
}
