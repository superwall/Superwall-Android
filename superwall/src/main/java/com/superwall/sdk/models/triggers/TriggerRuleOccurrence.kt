package com.superwall.sdk.models.triggers

import com.superwall.sdk.models.serialization.FallbackEnumSerializer
import com.superwall.sdk.models.serialization.IntegralIntSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Serializable
data class RawInterval(
    @SerialName("type")
    val type: IntervalType,
    @Serializable(with = IntegralIntSerializer::class)
    val minutes: Int? = null,
) {
    @Serializable(with = IntervalTypeSerializer::class)
    enum class IntervalType {
        @SerialName("MINUTES")
        MINUTES,

        @SerialName("INFINITY")
        INFINITY,
    }

    // An interval type this SDK doesn't know never expires, as on iOS.
    internal object IntervalTypeSerializer : FallbackEnumSerializer<IntervalType>(
        serialName = "com.superwall.sdk.models.triggers.RawInterval.IntervalType",
        values = IntervalType.values(),
        fallback = IntervalType.INFINITY,
    )
}

@Serializable
data class TriggerRuleOccurrence(
    @SerialName("key")
    val key: String,
    @SerialName("max_count")
    @Serializable(with = IntegralIntSerializer::class)
    var maxCount: Int,
    @SerialName("interval")
    val rawInterval: RawInterval,
) {
    @Transient
    val interval: Interval =
        when (rawInterval.type) {
            // Without a number of minutes there's no window to count in, so the limit
            // applies for all time, as on iOS (a 0-minute window would never count anything).
            RawInterval.IntervalType.MINUTES -> {
                rawInterval.minutes?.let { Interval.Minutes(it) } ?: Interval.Infinity
            }

            RawInterval.IntervalType.INFINITY -> {
                Interval.Infinity
            }
        }

    sealed class Interval {
        object Infinity : Interval()

        data class Minutes(
            val minutes: Int,
        ) : Interval()
    }

    companion object {
        fun stub() =
            TriggerRuleOccurrence(
                key = "abc",
                maxCount = 10,
                rawInterval = RawInterval(RawInterval.IntervalType.INFINITY),
            )
    }
}
