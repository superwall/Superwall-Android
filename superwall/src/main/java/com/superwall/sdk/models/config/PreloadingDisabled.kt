package com.superwall.sdk.models.config

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

@Serializable
data class PreloadingDisabled(
    @SerialName("all")
    val all: Boolean,
    @SerialName("triggers")
    @Serializable(with = PreloadingDisabledTriggersSerializer::class)
    val triggers: Set<String> = emptySet(),
) {
    companion object {
        fun stub() =
            PreloadingDisabled(
                all = false,
                triggers = emptySet(),
            )
    }
}

/**
 * Reads the placement names whose preloading is turned off. The backend sends them either as
 * strings or as `{"event_name": "..."}` objects; anything else in the list is skipped.
 * Encodes them as strings.
 */
internal object PreloadingDisabledTriggersSerializer : KSerializer<Set<String>> {
    private val delegate = SetSerializer(String.serializer())

    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(
        encoder: Encoder,
        value: Set<String>,
    ) = delegate.serialize(encoder, value)

    override fun deserialize(decoder: Decoder): Set<String> {
        val jsonDecoder = decoder as? JsonDecoder ?: return delegate.deserialize(decoder)
        val array =
            when (val element = jsonDecoder.decodeJsonElement()) {
                is JsonArray -> element
                is JsonNull -> return emptySet()
                else -> throw kotlinx.serialization.SerializationException("Expected a list of triggers, got $element")
            }
        return array
            .mapNotNull { element ->
                when (element) {
                    is JsonPrimitive -> {
                        if (element.isString) element.content else null
                    }

                    is JsonObject -> {
                        ((element["event_name"] ?: element["eventName"]) as? JsonPrimitive)
                            ?.takeIf { it.isString }
                            ?.contentOrNull
                    }

                    else -> {
                        null
                    }
                }
            }.toSet()
    }
}
