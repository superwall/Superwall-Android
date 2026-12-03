package com.superwall.sdk.paywall.view.webview.templating.models

import com.superwall.sdk.models.entitlements.Entitlement
import com.superwall.sdk.storage.core_data.toNullableTypedMap
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject

@Serializable
data class DeviceTemplate(
    val publicApiKey: String,
    val platform: String,
    val appUserId: String,
    val aliases: List<String>,
    val vendorId: String,
    val deviceId: String,
    val appVersion: String,
    val appVersionPadded: String,
    val osVersion: String,
    val deviceModel: String,
    val deviceLocale: String,
    val preferredLocale: String,
    val deviceLanguageCode: String,
    val preferredLanguageCode: String,
    val regionCode: String,
    val preferredRegionCode: String,
    val deviceCurrencyCode: String,
    val deviceCurrencySymbol: String,
    val timezoneOffset: Int,
    val radioType: String,
    val interfaceStyle: String,
    val fontSize: Int,
    val fontScale: Float,
    val isLowPowerModeEnabled: Boolean,
    val bundleId: String,
    val appInstallDate: String,
    val isMac: Boolean,
    val daysSinceInstall: Int,
    val minutesSinceInstall: Int,
    val daysSinceLastPaywallView: Int?,
    val minutesSinceLastPaywallView: Int?,
    val totalPaywallViews: Int,
    val utcDate: String,
    val localDate: String,
    val utcTime: String,
    val localTime: String,
    val utcDateTime: String,
    val localDateTime: String,
    val isSandbox: String,
    val activeEntitlements: List<String>,
    /** Deprecated key, kept for one release: use [activeEntitlementObjects]. */
    val activeEntitlementsObject: List<Map<String, String>>,
    val subscriptionStatus: String?,
    val activeProducts: List<String>,
    val isFirstAppOpen: Boolean,
    val sdkVersion: String,
    val sdkVersionPadded: String,
    val appBuildString: String,
    val appBuildStringNumber: Int?,
    val interfaceStyleMode: String,
    /** Sent as a comma-separated string, as on iOS. */
    @SerialName("capabilities")
    @Serializable(with = CommaSeparatedListSerializer::class)
    val capabilities: List<String>,
    @SerialName("capabilitiesConfig") val capabilitiesConfig: JsonElement,
    @SerialName("platformWrapper") val platformWrapper: String,
    @SerialName("platformWrapperVersion") val platformWrapperVersion: String,
    val deviceTier: String,
    @SerialName("totalReviewRequests") val reviewRequestCount: Int,
    val kotlinVersion: String,
    val storeFrontCountryCode: String? = null,
    @SerialName("adUserDataConsent") val adUserDataConsent: String = "granted",
    @SerialName("adPersonalizationConsent") val adPersonalizationConsent: String = "granted",
    @SerialName("adConsentSource") val adConsentSource: String = "default",
    /** The active entitlements in full, as iOS's `activeEntitlementObjects`. */
    val activeEntitlementObjects: List<Entitlement> = emptyList(),
    /** The kind of device (`phone`, `tablet`, `tv`, `car`, `watch` or `vr`). */
    val interfaceType: String? = null,
) {
    /**
     * The template as the paywall reads it. The keys match iOS. A `null` value is left out, as on
     * iOS. Until the next major release the snake_case keys Android used to send are sent too.
     */
    fun toDictionary(json: Json): Map<String, Any> {
        val dictionary =
            json
                .encodeToJsonElement(serializer(), this)
                .jsonObject
                .toNullableTypedMap()
                .filterValues { it != null }
        val legacy =
            mapOf(
                "platform_wrapper" to dictionary["platformWrapper"],
                "platform_wrapper_version" to dictionary["platformWrapperVersion"],
                "capabilities_config" to dictionary["capabilitiesConfig"],
                "reviewRequestCount" to dictionary["totalReviewRequests"],
            ).filterValues { it != null }
        @Suppress("UNCHECKED_CAST")
        return (dictionary + legacy) as Map<String, Any>
    }
}

/** A list of strings sent as one comma-separated string. */
internal object CommaSeparatedListSerializer : KSerializer<List<String>> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("CommaSeparatedList", PrimitiveKind.STRING)

    override fun serialize(
        encoder: Encoder,
        value: List<String>,
    ) {
        encoder.encodeString(value.joinToString(","))
    }

    override fun deserialize(decoder: Decoder): List<String> =
        decoder.decodeString().split(",").filter { it.isNotEmpty() }
}
