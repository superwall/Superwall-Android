package com.superwall.sdk.store.abstractions.product

import com.superwall.sdk.store.testmode.models.SuperwallProduct
import com.superwall.sdk.store.testmode.models.SuperwallProductPlatform
import com.superwall.sdk.store.testmode.models.SuperwallSubscriptionPeriod
import com.superwall.sdk.utilities.localizedMediumDateFormat
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * StoreProductType backed by a Superwall API product (from the /products endpoint).
 * Shared between test mode products and custom (CUSTOM-store) products that are not
 * fetched from Google Play.
 */
open class ApiStoreProduct(
    private val superwallProduct: SuperwallProduct,
) : StoreProductType {
    /** The platform this product belongs to, as reported by the /products endpoint. */
    val platform: SuperwallProductPlatform
        get() = superwallProduct.platform

    private val priceFormatterProvider = PriceFormatterProvider()

    // A product without a price formats as USD, as on iOS.
    private val priceFormatter by lazy {
        priceFormatterProvider.priceFormatter(currencyCode ?: "USD")
    }

    override val fullIdentifier: String
        get() = superwallProduct.identifier

    override val productIdentifier: String
        get() = superwallProduct.identifier

    override val storeFrontCountryCode: String?
        get() = superwallProduct.storefront

    override val price: BigDecimal by lazy {
        val amount = superwallProduct.price?.amount ?: 0
        // The amount is in cents for every currency.
        BigDecimal.valueOf(amount.toLong(), 2)
    }

    override val localizedPrice: String by lazy {
        format(price)
    }

    /**
     * The billing period, or null for a non-subscription product or a `period_count` below 1,
     * which then shows "n/a" for the computed prices instead of dividing by zero.
     */
    override val subscriptionPeriod: SubscriptionPeriod? by lazy {
        superwallProduct.subscription?.takeIf { it.periodCount > 0 }?.let { sub ->
            val unit =
                when (sub.period) {
                    SuperwallSubscriptionPeriod.DAY -> SubscriptionPeriod.Unit.day
                    SuperwallSubscriptionPeriod.WEEK -> SubscriptionPeriod.Unit.week
                    SuperwallSubscriptionPeriod.MONTH -> SubscriptionPeriod.Unit.month
                    SuperwallSubscriptionPeriod.YEAR -> SubscriptionPeriod.Unit.year
                }
            SubscriptionPeriod(value = sub.periodCount, unit = unit).normalized()
        }
    }

    override val localizedSubscriptionPeriod: String by lazy {
        subscriptionPeriod?.localizedDescription ?: ""
    }

    override val period: String by lazy { subscriptionPeriod?.periodName ?: "" }

    override val periodly: String by lazy { subscriptionPeriod?.periodlyName ?: "" }

    override val periodWeeks: Int by lazy { subscriptionPeriod?.periodWeeks ?: 0 }

    override val periodWeeksString: String by lazy { periodWeeks.toString() }

    override val periodMonths: Int by lazy { subscriptionPeriod?.periodMonths ?: 0 }

    override val periodMonthsString: String by lazy { periodMonths.toString() }

    override val periodYears: Int by lazy { subscriptionPeriod?.periodYears ?: 0 }

    override val periodYearsString: String by lazy { periodYears.toString() }

    override val periodDays: Int by lazy { subscriptionPeriod?.periodDays ?: 0 }

    override val periodDaysString: String by lazy { periodDays.toString() }

    private fun computedPrice(unit: SubscriptionPeriod.Unit): String {
        val sp = subscriptionPeriod ?: return "n/a"
        if (price.signum() == 0) return format(BigDecimal.ZERO)
        return format(sp.pricePer(unit, price))
    }

    override val dailyPrice: String by lazy { computedPrice(SubscriptionPeriod.Unit.day) }

    override val weeklyPrice: String by lazy { computedPrice(SubscriptionPeriod.Unit.week) }

    override val monthlyPrice: String by lazy { computedPrice(SubscriptionPeriod.Unit.month) }

    override val yearlyPrice: String by lazy { computedPrice(SubscriptionPeriod.Unit.year) }

    /** The trial length in days, as `/v1/products` sends it. Negative values count as no trial. */
    private val trialDays: Int
        get() = maxOf(0, superwallProduct.subscription?.trialPeriodDays ?: 0)

    override val hasFreeTrial: Boolean by lazy {
        trialDays > 0
    }

    override val localizedTrialPeriodPrice: String by lazy {
        format(trialPeriodPrice)
    }

    /** The price of the trial (`trial_period_price`), zero for a free one. */
    override val trialPeriodPrice: BigDecimal by lazy {
        val amount = superwallProduct.subscription?.trialPeriodPrice?.amount ?: 0
        BigDecimal.valueOf(amount.toLong(), 2)
    }

    override val trialPeriodEndDate: Date? by lazy {
        if (trialDays <= 0) return@lazy null
        val calendar = Calendar.getInstance()
        calendar.add(Calendar.DAY_OF_YEAR, trialDays)
        calendar.time
    }

    override val trialPeriodEndDateString: String by lazy {
        trialPeriodEndDate?.let { localizedMediumDateFormat().format(it) } ?: ""
    }

    // The trial counts come straight from the days the backend sends, as on iOS: a 360-day
    // trial is 51 weeks, not normalised into a year.
    override val trialPeriodDays: Int by lazy { trialDays }

    override val trialPeriodDaysString: String by lazy { trialPeriodDays.toString() }

    override val trialPeriodWeeks: Int by lazy { trialDays / 7 }

    override val trialPeriodWeeksString: String by lazy { trialPeriodWeeks.toString() }

    override val trialPeriodMonths: Int by lazy { trialDays / 30 }

    override val trialPeriodMonthsString: String by lazy { trialPeriodMonths.toString() }

    override val trialPeriodYears: Int by lazy { trialDays / 365 }

    override val trialPeriodYearsString: String by lazy { trialPeriodYears.toString() }

    override val trialPeriodText: String by lazy {
        if (trialDays <= 0) return@lazy ""
        "$trialDays-day"
    }

    /**
     * The trial price spread over [unit]: the trial price divided by the trial's days, times
     * 1, 7, 365/12 or 365, rounded down to 2 decimal places, as on iOS.
     */
    override fun trialPeriodPricePerUnit(unit: SubscriptionPeriod.Unit): String {
        val trialPrice = trialPeriodPrice
        if (trialPrice.signum() == 0 || subscriptionPeriod == null || trialDays <= 0) {
            return format(trialPrice)
        }
        // Days in one unit: 1, 7, 365/12 or 365. Multiply before dividing so the result is exact.
        val (days, perUnits) = unit.unitsOf(SubscriptionPeriod.Unit.day)
        val perUnit =
            trialPrice
                .multiply(BigDecimal.valueOf(days))
                .divide(BigDecimal.valueOf(perUnits * trialDays), 2, RoundingMode.DOWN)
        return format(perUnit)
    }

    private fun format(amount: BigDecimal): String = priceFormatter.format(amount)

    // Android formats prices for the device locale, so this is the device locale, not a
    // storefront's.
    override val locale: String by lazy { Locale.getDefault().toString() }

    override val languageCode: String? by lazy { Locale.getDefault().language }

    // The backend sends lower-case codes ("usd"); Currency.getInstance only accepts upper case.
    override val currencyCode: String? by lazy { superwallProduct.price?.currency?.uppercase(Locale.ROOT) }

    // A code the platform does not know is its own symbol, and an empty one has none, as the
    // price shows it (PriceFormatterProvider).
    override val currencySymbol: String? by lazy {
        currencyCode?.trim()?.let {
            try {
                java.util.Currency
                    .getInstance(it)
                    .symbol
            } catch (e: Throwable) {
                it
            }
        }
    }

    override val regionCode: String? by lazy { Locale.getDefault().country }

    override val productType: String
        get() = if (superwallProduct.subscription != null) "subs" else "inapp"
}
