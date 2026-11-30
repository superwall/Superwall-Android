package com.superwall.sdk.paywall.view.webview.templating.models

import com.superwall.sdk.models.serialization.AnySerializer
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * Encodes a template variable for the paywall. Like [AnySerializer], but keeps `null`s inside
 * lists and maps, as iOS does, so `[1, null, 2]` reaches the page with its indices intact and
 * `{"a": null}` keeps its key.
 */
internal object TemplateValueSerializer : KSerializer<Any> {
    override val descriptor: SerialDescriptor = AnySerializer.descriptor

    override fun serialize(
        encoder: Encoder,
        value: Any,
    ) {
        when (value) {
            is List<*> -> {
                encoder.encodeSerializableValue(ListSerializer(nullableValue), value)
            }

            is Map<*, *> -> {
                encoder.encodeSerializableValue(
                    MapSerializer(String.serializer(), nullableValue),
                    value.entries.associate { it.key.toString() to it.value },
                )
            }

            else -> {
                AnySerializer.serialize(encoder, value)
            }
        }
    }

    override fun deserialize(decoder: Decoder): Any = AnySerializer.deserialize(decoder)

    private val nullableValue: KSerializer<Any?> get() = TemplateValueSerializer.nullable
}
