package com.superwall.sdk.models.config

import com.superwall.sdk.config.ConfigLogic
import com.superwall.sdk.models.paywall.IntroOfferEligibility
import com.superwall.sdk.models.paywall.LocalNotificationType
import com.superwall.sdk.models.paywall.Paywall
import com.superwall.sdk.models.paywall.PaywallPresentationStyle
import com.superwall.sdk.models.product.ProductItem
import com.superwall.sdk.models.triggers.Experiment
import com.superwall.sdk.models.triggers.TriggerRuleOccurrence
import com.superwall.sdk.network.JsonFactory
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Decodes the backend's `/static_config` shape (`parity/static_config.json`, the base case of the
 * iOS/Android parity corpus) with the SDK's production [JsonFactory.JSON], changed one field at a
 * time. Each case is one the iOS SDK accepts; on Android it used to fail the whole config.
 */
class ConfigDecodingCompatibilityTest {
    private val json = JsonFactory.JSON

    private val base: JsonObject =
        json
            .parseToJsonElement(
                requireNotNull(javaClass.getResource("/parity/static_config.json")).readText(),
            ).jsonObject

    /** A copy of [base] with the value at [path] (keys and list indices) replaced by [change]. */
    private fun mutate(
        vararg path: Any,
        change: (JsonElement?) -> JsonElement?,
    ): String = edit(base, path.toList(), change).toString()

    private fun edit(
        element: JsonElement,
        path: List<Any>,
        change: (JsonElement?) -> JsonElement?,
    ): JsonElement {
        val key = path.first()
        val rest = path.drop(1)
        return when (element) {
            is JsonObject -> {
                val map = element.toMutableMap()
                val updated = if (rest.isEmpty()) change(map[key]) else edit(map[key]!!, rest, change)
                if (updated == null) map.remove(key) else map[key as String] = updated
                JsonObject(map)
            }

            is JsonArray -> {
                val list = element.toMutableList()
                val index = key as Int
                if (rest.isEmpty()) {
                    val updated = change(list.getOrNull(index))
                    if (index == list.size) {
                        list.add(updated!!)
                    } else if (updated == null) {
                        list.removeAt(index)
                    } else {
                        list[index] = updated
                    }
                } else {
                    list[index] = edit(list[index], rest, change)
                }
                JsonArray(list)
            }

            else -> {
                error("Can't follow $path into $element")
            }
        }
    }

    private fun obj(vararg pairs: Pair<String, Any?>): JsonObject =
        JsonObject(
            pairs.associate { (k, v) ->
                k to
                    when (v) {
                        null -> JsonNull
                        is JsonElement -> v
                        is String -> JsonPrimitive(v)
                        is Number -> JsonPrimitive(v)
                        is Boolean -> JsonPrimitive(v)
                        else -> error("unsupported $v")
                    }
            },
        )

    private fun decode(raw: String): Config = json.decodeFromString(Config.serializer(), raw)

    private fun paywall(raw: String): Paywall = decode(raw).paywalls.single()

    private val pw = arrayOf<Any>("paywall_responses", 0)

    @Test
    fun `the base config decodes`() {
        val config = decode(base.toString())
        assertEquals(1, config.triggers.size)
        assertEquals(
            3,
            config.paywalls
                .single()
                .productItems.size,
        )
    }

    // config-1
    @Test
    fun `an unknown key on a product's entitlement is ignored`() {
        val raw =
            mutate(*pw, "products_v2", 0, "entitlements", 0) {
                JsonObject(it!!.jsonObject + ("name" to JsonPrimitive("Pro")))
            }
        assertEquals(3, paywall(raw).productItems.size)

        val legacy =
            mutate("products", 0, "entitlements", 0) {
                JsonObject(it!!.jsonObject + ("name" to JsonPrimitive("Pro")))
            }
        assertEquals(1, decode(legacy).products.size)
    }

    // config-2, audience-10
    @Test
    fun `unknown enum values fall back as on iOS`() {
        assertEquals(
            PaywallPresentationStyle.Fullscreen,
            paywall(mutate(*pw, "presentation_style_v3") { obj("type" to "SHEET") }).presentation.style,
        )
        val variant = mutate("trigger_options", 0, "rules", 0, "variants", 0, "variant_type") { JsonPrimitive("CONTROL") }
        assertEquals(
            Experiment.Variant.VariantType.TREATMENT,
            decode(variant)
                .triggers
                .single()
                .rules
                .single()
                .variants
                .first()
                .type,
        )
        val interval = mutate("trigger_options", 0, "rules", 0, "occurrence", "interval") { obj("type" to "HOURS") }
        assertEquals(
            TriggerRuleOccurrence.Interval.Infinity,
            decode(interval)
                .triggers
                .single()
                .rules
                .single()
                .occurrence!!
                .interval,
        )
        assertEquals(
            Paywall.ToggleMode.DISABLED,
            paywall(mutate(*pw, "reroute_back_button") { JsonPrimitive("SOMETIMES") }).rerouteBackButton,
        )
    }

    // config-2, config-3
    @Test
    fun `an element that can't be decoded drops only that element`() {
        val computed =
            mutate("trigger_options", 0, "rules", 0, "computed_properties", 0) {
                obj("type" to "WEEKS_SINCE", "event_name" to "x")
            }
        assertTrue(
            decode(computed)
                .triggers
                .single()
                .rules
                .single()
                .computedPropertyRequests
                .isEmpty(),
        )

        val nullComputed = mutate("trigger_options", 0, "rules", 0, "computed_properties") { JsonNull }
        assertTrue(
            decode(nullComputed)
                .triggers
                .single()
                .rules
                .single()
                .computedPropertyRequests
                .isEmpty(),
        )

        val survey = mutate(*pw, "surveys", 0, "presentation_condition") { JsonPrimitive("ON_SOMETHING") }
        assertTrue(paywall(survey).surveys.isEmpty())

        val badProduct = mutate(*pw, "products_v2", 3) { JsonPrimitive(7) }
        assertEquals(3, paywall(badProduct).productItems.size)

        val nullProduct = mutate(*pw, "products_v2", 3) { JsonNull }
        assertEquals(3, paywall(nullProduct).productItems.size)

        val noStoreProduct = mutate(*pw, "products_v2", 0, "store_product") { null }
        assertEquals(listOf("annual:base:sw-auto", "live:price_1:no-trial"), paywall(noStoreProduct).productIds)

        val badV3 = mutate("products_v3", 2) { JsonPrimitive("x") }
        assertEquals(2, decode(badV3).productsV3!!.size)

        // A product granting an entitlement of a type the SDK doesn't know is dropped, as on iOS.
        val entitlementType = mutate(*pw, "products_v2", 0, "entitlements", 0, "type") { JsonPrimitive("OTHER") }
        assertEquals(listOf("annual:base:sw-auto", "live:price_1:no-trial"), paywall(entitlementType).productIds)

        val badTrigger = mutate("trigger_options", 1) { obj("event_name" to "v1_trigger", "trigger_version" to "V1") }
        assertEquals(listOf("paywall_open"), decode(badTrigger).triggers.map { it.eventName })
    }

    // config-4
    @Test
    fun `the backend's introductory offer eligibility is read`() {
        assertEquals(IntroOfferEligibility.ELIGIBLE, paywall(base.toString()).introOfferEligibility)
        assertEquals(
            IntroOfferEligibility.INELIGIBLE,
            paywall(mutate(*pw, "introductory_offer_eligibility") { JsonPrimitive("ALWAYS_INELIGIBLE") }).introOfferEligibility,
        )
        assertEquals(
            IntroOfferEligibility.AUTOMATIC,
            paywall(mutate(*pw, "introductory_offer_eligibility") { JsonPrimitive("NEW_VALUE") }).introOfferEligibility,
        )
    }

    @Test
    fun `a cached paywall round trips its intro offer eligibility`() {
        val roundTrip = json.encodeToString(Config.serializer(), decode(base.toString()))
        assertEquals(IntroOfferEligibility.ELIGIBLE, paywall(roundTrip).introOfferEligibility)
    }

    @Test
    fun `nulls for fields with defaults take the default, as on iOS`() {
        assertEquals(
            IntroOfferEligibility.AUTOMATIC,
            paywall(mutate(*pw, "introductory_offer_eligibility") { JsonNull }).introOfferEligibility,
        )
        assertEquals(FeatureGatingBehavior.NonGated, paywall(mutate(*pw, "feature_gating") { JsonNull }).featureGating)
        val nullType = mutate(*pw, "products_v2", 0, "entitlements", 0, "type") { JsonNull }
        assertEquals(3, paywall(nullType).productItems.size)
        assertEquals(false, decode(mutate("attribution_options", "mmp", "enabled") { JsonNull }).isMmpEnabled)
        decode(mutate(*pw, "presentation_condition") { JsonNull })
    }

    @Test
    fun `web2app settings that can't be decoded are ignored`() {
        assertNull(decode(mutate("web2app_config") { JsonArray(emptyList()) }).webToAppConfig)
        assertEquals(
            86_400_000L,
            decode(mutate("web2app_config", "entitlements_max_age_ms") { JsonPrimitive(86_400_000.0) })
                .webToAppConfig!!
                .entitlementsMaxAgeMs,
        )
    }

    // config-10
    @Test
    fun `only OTHER and CUSTOM stores become custom store products`() {
        val unknownStore = mutate(*pw, "products_v2", 0, "store_product", "store") { JsonPrimitive("AMAZON") }
        assertTrue(paywall(unknownStore).productItems.first().type is ProductItem.StoreProductType.Other)

        val other = mutate(*pw, "products_v2", 0, "store_product", "store") { JsonPrimitive("OTHER") }
        assertTrue(paywall(other).productItems.first().type is ProductItem.StoreProductType.Custom)
    }

    // config-13
    @Test
    fun `fields Android doesn't use aren't required`() {
        decode(mutate("postback") { null })
        decode(mutate("products") { null })
        decode(mutate(*pw, "presentation_condition") { null })
        decode(mutate(*pw, "presentation_style_v2") { null })
    }

    // config-14
    @Test
    fun `whole numbers sent as floats are accepted`() {
        assertEquals(3_600_000L, decode(mutate("app_session_timeout_ms") { JsonPrimitive(3_600_000.0) }).appSessionTimeout)
        val percentage = mutate(*pw, "url_config", "endpoints", 0, "percentage") { JsonPrimitive(99.6) }
        assertEquals(
            100,
            paywall(percentage)
                .urlConfig!!
                .endpoints
                .single()
                .score,
        )
    }

    // config-15
    @Test
    fun `a null composite id falls back to the store product id`() {
        val raw = mutate(*pw, "products_v2", 0, "sw_composite_product_id") { JsonNull }
        assertEquals("com.app.annual", paywall(raw).productItems.first().compositeId)

        val v3 = mutate("products_v3", 0, "sw_composite_product_id") { JsonNull }
        val ids = ConfigLogic.extractEntitlementsByProductIdFromCrossplatform(decode(v3).productsV3!!).keys
        assertTrue("null" !in ids)
        assertTrue("com.app.annual" in ids)
    }

    // config-16, audience-10
    @Test
    fun `a minutes interval without minutes never expires`() {
        val raw = mutate("trigger_options", 0, "rules", 0, "occurrence", "interval") { obj("type" to "MINUTES") }
        assertEquals(
            TriggerRuleOccurrence.Interval.Infinity,
            decode(raw)
                .triggers
                .single()
                .rules
                .single()
                .occurrence!!
                .interval,
        )
    }

    // config-17
    @Test
    fun `notifications of an unknown type are dropped`() {
        val raw =
            mutate(*pw, "local_notifications", 1) {
                obj("type" to "TRIAL_ENDING", "title" to "t", "body" to "b", "delay" to 1)
            }
        assertEquals(listOf(LocalNotificationType.TrialStarted), paywall(raw).localNotifications.map { it.type })
    }

    @Test
    fun `disable_preload triggers are read as strings or event name objects`() {
        val objects =
            mutate("disable_preload") {
                obj(
                    "all" to false,
                    "triggers" to JsonArray(listOf(obj("event_name" to "app_open"), JsonPrimitive("campaign_trigger"), JsonPrimitive(3))),
                )
            }
        assertEquals(setOf("app_open", "campaign_trigger"), decode(objects).preloadingDisabled.triggers)

        val roundTrip = json.encodeToString(Config.serializer(), decode(objects))
        assertEquals(setOf("app_open", "campaign_trigger"), decode(roundTrip).preloadingDisabled.triggers)
    }

    @Test
    fun `a paywall without url_config decodes`() {
        assertNull(paywall(mutate(*pw, "url_config") { null }).urlConfig)
    }
}
