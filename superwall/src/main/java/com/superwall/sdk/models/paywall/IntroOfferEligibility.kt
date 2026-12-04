package com.superwall.sdk.models.paywall

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * The paywall's intro offer eligibility override, sent by the backend as
 * `introductory_offer_eligibility`: `ALWAYS_ELIGIBLE`, `ALWAYS_INELIGIBLE` or `AUTOMATIC`.
 */
@Serializable(with = IntroOfferEligibilitySerializer::class)
enum class IntroOfferEligibility {
    @SerialName("ALWAYS_ELIGIBLE")
    ELIGIBLE,

    @SerialName("ALWAYS_INELIGIBLE")
    INELIGIBLE,

    @SerialName("AUTOMATIC")
    AUTOMATIC,
}

/**
 * Reads the backend's values. Anything else is [IntroOfferEligibility.AUTOMATIC], as on iOS.
 */
internal object IntroOfferEligibilitySerializer : KSerializer<IntroOfferEligibility> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("com.superwall.sdk.models.paywall.IntroOfferEligibility", PrimitiveKind.STRING)

    override fun serialize(
        encoder: Encoder,
        value: IntroOfferEligibility,
    ) = encoder.encodeString(
        when (value) {
            IntroOfferEligibility.ELIGIBLE -> "ALWAYS_ELIGIBLE"
            IntroOfferEligibility.INELIGIBLE -> "ALWAYS_INELIGIBLE"
            IntroOfferEligibility.AUTOMATIC -> "AUTOMATIC"
        },
    )

    override fun deserialize(decoder: Decoder): IntroOfferEligibility =
        when (decoder.decodeString()) {
            "ALWAYS_ELIGIBLE" -> IntroOfferEligibility.ELIGIBLE
            "ALWAYS_INELIGIBLE" -> IntroOfferEligibility.INELIGIBLE
            else -> IntroOfferEligibility.AUTOMATIC
        }
}
