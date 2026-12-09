package com.superwall.sdk.store.abstractions.product

import com.superwall.sdk.contrib.threeteen.AmountFormats
import org.threeten.bp.Period
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

data class SubscriptionPeriod(
    val value: Int,
    val unit: Unit,
) {
    enum class Unit {
        day,
        week,
        month,
        year,
    }

    val daysPerUnit: Double
        get() =
            when (unit) {
                Unit.day -> 1.0
                Unit.week -> 7.0
                Unit.month -> 30.0
                Unit.year -> 365.0
            }

    fun toMillis(): Long {
        val days =
            when (unit) {
                Unit.day -> value
                Unit.week -> value * 7
                Unit.month -> value * 30 // Approximation
                Unit.year -> value * 365 // Approximation
            }
        return days * 24L * 60 * 60 * 1000
    }

    /**
     * Simplifies a number of days into weeks and a number of months into years when nothing is
     * left over, as iOS does (7 days → 1 week, 12 months → 1 year). 30 days stays 30 days: a
     * month is 365/12 days in the price maths, so treating it as a month would change the
     * computed prices.
     */
    fun normalized(): SubscriptionPeriod =
        when (unit) {
            Unit.day -> if (value % 7 == 0) copy(value = value / 7, unit = Unit.week) else this
            Unit.month -> if (value % 12 == 0) copy(value = value / 12, unit = Unit.year) else this
            else -> this
        }

    fun toPeriod(): Period =
        when (unit) {
            Unit.day -> Period.ofDays(value)
            Unit.week -> Period.ofWeeks(value)
            Unit.month -> Period.ofMonths(value)
            Unit.year -> Period.ofYears(value)
        }

    companion object {
        fun from(subscriptionPeriodString: String): SubscriptionPeriod? {
            val period =
                try {
                    Period.parse(subscriptionPeriodString)
                } catch (e: Throwable) {
                    return null
                }

            val months = period.toTotalMonths()
            val days = period.days
            return when {
                months > 0 && days == 0 -> SubscriptionPeriod(months.toInt(), Unit.month)
                months == 0L && days > 0 -> SubscriptionPeriod(days, Unit.day)
                // Mixed periods (P1M2D) don't occur on Play; approximate a month as 30 days.
                months > 0 && days > 0 -> SubscriptionPeriod((months * 30 + days).toInt(), Unit.day)
                else -> null
            }?.normalized()
        }

        /**
         * A period from a number of days where a month is approximated as 30 days and a year as
         * 360, such as a web product's `periodDays`: 30 → 1 month, 365 → 365 days, 360 → 1 year.
         */
        internal fun fromApproximateDays(days: Int): SubscriptionPeriod =
            when {
                days % 360 == 0 -> SubscriptionPeriod(days / 360, Unit.year)
                days % 30 == 0 -> SubscriptionPeriod(days / 30, Unit.month).normalized()
                else -> SubscriptionPeriod(days, Unit.day).normalized()
            }
    }

    private val roundingMode = RoundingMode.DOWN
    private val outputScale = 2

    val toMillis: Long
        get() {
            val days = (this.value * this.daysPerUnit).toLong()
            return days * 24 * 60 * 60 * 1000 // days → hours → minutes → seconds → milliseconds
        }

    /**
     * The price for one [target] unit: `price / (units of target in this period)`, worked out
     * exactly and rounded down to 2 decimal places once at the end. Zero for an empty period.
     */
    fun pricePer(
        target: Unit,
        price: BigDecimal,
    ): BigDecimal {
        if (value <= 0) return BigDecimal.ZERO.setScale(outputScale)
        val (numerator, denominator) = unit.unitsOf(target)
        return price
            .multiply(BigDecimal.valueOf(denominator))
            .divide(BigDecimal.valueOf(numerator * value), outputScale, roundingMode)
    }

    fun pricePerDay(price: BigDecimal): BigDecimal = pricePer(Unit.day, price)

    fun pricePerWeek(price: BigDecimal): BigDecimal = pricePer(Unit.week, price)

    fun pricePerMonth(price: BigDecimal): BigDecimal = pricePer(Unit.month, price)

    fun pricePerYear(price: BigDecimal): BigDecimal = pricePer(Unit.year, price)

    // Template values shared by every product type, so Play, custom and test products agree.

    /** `period`: "day", "week", "month", "2 months", "quarter", "6 months" or "year". */
    val periodName: String
        get() =
            when (unit) {
                Unit.day -> if (value == 7) "week" else "day"
                Unit.week -> "week"
                Unit.month ->
                    when (value) {
                        2 -> "2 months"
                        3 -> "quarter"
                        6 -> "6 months"
                        else -> "month"
                    }
                Unit.year -> "year"
            }

    /** `periodly`: "daily", "weekly", "monthly", "every 2 months", "quarterly", "every 6 months" or "yearly". */
    val periodlyName: String
        get() =
            when {
                unit == Unit.month && (value == 2 || value == 6) -> "every $periodName"
                periodName == "day" -> "daily"
                else -> "${periodName}ly"
            }

    val periodDays: Int
        get() =
            when (unit) {
                Unit.day -> value
                Unit.week -> 7 * value
                Unit.month -> 30 * value
                Unit.year -> 365 * value
            }

    val periodWeeks: Int
        get() =
            when (unit) {
                Unit.day -> value / 7
                Unit.week -> value
                Unit.month -> 4 * value
                Unit.year -> 52 * value
            }

    val periodMonths: Int
        get() =
            when (unit) {
                Unit.day -> value / 30
                Unit.week -> value / 4
                Unit.month -> value
                Unit.year -> 12 * value
            }

    val periodYears: Int
        get() =
            when (unit) {
                Unit.day -> value / 365
                Unit.week -> value / 52
                Unit.month -> value / 12
                Unit.year -> value
            }

    /** The period in words for the device locale, such as "1 month" or "2 weeks". */
    val localizedDescription: String
        get() = AmountFormats.wordBased(toPeriod(), Locale.getDefault())
}

/**
 * How many [target] units one of this period's units holds, as an exact fraction
 * (numerator to denominator). A week is exactly 7 days, a month 365/12 days or 52/12 weeks,
 * and a year 365 days or 52 weeks, matching iOS.
 */
internal fun SubscriptionPeriod.Unit.unitsOf(target: SubscriptionPeriod.Unit): Pair<Long, Long> =
    when (target) {
        SubscriptionPeriod.Unit.day ->
            when (this) {
                SubscriptionPeriod.Unit.day -> 1L to 1L
                SubscriptionPeriod.Unit.week -> 7L to 1L
                SubscriptionPeriod.Unit.month -> 365L to 12L
                SubscriptionPeriod.Unit.year -> 365L to 1L
            }
        SubscriptionPeriod.Unit.week ->
            when (this) {
                SubscriptionPeriod.Unit.day -> 1L to 7L
                SubscriptionPeriod.Unit.week -> 1L to 1L
                SubscriptionPeriod.Unit.month -> 52L to 12L
                SubscriptionPeriod.Unit.year -> 52L to 1L
            }
        SubscriptionPeriod.Unit.month ->
            when (this) {
                SubscriptionPeriod.Unit.day -> 12L to 365L
                SubscriptionPeriod.Unit.week -> 12L to 52L
                SubscriptionPeriod.Unit.month -> 1L to 1L
                SubscriptionPeriod.Unit.year -> 12L to 1L
            }
        SubscriptionPeriod.Unit.year ->
            when (this) {
                SubscriptionPeriod.Unit.day -> 1L to 365L
                SubscriptionPeriod.Unit.week -> 1L to 52L
                SubscriptionPeriod.Unit.month -> 1L to 12L
                SubscriptionPeriod.Unit.year -> 1L to 1L
            }
    }
