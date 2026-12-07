package com.superwall.sdk.models.config

import com.superwall.sdk.models.SerializableEntity
import com.superwall.sdk.models.paywall.Paywall
import com.superwall.sdk.models.postback.LenientPostbackRequestSerializer
import com.superwall.sdk.models.postback.PostbackRequest
import com.superwall.sdk.models.product.CrossplatformProduct
import com.superwall.sdk.models.product.CrossplatformProductsSerializer
import com.superwall.sdk.models.product.ProductItem
import com.superwall.sdk.models.product.ProductItemsDeserializer
import com.superwall.sdk.models.serialization.LenientLongSerializer
import com.superwall.sdk.models.triggers.Trigger
import com.superwall.sdk.models.triggers.TriggersSerializer
import com.superwall.sdk.store.testmode.models.TestStoreUser
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class Config(
    @SerialName("triggerOptions")
    @Serializable(with = TriggersSerializer::class)
    var triggers: Set<Trigger>,
    @SerialName("paywallResponses") var paywalls: List<Paywall>,
    var logLevel: Int,
    @SerialName("postback")
    @Serializable(with = LenientPostbackRequestSerializer::class)
    var postback: PostbackRequest = PostbackRequest(products = emptyList()),
    @SerialName("appSessionTimeoutMs")
    @Serializable(with = LenientLongSerializer::class)
    var appSessionTimeout: Long,
    @SerialName("toggles") var rawFeatureFlags: List<RawFeatureFlag>,
    // Legacy: products_v3 replaces it.
    @SerialName("products")
    @Serializable(with = ProductItemsDeserializer::class)
    val products: List<ProductItem> = emptyList(),
    @SerialName("products_v3")
    @Serializable(with = CrossplatformProductsSerializer::class)
    val productsV3: List<CrossplatformProduct>? = null,
    @SerialName("disablePreload") var preloadingDisabled: PreloadingDisabled,
    @SerialName("localization") var localizationConfig: LocalizationConfig,
    var requestId: String? = null,
    @Transient var locales: Set<String> = emptySet(),
    @SerialName("web2app_config")
    @Serializable(with = LenientWebToAppConfigSerializer::class)
    var webToAppConfig: WebToAppConfig? = null,
    @SerialName("build_id") val buildId: String,
    @SerialName("bundle_id_config") val bundleIdConfig: String? = null,
    @SerialName("test_mode_user_ids") val testModeUserIds: List<TestStoreUser>? = null,
    @SerialName("prioritized_campaign_id") val prioritizedCampaignId: String? = null,
    @SerialName("attribution_options") val attributionOptions: AttributionOptions? = null,
) : SerializableEntity {
    init {
        locales = localizationConfig.locales.map { it.locale }.toSet()
    }

    /** Whether the backend has turned on Superwall's install attribution (MMP) for this app. */
    val isMmpEnabled: Boolean
        get() = attributionOptions?.mmp?.enabled == true

    val allComputedProperties: List<ComputedPropertyRequest>
        get() =
            triggers.flatMap { trigger ->
                trigger.rules.flatMap { rule ->
                    rule.computedPropertyRequests
                }
            }

    val featureFlags: FeatureFlags
        get() =
            FeatureFlags(
                enableMultiplePaywallUrls =
                    rawFeatureFlags.find { it.key == "enable_multiple_paywall_urls" }?.enabled
                        ?: false,
                enableConfigRefresh =
                    rawFeatureFlags.find { it.key == "enable_config_refresh_v2" }?.enabled
                        ?: false,
                enableSessionEvents =
                    rawFeatureFlags.find { it.key == "enable_session_events" }?.enabled
                        ?: false,
                enablePostback =
                    rawFeatureFlags.find { it.key == "enable_postback" }?.enabled
                        ?: false,
                enableUserIdSeed =
                    rawFeatureFlags.find { it.key == "enable_userid_seed" }?.enabled
                        ?: false,
                disableVerboseEvents =
                    rawFeatureFlags.find { it.key == "disable_verbose_events" }?.enabled
                        ?: false,
                enableCELLogging =
                    rawFeatureFlags.find { it.key == "enable_cel_logging" }?.enabled
                        ?: false,
                web2App =
                    rawFeatureFlags.find { it.key == "web_2_app" }?.enabled
                        ?: false,
                userNotifications =
                    rawFeatureFlags.find { it.key == "user_notifications" }?.enabled
                        ?: false,
            )

    companion object {
        fun stub(): Config =
            Config(
                triggers = setOf(Trigger.stub()),
                paywalls = listOf(Paywall.stub()),
                logLevel = 0,
                postback = PostbackRequest.stub(),
                appSessionTimeout = 3600000,
                rawFeatureFlags = emptyList(),
                preloadingDisabled = PreloadingDisabled.stub(),
                localizationConfig = LocalizationConfig(locales = emptyList()),
                buildId = "stub-build-id",
                products = emptyList(),
                productsV3 = null,
            )
    }
}
