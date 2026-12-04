package com.superwall.sdk.models.config

import com.superwall.sdk.models.serialization.LenientListSerializer
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Serializer
import java.util.Calendar

/**
 * A request to compute a device property associated with an event at runtime.
 */
@Serializable
data class ComputedPropertyRequest(
    val type: ComputedPropertyRequestType,
    val eventName: String,
) {
    /**
     * The type of device property to compute.
     */
    @Serializable(with = ComputedPropertyRequestTypeSerializer::class)
    enum class ComputedPropertyRequestType(
        val rawValue: String,
    ) {
        @SerialName("MINUTES_SINCE")
        MINUTES_SINCE("MINUTES_SINCE"),

        @SerialName("HOURS_SINCE")
        HOURS_SINCE("HOURS_SINCE"),

        @SerialName("DAYS_SINCE")
        DAYS_SINCE("DAYS_SINCE"),

        @SerialName("MONTHS_SINCE")
        MONTHS_SINCE("MONTHS_SINCE"),

        @SerialName("YEARS_SINCE")
        YEARS_SINCE("YEARS_SINCE"),

        @SerialName("PLACEMENTS_IN_DAY")
        PLACEMENTS_IN_DAY("PLACEMENTS_IN_DAY"),

        @SerialName("PLACEMENTS_IN_HOUR")
        PLACEMENTS_IN_HOUR("PLACEMENTS_IN_HOUR"),

        @SerialName("PLACEMENTS_IN_WEEK")
        PLACEMENTS_IN_WEEK("PLACEMENTS_IN_WEEK"),

        @SerialName("PLACEMENTS_IN_MONTH")
        PLACEMENTS_IN_MONTH("PLACEMENTS_IN_MONTH"),

        @SerialName("PLACEMENTS_SINCE_INSTALL")
        PLACEMENTS_SINCE_INSTALL("PLACEMENTS_SINCE_INSTALL"),

        ;

        val prefix: String
            get() =
                when (this) {
                    MINUTES_SINCE -> "minutesSince_"
                    HOURS_SINCE -> "hoursSince_"
                    DAYS_SINCE -> "daysSince_"
                    MONTHS_SINCE -> "monthsSince_"
                    YEARS_SINCE -> "yearsSince_"
                    PLACEMENTS_IN_DAY -> "placementsInDay_"
                    PLACEMENTS_IN_HOUR -> "placementsInHour_"
                    PLACEMENTS_IN_WEEK -> "placementsInWeek_"
                    PLACEMENTS_IN_MONTH -> "placementsInMonth_"
                    PLACEMENTS_SINCE_INSTALL -> "placementsSinceInstall_"
                }

        @Deprecated("No longer used by the SDK, which measures elapsed time and counts placements instead.")
        val calendarComponent: Int
            get() =
                when (this) {
                    MINUTES_SINCE -> Calendar.MINUTE
                    HOURS_SINCE -> Calendar.HOUR_OF_DAY
                    DAYS_SINCE -> Calendar.DAY_OF_MONTH
                    MONTHS_SINCE -> Calendar.MONTH
                    YEARS_SINCE -> Calendar.YEAR
                    PLACEMENTS_IN_DAY -> Calendar.DAY_OF_MONTH
                    PLACEMENTS_IN_HOUR -> Calendar.HOUR_OF_DAY
                    PLACEMENTS_IN_WEEK -> Calendar.WEEK_OF_YEAR
                    PLACEMENTS_IN_MONTH -> Calendar.MONTH
                    PLACEMENTS_SINCE_INSTALL -> Calendar.YEAR
                }

        @Deprecated("No longer used by the SDK, which measures elapsed time and counts placements instead.")
        fun dateComponent(components: Map<Int, Int>): Int? =
            when (this) {
                MINUTES_SINCE -> components[Calendar.MINUTE]
                HOURS_SINCE -> components[Calendar.HOUR_OF_DAY]
                DAYS_SINCE -> components[Calendar.DAY_OF_MONTH]
                MONTHS_SINCE -> components[Calendar.MONTH]
                YEARS_SINCE -> components[Calendar.YEAR]
                PLACEMENTS_IN_DAY -> components[Calendar.DAY_OF_MONTH]
                PLACEMENTS_IN_HOUR -> components[Calendar.HOUR_OF_DAY]
                PLACEMENTS_IN_WEEK -> components[Calendar.WEEK_OF_YEAR]
                PLACEMENTS_IN_MONTH -> components[Calendar.MONTH]
                PLACEMENTS_SINCE_INSTALL -> components[Calendar.YEAR]
            }
    }

    @Serializer(forClass = ComputedPropertyRequestType::class)
    object ComputedPropertyRequestTypeSerializer : KSerializer<ComputedPropertyRequestType> {
        override fun serialize(
            encoder: kotlinx.serialization.encoding.Encoder,
            value: ComputedPropertyRequestType,
        ) {
            encoder.encodeString(value.rawValue)
        }

        override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): ComputedPropertyRequestType {
            val rawValue = decoder.decodeString()
            return ComputedPropertyRequestType.values().find { it.rawValue == rawValue }
                ?: throw IllegalArgumentException("Unsupported computed property type.")
        }
    }
}

/**
 * Decodes computed property requests, dropping the ones that can't be decoded (such as one with a
 * type this SDK doesn't know), as iOS does. A `null` list is empty.
 */
internal object ComputedPropertyRequestsSerializer : LenientListSerializer<ComputedPropertyRequest>(
    ComputedPropertyRequest.serializer(),
)
