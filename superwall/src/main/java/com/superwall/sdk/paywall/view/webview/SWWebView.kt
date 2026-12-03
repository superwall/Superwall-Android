package com.superwall.sdk.paywall.view.webview

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import androidx.core.graphics.createBitmap
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent
import com.superwall.sdk.config.models.OnDeviceCaching
import com.superwall.sdk.config.options.PaywallOptions
import com.superwall.sdk.game.GameControllerManager
import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.misc.MainScope
import com.superwall.sdk.misc.asEither
import com.superwall.sdk.misc.runOnUiThread
import com.superwall.sdk.models.paywall.Paywall
import com.superwall.sdk.models.paywall.PaywallURL
import com.superwall.sdk.paywall.presentation.PaywallInfo
import com.superwall.sdk.paywall.view.PaywallViewState
import com.superwall.sdk.paywall.view.delegate.PaywallLoadingState
import com.superwall.sdk.paywall.view.webview.messaging.PaywallMessage
import com.superwall.sdk.paywall.view.webview.messaging.PaywallMessageHandler
import com.superwall.sdk.paywall.view.webview.messaging.PaywallMessageHandlerDelegate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch

@Suppress("ktlint:standard:class-naming")
interface PaywallInfoDelegate {
    val info: PaywallInfo
}

interface PaywallUIDelegate :
    PaywallInfoDelegate,
    PaywallMessageHandlerDelegate

interface SendPaywallMessages {
    fun handle(message: PaywallMessage)
}

class SWWebView internal constructor(
    context: Context,
    override val messageHandler: PaywallMessageHandler,
    private val onFinishedLoading: ((url: String) -> Unit)? = null,
    private val options: () -> PaywallOptions,
    private val track: suspend (TrackableSuperwallEvent) -> Unit,
    private val currentActivity: () -> Activity?,
    private val localResources: () -> Map<String, PaywallResource>,
    private val deviceLocale: () -> String?,
    private val gameControllerEnabled: () -> Boolean,
) : WebView(context),
    PaywallWebUI {
    override var delegate: PaywallUIDelegate? = null
    private val mainScope = MainScope()
    private val ioScope = IOScope()
    val activity: Activity?
        get() = currentActivity()
    private val gestureDetector: GestureDetector by lazy {
        GestureDetector(
            context,
            ScrollDisabledListener(),
        )
    }
    override var onScrollChangeListener: PaywallWebUI.OnScrollChangeListener? = null

    private val localResourceHandler by lazy {
        LocalResourceHandler(context, localResources)
    }

    override fun detach(fromView: ViewGroup) {
        fromView.removeView(this)
    }

    override fun attach(toView: ViewGroup) {
        if (parent == null) {
            toView.addView(this)
        }
        if (layoutParams.height != LayoutParams.MATCH_PARENT &&
            layoutParams.width != LayoutParams.MATCH_PARENT
        ) {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
    }

    var scrollEnabled = true

    var onRenderCrashed: (didCrash: Boolean, priority: Int) -> Unit =
        { i, e -> }

    private var onLoadFailed: (WebviewError) -> Unit = {}

    private companion object ChromeClient : WebChromeClient() {
        val posterBmp by lazy { createBitmap(10, 10) }

        private class ChromeClient(
            val activity: () -> Activity?,
        ) : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                // Don't log anything
                return true
            }

            override fun getDefaultVideoPoster(): Bitmap? = posterBmp

            override fun onJsAlert(
                view: WebView,
                url: String,
                message: String,
                result: JsResult,
            ): Boolean {
                AlertDialog
                    .Builder(activity() ?: return false)
                    .setMessage(message)
                    .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
                    .setOnCancelListener { result.cancel() }
                    .show()
                return true
            }

            override fun onJsConfirm(
                view: WebView,
                url: String,
                message: String,
                result: JsResult,
            ): Boolean {
                AlertDialog
                    .Builder(activity() ?: return false)
                    .setMessage(message)
                    .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
                    .show()
                return true
            }

            override fun onJsPrompt(
                view: WebView,
                url: String,
                message: String,
                defaultValue: String?,
                result: JsPromptResult,
            ): Boolean {
                val input = EditText(activity()).apply { setText(defaultValue ?: "") }
                AlertDialog
                    .Builder(activity() ?: return false)
                    .setMessage(message)
                    .setView(input)
                    .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm(input.text.toString()) }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
                    .show()
                return true
            }
        }
    }

    private var lastWebViewClient: WebViewClient? = null
    private var lastLoadedUrl: String? = null
    private val loadRetrier =
        PaywallLoadRetrier(scope = mainScope) { url ->
            if (!viewDestroyed) loadUrl(url)
        }

    private var hostPaused = false
    private var viewDestroyed = false
    // View callbacks can run from the superclass constructor, before Kotlin initializers.
    // The JVM default (false) keeps them from evaluating JS until this is set to true, so it
    // must stay a field with an initializer rather than being inlined.
    private var mediaLifecycleReady = true

    private fun updateMediaPlayback() {
        if (!mediaLifecycleReady || viewDestroyed) return
        val allowed = !hostPaused && isAttachedToWindow && isShown && windowVisibility == View.VISIBLE
        evaluateJavascript(MediaPlaybackScript.build(allowed), null)
    }

    /**
     * Whether the page is paused with [WebView.onPause]: it is off screen and finished loading, or
     * its host is paused.
     *
     * A preloaded paywall's WebView loads off screen and then waits in the cache, and a WebView
     * that isn't in a window still reports its page as visible. Every WebView in the app shares
     * one renderer main thread, so a cached paywall kept running its requestAnimationFrame, CSS
     * and Lottie animations unseen, slowing the paywall on screen and the host app. Pausing hides
     * the page (`document.visibilityState` becomes `"hidden"`) and stops its animation frames AND
     * its timers, so a preload is only paused once it is ready ([onPaywallReady]); before that it
     * must run to load, render and accept its templates.
     */
    internal var renderingPaused = false
        private set

    // Whether the loaded page reached PaywallLoadingState.Ready. Cleared on every (re)load, so a
    // page detached mid-load keeps running until it is ready instead of getting stuck half-loaded.
    private var paywallReady = false

    // Whether the page's runtime has started, for telling a failed runtime request that fails
    // the page from one that doesn't. Unlike paywallReady, an optimistic Ready doesn't count.
    private val runtimeReadiness = PaywallRuntimeReadiness()

    private fun pauseRendering() {
        if (viewDestroyed) return
        renderingPaused = true
        super<WebView>.onPause()
    }

    private fun resumeRendering() {
        if (viewDestroyed) return
        renderingPaused = false
        super<WebView>.onResume()
    }

    override fun onPaywallReady() {
        paywallReady = true
        runtimeReadiness.readyReported()
        // A runtime request that failed before this may have a reload waiting. The paywall
        // started without it, so reloading now would throw away a working page.
        if (runtimeReadiness.confirmed) loadRetrier.cancel()
        if (!isAttachedToWindow) pauseRendering()
    }

    override fun onPause() {
        hostPaused = true
        updateMediaPlayback()
        pauseRendering()
    }

    override fun onResume() {
        hostPaused = false
        resumeRendering()
        updateMediaPlayback()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // A cached view can be attached to a different host, including an embedded one.
        onResume()
    }

    override fun onDetachedFromWindow() {
        if (!viewDestroyed) evaluateJavascript(MediaPlaybackScript.build(false), null)
        super.onDetachedFromWindow()
        if (paywallReady) pauseRendering()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateMediaPlayback()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateMediaPlayback()
    }

    // The device preload script seeds `window.__SW_DEVICE_PRELOAD__` as soon as
    // the page starts loading, so translated paywalls render in the device locale
    // on first paint instead of waiting for the `template_variables` message. The
    // paywall runtime reads the global when its (network-fetched) bundle boots,
    // so an onPageStarted injection lands well before it; if it ever misses, the
    // runtime just falls back to waiting for `template_variables` as before.
    private fun currentDeviceLocale(): String? =
        delegate?.state?.locale
            ?: deviceLocale()

    private val onPageStartedPreloadHook: (WebView) -> Unit = { view ->
        updateMediaPlayback()
        currentDeviceLocale()?.let { locale ->
            view.evaluateJavascript(DevicePreloadScript.build(locale), null)
        }
    }

    internal fun prepareWebview() {
        // A reload (a config refresh of a cached paywall) must render until it is ready again.
        paywallReady = false
        runtimeReadiness.pageLoadStarted()
        if (renderingPaused) resumeRendering()
        addJavascriptInterface(messageHandler, "SWAndroid")

        val webSettings = this.settings
        setWebContentsDebuggingEnabled(false)
        webSettings.javaScriptEnabled = true
        webSettings.setSupportZoom(false)
        webSettings.builtInZoomControls = false
        webSettings.displayZoomControls = false
        webSettings.allowFileAccess = false
        webSettings.allowContentAccess = false
        webSettings.textZoom = 100
        // Enable inline media playback, requires API level 17
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            webSettings.mediaPlaybackRequiresUserGesture = false
        }
        this.setBackgroundColor(Color.TRANSPARENT)
        this.webChromeClient = ChromeClient({ activity })
    }

    internal fun loadPaywallWithFallbackUrl(paywall: Paywall) {
        prepareWebview()
        val client =
            WebviewFallbackClient(
                config =
                    paywall.urlConfig
                        ?: run {
                            Logger.debug(
                                LogLevel.error,
                                LogScope.paywallView,
                                "Tried to start a paywall with multiple URLS but without URL config",
                            )
                            return
                        },
                mainScope = mainScope,
                ioScope = ioScope,
                loadUrl = {
                    lastLoadedUrl = it.url
                    // Each fallback URL is a page of its own.
                    runtimeReadiness.pageLoadStarted()
                    super.loadUrl(transformUri(it.url))
                },
                stopLoading = {
                    stopLoading()
                },
                onCrashed = { view, detail ->
                    if (view == this) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            onRenderCrashed(
                                detail.didCrash(),
                                detail.rendererPriorityAtExit(),
                            )
                        } else {
                            onRenderCrashed(true, -1)
                        }
                    }
                },
                localResourceHandler = localResourceHandler,
                onPageStartedHook = onPageStartedPreloadHook,
                isPaywallReady = { runtimeReadiness.confirmed },
            )
        this.webViewClient = client
        lastWebViewClient = client
        listenToWebviewClientEvents(client)
        client.loadWithFallback()
    }

    override fun enableBackgroundRendering() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            // Temporary disabled
            //     settings.offscreenPreRaster = true
        }
    }

    // A dummy InputConnection suppresses the soft keyboard's IME pipeline so hardware key
    // events aren't consumed as text while capturing game-controller input. It must not be
    // used otherwise: text the keyboard commits through it is converted to key events via
    // KeyCharacterMap, which only maps ASCII, silently dropping all non-Latin input.
    // Chromium's own InputConnection is required for the keyboard to commit text
    // (Cyrillic, Korean, emoji, etc.) into paywall inputs.
    override fun onCreateInputConnection(outAttrs: EditorInfo?): InputConnection? =
        if (isGameControllerEnabled()) {
            BaseInputConnection(this, false)
        } else {
            super.onCreateInputConnection(outAttrs)
        }

    private fun isGameControllerEnabled(): Boolean = gameControllerEnabled()

    /** A fresh web view with the same message handler and inputs, used after the renderer crashes. */
    internal fun recreate(): SWWebView =
        SWWebView(
            context = context,
            messageHandler = messageHandler,
            onFinishedLoading = onFinishedLoading,
            options = options,
            track = track,
            currentActivity = currentActivity,
            localResources = localResources,
            deviceLocale = deviceLocale,
            gameControllerEnabled = gameControllerEnabled,
        )

    override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
        if (event == null || !isGameControllerEnabled()) {
            return super.dispatchKeyEvent(event)
        }
        runOnUiThread { GameControllerManager.shared.dispatchKeyEvent(event) }
        return true
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent?): Boolean {
        if (event == null || !isGameControllerEnabled()) {
            return super.dispatchGenericMotionEvent(event)
        }
        runOnUiThread { GameControllerManager.shared.dispatchMotionEvent(event) }
        return true
    }

    override fun loadUrl(url: String) {
        lastLoadedUrl = url
        prepareWebview()
        val client =
            DefaultWebviewClient(
                forUrl = url,
                ioScope = CoroutineScope(Dispatchers.IO),
                onWebViewCrash = { v, detail ->
                    if (v == this) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            onRenderCrashed(
                                detail.didCrash(),
                                detail.rendererPriorityAtExit(),
                            )
                        } else {
                            onRenderCrashed(true, -1)
                        }
                    }
                },
                localResourceHandler = localResourceHandler,
                onPageStartedHook = onPageStartedPreloadHook,
                isPaywallReady = { runtimeReadiness.confirmed },
            )
        this.webViewClient = client
        lastWebViewClient = client

        listenToWebviewClientEvents(client)
        super.loadUrl(transformUri(url))
    }

    private fun transformUri(url: String): String {
        // Parse the url and add the query parameter
        val uri = Uri.parse(url)

        // Add a query parameter
        val builder = uri.buildUpon()
        builder.appendQueryParameter("platform", "android")
        builder.appendQueryParameter("transport", "android")
        builder.appendQueryParameter("debug", "true")
//        builder.appendQueryParameter("pjs", "http://10.0.2.2:4444/runtime/dev/entrypoint.js")
        val newUri = builder.build()

        // Use the new URL
        val urlString = newUri.toString()
        Logger.debug(
            LogLevel.debug,
            LogScope.paywallView,
            "SWWebView.loadUrl: $urlString",
        )
        return urlString
    }

    private fun listenToWebviewClientEvents(client: DefaultWebviewClient) {
        ioScope.launch {
            client.webviewClientEvents
                .takeWhile {
                    mainScope
                        .async {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                webViewClient == client
                            } else {
                                lastWebViewClient == client
                            }
                        }.await()
                }.collect {
                    fun log(
                        message: String,
                        info: Map<String, Any> = emptyMap(),
                    ) {
                        Logger.debug(
                            LogLevel.error,
                            LogScope.paywallView,
                            message,
                            info = info,
                        )
                    }
                    mainScope.launch {
                        when (it) {
                            is WebviewClientEvent.OnError -> {
                                trackPaywallError(
                                    it.webviewError,
                                    when (val e = it.webviewError) {
                                        is WebviewError.NetworkError -> {
                                            log(
                                                "Paywall loading failed due to network error - ${e.code} - ${e.description}",
                                            )
                                            listOf(e.url)
                                        }

                                        is WebviewError.NoUrls -> {
                                            log(
                                                "Paywall loading failed - no URL's to load",
                                            )
                                            emptyList()
                                        }

                                        is WebviewError.MaxAttemptsReached -> {
                                            log(
                                                "Paywall loading failed - maximum attempts reached.",
                                            )
                                            e.urls
                                        }

                                        is WebviewError.AllUrlsFailed -> {
                                            log(
                                                "Paywall loading failed - ${e.urls.size}/${e.urls.size} tried",
                                            )
                                            e.urls
                                        }

                                        is WebviewError.Timeout -> {
                                            log(
                                                "Paywall loading reached user defined timeout - the paywall might still display",
                                            )
                                            listOfNotNull(lastLoadedUrl)
                                        }
                                    },
                                )
                                val error = it.webviewError
                                val outOfAttempts =
                                    when (error) {
                                        is WebviewError.NoUrls,
                                        is WebviewError.AllUrlsFailed,
                                        is WebviewError.MaxAttemptsReached,
                                        -> true

                                        is WebviewError.NetworkError ->
                                            when (lastWebViewClient) {
                                                is WebviewFallbackClient -> {
                                                    // NO-OP as it has internal fallback; it reports
                                                    // AllUrlsFailed/MaxAttemptsReached when that runs out.
                                                    false
                                                }

                                                is DefaultWebviewClient -> {
                                                    val url = lastLoadedUrl
                                                    if (url == null) {
                                                        false
                                                    } else {
                                                        when (val outcome = loadRetrier.onLoadFailed(url)) {
                                                            is PaywallLoadRetrier.Outcome.Scheduled -> {
                                                                log(
                                                                    "Paywall loading failed - retrying $url in ${outcome.delayMs}ms",
                                                                )
                                                                false
                                                            }

                                                            PaywallLoadRetrier.Outcome.AlreadyScheduled -> false

                                                            PaywallLoadRetrier.Outcome.Exhausted -> true
                                                        }
                                                    }
                                                }

                                                else -> false
                                            }

                                        is WebviewError.Timeout -> false
                                    }
                                if (outOfAttempts) {
                                    log("Paywall loading failed - no attempts left for ${delegate?.state?.paywall?.identifier}")
                                    onLoadFailed(error)
                                }
                            }

                            is WebviewClientEvent.OnResourceError -> {
                                trackPaywallResourceError(
                                    it.webviewError,
                                    when (val e = it.webviewError) {
                                        is WebviewError.NetworkError ->
                                            e.url

                                        is WebviewError.NoUrls ->
                                            ""

                                        is WebviewError.MaxAttemptsReached ->
                                            e.urls.first()

                                        is WebviewError.AllUrlsFailed -> e.urls.first()
                                        is WebviewError.Timeout -> lastLoadedUrl ?: ""
                                    },
                                )
                            }

                            is WebviewClientEvent.OnPageFinished -> {
                                // Reinstall after navigation in case the early injection was lost.
                                updateMediaPlayback()
                                // The reloads are not restored here: a page-level failure can
                                // arrive after the page finished, and restoring them would let
                                // such a page be reloaded forever. setup() starts each load afresh.
                                asEither {
                                    mainScope.launch {
                                        this@SWWebView.scrollTo(0, 0)
                                    }
                                }
                                if (options().optimisticLoading) {
                                    delegate?.let { delegate ->
                                        // A failed page finishes too, so this Ready doesn't
                                        // show that the runtime started.
                                        runtimeReadiness.optimisticReadySent()
                                        delegate.updateState(
                                            PaywallViewState.Updates.SetLoadingState(
                                                PaywallLoadingState.Ready,
                                            ),
                                        )
                                    }
                                }
                                onFinishedLoading?.invoke(it.url)
                            }

                            is WebviewClientEvent.LoadingFallback -> {
                                trackLoadFallback()
                            }
                        }
                    }
                }
        }
    }

    private fun trackLoadFallback() {
        mainScope.launch {
            delegate?.updateState(PaywallViewState.Updates.WebLoadingFailed)

            val paywallInfo = delegate?.info ?: return@launch

            val trackedEvent =
                InternalSuperwallEvent.PaywallWebviewLoad(
                    state =
                        InternalSuperwallEvent.PaywallWebviewLoad.State.Fallback,
                    paywallInfo = paywallInfo,
                )
            track(trackedEvent)
        }
    }

    private fun trackPaywallError(
        error: WebviewError,
        urls: List<String>,
    ) {
        mainScope.launch {
            delegate?.updateState(PaywallViewState.Updates.WebLoadingFailed)

            val paywallInfo = delegate?.info ?: return@launch

            val trackedEvent =
                InternalSuperwallEvent.PaywallWebviewLoad(
                    state =
                        InternalSuperwallEvent.PaywallWebviewLoad.State.Fail(
                            error,
                            urls,
                        ),
                    paywallInfo = paywallInfo,
                )
            track(trackedEvent)
        }
    }

    private fun trackPaywallResourceError(
        error: WebviewError,
        url: String,
    ) {
        mainScope.launch {
            val trackedEvent =
                InternalSuperwallEvent.PaywallResourceLoadFail(
                    url = url,
                    error = error.toString(),
                )
            track(trackedEvent)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean =
        if (scrollEnabled || event.action != MotionEvent.ACTION_MOVE) {
            super.onTouchEvent(event)
        } else {
            val gesture = gestureDetector.onTouchEvent(event)
            if (!gesture) {
                super.onTouchEvent(event)
            } else {
                gesture
            }
        }

    override fun onScrollChanged(
        horizontalOrigin: Int,
        verticalOrigin: Int,
        oldHorizontal: Int,
        oldVertical: Int,
    ) {
        super.onScrollChanged(horizontalOrigin, verticalOrigin, oldHorizontal, oldVertical)
        onScrollChangeListener?.onScrollChanged(
            horizontalOrigin,
            verticalOrigin,
            oldHorizontal,
            oldVertical,
        )
    }

    override fun destroyView() {
        onScrollChangeListener = null
        destroy()
    }

    override fun destroy() {
        viewDestroyed = true
        loadRetrier.cancel()
        onScrollChangeListener = null
        super.destroy()
    }

    override fun onView(perform: View.() -> Unit) = perform(this)

    override fun evaluate(
        code: String,
        resultCallback: ((String?) -> Unit)?,
    ) {
        // Messages are posted from coroutines, so one can arrive after the view is destroyed
        // (paywall_close is sent while the paywall is being torn down) or after its renderer died.
        // Neither may take the app down with it.
        if (viewDestroyed) return
        try {
            evaluateJavascript(code, resultCallback)
        } catch (e: Throwable) {
            Logger.debug(
                LogLevel.error,
                LogScope.paywallView,
                "Could not evaluate JS in the paywall's webview",
                error = e,
            )
        }
    }

    override fun setup(
        url: PaywallURL,
        onRenderCrashed: (Boolean, Int) -> Unit,
        onLoadFailed: (WebviewError) -> Unit,
    ) {
        this.onRenderCrashed = onRenderCrashed
        this.onLoadFailed = onLoadFailed
        scrollEnabled = delegate?.state?.paywall?.isScrollEnabled ?: true
        loadRetrier.reset()
        mainScope.launch {
            val state = delegate?.state ?: return@launch
            if (state.paywall.onDeviceCache is OnDeviceCaching.Enabled) {
                settings.cacheMode = WebSettings.LOAD_CACHE_ELSE_NETWORK
            } else {
                settings.cacheMode = WebSettings.LOAD_DEFAULT
            }
            if (state.useMultipleUrls) {
                loadPaywallWithFallbackUrl(state.paywall)
            } else {
                loadUrl(url.value)
            }
        }
    }
}

object WebviewChecker {
    val webviewExists by lazy {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WebView.getCurrentWebViewPackage() != null
            } else {
                runCatching { CookieManager.getInstance() }.isSuccess
            }
        } catch (e: Throwable) {
            false
        }
    }
}
