package com.superwall.sdk.models.serialization

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull

/**
 * Saves user attributes as a JSON object, as iOS does.
 *
 * - A `null` inside a nested list or map is kept as JSON `null` (it used to be dropped).
 * - A top-level value that can't be represented as JSON (a `Date`, a non-finite number, an
 *   unknown type) is left out instead of being written as `null`. Reading skips a top-level
 *   `null`, so attributes saved by earlier versions with such a value load again, less that key,
 *   instead of failing to load altogether.
 */
internal object UserAttributesSerializer : KSerializer<Map<String, Any>> {
    override val descriptor: SerialDescriptor = JsonObject.serializer().descriptor

    override fun serialize(
        encoder: Encoder,
        value: Map<String, Any>,
    ) {
        val jsonEncoder =
            encoder as? JsonEncoder
                ?: throw SerializationException("User attributes can only be saved as JSON")
        val content =
            value.entries
                .mapNotNull { (key, item) -> item.toJsonElementOrNull()?.let { key to it } }
                .toMap()
        jsonEncoder.encodeJsonElement(JsonObject(content))
    }

    override fun deserialize(decoder: Decoder): Map<String, Any> {
        val jsonDecoder =
            decoder as? JsonDecoder
                ?: throw SerializationException("User attributes can only be read from JSON")
        val element = jsonDecoder.decodeJsonElement() as? JsonObject ?: return emptyMap()
        return element.entries
            .mapNotNull { (key, item) -> item.toAttributeValue()?.let { key to it } }
            .toMap()
    }

    /** The JSON for [this], or `null` when it can't be represented as JSON. */
    internal fun Any?.toJsonElementOrNull(): JsonElement? =
        when (this) {
            null -> JsonNull
            is String -> JsonPrimitive(this)
            is Boolean -> JsonPrimitive(this)
            is Double -> if (isFinite()) JsonPrimitive(this) else null
            is Float -> if (isFinite()) JsonPrimitive(this) else null
            is Number -> JsonPrimitive(this)
            is List<*> -> JsonArray(mapNotNull { it.toJsonElementOrNull() })
            is Array<*> -> JsonArray(mapNotNull { it.toJsonElementOrNull() })
            is Map<*, *> ->
                JsonObject(
                    entries
                        .mapNotNull { (key, item) -> item.toJsonElementOrNull()?.let { key.toString() to it } }
                        .toMap(),
                )
            else -> null
        }

    private fun JsonElement.toAttributeValue(): Any? =
        when (this) {
            is JsonNull -> null
            is JsonPrimitive ->
                when {
                    isString -> content
                    booleanOrNull != null -> boolean
                    intOrNull != null -> int
                    longOrNull != null -> long
                    doubleOrNull != null -> double
                    else -> content
                }
            is JsonArray -> map { it.toAttributeValue() }
            is JsonObject -> mapValues { (_, item) -> item.toAttributeValue() }
        }
}
