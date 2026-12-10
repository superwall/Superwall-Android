package com.superwall.sdk.models.serialization

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.math.roundToLong

/*
 * Serializers that keep server payloads forward compatible, as the iOS SDK's decoding is: a value
 * the SDK doesn't know, or one malformed element, must never fail the whole config or paywall.
 */

/**
 * Decodes [element] with [serializer], or returns `null` when it can't be decoded.
 */
internal fun <T> Json.decodeOrNull(
    serializer: KSerializer<T>,
    element: JsonElement,
): T? =
    try {
        decodeFromJsonElement(serializer, element)
    } catch (e: IllegalArgumentException) {
        // SerializationException, and the `jsonObject`/`jsonPrimitive` casts, are
        // IllegalArgumentExceptions.
        null
    } catch (e: IllegalStateException) {
        null
    }

/**
 * Decodes the elements of [array] one by one, dropping the ones that can't be decoded.
 */
internal fun <T> Json.decodeEachOrDrop(
    serializer: KSerializer<T>,
    array: JsonArray,
): List<T> = array.mapNotNull { decodeOrNull(serializer, it) }

/**
 * Decodes a JSON array element by element and drops the elements that fail to decode, like
 * iOS's `[Throwable<T>]`. A `null` array decodes as an empty list. Encodes as a plain list.
 */
internal open class LenientListSerializer<T>(
    private val elementSerializer: KSerializer<T>,
    private val keep: (T) -> Boolean = { true },
) : KSerializer<List<T>> {
    private val delegate = ListSerializer(elementSerializer)

    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(
        encoder: Encoder,
        value: List<T>,
    ) = delegate.serialize(encoder, value)

    override fun deserialize(decoder: Decoder): List<T> {
        val jsonDecoder = decoder as? JsonDecoder ?: return delegate.deserialize(decoder).filter(keep)
        return when (val element = jsonDecoder.decodeJsonElement()) {
            is JsonNull -> emptyList()
            is JsonArray -> jsonDecoder.json.decodeEachOrDrop(elementSerializer, element).filter(keep)
            else -> throw SerializationException("Expected a JSON array, got $element")
        }
    }
}

/**
 * Decodes a string enum, mapping any value it doesn't know to [fallback] instead of failing.
 */
internal open class FallbackEnumSerializer<T : Enum<T>>(
    serialName: String,
    private val values: Array<T>,
    private val fallback: T,
    private val rawValue: (T) -> String = { it.name },
) : KSerializer<T> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor(serialName, PrimitiveKind.STRING)

    override fun serialize(
        encoder: Encoder,
        value: T,
    ) = encoder.encodeString(rawValue(value))

    override fun deserialize(decoder: Decoder): T {
        val raw = decoder.decodeString()
        return values.firstOrNull { rawValue(it) == raw } ?: fallback
    }
}

private fun Decoder.decodeLenientNumber(allowFraction: Boolean): Long {
    val jsonDecoder = this as? JsonDecoder ?: return decodeLong()
    val primitive =
        jsonDecoder.decodeJsonElement() as? JsonPrimitive
            ?: throw SerializationException("Expected a number")
    primitive.longOrNull?.let { return it }
    val double =
        primitive.doubleOrNull?.takeIf { it.isFinite() }
            ?: throw SerializationException("Expected a number, got $primitive")
    if (!allowFraction && double != Math.floor(double)) {
        throw SerializationException("Expected a whole number, got $primitive")
    }
    return double.roundToLong()
}

/**
 * Decodes a number of milliseconds that the backend types as a float (Zod `number`), so
 * `15000.0` or `15000.5` are accepted, as iOS (which reads them as a `Double`) accepts them.
 * A fraction is rounded.
 */
internal object LenientLongSerializer : KSerializer<Long> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("com.superwall.sdk.LenientLong", PrimitiveKind.LONG)

    override fun serialize(
        encoder: Encoder,
        value: Long,
    ) = encoder.encodeLong(value)

    override fun deserialize(decoder: Decoder): Long = decoder.decodeLenientNumber(allowFraction = true)
}

/**
 * Decodes a whole number written as a float (`60.0`), as iOS's `Int` decoding accepts. A number
 * with a fraction is rejected, as on iOS.
 */
internal object IntegralLongSerializer : KSerializer<Long> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("com.superwall.sdk.IntegralLong", PrimitiveKind.LONG)

    override fun serialize(
        encoder: Encoder,
        value: Long,
    ) = encoder.encodeLong(value)

    override fun deserialize(decoder: Decoder): Long = decoder.decodeLenientNumber(allowFraction = false)
}

private fun Long.toIntOrThrow(): Int {
    if (this < Int.MIN_VALUE || this > Int.MAX_VALUE) {
        throw SerializationException("$this doesn't fit in an Int")
    }
    return toInt()
}

/** [IntegralLongSerializer] for `Int` fields. */
internal object IntegralIntSerializer : KSerializer<Int> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("com.superwall.sdk.IntegralInt", PrimitiveKind.INT)

    override fun serialize(
        encoder: Encoder,
        value: Int,
    ) = encoder.encodeInt(value)

    override fun deserialize(decoder: Decoder): Int = decoder.decodeLenientNumber(allowFraction = false).toIntOrThrow()
}

/**
 * Decodes an `Int` that iOS reads as a `Double`, rounding a fraction (`33.5`), so a value iOS
 * accepts doesn't fail the payload.
 */
internal object LenientIntSerializer : KSerializer<Int> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("com.superwall.sdk.LenientInt", PrimitiveKind.INT)

    override fun serialize(
        encoder: Encoder,
        value: Int,
    ) = encoder.encodeInt(value)

    override fun deserialize(decoder: Decoder): Int = decoder.decodeLenientNumber(allowFraction = true).toIntOrThrow()
}
