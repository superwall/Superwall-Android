package com.superwall.sdk.models.serialization

import com.superwall.sdk.utilities.isoUtcString
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.util.Date

/**
 * Writes a date as UTC with a `Z` designator (`2023-11-14T22:13:20.123Z`), as iOS does,
 * so the backend doesn't have to guess its time zone. Reads anything [DateSerializer] reads.
 */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
internal object UtcDateSerializer : KSerializer<Date> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("UtcDate", PrimitiveKind.STRING)

    override fun serialize(
        encoder: Encoder,
        value: Date,
    ) {
        encoder.encodeString(value.isoUtcString())
    }

    override fun deserialize(decoder: Decoder): Date = DateSerializer.deserialize(decoder)
}
