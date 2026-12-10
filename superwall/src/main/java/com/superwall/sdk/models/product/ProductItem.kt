package com.superwall.sdk.models.product

import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.models.entitlements.Entitlement
import com.superwall.sdk.models.serialization.decodeEachOrDrop
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.listSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Serializable(with = StoreSerializer::class)
enum class Store {
    @SerialName("PLAY_STORE")
    PLAY_STORE,

    @SerialName("APP_STORE")
    APP_STORE,

    @SerialName("STRIPE")
    STRIPE,

    @SerialName("PADDLE")
    PADDLE,

    @SerialName("SUPERWALL")
    SUPERWALL,

    @SerialName("CUSTOM")
    CUSTOM,

    @SerialName("OTHER")
    OTHER,

    ;

    companion object {
        fun fromValue(value: String): Store =
            when (value) {
                "PLAY_STORE" -> PLAY_STORE
                "APP_STORE" -> APP_STORE
                "STRIPE" -> STRIPE
                "PADDLE" -> PADDLE
                "SUPERWALL" -> SUPERWALL
                "CUSTOM" -> CUSTOM
                else -> OTHER
            }
    }
}

// Unknown store types from the backend decode as OTHER instead of throwing,
// regardless of how the decoding Json instance is configured.
object StoreSerializer : KSerializer<Store> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("Store", PrimitiveKind.STRING)

    override fun serialize(
        encoder: Encoder,
        value: Store,
    ) = encoder.encodeString(value.name)

    override fun deserialize(decoder: Decoder): Store = Store.fromValue(decoder.decodeString())
}

sealed class Offer {
    @Serializable
    data class Automatic(
        val type: String = "AUTOMATIC",
    ) : Offer()

    /** Don't select any offer - use base plan/option only */
    @Serializable
    object NoOffer : Offer() {
        const val TYPE = "NO_OFFER"
    }

    @Serializable
    data class Specified(
        val type: String = "SPECIFIED",
        val offerIdentifier: String,
    ) : Offer()
}

@Serializable(with = PlayStoreProductSerializer::class)
data class PlayStoreProduct(
    @SerialName("store")
    val store: Store = Store.PLAY_STORE,
    @SerialName("product_identifier")
    val productIdentifier: String,
    @SerialName("base_plan_identifier")
    val basePlanIdentifier: String,
    @SerialName("offer")
    val offer: Offer,
) {
    val fullIdentifier: String
        get() =
            when {
                // Note:
                // While IAP/OTP can have offers, they cannot have offers without also having purchase option
                // So this logic is left to detect old IAP's
                basePlanIdentifier.isEmpty() -> productIdentifier
                offer is Offer.Automatic -> "$productIdentifier:$basePlanIdentifier:sw-auto"
                offer is Offer.NoOffer -> "$productIdentifier:$basePlanIdentifier:sw-none"
                offer is Offer.Specified -> "$productIdentifier:$basePlanIdentifier:${offer.offerIdentifier}"
                else -> "$productIdentifier:$basePlanIdentifier"
            }
}

@Serializable
data class AppStoreProduct(
    @SerialName("store")
    val store: Store = Store.APP_STORE,
    @SerialName("product_identifier")
    val productIdentifier: String,
) {
    val fullIdentifier: String
        get() = productIdentifier
}

@Serializable
data class StripeProduct(
    @SerialName("store")
    val store: Store = Store.STRIPE,
    @SerialName("environment")
    val environment: String,
    @SerialName("product_identifier")
    val productIdentifier: String,
    @SerialName("trial_days")
    val trialDays: Int? = null,
) {
    val fullIdentifier: String
        get() = productIdentifier
}

@Serializable
data class PaddleProduct(
    @SerialName("store")
    val store: Store = Store.PADDLE,
    @SerialName("environment")
    val environment: String,
    @SerialName("product_identifier")
    val productIdentifier: String,
    @SerialName("trial_days")
    val trialDays: Int? = null,
) {
    val fullIdentifier: String
        get() = productIdentifier
}

@Serializable
data class CustomStoreProduct(
    @SerialName("store")
    val store: Store = Store.CUSTOM,
    @SerialName("product_identifier")
    val productIdentifier: String,
) {
    val fullIdentifier: String
        get() = productIdentifier
}

@Serializable
data class UnknownStoreProduct(
    @SerialName("product_identifier")
    val productIdentifier: String,
    @SerialName("store")
    val store: Store = Store.OTHER,
)

object PlayStoreProductSerializer : KSerializer<PlayStoreProduct> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("PlayStoreProduct")

    override fun serialize(
        encoder: Encoder,
        value: PlayStoreProduct,
    ) {
        val jsonEncoder =
            encoder as? JsonEncoder
                ?: throw SerializationException("This class can be saved only by Json")
        val jsonObj =
            buildJsonObject {
                put("store", JsonPrimitive(value.store.name))
                put("product_identifier", JsonPrimitive(value.productIdentifier))
                put("base_plan_identifier", JsonPrimitive(value.basePlanIdentifier))
                val offer =
                    when (val offer = value.offer) {
                        is Offer.Automatic -> JsonObject(mapOf("type" to JsonPrimitive(offer.type)))
                        is Offer.NoOffer -> JsonObject(mapOf("type" to JsonPrimitive(Offer.NoOffer.TYPE)))
                        is Offer.Specified ->
                            JsonObject(
                                mapOf(
                                    "type" to JsonPrimitive(offer.type),
                                    "offer_identifier" to JsonPrimitive(offer.offerIdentifier),
                                ),
                            )
                    }
                put("offer", offer)
            }
        jsonEncoder.encodeJsonElement(jsonObj)
    }

    override fun deserialize(decoder: Decoder): PlayStoreProduct {
        val jsonDecoder =
            decoder as? JsonDecoder
                ?: throw SerializationException("This class can be loaded only by Json")
        val jsonObject = jsonDecoder.decodeJsonElement() as JsonObject

        val store =
            try {
                Store.fromValue(
                    jsonObject["store"].stringOrNull()
                        ?: throw SerializationException("Store is missing"),
                )
            } catch (throwable: Throwable) {
                // / Default to play store
                Store.PLAY_STORE
            }
        val productIdentifier =
            jsonObject["product_identifier"].stringOrNull()
                ?: (jsonObject["product"] as? JsonObject)?.get("product_identifier").stringOrNull()
                ?: throw SerializationException("product_identifier is missing")
        val basePlanIdentifier =
            jsonObject["base_plan_identifier"].stringOrNull() ?: ""
        val offerJsonObject =
            jsonObject["offer"] as? JsonObject
        val type = offerJsonObject?.get("type").stringOrNull()

        val offer =
            when (type) {
                "AUTOMATIC" -> Offer.Automatic()
                "NO_OFFER" -> Offer.NoOffer
                "SPECIFIED" -> {
                    val offerIdentifier =
                        offerJsonObject?.get("offer_identifier").stringOrNull()
                            ?: throw SerializationException("offer_identifier is missing")
                    Offer.Specified(offerIdentifier = offerIdentifier)
                }

                else -> {
                    Logger.debug(
                        LogLevel.debug,
                        LogScope.configManager,
                        "Unknown offer type for $productIdentifier, fallback to none",
                    )
                    Offer.NoOffer
                }
            }

        return PlayStoreProduct(store, productIdentifier, basePlanIdentifier, offer)
    }
}

object StoreProductSerializer : KSerializer<ProductItem.StoreProductType> {
    /** Written as the store of a saved product from a store this SDK doesn't know. */
    private const val UNSUPPORTED_STORE = "UNSUPPORTED"

    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("StoreProduct")

    override fun serialize(
        encoder: Encoder,
        value: ProductItem.StoreProductType,
    ) {
        val jsonEncoder =
            encoder as? JsonEncoder
                ?: throw SerializationException("This class can be saved only by Json")
        val jsonElement =
            when (value) {
                is ProductItem.StoreProductType.PlayStore ->
                    jsonEncoder.json.encodeToJsonElement(PlayStoreProductSerializer, value.product)

                is ProductItem.StoreProductType.AppStore ->
                    jsonEncoder.json.encodeToJsonElement(
                        AppStoreProduct.serializer(),
                        value.product,
                    )

                is ProductItem.StoreProductType.Stripe ->
                    jsonEncoder.json.encodeToJsonElement(StripeProduct.serializer(), value.product)

                is ProductItem.StoreProductType.Paddle ->
                    jsonEncoder.json.encodeToJsonElement(PaddleProduct.serializer(), value.product)

                is ProductItem.StoreProductType.Custom ->
                    jsonEncoder.json.encodeToJsonElement(CustomStoreProduct.serializer(), value.product)

                is ProductItem.StoreProductType.Other -> {
                    val encoded =
                        jsonEncoder.json.encodeToJsonElement(
                            UnknownStoreProduct.serializer(),
                            value.product,
                        )
                    if (value.product.store == Store.OTHER) {
                        // The store's own name isn't kept, and the literal OTHER would be read
                        // back as a custom store product. Any other unknown name reads back as this.
                        JsonObject(encoded.jsonObject + ("store" to JsonPrimitive(UNSUPPORTED_STORE)))
                    } else {
                        encoded
                    }
                }
            }
        jsonEncoder.encodeJsonElement(jsonElement)
    }

    override fun deserialize(decoder: Decoder): ProductItem.StoreProductType {
        val jsonDecoder =
            decoder as? JsonDecoder
                ?: throw SerializationException("This class can be loaded only by Json")
        val jsonObject = jsonDecoder.decodeJsonElement().jsonObject
        val storeValue =
            jsonObject["store"].stringOrNull()
                ?: (jsonObject["product"] as? JsonObject)?.get("store").stringOrNull()
                ?: throw SerializationException("Store is missing")
        val store = Store.fromValue(storeValue)
        val json = jsonDecoder.json
        if (store == Store.OTHER && storeValue != Store.OTHER.name) {
            // A store this SDK doesn't know (not the literal OTHER, which the backend sends for
            // custom store products) can't be bought, so it never becomes a Custom product.
            val product = json.decodeFromJsonElement(UnknownStoreProduct.serializer(), jsonObject)
            return ProductItem.StoreProductType.Other(product)
        }
        return when (store) {
            Store.PLAY_STORE -> {
                val product = json.decodeFromJsonElement(PlayStoreProductSerializer, jsonObject)
                ProductItem.StoreProductType.PlayStore(product)
            }

            Store.APP_STORE -> {
                val product = json.decodeFromJsonElement(AppStoreProduct.serializer(), jsonObject)
                ProductItem.StoreProductType.AppStore(product)
            }

            Store.STRIPE -> {
                val product = json.decodeFromJsonElement(StripeProduct.serializer(), jsonObject)
                ProductItem.StoreProductType.Stripe(product)
            }

            Store.PADDLE -> {
                val product = json.decodeFromJsonElement(PaddleProduct.serializer(), jsonObject)
                ProductItem.StoreProductType.Paddle(product)
            }

            Store.CUSTOM -> {
                val product = json.decodeFromJsonElement(CustomStoreProduct.serializer(), jsonObject)
                ProductItem.StoreProductType.Custom(product)
            }

            Store.SUPERWALL -> {
                val product =
                    json.decodeFromJsonElement(UnknownStoreProduct.serializer(), jsonObject)
                ProductItem.StoreProductType.Other(product)
            }

            Store.OTHER -> {
                // API contract: custom store products are sent with store == OTHER so SDKs
                // that predate CUSTOM ignore them. Try the custom product shape first and
                // fall back to Other if the fields don't match.
                try {
                    val product =
                        json.decodeFromJsonElement(CustomStoreProduct.serializer(), jsonObject)
                    ProductItem.StoreProductType.Custom(product)
                } catch (e: SerializationException) {
                    val product =
                        json.decodeFromJsonElement(UnknownStoreProduct.serializer(), jsonObject)
                    ProductItem.StoreProductType.Other(product)
                }
            }
        }
    }
}

sealed interface TemplatingProduct

@Serializable(with = ProductItemSerializer::class)
data class ProductItem(
    @SerialName("sw_composite_product_id")
    val compositeId: String,
    // Note: This is used only by paywall as a reference to the object. Otherwise, it is empty.
    @SerialName("reference_name")
    val name: String,
    @SerialName("store_product")
    val type: StoreProductType,
    @SerialName("entitlements")
    val entitlements: Set<Entitlement>,
) : TemplatingProduct {
    @Serializable
    sealed class StoreProductType {
        @Serializable
        data class PlayStore(
            val product: PlayStoreProduct,
        ) : StoreProductType()

        @Serializable
        data class AppStore(
            val product: AppStoreProduct,
        ) : StoreProductType()

        @Serializable
        data class Stripe(
            val product: StripeProduct,
        ) : StoreProductType()

        @Serializable
        data class Paddle(
            val product: PaddleProduct,
        ) : StoreProductType()

        @Serializable
        data class Custom(
            val product: CustomStoreProduct,
        ) : StoreProductType()

        @Serializable
        data class Other(
            val product: UnknownStoreProduct,
        ) : StoreProductType()
    }

    val fullProductId: String
        get() =
            when (type) {
                is StoreProductType.PlayStore -> type.product.fullIdentifier
                is StoreProductType.AppStore -> type.product.fullIdentifier
                is StoreProductType.Stripe -> type.product.fullIdentifier
                is StoreProductType.Paddle -> type.product.fullIdentifier
                is StoreProductType.Custom -> type.product.fullIdentifier
                is StoreProductType.Other -> type.product.productIdentifier
            }

    companion object {
        fun fromCrossplatformProduct(product: CrossplatformProduct) =
            ProductItem(
                name = product.name,
                entitlements = product.entitlements.toSet(),
                type = product.storeProduct.toStoreProductType(),
                compositeId = product.compositeId,
            )
    }
}

@Serializer(forClass = ProductItem::class)
object ProductItemSerializer : KSerializer<ProductItem> {
    override fun serialize(
        encoder: Encoder,
        value: ProductItem,
    ) {
        // Create a JSON object with custom field names for serialization
        val jsonOutput =
            encoder as? JsonEncoder
                ?: throw SerializationException("This class can be saved only by Json")
        val jsonObject =
            buildJsonObject {
                put("product", JsonPrimitive(value.name))
                // Use compositeId (the authoritative ID from server) instead of computed fullProductId
                // to ensure the webview sends back the correct ID for cache lookup during purchase
                put("productId", JsonPrimitive(value.compositeId))
                val storeProductElement =
                    jsonOutput.json.encodeToJsonElement(StoreProductSerializer, value.type)
                put("store_product", storeProductElement)
            }
        // Encode the JSON object
        jsonOutput.encodeJsonElement(jsonObject)
    }

    override fun deserialize(decoder: Decoder): ProductItem {
        // Decode the JSON object
        val jsonInput =
            decoder as? JsonDecoder
                ?: throw SerializationException("This class can be loaded only by Json")
        val jsonObject = jsonInput.decodeJsonElement().jsonObject

        // API responses use reference_name; serialized cache entries use product.
        val name =
            jsonObject["reference_name"].stringOrNull()
                ?: jsonObject["product"].stringOrNull()
                ?: ""
        val storeProductJsonObject =
            jsonObject["store_product"] as? JsonObject
                ?: throw SerializationException("Missing store_product")
        val entitlements = jsonInput.json.decodeEntitlements(jsonObject["entitlements"]).toSet()

        val storeProductType =
            jsonInput.json.decodeFromJsonElement(StoreProductSerializer, storeProductJsonObject)

        val compositeIdFromJson = jsonObject["sw_composite_product_id"].stringOrNull()
        val compositeId =
            compositeIdFromJson
                ?: when (storeProductType) {
                    is ProductItem.StoreProductType.PlayStore -> storeProductType.product.fullIdentifier
                    is ProductItem.StoreProductType.AppStore -> storeProductType.product.fullIdentifier
                    is ProductItem.StoreProductType.Stripe -> storeProductType.product.fullIdentifier
                    is ProductItem.StoreProductType.Paddle -> storeProductType.product.fullIdentifier
                    is ProductItem.StoreProductType.Custom -> storeProductType.product.fullIdentifier
                    is ProductItem.StoreProductType.Other -> storeProductType.product.productIdentifier
                }

        return ProductItem(
            name = name,
            type = storeProductType,
            entitlements = entitlements,
            compositeId = compositeId,
        )
    }
}

/**
 * The string content of a JSON primitive, or `null` for a missing value, JSON `null` or a
 * non-primitive (`jsonPrimitive.content` turns JSON `null` into the string "null").
 */
internal fun JsonElement?.stringOrNull(): String? = (this as? JsonPrimitive)?.contentOrNull

/**
 * Decodes a product's entitlements with the decoding [Json] (so unknown keys are ignored). A
 * missing or `null` list is empty. An entitlement that can't be decoded, such as one with a type
 * this SDK doesn't know, fails the product, which the product list then drops, as iOS does: a
 * product shouldn't be offered with only some of the entitlements it grants.
 */
internal fun Json.decodeEntitlements(element: JsonElement?): List<Entitlement> =
    when (element) {
        null, is JsonNull -> emptyList()
        is JsonArray -> element.map { decodeFromJsonElement(Entitlement.serializer(), it) }
        else -> throw SerializationException("Expected a list of entitlements, got $element")
    }

/**
 * Decodes a list of products, dropping the ones that can't be decoded.
 */
object ProductItemsDeserializer : KSerializer<List<ProductItem>> {
    override val descriptor: SerialDescriptor =
        listSerialDescriptor(ProductItem.serializer().descriptor)

    override fun serialize(
        encoder: Encoder,
        value: List<ProductItem>,
    ) {
        encoder.encodeSerializableValue(ListSerializer(ProductItem.serializer()), value)
    }

    override fun deserialize(decoder: Decoder): List<ProductItem> {
        // Ensure we're working with JsonDecoder and thus can navigate the JSON structure
        require(decoder is JsonDecoder) // This line ensures we have a JsonDecoder

        return when (val element = decoder.decodeJsonElement()) {
            is JsonNull -> emptyList()
            is JsonArray -> decoder.json.decodeEachOrDrop(ProductItem.serializer(), element)
            else -> throw SerializationException("Expected a list of products, got $element")
        }
    }
}
