package com.superwall.sdk.paywall.view

import android.app.Activity
import android.content.Intent
import android.net.Uri
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent.CustomPlacement
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent.ReviewRequested
import com.superwall.sdk.analytics.internal.trackable.Trackable
import com.superwall.sdk.delegate.SuperwallDelegateAdapter
import com.superwall.sdk.dependencies.DeviceHelperFactory
import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.misc.MainScope
import com.superwall.sdk.misc.launchWithTracking
import com.superwall.sdk.network.device.DeviceHelper
import com.superwall.sdk.paywall.presentation.PaywallCloseReason
import com.superwall.sdk.paywall.presentation.internal.dismiss
import com.superwall.sdk.paywall.presentation.internal.state.PaywallResult
import com.superwall.sdk.paywall.view.delegate.PaywallLoadingState
import com.superwall.sdk.paywall.view.delegate.PaywallViewEventCallback
import com.superwall.sdk.paywall.view.webview.messaging.PaywallWebEvent
import com.superwall.sdk.paywall.view.webview.messaging.parsePaywallUrl
import com.superwall.sdk.review.ReviewManager
import com.superwall.sdk.storage.ReviewCount
import com.superwall.sdk.storage.ReviewData
import com.superwall.sdk.storage.Storage
import com.superwall.sdk.storage.core_data.convertFromJsonElementKeepingIntegers
import com.superwall.sdk.store.transactions.TransactionManager
import com.superwall.sdk.store.transactions.TransactionManager.PurchaseSource.Internal
import kotlinx.coroutines.launch

/**
 * Handles the events a paywall's web view sends: close, purchase, restore, links, custom actions,
 * custom placements, review requests and notifications.
 *
 * The container hands this to every [PaywallView] it creates as its event callback.
 * [com.superwall.sdk.Superwall.eventDidOccur] forwards here too, for views made elsewhere.
 */
internal class PaywallEventHandler(
    private val mainScope: MainScope,
    private val ioScope: IOScope,
    private val transactionManager: TransactionManager,
    private val delegate: SuperwallDelegateAdapter,
    private val track: suspend (Trackable) -> Unit,
    private val reviewManager: ReviewManager,
    private val deviceHelper: DeviceHelper,
    private val storage: Storage,
    private val notificationFactory: DeviceHelperFactory,
    private val recheckPreload: suspend () -> Unit,
    /** The current activity, used for the in-app review and notifications. */
    private val currentActivity: () -> Activity?,
    /** The activity the app supplied, tried first for the Play Store fallback. */
    private val providedActivity: () -> Activity?,
    private val dismissPaywall: suspend (PaywallView, PaywallResult, PaywallCloseReason) -> Unit = { view, result, reason ->
        dismiss(view, result = result, closeReason = reason)
    },
    private val openUrl: (Activity, String) -> Unit = { activity, url ->
        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    },
    private val scheduleNotifications: suspend (PaywallView, PaywallWebEvent.ScheduleNotification, Activity?, DeviceHelperFactory) -> Boolean =
        { view, event, activity, factory ->
            val notifications = PaywallNotifications.forPaywall(view, activity)
            // Cancel any existing fallback notification of the same type before scheduling
            // the dynamic notification from the paywall
            notifications?.attemptToSchedule(
                notifications = listOf(event.localNotification),
                factory = factory,
                cancelExisting = true,
                applySandboxScaling = true,
            ) != null
        },
) : PaywallViewEventCallback {
    override suspend fun eventDidOccur(
        paywallEvent: PaywallWebEvent,
        paywallView: PaywallView,
    ) {
        mainScope.launchWithTracking {
            Logger.debug(
                logLevel = LogLevel.debug,
                scope = LogScope.paywallView,
                message = "Event Did Occur",
                info = mapOf("event" to paywallEvent),
            )

            when (paywallEvent) {
                is PaywallWebEvent.Closed -> {
                    dismissPaywall(
                        paywallView,
                        PaywallResult.Declined(),
                        PaywallCloseReason.ManualClose,
                    )
                }

                is PaywallWebEvent.InitiatePurchase -> {
                    // The transaction manager turns this purchase away while another paywall
                    // purchase runs; the loading state is shown only when it starts.
                    launch {
                        transactionManager.purchase(
                            Internal(
                                paywallEvent.productId,
                                paywallView.controller.state,
                                replacementMode = paywallEvent.replacementMode,
                            ),
                            shouldDismiss = paywallEvent.shouldDismiss,
                            onAdmitted = {
                                paywallView.updateState(
                                    PaywallViewState.Updates.SetLoadingState(PaywallLoadingState.LoadingPurchase),
                                )
                            },
                        )
                    }
                }

                is PaywallWebEvent.InitiateRestore -> {
                    transactionManager.tryToRestorePurchases(paywallView)
                }

                is PaywallWebEvent.OpenedURL -> {
                    delegate.paywallWillOpenURL(url = paywallEvent.url)
                }

                is PaywallWebEvent.OpenedUrlInChrome -> {
                    delegate.paywallWillOpenURL(url = paywallEvent.url)
                }

                is PaywallWebEvent.OpenedDeepLink -> {
                    delegate.paywallWillOpenDeepLink(url = paywallEvent.url)
                    // The link has been handed to the app, which shows its own screen, so the
                    // paywall closes as on iOS. A redemption link leaves it open: the
                    // redemption result is shown on top of it.
                    if (!isRedemptionLink(paywallEvent.url.toString())) {
                        dismissPaywall(
                            paywallView,
                            PaywallResult.Declined(),
                            PaywallCloseReason.SystemLogic,
                        )
                    }
                }

                is PaywallWebEvent.Custom -> {
                    delegate.handleCustomPaywallAction(name = paywallEvent.string)
                }

                is PaywallWebEvent.CustomPlacement -> {
                    @Suppress("UNCHECKED_CAST")
                    track(
                        CustomPlacement(
                            placementName = paywallEvent.name,
                            params =
                                paywallEvent.params.convertFromJsonElementKeepingIntegers() as? Map<String, Any>
                                    ?: emptyMap(),
                            paywallInfo = paywallView.info,
                        ),
                    )
                }

                is PaywallWebEvent.RequestReview -> {
                    ioScope.launch { requestReview(paywallEvent, paywallView) }
                }

                is PaywallWebEvent.ScheduleNotification -> {
                    val scheduled =
                        scheduleNotifications(
                            paywallView,
                            paywallEvent,
                            currentActivity(),
                            notificationFactory,
                        )
                    if (!scheduled) {
                        Logger.debug(
                            LogLevel.error,
                            LogScope.paywallView,
                            message = "No superwall paywall host alive to schedule notifications",
                        )
                    }
                }

                is PaywallWebEvent.RequestPermission -> {
                    Logger.debug(
                        LogLevel.debug,
                        LogScope.paywallView,
                        message = "Permission requested: ${paywallEvent.permissionType.rawValue}",
                    )
                }

                is PaywallWebEvent.RequestCallback -> {
                    Logger.debug(
                        LogLevel.debug,
                        LogScope.paywallView,
                        message = "Custom callback requested: ${paywallEvent.name}",
                    )
                }
            }
        }
    }

    private suspend fun requestReview(
        paywallEvent: PaywallWebEvent.RequestReview,
        paywallView: PaywallView,
    ) {
        try {
            when (paywallEvent.type) {
                PaywallWebEvent.RequestReview.Type.INAPP -> {
                    val reviewInfo = reviewManager.requestReviewFlow()
                    val activity = currentActivity() ?: return
                    reviewManager.launchReviewFlow(activity, reviewInfo)
                    // Track successful review request
                    val currentCount = deviceHelper.reviewRequestsTotal()
                    storage.write(ReviewData, ReviewCount(currentCount + 1))
                    track(
                        ReviewRequested(
                            count = currentCount + 1,
                            type = paywallEvent.type.rawValue,
                        ),
                    )
                    recheckPreload()
                }

                else -> {
                    val packageName = deviceHelper.urlScheme
                    val url = "https://play.google.com/store/apps/details?id=$packageName"
                    val activity =
                        providedActivity() ?: paywallView.encapsulatingActivity?.get() ?: return
                    openUrl(activity, url)
                    // Counted like an in-app review request, as on iOS.
                    val currentCount = deviceHelper.reviewRequestsTotal()
                    storage.write(ReviewData, ReviewCount(currentCount + 1))
                    track(
                        ReviewRequested(
                            count = currentCount + 1,
                            type = paywallEvent.type.rawValue,
                        ),
                    )
                    recheckPreload()
                }
            }
        } catch (e: Exception) {
            Logger.debug(
                logLevel = LogLevel.error,
                scope = LogScope.paywallView,
                message = "Failed to request review",
                error = e,
            )
        }
    }
}

/**
 * Whether [url] is a Superwall web checkout redemption link, such as
 * `myapp://superwall/redeem?code=…`, which the paywall stays open for. Matches the links
 * [com.superwall.sdk.deeplinks.redeemableCode] accepts.
 */
internal fun isRedemptionLink(url: String): Boolean {
    val uri = parsePaywallUrl(url) ?: return false
    // `URI.host` is null for a host RFC 2396 doesn't allow, such as `superwall_app`, which
    // Android's `Uri.host` reads from the authority all the same: between the last `@` and `:`.
    val host =
        uri.host
            ?: uri.rawAuthority
                ?.substringAfterLast('@')
                ?.substringBeforeLast(':')
                ?.let(::decodeUriComponent)
    if (host?.contains("superwall") != true) return false
    // Split the raw path and decode only the last segment, as Android's `Uri.lastPathSegment`
    // does: `foo%2Fredeem` is one segment, `foo/redeem`, not a path ending in `redeem`.
    val lastSegment = uri.rawPath?.trimEnd('/')?.substringAfterLast('/')?.let(::decodeUriComponent)
    if (lastSegment != "redeem") return false
    val names =
        uri.rawQuery
            ?.split('&')
            // Raw, as Android's `Uri.getQueryParameter` compares the encoded key: `%63ode` isn't `code`.
            ?.map { it.substringBefore('=') }
            .orEmpty()
    return "code" in names || "codes" in names
}

/** Percent-decodes [value] without turning `+` into a space, as Android's `Uri` does. */
private fun decodeUriComponent(value: String): String =
    java.net.URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
