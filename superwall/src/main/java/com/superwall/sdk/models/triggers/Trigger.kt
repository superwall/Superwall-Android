package com.superwall.sdk.models.triggers

import com.superwall.sdk.models.serialization.LenientListSerializer
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

@Serializable
data class Trigger(
    var eventName: String,
    var rules: List<TriggerRule>,
) {
    companion object {
        fun stub() =
            Trigger(
                eventName = "an_event",
                rules = emptyList(),
            )
    }
}

/**
 * Decodes the config's triggers, dropping a trigger that can't be decoded instead of failing the
 * whole config. A trigger is dropped whole, never one of its rules, since dropping a rule could
 * let a later, broader audience match. iOS does the same.
 */
internal object TriggersSerializer : KSerializer<Set<Trigger>> {
    private val list = LenientListSerializer(Trigger.serializer())
    private val set = SetSerializer(Trigger.serializer())

    override val descriptor: SerialDescriptor = set.descriptor

    override fun serialize(
        encoder: Encoder,
        value: Set<Trigger>,
    ) = set.serialize(encoder, value)

    override fun deserialize(decoder: Decoder): Set<Trigger> = list.deserialize(decoder).toSet()
}
