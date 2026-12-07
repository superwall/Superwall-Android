package com.superwall.sdk.paywall.view.webview.messaging

import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.models.paywall.LocalNotificationType
import com.superwall.sdk.paywall.presentation.CustomCallbackBehavior
import com.superwall.sdk.permissions.PermissionType
import com.superwall.sdk.storage.core_data.convertFromJsonElement
import com.superwall.sdk.store.ProductReplacement
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.URI

private val json = Json { ignoreUnknownKeys = true }

data class WrappedPaywallMessages(
    var version: Int = 1,
    val payload: PayloadMessages,
)

data class PayloadMessages(
    val messages: List<PaywallMessage>,
)

sealed class PaywallMessage {
    data class OnReady(
        val paywallJsVersion: String,
    ) : PaywallMessage()

    object TemplateParamsAndUserAttributes : PaywallMessage()

    object Close : PaywallMessage()

    object Restore : PaywallMessage()

    data class RestoreFailed(
        val message: String,
    ) : PaywallMessage()

    data class OpenUrl(
        val url: URI,
        var browserType: BrowserType?,
    ) : PaywallMessage() {
        enum class BrowserType(
            val rawName: String,
        ) {
            PAYMENT_SHEET("payment_sheet"),
        }
    }

    data class OpenUrlInBrowser(
        val url: URI,
        // Whether the link teleports the user to a web flow in the browser, such as the
        // paywall's checkout page, which is tracked as `teleport_open`.
        val isTeleport: Boolean = false,
        // Whether the page wants its waiting screen drawn before the browser opens.
        val drawsWaitingScreen: Boolean = false,
        // What the page says about the teleport it opens, from pages that send it.
        val teleport: TeleportOpening? = null,
    ) : PaywallMessage() {
        data class TeleportOpening(
            val teleportId: String?,
            val productId: String?,
            val shouldDismiss: Boolean?,
        ) {
            val isEmpty: Boolean
                get() = teleportId == null && productId == null && shouldDismiss == null
        }
    }

    /**
     * The page started a web checkout. A teleport sends one with its own id just before it
     * opens, which is how a page that doesn't name the teleport on `open_url_external` still
     * says which one it opened.
     */
    data class StripeCheckoutStart(
        val checkoutContextId: String,
        val productId: String,
    ) : PaywallMessage()

    /** The page found a web checkout paid. */
    data class StripeCheckoutComplete(
        val checkoutContextId: String,
        val productId: String,
        // Null when the page didn't say whether the paywall dismisses after the purchase.
        val shouldDismiss: Boolean?,
    ) : PaywallMessage()

    /** The page gave up on a web checkout: the user left it, or it expired unpaid. */
    data class StripeCheckoutAbandon(
        val checkoutContextId: String,
        val productId: String,
    ) : PaywallMessage()

    /**
     * The page's teleport waiting screen went up or came down. iOS checks the teleport itself
     * meanwhile, since its pages can't run in the background. Here the page checks when the
     * paywall is back on screen, so these need no handling.
     */
    object TeleportWatchStart : PaywallMessage()

    object TeleportWatchEnd : PaywallMessage()

    data class OpenDeepLink(
        val url: URI,
    ) : PaywallMessage()

    data class Purchase(
        val product: String,
        // Null when the page doesn't know the product's id; the handler then resolves it
        // from the paywall's product with the reference name [product].
        val productId: String?,
        val shouldDismiss: Boolean,
        // Set when the purchase should replace the user's existing subscription
        val replacementMode: ProductReplacement.Mode? = null,
    ) : PaywallMessage()

    data class Custom(
        val data: String,
    ) : PaywallMessage()

    data class CustomPlacement(
        val name: String,
        val params: JsonObject,
    ) : PaywallMessage()

    object PaywallOpen : PaywallMessage()

    object PaywallClose : PaywallMessage()

    /**
     * SDK-originated: forwards a system back press into the paywall as
     * `back_button_input`. The paywall navigates its flow back one page or
     * posts `close` to dismiss.
     */
    object BackButtonPressed : PaywallMessage()

    object TransactionStart : PaywallMessage()

    object TransactionAbandon : PaywallMessage()

    data class TransactionComplete(
        val productIdentifier: String,
    ) : PaywallMessage()

    data class TrialStarted(
        val trialEndDate: Long?,
        val productIdentifier: String,
    ) : PaywallMessage()

    data class UserAttributesUpdated(
        val data: Map<String, Any>,
    ) : PaywallMessage()

    data class RequestReview(
        val type: Type,
    ) : PaywallMessage() {
        enum class Type(
            val rawName: String,
        ) {
            INAPP("in-app"),
            EXTERNAL("external"),
        }
    }

    data class ScheduleNotification(
        val id: String,
        val type: LocalNotificationType,
        val title: String,
        val subtitle: String,
        val body: String,
        val delay: Long,
    ) : PaywallMessage()

    data class RequestPermission(
        val permissionType: PermissionType,
        val requestId: String,
    ) : PaywallMessage()

    data class RequestCallback(
        val requestId: String,
        val name: String,
        val behavior: CustomCallbackBehavior,
        val variables: Map<String, Any>?,
    ) : PaywallMessage()

    data class PageView(
        val data: PageViewData,
    ) : PaywallMessage()

    data class HapticFeedback(
        val hapticType: HapticType,
    ) : PaywallMessage() {
        enum class HapticType(
            val rawName: String,
        ) {
            LIGHT("light"),
            MEDIUM("medium"),
            HEAVY("heavy"),
            SUCCESS("success"),
            WARNING("warning"),
            ERROR("error"),
            SELECTION("selection"),
            ;

            companion object {
                fun fromRaw(value: String): HapticType? = entries.firstOrNull { it.rawName == value }
            }
        }
    }
}

fun parseWrappedPaywallMessages(jsonString: String): Result<WrappedPaywallMessages> =
    try {
        Logger.debug(
            LogLevel.debug,
            LogScope.superwallCore,
            "SWWebViewInterface $jsonString",
        )
        val jsonObject = json.parseToJsonElement(jsonString).jsonObject
        val version = jsonObject["version"]?.jsonPrimitive?.intOrNull ?: 1
        val payloadJson = jsonObject["payload"]!!.jsonObject
        val messagesJsonArray = payloadJson["events"]!!.jsonArray
        val messages = mutableListOf<PaywallMessage>()

        for (element in messagesJsonArray) {
            // A message that can't be parsed is skipped, so the others in the batch still run.
            runCatching { parsePaywallMessage(element.jsonObject) }
                .onSuccess { message -> message?.let { messages.add(it) } }
                .onFailure {
                    Logger.debug(
                        LogLevel.warn,
                        LogScope.superwallCore,
                        "SWWebViewInterface: Skipping a paywall message that couldn't be parsed - $it",
                    )
                }
        }

        Result.success(WrappedPaywallMessages(version, PayloadMessages(messages)))
    } catch (e: Throwable) {
        Result.failure(e)
    }

private fun parsePaywallMessage(json: JsonObject): PaywallMessage? {
    val eventName = json["event_name"]!!.jsonPrimitive.content

    return when (eventName) {
        "ping" -> PaywallMessage.OnReady(json["version"]!!.jsonPrimitive.content)
        "close" -> PaywallMessage.Close
        "restore" -> PaywallMessage.Restore
        "open_url" ->
            PaywallMessage.OpenUrl(
                URI(json["url"]!!.jsonPrimitive.content),
                json["browser_type"]?.jsonPrimitive?.contentOrNull?.let {
                    when (it) {
                        PaywallMessage.OpenUrl.BrowserType.PAYMENT_SHEET.rawName -> PaywallMessage.OpenUrl.BrowserType.PAYMENT_SHEET
                        else -> null
                    }
                },
            )

        "open_url_external" -> {
            val isTeleport = json["teleport"]?.jsonPrimitive?.booleanOrNull ?: false
            val opening =
                PaywallMessage.OpenUrlInBrowser.TeleportOpening(
                    teleportId = json["teleport_id"]?.jsonPrimitive?.contentOrNull,
                    productId = json["product_identifier"]?.jsonPrimitive?.contentOrNull,
                    shouldDismiss = json["should_dismiss"]?.jsonPrimitive?.booleanOrNull,
                )
            PaywallMessage.OpenUrlInBrowser(
                url = URI(json["url"]!!.jsonPrimitive.content),
                isTeleport = isTeleport,
                drawsWaitingScreen = json["waiting_screen"]?.jsonPrimitive?.booleanOrNull ?: false,
                teleport = opening.takeIf { isTeleport && !it.isEmpty },
            )
        }

        "stripe_checkout_start" ->
            PaywallMessage.StripeCheckoutStart(
                checkoutContextId = json["checkout_context_id"]!!.jsonPrimitive.content,
                productId = json["product_identifier"]?.jsonPrimitive?.contentOrNull ?: "",
            )

        "stripe_checkout_complete" ->
            PaywallMessage.StripeCheckoutComplete(
                checkoutContextId = json["checkout_context_id"]!!.jsonPrimitive.content,
                productId = json["product_identifier"]?.jsonPrimitive?.contentOrNull ?: "",
                shouldDismiss = json["should_dismiss"]?.jsonPrimitive?.booleanOrNull,
            )

        "stripe_checkout_abandon" ->
            PaywallMessage.StripeCheckoutAbandon(
                checkoutContextId = json["checkout_context_id"]!!.jsonPrimitive.content,
                productId = json["product_identifier"]?.jsonPrimitive?.contentOrNull ?: "",
            )

        "teleport_watch_start" -> PaywallMessage.TeleportWatchStart
        "teleport_watch_end" -> PaywallMessage.TeleportWatchEnd

        "open_deep_link" -> PaywallMessage.OpenDeepLink(URI(json["link"]!!.jsonPrimitive.content))
        "purchase" ->
            PaywallMessage.Purchase(
                json["product"]!!.jsonPrimitive.content,
                json["product_identifier"]?.jsonPrimitive?.contentOrNull,
                json["should_dismiss"]?.jsonPrimitive?.booleanOrNull ?: true,
                // An unknown mode falls back to a normal purchase
                ProductReplacement.Mode.fromRawName(
                    (json["replacement"] as? JsonObject)?.get("mode")?.jsonPrimitive?.contentOrNull,
                ),
            )

        "custom" -> PaywallMessage.Custom(json["data"]!!.jsonPrimitive.content)
        "custom_placement" ->
            PaywallMessage.CustomPlacement(
                json["name"]!!.jsonPrimitive.content,
                json["params"]!!.jsonObject,
            )

        "request_store_review" ->
            PaywallMessage.RequestReview(
                when (json["review_type"]!!.jsonPrimitive.content) {
                    "external" -> PaywallMessage.RequestReview.Type.EXTERNAL
                    "in-app" -> PaywallMessage.RequestReview.Type.INAPP
                    else -> PaywallMessage.RequestReview.Type.INAPP
                },
            )

        "user_attribute_updated" -> {
            PaywallMessage.UserAttributesUpdated(
                (json["attributes"]!!.jsonArray.convertFromJsonElement() as List<Map<String, Any>>)
                    .associate {
                        it["key"] as String to ((it["value"] as Any?) ?: "")
                    },
            )
        }

        "schedule_notification" ->
            PaywallMessage.ScheduleNotification(
                type =
                    when (json["type"]?.jsonPrimitive?.contentOrNull) {
                        "TRIAL_STARTED" -> LocalNotificationType.TrialStarted
                        else -> LocalNotificationType.Unsupported
                    },
                id = json["id"]?.jsonPrimitive?.contentOrNull ?: "",
                title = json["title"]?.jsonPrimitive?.contentOrNull ?: "",
                subtitle = json["subtitle"]?.jsonPrimitive?.contentOrNull ?: "",
                body = json["body"]?.jsonPrimitive?.contentOrNull ?: "",
                delay = json["delay"]?.jsonPrimitive?.longOrNull ?: 0L,
            )

        "request_permission" -> {
            val permissionTypeRaw =
                json["permission_type"]?.jsonPrimitive?.contentOrNull
                    ?: throw IllegalArgumentException("request_permission missing permission_type")
            val permissionType =
                PermissionType.fromRaw(permissionTypeRaw)
                    ?: throw IllegalArgumentException("Unknown permission_type: $permissionTypeRaw")
            val requestId =
                json["request_id"]?.jsonPrimitive?.contentOrNull
                    ?: throw IllegalArgumentException("request_permission missing request_id")
            PaywallMessage.RequestPermission(
                permissionType = permissionType,
                requestId = requestId,
            )
        }

        "page_view" ->
            PaywallMessage.PageView(
                PageViewData(
                    pageNodeId = json["page_node_id"]!!.jsonPrimitive.content,
                    flowPosition = json["flow_position"]!!.jsonPrimitive.int,
                    pageName = json["page_name"]!!.jsonPrimitive.content,
                    navigationNodeId = json["navigation_node_id"]!!.jsonPrimitive.content,
                    previousPageNodeId = json["previous_page_node_id"]?.jsonPrimitive?.contentOrNull,
                    previousFlowPosition = json["previous_flow_position"]?.jsonPrimitive?.intOrNull,
                    navigationType = json["type"]!!.jsonPrimitive.content,
                    timeOnPreviousPageMs = json["time_on_previous_page_ms"]?.jsonPrimitive?.intOrNull,
                ),
            )

        "haptic_feedback" -> {
            val style =
                json["haptic_type"]?.jsonPrimitive?.contentOrNull?.let {
                    PaywallMessage.HapticFeedback.HapticType.fromRaw(it)
                } ?: throw IllegalArgumentException("haptic_feedback missing or unknown haptic_type")
            PaywallMessage.HapticFeedback(hapticType = style)
        }

        "request_callback" -> {
            val requestId =
                json["request_id"]?.jsonPrimitive?.contentOrNull
                    ?: throw IllegalArgumentException("request_callback missing request_id")
            val name =
                json["name"]?.jsonPrimitive?.contentOrNull
                    ?: throw IllegalArgumentException("request_callback missing name")
            val behaviorRaw =
                json["behavior"]?.jsonPrimitive?.contentOrNull
                    ?: throw IllegalArgumentException("request_callback missing behavior")
            val behavior =
                CustomCallbackBehavior.fromRaw(behaviorRaw)
                    ?: throw IllegalArgumentException("Unknown behavior: $behaviorRaw")
            val variables =
                json["variables"]?.jsonObject?.let { variablesJson ->
                    variablesJson.convertFromJsonElement() as? Map<String, Any>
                }
            PaywallMessage.RequestCallback(
                requestId = requestId,
                name = name,
                behavior = behavior,
                variables = variables,
            )
        }

        else -> {
            Logger.debug(
                LogLevel.warn,
                LogScope.superwallCore,
                "Skipping paywall message with unknown event name: $eventName",
            )
            null
        }
    }
}
