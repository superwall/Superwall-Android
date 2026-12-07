package com.superwall.sdk.deeplinks

import android.net.Uri
import com.superwall.sdk.Superwall
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent
import com.superwall.sdk.config.models.ConfigurationStatus
import com.superwall.sdk.config.toConfigurationStatus
import com.superwall.sdk.debug.DebugManager
import com.superwall.sdk.dependencies.SuperwallGraph
import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.misc.toResult
import com.superwall.sdk.paywall.presentation.PaywallInfo
import com.superwall.sdk.utilities.withErrorTracking
import com.superwall.sdk.web.WebPaywallRedeemer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.net.URI
import java.util.concurrent.ConcurrentLinkedDeque

class DeepLinkRouter internal constructor(
    val redeemer: WebPaywallRedeemer,
    val ioScope: IOScope,
    val debugManager: DebugManager,
    val track: suspend (TrackableSuperwallEvent) -> Unit,
    private val configurationState: () -> Flow<ConfigurationStatus>,
    // The info of the presented paywall, if one is presented.
    private val presentedPaywallInfo: () -> PaywallInfo? = { null },
    // A return link brought the user back from a teleported web flow, for the reason it gave.
    private val teleportReturned: (reason: String?) -> Unit = {},
) {
    companion object {
        private var unhandledDeepLinks = ConcurrentLinkedDeque<Uri>()

        fun handleDeepLink(uri: Uri): Result<Boolean> {
            val configuredContainer =
                SuperwallGraph.container?.takeIf {
                    it.configManager.configState.value
                        .toConfigurationStatus() is ConfigurationStatus.Configured
                }
            if (configuredContainer != null) {
                configuredContainer.deepLinkRouter.handleDeepLink(uri)
            } else {
                unhandledDeepLinks.add(uri)
            }
            Logger.debug(
                LogLevel.info,
                LogScope.deepLinks,
                "Superwall handling provided deep link",
            )

            val handled =
                uri.isSuperwallReturnLink ||
                    uri.redeemableCode.isSuccess ||
                    DebugManager.outcomeForDeepLink(uri).isSuccess

            if (handled) {
                return Result.success(true)
            } else {
                Logger.debug(
                    LogLevel.info,
                    LogScope.deepLinks,
                    "Superwall not handling the provided deep link",
                )
                return Result.failure(IllegalArgumentException("Not a superwall link"))
            }
        }
    }

    init {
        ioScope.launch {
            Superwall.hasInitialized.first { it }
            configurationState().first { it is ConfigurationStatus.Configured }
            while (unhandledDeepLinks.isNotEmpty()) {
                val next = unhandledDeepLinks.pop()
                this@DeepLinkRouter.handleDeepLink(next)
                unhandledDeepLinks.remove(next)
            }
        }
    }

    fun handleDeepLink(uri: Uri): Result<Boolean> =
        withErrorTracking<Boolean> {
            if (uri.isSuperwallReturnLink) {
                handleReturnLink(uri)
                return@withErrorTracking true
            }
            ioScope.launch {
                track(InternalSuperwallEvent.DeepLink(uri = URI.create(uri.toString())))
            }
            val handledAsRedemption =
                redeemer.deepLinkReferrer
                    .handleDeepLink(uri)
                    .onSuccess {
                        ioScope.launch {
                            redeemer.redeem(WebPaywallRedeemer.RedeemType.Code(it))
                        }
                    }.isSuccess

            val result: Boolean =
                if (handledAsRedemption) {
                    true
                } else {
                    debugManager.handle(deepLinkUrl = uri)
                }
            result
        }.toResult()

    /**
     * A return link brings the user back from a teleported web flow, such as a paywall's
     * checkout page, and leaves the paywall open. It's tracked as `teleport_return` instead of
     * `deepLink_open`, with the presented paywall's info if there is one.
     */
    private fun handleReturnLink(uri: Uri) {
        val reason = uri.superwallReturnReason
        // The paywall that teleported takes its waiting screen down and checks the teleport.
        teleportReturned(reason)
        val paywallInfo = presentedPaywallInfo()
        ioScope.launch {
            track(InternalSuperwallEvent.TeleportReturn(paywallInfo = paywallInfo, reason = reason))
        }
    }
}

/**
 * Whether this link brings the user back to the app from a teleported Superwall web flow, such
 * as a paywall's checkout page. Matches `scheme://superwall/return` and
 * `https://<subdomain>.superwall.link/app-link/superwall/return`.
 */
internal val Uri.isSuperwallReturnLink: Boolean
    get() {
        val isWebLink = scheme == "http" || scheme == "https"
        return if (isWebLink) {
            host?.endsWith(".superwall.link") == true && path == "/app-link/superwall/return"
        } else {
            host == "superwall" && path == "/return"
        }
    }

/**
 * Why the web flow sent the user back, when it says, such as `purchased` after paying on a
 * checkout page or `closed` when they closed it instead.
 */
internal val Uri.superwallReturnReason: String?
    get() = runCatching { getQueryParameter("reason") }.getOrNull()

internal val Uri.redeemableCode: Result<String>
    get() {
        val failure =
            Result.failure<String>(UnsupportedOperationException("Link not valid for redemption"))
        return if (host?.contains("superwall") == true && lastPathSegment.equals("redeem")) {
            (getQueryParameter("code") ?: getQueryParameter("codes"))?.let {
                Result.success(it)
            } ?: failure
        } else {
            failure
        }
    }
