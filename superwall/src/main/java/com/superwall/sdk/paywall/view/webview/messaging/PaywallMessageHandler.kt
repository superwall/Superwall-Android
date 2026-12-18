package com.superwall.sdk.paywall.view.webview.messaging

import TemplateLogic
import android.app.Activity
import android.os.Build
import android.view.HapticFeedbackConstants
import android.webkit.JavascriptInterface
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent
import com.superwall.sdk.analytics.superwall.SuperwallEvents
import com.superwall.sdk.config.options.EventTrackingBehavior
import com.superwall.sdk.dependencies.OptionsFactory
import com.superwall.sdk.dependencies.VariablesFactory
import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.misc.MainScope
import com.superwall.sdk.models.paywall.LocalNotification
import com.superwall.sdk.models.paywall.Paywall
import com.superwall.sdk.paywall.presentation.CustomCallback
import com.superwall.sdk.paywall.presentation.CustomCallbackRegistry
import com.superwall.sdk.paywall.presentation.CustomCallbackResult
import com.superwall.sdk.paywall.presentation.CustomCallbackResultStatus
import com.superwall.sdk.paywall.view.PaywallView
import com.superwall.sdk.paywall.view.PaywallViewState
import com.superwall.sdk.paywall.view.delegate.PaywallLoadingState
import com.superwall.sdk.paywall.view.webview.SendPaywallMessages
import com.superwall.sdk.permissions.PermissionStatus
import com.superwall.sdk.permissions.UserPermissions
import com.superwall.sdk.storage.core_data.convertFromJsonElement
import com.superwall.sdk.storage.core_data.convertToJsonElement
import com.superwall.sdk.store.ProductReplacement
import com.superwall.sdk.utilities.withErrorTracking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.net.URI
import java.util.Date
import java.util.Queue
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.resume

// Bound the wait so a hung product/attribute fetch cannot silence paywall_open.
// The in-flight template send is not cancelled; it still posts and marks Ready.
internal const val TEMPLATE_OPEN_WAIT_MS = 10_000L

interface PaywallStateDelegate {
    val state: PaywallViewState

    fun updateState(update: PaywallViewState.Updates)
}

interface PaywallMessageHandlerDelegate : PaywallStateDelegate {
    fun eventDidOccur(paywallWebEvent: PaywallWebEvent)

    fun openDeepLink(url: String)

    fun presentBrowserInApp(url: String)

    fun presentBrowserExternal(url: String)

    fun evaluate(
        code: String,
        resultCallback: ((String?) -> Unit)?,
    )

    fun presentPaymentSheet(url: String)
}

/**
 * What a paywall does for its page's teleport: a web flow, such as the paywall's checkout page,
 * opened in the user's browser, which the user comes back from through a return link. Kept apart
 * from [PaywallMessageHandlerDelegate], which is public and can't take new methods.
 */
internal interface PaywallTeleportDelegate {
    /** Opens [url] in the user's browser. When [drawsWaitingScreen], the page's waiting screen is drawn first. */
    fun presentTeleport(
        url: String,
        drawsWaitingScreen: Boolean,
    )

    /** The page opened the teleport [teleportId] in the browser. */
    fun teleportDidOpen(
        teleportId: String,
        productId: String,
        shouldDismiss: Boolean?,
    )

    /** The page found the checkout its teleport led to paid. */
    fun teleportCheckoutCompleted(
        teleportId: String?,
        checkoutContextId: String,
        productId: String,
        shouldDismiss: Boolean?,
    )

    /** The page gave up on its teleport. */
    fun teleportCheckoutAbandoned(teleportId: String?)

    /** The page that opened the teleport [teleportId] was replaced, so it won't report how it went. */
    fun teleportPageWentAway(teleportId: String)
}

class PaywallMessageHandler(
    private val factory: VariablesFactory,
    private val options: OptionsFactory,
    private val track: suspend (TrackableSuperwallEvent) -> Unit,
    private val setAttributes: (Map<String, Any?>) -> Unit,
    private val getView: () -> PaywallView?,
    private val mainScope: MainScope,
    private val ioScope: CoroutineScope,
    private val json: Json = Json { encodeDefaults = true },
    private val encodeToB64: (String) -> String,
    private val userPermissions: UserPermissions,
    private val getActivity: () -> Activity?,
    private val customCallbackRegistry: CustomCallbackRegistry,
) : SendPaywallMessages {
    private companion object {
        val selectionString =
            """var css = '*{-webkit-touch-callout:none;-webkit-user-select:none} .w-webflow-badge { display: none !important; }';
                    var head = document.head || document.getElementsByTagName('head')[0];
                    var style = document.createElement('style'); style.type = 'text/css';
                    style.appendChild(document.createTextNode(css)); head.appendChild(style); """
        val preventZoom =
            """var meta = document.createElement('meta');
                        meta.name = 'viewport';
                        meta.content = 'width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no';
                        var head = document.getElementsByTagName('head')[0];
                        head.appendChild(meta);"""
    }

    var messageHandler: PaywallMessageHandlerDelegate? = null

    private data class PendingLifecycle(
        val message: PaywallMessage,
        val shouldSend: () -> Boolean = { true },
    )

    // template_variables after paywall_open is treated as a fresh load by the
    // runtime, which then drops later page_views. Template construction is slow,
    // so open/close wait until every in-flight template send has posted.
    // Other events do not wait.
    private val lifecycleLock = Any()
    private val inFlightTemplateSends = mutableSetOf<Job>()
    private val queue: Queue<PendingLifecycle> = ConcurrentLinkedQueue()

    // Whether the paywall was last opened and not closed since (guarded by lifecycleLock):
    // a page that pings meanwhile, e.g. after reloading itself, is told it is open.
    private var isPaywallOpen = false

    // The last open or close on its way to the page (guarded by lifecycleLock).
    private var lastLifecycleSend: Job? = null

    // Opens that left the queue and are waiting for the templates (guarded by lifecycleLock).
    // A page that pings meanwhile gets that open, so it isn't queued a second one.
    private var opensAwaitingTemplates = 0

    /** The paywall's side of a teleport, set with [messageHandler]. Without one, a teleport opens as a plain link. */
    internal var teleportDelegate: PaywallTeleportDelegate? = null

    // What the current page has said about its teleport. The page's messages arrive on the
    // web view's bridge thread and the paywall's dismissal reads this on the main thread.
    private val teleportLock = Any()
    private var teleport = TeleportProgress()

    /** Applies [update] to what the page has said about its teleport, and returns what it was before. */
    private fun updateTeleport(update: (TeleportProgress) -> TeleportProgress): TeleportProgress =
        synchronized(teleportLock) {
            teleport.also { teleport = update(it) }
        }

    private data class TeleportProgress(
        // The last `stripe_checkout_start`, until the page opens that checkout or says how it
        // went. A teleport sends one with its own id just before it opens.
        val lastCheckoutStart: PaywallMessage.StripeCheckoutStart? = null,
        // The teleport the page last opened, until it reports how it went.
        val openTeleportId: String? = null,
        // Whether the page has opened a teleport. Only such a page's web checkouts are finished
        // here: a page that takes payment in the checkout sheet redeems through a deep link.
        val hasTeleported: Boolean = false,
    )

    /**
     * The teleport the page opened and hasn't reported on, forgotten by this call. For when the
     * paywall is dismissed: its page may not get to report how the teleport went.
     */
    internal fun takeOpenTeleportId(): String? = updateTeleport { it.copy(openTeleportId = null) }.openTeleportId

    private fun launchTemplateSend(block: suspend () -> Unit) {
        synchronized(lifecycleLock) {
            launchTemplateSendLocked(block)
        }
    }

    // Caller holds lifecycleLock. Register the job before it starts so a
    // concurrent open cannot observe "loaded, nothing in flight."
    private fun launchTemplateSendLocked(block: suspend () -> Unit) {
        val job =
            ioScope.launch(start = CoroutineStart.LAZY) {
                block()
            }
        inFlightTemplateSends.add(job)
        job.invokeOnCompletion {
            synchronized(lifecycleLock) {
                inFlightTemplateSends.remove(job)
            }
        }
        job.start()
    }

    /** Whether every template send finished, as opposed to the wait timing out. */
    private suspend fun awaitInFlightTemplates(): Boolean {
        val completed =
            withTimeoutOrNull(TEMPLATE_OPEN_WAIT_MS) {
                while (true) {
                    val jobs = synchronized(lifecycleLock) { inFlightTemplateSends.toList() }
                    if (jobs.isEmpty()) return@withTimeoutOrNull Unit
                    jobs.forEach { it.join() }
                }
            }
        if (completed == null) {
            Logger.debug(
                LogLevel.warn,
                LogScope.paywallView,
                "Timed out waiting for template_variables; sending lifecycle anyway",
            )
        }
        return completed != null
    }

    private fun sendLifecycleWhenReady(pending: PendingLifecycle) {
        synchronized(lifecycleLock) {
            val isClose = pending.message is PaywallMessage.PaywallClose
            // An open still queued was never sent, so the page doesn't know the paywall is open:
            // a close takes that open back, and tells the page nothing. Sending both would also
            // let the close go first, as the open only leaves the queue once the templates are in.
            val tookBackOpen = isClose && queue.removeAll { it.message is PaywallMessage.PaywallOpen }
            if (messageHandler?.state?.paywall?.paywalljsVersion == null) {
                if (!isClose) queue.offer(pending)
                return
            }
            if (tookBackOpen) return
            // Each send waits for the one before it, so a close can't overtake its open.
            val previous = lastLifecycleSend
            val isOpen = pending.message is PaywallMessage.PaywallOpen
            if (isOpen) opensAwaitingTemplates++
            lastLifecycleSend =
                ioScope.launch {
                    previous?.join()
                    // Stop counting as waiting only when no template send is left: a ping that
                    // starts one after the wait ended is either waited for here or, once this
                    // open is on its way, queues its own.
                    while (true) {
                        val finished = awaitInFlightTemplates()
                        val done =
                            synchronized(lifecycleLock) {
                                (!finished || inFlightTemplateSends.isEmpty()).also {
                                    if (it && isOpen) opensAwaitingTemplates--
                                }
                            }
                        if (done) break
                    }
                    if (!pending.shouldSend()) return@launch
                    // Reload nulls the version; an open that was already in flight must not
                    // land on the replacement document before it is ready.
                    val paywall = messageHandler?.state?.paywall ?: return@launch
                    if (paywall.paywalljsVersion == null) return@launch
                    if (pending.message is PaywallMessage.PaywallOpen) {
                        pass(
                            eventName = SuperwallEvents.PaywallOpen.rawName,
                            paywall = paywall,
                            payload = presentationPayload(),
                        )
                    } else {
                        pass(eventName = SuperwallEvents.PaywallClose.rawName, paywall = paywall)
                    }
                }
        }
    }

    // How this presentation came about, so purchases the paywall starts (web checkouts,
    // teleports) are attributed to it. Keys without a value are left out, as on iOS.
    private fun presentationPayload(): Map<String, Any> {
        val info = messageHandler?.state?.info ?: return emptyMap()
        return buildMap {
            put("presented_by", info.presentedBy)
            info.presentationId?.let { put("presentation_id", it) }
            info.presentationSourceType?.let { put("presentation_source_type", it) }
            info.presentedByEventWithId?.let { put("presented_by_event_id", it) }
            info.presentedByEventWithName?.let { put("presented_by_event_name", it) }
        }
    }

    // Called on the old handler before the WebView is replaced. Cancel work for
    // the old document and restore an open only if that presentation is still up.
    internal fun resetForWebViewReload() {
        synchronized(lifecycleLock) {
            inFlightTemplateSends.toList().forEach { it.cancel() }
            inFlightTemplateSends.clear()
            queue.clear()
            messageHandler?.updateState(PaywallViewState.Updates.SetPaywallJsVersion(null))
            queueOpenIfPresentedLocked()
        }
    }

    // Caller holds lifecycleLock. Queues paywall_open for the next ready page while
    // the presentation is up, to be sent only if that presentation still is.
    private fun queueOpenIfPresentedLocked() {
        val state = messageHandler?.state
        if (state?.isPresented == true && !state.closedForBackground) {
            val lastOpen = state.lastOpen
            queue.offer(
                PendingLifecycle(PaywallMessage.PaywallOpen) {
                    val current = messageHandler?.state
                    current?.isPresented == true &&
                        !current.closedForBackground &&
                        current.lastOpen === lastOpen
                },
            )
        }
    }

    @JavascriptInterface
    fun postMessage(message: String) {
        // Print out the message to the console using Log.d
        Logger.debug(
            LogLevel.debug,
            LogScope.superwallCore,
        ) { "SWWebViewInterface: $message" }

        // Attempt to parse the message to json
        parseWrappedPaywallMessages(message)
            .fold({
                for (paywallMessage in it.payload.messages) {
                    Logger.debug(
                        LogLevel.debug,
                        LogScope.superwallCore,
                    ) { "SWWebViewInterface: ${paywallMessage.javaClass.simpleName}" }
                    handle(paywallMessage)
                }
            }, {
                it.printStackTrace()
                Logger.debug(
                    LogLevel.debug,
                    LogScope.superwallCore,
                    "SWWebViewInterface: Error parsing message - $it",
                )
                return@fold
            })
    }

    override fun handle(message: PaywallMessage) {
        Logger.debug(
            LogLevel.debug,
            LogScope.superwallCore,
        ) { "!! PaywallMessageHandler: Handling message: $message ${messageHandler?.state?.paywall}, delegeate: $messageHandler" }
        val paywall = messageHandler?.state?.paywall ?: return
        Logger.debug(
            LogLevel.debug,
            LogScope.superwallCore,
        ) { "!! PaywallMessageHandler: Paywall: $paywall, delegeate: $messageHandler" }
        when (message) {
            is PaywallMessage.TemplateParamsAndUserAttributes ->
                launchTemplateSend { passTemplatesToWebView(paywall) }

            is PaywallMessage.OnReady -> {
                val loadedAt = Date()
                Logger.debug(
                    LogLevel.debug,
                    LogScope.superwallCore,
                    "!! PaywallMessageHandler: Ready !!",
                )
                // A new page knows nothing of the teleport the last one opened.
                updateTeleport { TeleportProgress() }.openTeleportId?.let {
                    teleportDelegate?.teleportPageWentAway(it)
                }
                synchronized(lifecycleLock) {
                    messageHandler?.updateState(
                        PaywallViewState.Updates.SetPaywallJsVersion(message.paywallJsVersion),
                    )
                    // A page that reloaded itself pings again: tell it the paywall is open.
                    if (
                        isPaywallOpen &&
                        opensAwaitingTemplates == 0 &&
                        queue.none { it.message is PaywallMessage.PaywallOpen }
                    ) {
                        queueOpenIfPresentedLocked()
                    }
                    launchTemplateSendLocked {
                        didLoadWebView(paywall, loadedAt)
                    }
                }
            }

            is PaywallMessage.Close -> {
                hapticFeedback()
                messageHandler?.eventDidOccur(PaywallWebEvent.Closed)
            }

            is PaywallMessage.OpenUrl ->
                openUrl(
                    message.url,
                    message.browserType == PaywallMessage.OpenUrl.BrowserType.PAYMENT_SHEET,
                )

            is PaywallMessage.OpenUrlInBrowser -> {
                if (message.isTeleport) {
                    recordTeleportOpen(message.teleport)
                }
                updateTeleport { it.copy(lastCheckoutStart = null) }
                openUrlInBrowser(message.url, message.isTeleport, message.drawsWaitingScreen)
            }

            is PaywallMessage.InitiateWebCheckout -> Unit

            is PaywallMessage.StripeCheckoutStart -> {
                updateTeleport { it.copy(lastCheckoutStart = message) }
                trackStripeCheckout(InternalSuperwallEvent.StripeCheckout.State.Start, message.productId)
            }

            is PaywallMessage.StripeCheckoutSubmit ->
                trackStripeCheckout(InternalSuperwallEvent.StripeCheckout.State.Submit, message.productId)

            is PaywallMessage.StripeCheckoutComplete -> {
                trackStripeCheckout(InternalSuperwallEvent.StripeCheckout.State.Complete, message.productId)
                val progress = updateTeleport { it.copy(lastCheckoutStart = null, openTeleportId = null) }
                if (progress.hasTeleported) {
                    teleportDelegate?.teleportCheckoutCompleted(
                        teleportId = progress.openTeleportId,
                        checkoutContextId = message.checkoutContextId,
                        productId = message.productId,
                        shouldDismiss = message.shouldDismiss,
                    )
                }
            }

            is PaywallMessage.StripeCheckoutFail ->
                trackStripeCheckout(InternalSuperwallEvent.StripeCheckout.State.Fail, message.productId)

            is PaywallMessage.StripeCheckoutAbandon -> {
                val progress = updateTeleport { it.copy(lastCheckoutStart = null, openTeleportId = null) }
                if (progress.hasTeleported) {
                    teleportDelegate?.teleportCheckoutAbandoned(progress.openTeleportId)
                }
            }

            // The page checks its teleport itself when the paywall is back on screen, and
            // TeleportManager.recover() covers a page that isn't there to, so the watch iOS
            // runs natively needs no handling.
            is PaywallMessage.TeleportWatchStart,
            is PaywallMessage.TeleportWatchEnd,
            -> Unit

            // Not handled on Android yet: custom store checkout. Logged so a page that relies
            // on it can be traced.
            is PaywallMessage.CustomCheckoutStart,
            is PaywallMessage.CustomCheckoutComplete,
            is PaywallMessage.CustomCheckoutAbandon,
            is PaywallMessage.CustomCheckoutFail,
            ->
                Logger.debug(
                    LogLevel.debug,
                    LogScope.paywallView,
                    "Paywall message not handled on Android: ${message.javaClass.simpleName}",
                )

            is PaywallMessage.OpenDeepLink -> openDeepLink(message.url.toString())
            is PaywallMessage.Restore -> restorePurchases()
            is PaywallMessage.Purchase -> {
                val productId =
                    message.productId ?: paywall.productItems
                        .firstOrNull { it.name == message.product }
                        ?.fullProductId
                if (productId == null) {
                    Logger.debug(
                        LogLevel.error,
                        LogScope.paywallView,
                        "Purchase requested for product \"${message.product}\", but the paywall has no product with that name.",
                    )
                } else {
                    purchaseProduct(
                        withId = productId,
                        shouldDismiss = message.shouldDismiss,
                        replacementMode = message.replacementMode,
                    )
                }
            }

            is PaywallMessage.PaywallOpen,
            is PaywallMessage.PaywallClose,
            -> {
                // One critical section: a ping handled between the two would see the paywall
                // open with no open queued, queue one, and the page would be told twice.
                synchronized(lifecycleLock) {
                    isPaywallOpen = message is PaywallMessage.PaywallOpen
                    sendLifecycleWhenReady(PendingLifecycle(message))
                }
            }

            is PaywallMessage.BackButtonPressed ->
                ioScope.launch {
                    pass(eventName = "back_button_input", paywall = paywall)
                }

            is PaywallMessage.Custom -> handleCustomEvent(message.data)
            is PaywallMessage.CustomPlacement -> handleCustomPlacement(message.name, message.params)
            is PaywallMessage.RestoreFailed ->
                ioScope.launch {
                    pass(SuperwallEvents.RestoreFail.rawName, paywall)
                }

            is PaywallMessage.RestoreStart ->
                ioScope.launch {
                    pass(SuperwallEvents.RestoreStart.rawName, paywall)
                }

            is PaywallMessage.RestoreComplete ->
                ioScope.launch {
                    pass(SuperwallEvents.RestoreComplete.rawName, paywall)
                }

            is PaywallMessage.TransactionFail ->
                ioScope.launch {
                    pass(SuperwallEvents.TransactionFail.rawName, paywall)
                }

            is PaywallMessage.TransactionRestore ->
                ioScope.launch {
                    pass(SuperwallEvents.TransactionRestore.rawName, paywall)
                }

            is PaywallMessage.RequestReview -> handleRequestReview(message)

            is PaywallMessage.TransactionStart -> {
                ioScope.launch {
                    pass(eventName = SuperwallEvents.TransactionStart.rawName, paywall = paywall)
                }
            }

            is PaywallMessage.TransactionAbandon -> {
                ioScope.launch {
                    pass(eventName = SuperwallEvents.TransactionAbandon.rawName, paywall = paywall)
                }
            }

            is PaywallMessage.UserAttributesUpdated -> {
                setAttributes(message.data)
            }

            is PaywallMessage.TransactionComplete -> {
                ioScope.launch {
                    pass(
                        SuperwallEvents.TransactionComplete.rawName,
                        paywall,
                        mapOf("product_identifier" to message.productIdentifier),
                    )
                }
            }

            is PaywallMessage.TrialStarted -> {
                ioScope.launch {
                    pass(
                        eventName = SuperwallEvents.FreeTrialStart.rawName,
                        paywall = paywall,
                        payload =
                            buildMap {
                                message.trialEndDate?.let { put("trial_end_date", it) }
                                put("product_identifier", message.productIdentifier)
                            },
                    )
                }
            }

            is PaywallMessage.ScheduleNotification ->
                messageHandler?.eventDidOccur(
                    PaywallWebEvent.ScheduleNotification(
                        LocalNotification(
                            id = message.id,
                            type = message.type,
                            title = message.title,
                            subtitle = message.subtitle,
                            body = message.body,
                            delay = message.delay,
                        ),
                    ),
                )

            is PaywallMessage.RequestPermission -> handleRequestPermission(message)

            // Answered right away, so the page runs what it does when the permission isn't
            // granted instead of waiting forever.
            is PaywallMessage.RequestUnsupportedPermission ->
                ioScope.launch {
                    sendPermissionResult(
                        requestId = message.requestId,
                        permissionType = message.permissionType,
                        status = PermissionStatus.UNSUPPORTED,
                    )
                }

            is PaywallMessage.RequestCallback -> handleRequestCallback(message)

            is PaywallMessage.HapticFeedback -> triggerHapticFeedback(message.hapticType)

            is PaywallMessage.PageView -> {
                val paywallInfo = messageHandler?.state?.info ?: return
                ioScope.launch {
                    track(
                        InternalSuperwallEvent.PaywallPageView(
                            paywallInfo = paywallInfo,
                            data = message.data,
                        ),
                    )
                }
            }

            else -> {
                Logger.debug(
                    LogLevel.error,
                    LogScope.superwallCore,
                    "!! PaywallMessageHandler: Unknown message type: $message",
                )
            }
        }
    }

    // Serialize the event to JSON and pass as B64 encoded string
    private suspend fun pass(
        eventName: String,
        paywall: Paywall,
        payload: Map<String, Any> = emptyMap(),
    ) {
        val eventList =
            listOf(
                mapOf(
                    "event_name" to eventName,
                    "paywall_id" to paywall.databaseId,
                    "paywall_identifier" to paywall.identifier,
                ) + payload,
            )
        val jsonString =
            try {
                json.encodeToString(eventList.convertToJsonElement())
            } catch (e: Throwable) {
                e.printStackTrace()
                "{\"event_name\":\"$eventName\"}"
            }
        passMessageToWebView(base64String = encodeToB64(jsonString))
    }

    // Informs the web paywall of the current event tracking behavior so it can
    // honor opt-outs (e.g. suppressing first-party collector sends for GDPR).
    suspend fun passEventTrackingBehaviorToWebView(behavior: EventTrackingBehavior) {
        val eventList =
            listOf(
                mapOf(
                    "event_name" to "event_tracking_behavior",
                    "behavior" to behavior.description,
                ),
            )
        val jsonString =
            try {
                json.encodeToString(eventList.convertToJsonElement())
            } catch (e: Throwable) {
                Logger.debug(
                    LogLevel.error,
                    LogScope.superwallCore,
                    "Error encoding event_tracking_behavior: ${e.message}",
                    error = e,
                )
                return
            }
        passMessageToWebView(base64String = encodeToB64(jsonString))
    }

    // Passes the templated variables and params to the webview.
    // This is called every paywall open incase variables like user attributes have changed.
    private suspend fun passTemplatesToWebView(paywall: Paywall) {
        val eventData =
            messageHandler
                ?.state
                ?.request
                ?.presentationInfo
                ?.eventData
        val templates =
            TemplateLogic.getBase64EncodedTemplates(
                paywall = paywall,
                event = eventData,
                factory = factory,
                json = json,
                encodeToBase64 = encodeToB64,
            )
        passMessageToWebView(base64String = templates)
    }

    private suspend fun passMessageToWebView(base64String: String) {
        val templateScript = """
      window.paywall.accept64('$base64String');
    """

        // The script carries the templates, which hold user attributes and customer info, and
        // logs reach the app's delegate, so only its size is logged.
        Logger.debug(
            logLevel = LogLevel.debug,
            scope = LogScope.paywallView,
            info = { mapOf("length" to templateScript.length) },
            message = { "Posting Message" },
        )

        withContext(Dispatchers.Main) {
            currentCoroutineContext().ensureActive()
            messageHandler?.evaluate(templateScript) { result ->
                logUnexpectedEvaluationResult(templateScript, result)
            }
        }
    }

    /**
     * `WebView.evaluateJavascript` passes the script's return value, JSON-encoded, not an error.
     * `accept64` returns nothing, which arrives as the string "null" on every successful post,
     * so that value is expected. Anything else is logged as before.
     */
    private fun logUnexpectedEvaluationResult(
        script: String,
        result: String?,
    ) {
        if (result == null || result == "null") return
        Logger.debug(
            logLevel = LogLevel.error,
            scope = LogScope.paywallView,
            error = java.lang.Exception(result),
            info = { mapOf("length" to script.length) },
            message = { "Error Evaluating JS" },
        )
    }

    // Passes in the HTML substitutions, templates and other scripts to make the webview feel native.
    private suspend fun didLoadWebView(
        paywall: Paywall,
        loadedAt: Date,
    ) {
        ioScope.launch {
            val delegate = this@PaywallMessageHandler.messageHandler
            if (delegate != null) {
                delegate.updateState(PaywallViewState.Updates.WebLoadingEnded(loadedAt))

                val paywallInfo = delegate.state.info
                val trackedEvent =
                    InternalSuperwallEvent.PaywallWebviewLoad(
                        state = InternalSuperwallEvent.PaywallWebviewLoad.State.Complete(),
                        paywallInfo = paywallInfo,
                    )
                track(trackedEvent)

                val behavior = options.makeSuperwallOptions().eventTrackingBehavior
                passEventTrackingBehaviorToWebView(behavior)
            }
        }

        Logger.debug(
            LogLevel.debug,
            LogScope.superwallCore,
            "!! PaywallMessageHandler: didLoadWebView",
        )

        val htmlSubstitutions = paywall.htmlSubstitutions
        val eventData =
            messageHandler
                ?.state
                ?.request
                ?.presentationInfo
                ?.eventData
        val templates =
            TemplateLogic.getBase64EncodedTemplates(
                paywall = paywall,
                event = eventData,
                factory = factory,
                json = json,
                encodeToBase64 = encodeToB64,
            )
        val scriptSrc = """
      window.paywall.accept64('$templates');
      window.paywall.accept64('$htmlSubstitutions');
    """

        // Only the size: the script carries the templates, see passMessageToWebView.
        Logger.debug(
            logLevel = LogLevel.debug,
            scope = LogScope.paywallView,
            info = { mapOf("length" to scriptSrc.length) },
            message = { "Posting Message" },
        )

        // Await the post so an in-flight paywall_open that joins this job
        // cannot overtake the templates.
        withContext(Dispatchers.Main) {
            currentCoroutineContext().ensureActive()
            messageHandler?.evaluate(scriptSrc) { result ->
                logUnexpectedEvaluationResult(scriptSrc, result)
            }

            // block selection
            messageHandler?.evaluate(selectionString, null)
            messageHandler?.evaluate(preventZoom, null)
            flushPendingMessagesInternal()
            messageHandler?.updateState(
                PaywallViewState.Updates.SetLoadingState(
                    PaywallLoadingState.Ready,
                ),
            )
        }
    }

    fun flushPendingMessages() {
        ioScope.launch {
            mainScope.launch {
                flushPendingMessagesInternal()
            }
        }
    }

    private fun flushPendingMessagesInternal() {
        // Snapshot first. sendLifecycleWhenReady re-queues when the webview
        // is not ready; draining until empty would spin on the main thread.
        val pending = ArrayList<PendingLifecycle>()
        while (true) {
            val next = queue.poll() ?: break
            pending.add(next)
        }
        pending.forEach { sendLifecycleWhenReady(it) }
    }

    private fun openUrl(
        url: URI,
        isPaymentSheet: Boolean,
    ) {
        detectHiddenPaywallEvent(
            "openUrl",
            mapOf("url" to url.toString()),
        )
        hapticFeedback()
        if (isPaymentSheet) {
            // Web checkout isn't a link the paywall opens, so the delegate isn't told, as on iOS.
            messageHandler?.presentPaymentSheet(url.toString())
        } else {
            messageHandler?.eventDidOccur(PaywallWebEvent.OpenedURL(url))
            messageHandler?.presentBrowserInApp(url.toString())
        }
    }

    private fun recordTeleportOpen(opening: PaywallMessage.TeleportOpening?) {
        // A page that doesn't name its teleport said which one it is in the checkout start before.
        val teleportIdIn = { progress: TeleportProgress ->
            opening?.teleportId ?: progress.lastCheckoutStart?.checkoutContextId
        }
        val before =
            updateTeleport {
                it.copy(hasTeleported = true, openTeleportId = teleportIdIn(it) ?: it.openTeleportId)
            }
        teleportDelegate?.teleportDidOpen(
            teleportId = teleportIdIn(before) ?: return,
            productId = opening?.productId ?: before.lastCheckoutStart?.productId ?: "",
            shouldDismiss = opening?.shouldDismiss,
        )
    }

    private fun openUrlInBrowser(
        url: URI,
        isTeleport: Boolean,
        drawsWaitingScreen: Boolean,
    ) {
        detectHiddenPaywallEvent(
            "openUrlInSafari",
            mapOf("url" to url),
        )
        hapticFeedback()
        messageHandler?.eventDidOccur(PaywallWebEvent.OpenedUrlInChrome(url))
        val teleportDelegate = teleportDelegate
        if (isTeleport && teleportDelegate != null) {
            teleportDelegate.presentTeleport(url.toString(), drawsWaitingScreen)
        } else {
            messageHandler?.presentBrowserExternal(url.toString())
        }
        if (isTeleport) {
            trackTeleportOpen()
        }
    }

    private fun openDeepLink(url: String) {
        detectHiddenPaywallEvent(
            "openDeepLink",
            mapOf("url" to url),
        )
        hapticFeedback()
        messageHandler?.openDeepLink(url)
    }

    private fun restorePurchases() {
        detectHiddenPaywallEvent("restore")
        hapticFeedback()
        messageHandler?.eventDidOccur(PaywallWebEvent.InitiateRestore)
    }

    private fun purchaseProduct(
        withId: String,
        shouldDismiss: Boolean,
        replacementMode: ProductReplacement.Mode?,
    ) {
        detectHiddenPaywallEvent("purchase")
        hapticFeedback()
        messageHandler?.eventDidOccur(PaywallWebEvent.InitiatePurchase(withId, shouldDismiss, replacementMode))
    }

    private fun handleCustomEvent(customEvent: String) {
        detectHiddenPaywallEvent(
            "custom",
            mapOf("custom_event" to customEvent),
        )
        messageHandler?.eventDidOccur(PaywallWebEvent.Custom(customEvent))
    }

    private fun handleCustomPlacement(
        name: String,
        params: JsonObject,
    ) {
        messageHandler?.eventDidOccur(PaywallWebEvent.CustomPlacement(name, params))
    }

    private fun handleRequestReview(request: PaywallMessage.RequestReview) {
        hapticFeedback()
        messageHandler?.eventDidOccur(
            PaywallWebEvent.RequestReview(
                when (request.type) {
                    PaywallMessage.RequestReview.Type.EXTERNAL -> PaywallWebEvent.RequestReview.Type.EXTERNAL

                    else -> PaywallWebEvent.RequestReview.Type.INAPP
                },
            ),
        )
    }

    private fun handleRequestPermission(request: PaywallMessage.RequestPermission) {
        val activity = getActivity()
        val paywallIdentifier = messageHandler?.state?.paywall?.identifier ?: ""
        val permissionName = request.permissionType.rawValue

        messageHandler?.eventDidOccur(
            PaywallWebEvent.RequestPermission(
                permissionType = request.permissionType,
                requestId = request.requestId,
            ),
        )

        // Track permission requested event
        ioScope.launch {
            track(
                InternalSuperwallEvent.Permission(
                    state = InternalSuperwallEvent.Permission.State.Requested,
                    permissionName = permissionName,
                    paywallIdentifier = paywallIdentifier,
                ),
            )
        }

        if (activity == null) {
            Logger.debug(
                LogLevel.error,
                LogScope.superwallCore,
                "Cannot request permission - no activity available",
            )
            // Send unsupported status back to webview since we can't request
            ioScope.launch {
                sendPermissionResult(
                    requestId = request.requestId,
                    permissionType = request.permissionType.rawValue,
                    status = PermissionStatus.UNSUPPORTED,
                )
            }
            return
        }

        ioScope.launch {
            val status =
                try {
                    userPermissions.requestPermission(activity, request.permissionType)
                } catch (e: Exception) {
                    Logger.debug(
                        LogLevel.error,
                        LogScope.superwallCore,
                        "Error requesting permission: ${e.message}",
                        error = e,
                    )
                    PermissionStatus.UNSUPPORTED
                }

            // Track permission result event
            when (status) {
                PermissionStatus.GRANTED -> {
                    track(
                        InternalSuperwallEvent.Permission(
                            state = InternalSuperwallEvent.Permission.State.Granted,
                            permissionName = permissionName,
                            paywallIdentifier = paywallIdentifier,
                        ),
                    )
                }

                PermissionStatus.DENIED, PermissionStatus.UNSUPPORTED -> {
                    track(
                        InternalSuperwallEvent.Permission(
                            state = InternalSuperwallEvent.Permission.State.Denied,
                            permissionName = permissionName,
                            paywallIdentifier = paywallIdentifier,
                        ),
                    )
                }
            }

            sendPermissionResult(
                requestId = request.requestId,
                permissionType = request.permissionType.rawValue,
                status = status,
            )
        }
    }

    /**
     * Send a permission_result message back to the webview
     */
    private suspend fun sendPermissionResult(
        requestId: String,
        permissionType: String,
        status: PermissionStatus,
    ) {
        val eventList =
            listOf(
                mapOf(
                    "event_name" to "permission_result",
                    "permission_type" to permissionType,
                    "request_id" to requestId,
                    "status" to status.rawValue,
                ),
            )

        val jsonString =
            try {
                json.encodeToString(eventList.convertToJsonElement())
            } catch (e: Throwable) {
                Logger.debug(
                    LogLevel.error,
                    LogScope.superwallCore,
                    "Error encoding permission result: ${e.message}",
                    error = e,
                )
                return
            }

        Logger.debug(
            LogLevel.debug,
            LogScope.superwallCore,
            "Sending permission_result: $jsonString",
        )

        passMessageToWebView(base64String = encodeToB64(jsonString))
    }

    private fun handleRequestCallback(request: PaywallMessage.RequestCallback) {
        val paywallIdentifier = messageHandler?.state?.paywall?.identifier ?: ""

        // Emit event to listeners
        messageHandler?.eventDidOccur(
            PaywallWebEvent.RequestCallback(
                name = request.name,
                behavior = request.behavior,
                requestId = request.requestId,
                variables = request.variables,
            ),
        )

        // Get the callback handler from the registry
        val callbackHandler = customCallbackRegistry.getHandler(paywallIdentifier)

        if (callbackHandler == null) {
            Logger.debug(
                LogLevel.warn,
                LogScope.superwallCore,
                "No custom callback handler registered for callback: ${request.name}",
            )
            // Send failure response if no handler is registered
            ioScope.launch {
                sendCallbackResult(
                    requestId = request.requestId,
                    name = request.name,
                    status = CustomCallbackResultStatus.FAILURE,
                    data = null,
                )
            }
            return
        }

        ioScope.launch {
            val result =
                try {
                    val callback =
                        CustomCallback(
                            name = request.name,
                            variables = request.variables,
                        )
                    callbackHandler(callback)
                } catch (e: Exception) {
                    Logger.debug(
                        LogLevel.error,
                        LogScope.superwallCore,
                        "Error executing custom callback: ${e.message}",
                        error = e,
                    )
                    CustomCallbackResult.failure()
                }

            sendCallbackResult(
                requestId = request.requestId,
                name = request.name,
                status = result.status,
                data = result.data,
            )
        }
    }

    /**
     * Send a callback_result message back to the webview
     */
    private suspend fun sendCallbackResult(
        requestId: String,
        name: String,
        status: CustomCallbackResultStatus,
        data: Map<String, Any>?,
    ) {
        val eventMap =
            mutableMapOf<String, Any>(
                "event_name" to "callback_result",
                "request_id" to requestId,
                "name" to name,
                "status" to status.rawValue,
            )

        if (data != null) {
            eventMap["data"] = data
        }

        val eventList = listOf(eventMap)

        val jsonString =
            try {
                json.encodeToString(eventList.convertToJsonElement())
            } catch (e: Throwable) {
                Logger.debug(
                    LogLevel.error,
                    LogScope.superwallCore,
                    "Error encoding callback result: ${e.message}",
                    error = e,
                )
                return
            }

        Logger.debug(
            LogLevel.debug,
            LogScope.superwallCore,
            "Sending callback_result: $jsonString",
        )

        passMessageToWebView(base64String = encodeToB64(jsonString))
    }

    private fun trackStripeCheckout(
        state: InternalSuperwallEvent.StripeCheckout.State,
        productId: String,
    ) {
        val viewState = messageHandler?.state ?: return
        val paywallInfo = viewState.info
        val isTriggeredFromEvent = viewState.request?.presentationInfo?.eventData != null
        ioScope.launch {
            track(
                InternalSuperwallEvent.StripeCheckout(
                    state = state,
                    productId = productId,
                    paywallInfo = paywallInfo,
                    isTriggeredFromEvent = isTriggeredFromEvent,
                ),
            )
        }
    }

    private fun trackTeleportOpen() {
        val paywallInfo = messageHandler?.state?.info ?: return
        ioScope.launch {
            track(InternalSuperwallEvent.TeleportOpen(paywallInfo))
        }
    }

    private fun detectHiddenPaywallEvent(
        eventName: String,
        userInfo: Map<String, Any>? = null,
    ) {
        if (messageHandler?.state?.isPresented == true) {
            return
        }

        val paywallDebugDescription = getView().toString()

        var info: MutableMap<String, Any> =
            mutableMapOf(
                "self" to this,
                "Superwall.instance.paywallViewController" to paywallDebugDescription,
                "event" to eventName,
            )
        userInfo?.let {
            info.putAll(userInfo)
        }

        Logger.debug(
            logLevel = LogLevel.error,
            scope = LogScope.paywallView,
            message = "Received Event on Hidden Superwall",
            info = info,
        )
    }

    private fun hapticFeedback() {
        val options = options.makeSuperwallOptions()
        val isHapticFeedbackEnabled = options.paywalls.isHapticFeedbackEnabled
        val isGameControllerEnabled = options.isGameControllerEnabled

        if (!isHapticFeedbackEnabled || isGameControllerEnabled) {
            return
        }

        mainScope.launch {
            getView()?.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        }
    }

    private fun triggerHapticFeedback(hapticType: PaywallMessage.HapticFeedback.HapticType) {
        withErrorTracking {
            val options = options.makeSuperwallOptions()
            if (!options.paywalls.isHapticFeedbackEnabled || options.isGameControllerEnabled) {
                return
            }

            val feedbackConstant =
                when (hapticType) {
                    PaywallMessage.HapticFeedback.HapticType.LIGHT -> HapticFeedbackConstants.CLOCK_TICK
                    PaywallMessage.HapticFeedback.HapticType.MEDIUM -> HapticFeedbackConstants.VIRTUAL_KEY
                    PaywallMessage.HapticFeedback.HapticType.HEAVY -> HapticFeedbackConstants.LONG_PRESS
                    PaywallMessage.HapticFeedback.HapticType.SUCCESS ->
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            HapticFeedbackConstants.CONFIRM
                        } else {
                            HapticFeedbackConstants.VIRTUAL_KEY
                        }

                    PaywallMessage.HapticFeedback.HapticType.WARNING -> HapticFeedbackConstants.LONG_PRESS
                    PaywallMessage.HapticFeedback.HapticType.ERROR ->
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            HapticFeedbackConstants.REJECT
                        } else {
                            HapticFeedbackConstants.LONG_PRESS
                        }

                    PaywallMessage.HapticFeedback.HapticType.SELECTION -> HapticFeedbackConstants.CLOCK_TICK
                }

            mainScope.launch {
                getView()?.performHapticFeedback(feedbackConstant)
            }
        }
    }

    /**
     * Gets the current state from the paywall webview by evaluating JavaScript.
     * @return A map containing the paywall state, or an empty map if evaluation fails.
     */
    suspend fun getState(): Map<String, Any> {
        val messageScript = "window.app.getAllState();"

        Logger.debug(
            logLevel = LogLevel.debug,
            scope = LogScope.paywallView,
            message = "Getting state",
            info = mapOf("message" to messageScript),
        )

        return withTimeoutOrNull(1000) {
            suspendCancellableCoroutine { continuation ->
                mainScope.launch {
                    messageHandler?.evaluate(messageScript) { result ->
                        if (result != null) {
                            try {
                                val parsed = json.parseToJsonElement(result)
                                val converted = parsed.convertFromJsonElement()
                                val stateMap =
                                    replaceNullsWithEmpty(converted) as? Map<String, Any>
                                        ?: emptyMap()
                                continuation.resume(stateMap)
                            } catch (e: Exception) {
                                Logger.debug(
                                    logLevel = LogLevel.error,
                                    scope = LogScope.paywallView,
                                    message = "Error parsing state JSON",
                                    info = mapOf("message" to messageScript, "result" to result),
                                    error = e,
                                )
                                continuation.resume(emptyMap())
                            }
                        } else {
                            continuation.resume(emptyMap())
                        }
                    } ?: run {
                        continuation.resume(emptyMap())
                    }
                }
            }
        } ?: emptyMap()
    }

    private fun replaceNullsWithEmpty(value: Any?): Any =
        when (value) {
            null -> ""
            is Map<*, *> -> value.mapValues { (_, v) -> replaceNullsWithEmpty(v) }
            is List<*> -> value.map { replaceNullsWithEmpty(it) }
            else -> value
        }
}
