package com.superwall.sdk.paywall.view.webview.messaging

import android.icu.text.IDNA
import android.os.Build
import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.models.paywall.LocalNotificationType
import com.superwall.sdk.paywall.presentation.CustomCallbackBehavior
import com.superwall.sdk.permissions.PermissionType
import com.superwall.sdk.storage.core_data.convertFromJsonElementKeepingIntegers
import com.superwall.sdk.store.ProductReplacement
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.IDN
import java.net.URI
import java.net.URISyntaxException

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

    /** SDK-originated: tells the paywall a restore started, as `restore_start`. */
    object RestoreStart : PaywallMessage()

    /** SDK-originated: tells the paywall a restore succeeded, as `restore_complete`. */
    object RestoreComplete : PaywallMessage()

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

    // The overloads keep the one-argument constructor this class was published with.
    data class OpenUrlInBrowser
        @JvmOverloads
        constructor(
            val url: URI,
            /** Whether the page draws its own waiting screen while the user is away. */
            val drawsWaitingScreen: Boolean = false,
            /** Whether the page sends the user to a web flow that returns with a link (a teleport). */
            val isTeleport: Boolean = false,
            /** What the page says about the teleport it opens, from pages that send it. */
            val teleport: TeleportOpening? = null,
        ) : PaywallMessage()

    /** What a page says about the teleport it opens with `open_url_external`. */
    data class TeleportOpening(
        val teleportId: String?,
        val productId: String?,
        val shouldDismiss: Boolean?,
    )

    /** The page watches a teleport's status while the user is away in the browser. */
    data class TeleportWatchStart(
        val teleportId: String,
        val teleportStatusUrl: URI,
        val checkoutStatusUrl: URI?,
        val publicApiKey: String,
    ) : PaywallMessage()

    object TeleportWatchEnd : PaywallMessage()

    /** Sent by older pages before a web checkout; kept so it isn't reported as unknown. */
    data class InitiateWebCheckout(
        val checkoutContextId: String,
    ) : PaywallMessage()

    data class StripeCheckoutStart(
        val checkoutContextId: String,
        val productId: String,
    ) : PaywallMessage()

    data class StripeCheckoutSubmit(
        val checkoutContextId: String,
        val productId: String,
    ) : PaywallMessage()

    data class StripeCheckoutComplete(
        val checkoutContextId: String,
        val productId: String,
        val shouldDismiss: Boolean?,
    ) : PaywallMessage()

    data class StripeCheckoutFail(
        val checkoutContextId: String,
        val productId: String,
    ) : PaywallMessage()

    data class StripeCheckoutAbandon(
        val checkoutContextId: String,
        val productId: String,
    ) : PaywallMessage()

    data class CustomCheckoutStart(
        val productId: String,
        val customTransactionId: String,
    ) : PaywallMessage()

    data class CustomCheckoutComplete(
        val productId: String,
        val customTransactionId: String,
        val shouldDismiss: Boolean,
    ) : PaywallMessage()

    data class CustomCheckoutAbandon(
        val productId: String,
        /** `buyer`, `paywall_closed` or `timeout`. A missing or unknown reason counts as `buyer`. */
        val reason: String,
    ) : PaywallMessage()

    data class CustomCheckoutFail(
        val productId: String,
        val message: String,
    ) : PaywallMessage()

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

    /** SDK-originated: a purchase failed or is waiting on approval, as `transaction_fail`. */
    object TransactionFail : PaywallMessage()

    /** SDK-originated: a restore went through, as `transaction_restore`. */
    object TransactionRestore : PaywallMessage()

    data class TransactionComplete(
        val productIdentifier: String,
    ) : PaywallMessage()

    data class TrialStarted(
        val trialEndDate: Long?,
        val productIdentifier: String,
    ) : PaywallMessage()

    data class UserAttributesUpdated(
        // A null value removes the attribute.
        val data: Map<String, Any?>,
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

    /** A permission this SDK can't request on Android, answered with `unsupported`. */
    data class RequestUnsupportedPermission(
        val permissionType: String,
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

/** The value of [key] when it's a JSON string, otherwise null. `null` and numbers aren't strings. */
private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.requireString(key: String): String = string(key) ?: throw IllegalArgumentException("Missing or non-string $key")

/** The string at [key], null when it's absent or `null`, and an error when it's another type. */
private fun JsonObject.optionalString(key: String): String? {
    val element = this[key]
    if (element == null || element is JsonNull) return null
    return (element as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: throw IllegalArgumentException("Non-string $key")
}

/** The boolean at [key], null when it's absent or `null`, and an error when it's another type. */
private fun JsonObject.optionalBoolean(key: String): Boolean? {
    val element = this[key]
    if (element == null || element is JsonNull) return null
    return (element as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        ?: throw IllegalArgumentException("Non-boolean $key")
}

/** Like [optionalBoolean], but a wrong type counts as absent. */
private fun JsonObject.lenientBoolean(key: String): Boolean? = runCatching { optionalBoolean(key) }.getOrNull()

private fun JsonObject.requireInt(key: String): Int =
    (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        ?: throw IllegalArgumentException("Missing or non-integer $key")

/**
 * The whole number at [key], null when it's absent or `null`, and an error when it's another type.
 * A whole number an Int can't hold is null too, so the message is kept without it.
 */
private fun JsonObject.optionalInt(key: String): Int? {
    val element = this[key]
    if (element == null || element is JsonNull) return null
    val number =
        (element as? JsonPrimitive)?.takeUnless { it.isString }
            ?: throw IllegalArgumentException("Non-integer $key")
    return number.intOrNull
        ?: if (number.longOrNull != null) null else throw IllegalArgumentException("Non-integer $key")
}

private fun JsonObject.requireNumber(key: String): Double =
    (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
        ?: throw IllegalArgumentException("Missing or non-numeric $key")

private fun JsonObject.requireUrl(key: String): URI =
    parsePaywallUrl(requireString(key)) ?: throw IllegalArgumentException("Invalid URL in $key")

private const val URL_CHARACTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~:/?#[]@!$&'()*+,;="

private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

/**
 * Parses a link from the page as iOS does: characters a URL can't hold, such as spaces, quotes
 * or non-ASCII letters, are percent-encoded instead of the link being dropped. Null when it
 * still isn't a URL.
 */
internal fun parsePaywallUrl(raw: String): URI? {
    if (raw.isEmpty()) return null
    val source = withAsciiHost(raw)
    val encoded = StringBuilder()
    var index = 0
    while (index < source.length) {
        val char = source[index]
        when {
            char == '%' && index + 2 < source.length && source[index + 1].isHexDigit() && source[index + 2].isHexDigit() -> {
                encoded.append(source, index, index + 3)
                index += 3
                continue
            }
            char in URL_CHARACTERS -> encoded.append(char)
            else -> {
                val codePoint = source.codePointAt(index)
                String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8).forEach {
                    encoded.append('%').append(String.format("%02X", it.toInt() and 0xFF))
                }
                index += Character.charCount(codePoint)
                continue
            }
        }
        index++
    }
    val uri =
        try {
            URI(encoded.toString())
        } catch (e: URISyntaxException) {
            return null
        }
    // A web link needs a host made of characters a host can hold; one with a space in it, say,
    // is dropped. `URI.host` can't decide this: it follows RFC 2396, so it has no host for
    // browser-valid links such as `https://my_host.example` or `https://%65xample.com`.
    val isWebLink = uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true)
    return if (isWebLink && !hasValidHost(source, uri)) null else uri
}

/**
 * Whether the web link [source] has a host RFC 3986 allows: an IP literal in brackets, or a
 * non-empty name of unreserved characters, sub-delimiters and percent-encoded octets.
 */
private fun hasValidHost(
    source: String,
    uri: URI,
): Boolean {
    val authorityStart = source.indexOf("://") + 3
    val authorityEnd =
        source.indexOfAny(charArrayOf('/', '?', '#'), authorityStart).takeIf { it >= 0 } ?: source.length
    val authority = source.substring(authorityStart, authorityEnd)
    val hostAndPort = authority.substring(authority.lastIndexOf('@') + 1)
    if (hostAndPort.startsWith("[")) return uri.host != null
    val host = hostAndPort.substringBefore(':')
    if (host.isEmpty()) return false
    var index = 0
    while (index < host.length) {
        val char = host[index]
        when {
            char == '%' -> {
                if (index + 2 >= host.length || !host[index + 1].isHexDigit() || !host[index + 2].isHexDigit()) return false
                index += 3
                continue
            }
            char !in HOST_CHARACTERS -> return false
        }
        index++
    }
    return true
}

private const val HOST_CHARACTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~!$&'()*+,;="

/** A web [raw] link with an internationalized host name in its ASCII (punycode) form, as iOS gives it. */
private fun withAsciiHost(raw: String): String {
    if (!raw.startsWith("http://", ignoreCase = true) && !raw.startsWith("https://", ignoreCase = true)) return raw
    val authorityStart = raw.indexOf("://") + 3
    val authorityEnd =
        raw.indexOfAny(charArrayOf('/', '?', '#'), authorityStart).takeIf { it >= 0 } ?: raw.length
    val authority = raw.substring(authorityStart, authorityEnd)
    val hostStart = authority.lastIndexOf('@') + 1
    val portStart = authority.indexOf(':', hostStart).takeIf { it >= 0 } ?: authority.length
    val host = authority.substring(hostStart, portStart)
    if (host.all { it.code < 128 }) return raw
    val asciiHost = asciiHostName(host) ?: return raw
    return raw.substring(0, authorityStart) +
        authority.substring(0, hostStart) + asciiHost + authority.substring(portStart) +
        raw.substring(authorityEnd)
}

/**
 * [host] in ASCII the way iOS (UTS #46, non-transitional) converts it.
 *
 * From API 24 the platform's own UTS #46 implementation does it. Below that, and for a host it
 * reports an error in, [mappedAsciiHostName] does.
 */
internal fun asciiHostName(host: String): String? = platformAsciiHostName(host) ?: mappedAsciiHostName(host)

/** [host] converted by ICU's UTS #46, or null when it isn't there (API 23) or finds an error. */
private fun platformAsciiHostName(host: String): String? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null
    return runCatching {
        val info = IDNA.Info()
        val ascii =
            IDNA
                .getUTS46Instance(IDNA.NONTRANSITIONAL_TO_ASCII or IDNA.NONTRANSITIONAL_TO_UNICODE)
                .nameToASCII(host, StringBuilder(), info)
                .toString()
        ascii.takeIf { !info.hasErrors() && it.isNotEmpty() }
    }.getOrNull()
}

/**
 * [host] converted without the platform's UTS #46.
 *
 * `IDN.toASCII` implements IDNA 2003, which maps the four "deviation" characters away:
 * `faß.de` becomes `fass.de`, a different domain. A label holding one of them is
 * mapped (see [nonTransitionalLabel]) and punycode-encoded as it is, so `faß.de` becomes
 * `xn--fa-hia.de` and `βόλος.gr` becomes `xn--nxasmm1c.gr`, as on iOS. Other labels go
 * through `IDN.toASCII`, which agrees with UTS #46 for them.
 */
internal fun mappedAsciiHostName(host: String): String? {
    val labels = host.split('.', '\u3002', '\uFF0E', '\uFF61')
    return runCatching {
        labels.joinToString(".") { label ->
            when {
                label.all { it.code < 128 } -> label.lowercase(java.util.Locale.ROOT)
                label.any { it in IDNA_DEVIATIONS } -> "xn--" + punycode(nonTransitionalLabel(label))
                else -> IDN.toASCII(label)
            }
        }
    }.getOrNull()
}

private val IDNA_DEVIATIONS = setOf('\u00DF', '\u03C2', '\u200C', '\u200D')

/** Code points UTS #46 drops from a label, such as the soft hyphen and variation selectors. */
private fun isIgnoredInHostName(codePoint: Int): Boolean =
    codePoint == 0x00AD ||
        codePoint == 0x034F ||
        codePoint in 0x180B..0x180D ||
        codePoint == 0x200B ||
        codePoint == 0x2060 ||
        codePoint == 0x2064 ||
        codePoint in 0xFE00..0xFE0F ||
        codePoint == 0xFEFF ||
        codePoint in 0xE0100..0xE01EF

/**
 * [label] as UTS #46 maps it before encoding: ignored code points dropped, compatibility forms
 * folded (a full-width `Ｆ` becomes `f`), lowercased and composed.
 *
 * It is lowercased code point by code point, so a final capital sigma becomes σ, as UTS #46
 * maps it, not the contextual ς `String.lowercase` gives. Two letters don't lowercase to what
 * UTS #46 maps them to: `İ` keeps its dot (`i` + U+0307) and `ẞ` becomes `ss`.
 */
private fun nonTransitionalLabel(label: String): String {
    val compatible = java.text.Normalizer.normalize(label, java.text.Normalizer.Form.NFKC)
    val lowered = StringBuilder()
    var index = 0
    while (index < compatible.length) {
        val codePoint = compatible.codePointAt(index)
        when {
            isIgnoredInHostName(codePoint) -> Unit
            codePoint == 0x0130 -> lowered.append("i\u0307")
            codePoint == 0x1E9E -> lowered.append("ss")
            else -> lowered.appendCodePoint(Character.toLowerCase(codePoint))
        }
        index += Character.charCount(codePoint)
    }
    return java.text.Normalizer.normalize(lowered, java.text.Normalizer.Form.NFKC)
}

/** The RFC 3492 punycode encoding of [input], without the `xn--` prefix. */
private fun punycode(input: String): String {
    val base = 36
    val tMin = 1
    val tMax = 26
    val skew = 38
    val damp = 700
    // String.codePoints() needs API 24; minSdk is 23.
    val codePointList = ArrayList<Int>(input.length)
    var offset = 0
    while (offset < input.length) {
        val codePoint = Character.codePointAt(input, offset)
        codePointList.add(codePoint)
        offset += Character.charCount(codePoint)
    }
    val codePoints = codePointList.toIntArray()
    val output = StringBuilder()
    codePoints.filter { it < 0x80 }.forEach { output.append(it.toChar()) }
    val basicCount = output.length
    var handled = basicCount
    if (basicCount > 0) output.append('-')

    fun digit(d: Int): Char = if (d < 26) 'a' + d else '0' + (d - 26)

    fun adapt(
        deltaIn: Int,
        numPoints: Int,
        firstTime: Boolean,
    ): Int {
        var delta = if (firstTime) deltaIn / damp else deltaIn / 2
        delta += delta / numPoints
        var k = 0
        while (delta > ((base - tMin) * tMax) / 2) {
            delta /= base - tMin
            k += base
        }
        return k + (base - tMin + 1) * delta / (delta + skew)
    }

    var n = 0x80
    var delta = 0L
    var bias = 72
    while (handled < codePoints.size) {
        val m = codePoints.filter { it >= n }.min()
        delta += (m - n).toLong() * (handled + 1)
        n = m
        for (c in codePoints) {
            if (c < n) delta++
            if (c == n) {
                var q = delta
                var k = base
                while (true) {
                    val t = if (k <= bias) tMin else if (k >= bias + tMax) tMax else k - bias
                    if (q < t) break
                    output.append(digit((t + (q - t) % (base - t)).toInt()))
                    q = (q - t) / (base - t)
                    k += base
                }
                output.append(digit(q.toInt()))
                bias = adapt(delta.toInt(), handled + 1, handled == basicCount)
                delta = 0
                handled++
            }
        }
        delta++
        n++
    }
    return output.toString()
}

private fun parsePaywallMessage(json: JsonObject): PaywallMessage? {
    val eventName = json.requireString("event_name")

    return when (eventName) {
        "ping" -> PaywallMessage.OnReady(json.requireString("version"))
        "close" -> PaywallMessage.Close
        "restore" -> PaywallMessage.Restore
        "open_url" ->
            PaywallMessage.OpenUrl(
                json.requireUrl("url"),
                json.string("browser_type")?.let {
                    when (it) {
                        PaywallMessage.OpenUrl.BrowserType.PAYMENT_SHEET.rawName -> PaywallMessage.OpenUrl.BrowserType.PAYMENT_SHEET
                        else -> null
                    }
                },
            )

        "open_url_external" -> {
            val isTeleport = json.lenientBoolean("teleport") ?: false
            val opening =
                PaywallMessage.TeleportOpening(
                    teleportId = runCatching { json.optionalString("teleport_id") }.getOrNull(),
                    productId = runCatching { json.optionalString("product_identifier") }.getOrNull(),
                    shouldDismiss = json.lenientBoolean("should_dismiss"),
                )
            val hasOpening = opening.teleportId != null || opening.productId != null || opening.shouldDismiss != null
            PaywallMessage.OpenUrlInBrowser(
                url = json.requireUrl("url"),
                drawsWaitingScreen = json.lenientBoolean("waiting_screen") ?: false,
                isTeleport = isTeleport,
                teleport = if (isTeleport && hasOpening) opening else null,
            )
        }

        "teleport_watch_start" ->
            PaywallMessage.TeleportWatchStart(
                teleportId = json.requireString("teleport_id"),
                teleportStatusUrl = json.requireUrl("teleport_status_url"),
                checkoutStatusUrl = json.string("checkout_status_url")?.let(::parsePaywallUrl),
                publicApiKey = json.requireString("public_api_key"),
            )

        "teleport_watch_end" -> PaywallMessage.TeleportWatchEnd
        "open_deep_link" -> PaywallMessage.OpenDeepLink(json.requireUrl("link"))
        "purchase" -> {
            // The page leaves out the id when it has no product loaded for the slot, and the
            // handler then finds it by the reference name.
            val product = json.string("product")
            val productId = json.string("product_identifier")
            if (product == null && productId == null) {
                throw IllegalArgumentException("purchase names no product")
            }
            PaywallMessage.Purchase(
                product ?: "",
                productId,
                json.optionalBoolean("should_dismiss") ?: true,
                // An unknown mode falls back to a normal purchase
                ProductReplacement.Mode.fromRawName(
                    (json["replacement"] as? JsonObject)?.get("mode")?.jsonPrimitive?.contentOrNull,
                ),
            )
        }

        "custom" -> PaywallMessage.Custom(json.requireString("data"))
        "custom_placement" ->
            PaywallMessage.CustomPlacement(
                json.requireString("name"),
                // The page always sends params as an object; a placement whose params aren't one is skipped.
                json["params"] as? JsonObject ?: throw IllegalArgumentException("custom_placement params is not an object"),
            )

        "initiate_web_checkout" -> PaywallMessage.InitiateWebCheckout(json.requireString("checkout_context_id"))
        "stripe_checkout_start" ->
            PaywallMessage.StripeCheckoutStart(
                json.requireString("checkout_context_id"),
                json.requireString("product_identifier"),
            )

        "stripe_checkout_submit" ->
            PaywallMessage.StripeCheckoutSubmit(
                json.requireString("checkout_context_id"),
                json.requireString("product_identifier"),
            )

        "stripe_checkout_complete" ->
            PaywallMessage.StripeCheckoutComplete(
                json.requireString("checkout_context_id"),
                json.requireString("product_identifier"),
                json.lenientBoolean("should_dismiss"),
            )

        "stripe_checkout_fail" ->
            PaywallMessage.StripeCheckoutFail(
                json.requireString("checkout_context_id"),
                json.requireString("product_identifier"),
            )

        "stripe_checkout_abandon" ->
            PaywallMessage.StripeCheckoutAbandon(
                json.requireString("checkout_context_id"),
                json.requireString("product_identifier"),
            )

        "custom_checkout_start" ->
            PaywallMessage.CustomCheckoutStart(
                json.requireString("product_identifier"),
                json.requireString("custom_transaction_id"),
            )

        "custom_checkout_complete" ->
            PaywallMessage.CustomCheckoutComplete(
                json.requireString("product_identifier"),
                json.requireString("custom_transaction_id"),
                json.lenientBoolean("should_dismiss") ?: true,
            )

        "custom_checkout_abandon" ->
            PaywallMessage.CustomCheckoutAbandon(
                json.requireString("product_identifier"),
                json.string("reason")?.takeIf { it in setOf("buyer", "paywall_closed", "timeout") } ?: "buyer",
            )

        "custom_checkout_fail" ->
            PaywallMessage.CustomCheckoutFail(
                json.requireString("product_identifier"),
                json.string("message") ?: "",
            )

        "request_store_review" ->
            PaywallMessage.RequestReview(
                when (json.requireString("review_type")) {
                    "external" -> PaywallMessage.RequestReview.Type.EXTERNAL
                    "in-app" -> PaywallMessage.RequestReview.Type.INAPP
                    else -> throw IllegalArgumentException("Unknown review_type")
                },
            )

        "user_attribute_updated" -> {
            // The page always sends attributes as a list; an update whose attributes aren't one is skipped.
            val attributes =
                json["attributes"] as? JsonArray
                    ?: throw IllegalArgumentException("user_attribute_updated attributes is not a list")
            PaywallMessage.UserAttributesUpdated(userAttributes(attributes))
        }

        "schedule_notification" ->
            PaywallMessage.ScheduleNotification(
                type =
                    when (json.requireString("type")) {
                        "TRIAL_STARTED" -> LocalNotificationType.TrialStarted
                        else -> throw IllegalArgumentException("Unknown notification type")
                    },
                // The page always sends a string id ("paywallId + type"); a notification without one
                // isn't scheduled.
                id = json.requireString("id"),
                title = json.requireString("title"),
                subtitle = json.optionalString("subtitle") ?: "",
                body = json.requireString("body"),
                delay = json.requireNumber("delay").toLong(),
            )

        "request_permission" -> {
            val permissionTypeRaw = json.requireString("permission_type")
            val requestId = json.requireString("request_id")
            val permissionType = PermissionType.fromRaw(permissionTypeRaw)
            if (permissionType == null) {
                PaywallMessage.RequestUnsupportedPermission(
                    permissionType = permissionTypeRaw,
                    requestId = requestId,
                )
            } else {
                PaywallMessage.RequestPermission(
                    permissionType = permissionType,
                    requestId = requestId,
                )
            }
        }

        "page_view" ->
            PaywallMessage.PageView(
                PageViewData(
                    pageNodeId = json.requireString("page_node_id"),
                    flowPosition = json.requireInt("flow_position"),
                    pageName = json.requireString("page_name"),
                    navigationNodeId = json.requireString("navigation_node_id"),
                    previousPageNodeId = json.optionalString("previous_page_node_id"),
                    previousFlowPosition = json.optionalInt("previous_flow_position"),
                    navigationType = json.requireString("type"),
                    timeOnPreviousPageMs = json.optionalInt("time_on_previous_page_ms"),
                ),
            )

        "haptic_feedback" -> {
            val style =
                json.string("haptic_type")?.let {
                    PaywallMessage.HapticFeedback.HapticType.fromRaw(it)
                } ?: throw IllegalArgumentException("haptic_feedback missing or unknown haptic_type")
            PaywallMessage.HapticFeedback(hapticType = style)
        }

        "request_callback" -> {
            val requestId = json.requireString("request_id")
            val name = json.requireString("name")
            val behaviorRaw = json.requireString("behavior")
            val behavior =
                CustomCallbackBehavior.fromRaw(behaviorRaw)
                    ?: throw IllegalArgumentException("Unknown behavior: $behaviorRaw")

            @Suppress("UNCHECKED_CAST")
            val variables =
                (json["variables"] as? JsonObject)?.convertFromJsonElementKeepingIntegers() as? Map<String, Any>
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

/**
 * The `{key, value}` entries of `user_attribute_updated` as a map. An entry without a string key
 * is skipped, and a `null` or missing value is kept as null, which removes the attribute.
 */
private fun userAttributes(attributes: JsonArray): Map<String, Any?> {
    val result = LinkedHashMap<String, Any?>()
    attributes.forEach { entry ->
        val attribute = entry as? JsonObject ?: return@forEach
        val key = attribute.string("key") ?: return@forEach
        result[key] = attribute["value"]?.convertFromJsonElementKeepingIntegers()
    }
    return result
}
