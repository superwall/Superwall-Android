package com.superwall.sdk.store.abstractions.product

import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.ProductDetails.RecurrenceMode
import com.superwall.sdk.products.mockProductDetails
import com.superwall.sdk.products.mockSubscriptionOfferDetails
import com.superwall.sdk.store.testmode.models.SuperwallProduct
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.math.BigDecimal
import java.text.DateFormat
import java.util.Calendar
import java.util.Currency
import java.util.Locale

/**
 * Product variables that must match the iOS SDK. The expected values are golden vectors shared
 * with iOS's `ProductVariablesParityTests`, from the iOS ⇄ Android parity audit (products-1 to
 * products-16).
 */
class ProductVariablesParityTest {
    private lateinit var previousLocale: Locale

    @Before
    fun setUp() {
        previousLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
    }

    @After
    fun tearDown() {
        Locale.setDefault(previousLocale)
    }

    private val json = Json { ignoreUnknownKeys = true }

    private fun apiProduct(
        price: String = """{"amount":999,"currency":"USD"}""",
        subscription: String? = """{"period":"month","period_count":1}""",
    ): StoreProduct {
        val raw =
            """{"object":"product","identifier":"custom","platform":"custom","price":$price,""" +
                """"subscription":${subscription ?: "null"},"entitlements":[],"storefront":"USA"}"""
        return StoreProduct.custom(ApiStoreProduct(json.decodeFromString(SuperwallProduct.serializer(), raw)))
    }

    private fun phase(
        micros: Long,
        billingPeriod: String,
        cycles: Int = 0,
        currency: String = "USD",
        recurrence: Int = RecurrenceMode.INFINITE_RECURRING,
    ): ProductDetails.PricingPhase =
        mockk<ProductDetails.PricingPhase>().apply {
            every { formattedPrice } returns "unused"
            every { priceAmountMicros } returns micros
            every { priceCurrencyCode } returns currency
            every { getBillingPeriod() } returns billingPeriod
            every { getBillingCycleCount() } returns cycles
            every { getRecurrenceMode() } returns recurrence
        }

    private fun playProduct(
        base: ProductDetails.PricingPhase,
        intro: ProductDetails.PricingPhase? = null,
    ): StoreProduct {
        val offers =
            mutableListOf(
                mockSubscriptionOfferDetails(token = "base", offerId = "", basePlanId = "base", pricingPhases = listOf(base)),
            )
        if (intro != null) {
            offers +=
                mockSubscriptionOfferDetails(
                    token = "intro",
                    offerId = "intro",
                    basePlanId = "base",
                    pricingPhases = listOf(intro, base),
                )
        }
        val details = mockProductDetails(productId = "prod", subscriptionOfferDetails = offers)
        return StoreProduct(RawStoreProduct(details, "prod:base:sw-auto", BasePlanType.Specific("base"), OfferType.Auto))
    }

    // products-1: the backend sends "usd"; this threw a NullPointerException.
    @Test
    fun lowercase_currency_formats_as_upper_case() {
        val product = apiProduct(price = """{"amount":999,"currency":"usd"}""")
        val attributes = product.attributes
        assertEquals("$9.99", attributes["price"])
        assertEquals("USD", attributes["currencyCode"])
        assertEquals("$9.99", attributes["monthlyPrice"])
    }

    // A code the platform does not know is never shown as another currency (a price of XYZ 9.99
    // read "$9.99"). On the JVM, java.util.Currency rejects any code outside ISO 4217, so XYZ
    // takes this path here. On a device, Android's ICU accepts any three ASCII letters, so XYZ
    // formats as a currency of its own there ("XYZ 9.99") and only a code like ZZ9 takes it.
    @Test
    fun unknown_or_empty_currency_is_not_shown_as_another_currency() {
        for (code in listOf("XYZ", "ZZ9")) {
            val attributes = apiProduct(price = """{"amount":999,"currency":"$code"}""").attributes
            for (key in listOf("price", "monthlyPrice", "yearlyPrice")) {
                val text = attributes[key]!!
                assertFalse("$key for $code: $text", text.contains("$"))
                assertTrue("$key for $code: $text", text.startsWith(code))
            }
            assertEquals("$code\u00A09.99", attributes["price"])
            assertEquals(code, attributes["currencySymbol"])
            assertEquals(code, attributes["currencyCode"])
        }
        val empty = apiProduct(price = """{"amount":999,"currency":""}""").attributes
        assertEquals("9.99", empty["price"])
        assertEquals("", empty["currencySymbol"])
    }

    // On API 23, Currency.getInstance reads only the first three characters, so "EURO" is taken
    // for EUR. That lookup stands in here, since the JVM rejects "EURO": a code that isn't three
    // characters never reaches the platform's lookup and is never shown as another currency.
    @Test
    fun code_that_is_not_three_characters_is_never_read_as_a_currency() {
        val jvm = platformCurrency
        platformCurrency = { code -> Currency.getInstance(code.take(3)) }
        try {
            val attributes = apiProduct(price = """{"amount":999,"currency":"EURO"}""").attributes
            assertEquals("EURO\u00A09.99", attributes["price"])
            assertEquals("EURO", attributes["currencySymbol"])
        } finally {
            platformCurrency = jvm
        }
    }

    @Test
    fun lowercase_real_currency_keeps_its_symbol() {
        val attributes = apiProduct(price = """{"amount":999,"currency":"eur"}""").attributes
        assertEquals("€9.99", attributes["price"])
        assertEquals("€", attributes["currencySymbol"])
        assertEquals("EUR", attributes["currencyCode"])
    }

    // products-2: the decimal places follow the currency, not the device locale.
    @Test
    fun decimal_places_follow_the_currency() {
        val provider = PriceFormatterProvider()
        assertEquals(0, provider.priceFormatter("JPY").maximumFractionDigits)
        assertEquals(3, provider.priceFormatter("KWD").maximumFractionDigits)
        Locale.setDefault(Locale.JAPAN)
        val usd = PriceFormatterProvider().priceFormatter("USD")
        assertEquals(2, usd.maximumFractionDigits)
        assertEquals(true, usd.format(BigDecimal("1.99")).contains("1.99"))
    }

    // products-3: a paid trial on a custom product was shown as free.
    @Test
    fun paid_trial_price_is_read_from_trial_period_price() {
        val attributes =
            apiProduct(
                subscription =
                    """{"period":"month","period_count":1,"trial_period_days":7,""" +
                        """"trial_period_price":{"amount":99,"currency":"USD"}}""",
            ).attributes
        assertEquals("$0.99", attributes["trialPeriodPrice"])
        assertEquals("0.99", attributes["rawTrialPeriodPrice"])
        assertEquals("$0.14", attributes["trialPeriodDailyPrice"])
        assertEquals("$0.99", attributes["trialPeriodWeeklyPrice"])
        assertEquals("$4.30", attributes["trialPeriodMonthlyPrice"])
        assertEquals("$51.62", attributes["trialPeriodYearlyPrice"])
    }

    // products-4: 3-decimal currencies lost their last digit.
    @Test
    fun play_prices_keep_every_decimal() {
        val product = playProduct(phase(12_345_678, "P1M", currency = "BHD"))
        assertEquals("12.345678", product.attributes["rawPrice"])
        assertEquals(true, product.localizedPrice.endsWith("12.346"))
    }

    // products-5: the yearly price of a weekly product overshot.
    @Test
    fun derived_prices_are_exact() {
        val weekly = SubscriptionPeriod(1, SubscriptionPeriod.Unit.week)
        assertEquals(BigDecimal("10399.48"), weekly.pricePerYear(BigDecimal("199.99")))
        assertEquals(BigDecimal("3119.48"), weekly.pricePerYear(BigDecimal("59.99")))
        val monthly = SubscriptionPeriod(1, SubscriptionPeriod.Unit.month)
        assertEquals(BigDecimal("0.32"), monthly.pricePerDay(BigDecimal("9.99")))
        assertEquals(BigDecimal("2.30"), monthly.pricePerWeek(BigDecimal("9.99")))
    }

    // products-5 and products-6: intro maths, with a week of exactly 7 days.
    @Test
    fun intro_per_unit_prices_are_exact() {
        val product =
            playProduct(
                base = phase(59_990_000, "P1M"),
                intro = phase(19_990_000, "P1W", cycles = 2, recurrence = RecurrenceMode.FINITE_RECURRING),
            )
        assertEquals("$2.85", product.trialPeriodPricePerUnit(SubscriptionPeriod.Unit.day))
        assertEquals("$19.99", product.trialPeriodPricePerUnit(SubscriptionPeriod.Unit.week))
        assertEquals("$39.98", product.trialPeriodPricePerUnit(SubscriptionPeriod.Unit.month))

        // 12/52 cut to 6 decimal places made this $2,039,996.70.
        val large =
            playProduct(
                base = phase(999_990_000_000, "P1Y"),
                intro = phase(470_768_000_000, "P1W", cycles = 5, recurrence = RecurrenceMode.FINITE_RECURRING),
            )
        assertEquals("$2,039,994.66", large.trialPeriodPricePerUnit(SubscriptionPeriod.Unit.month))
    }

    // products-7 and products-11: one normalised period, described the same way everywhere.
    @Test
    fun periods_are_normalised_like_ios() {
        assertEquals(SubscriptionPeriod(30, SubscriptionPeriod.Unit.day), SubscriptionPeriod.from("P30D"))
        assertEquals(SubscriptionPeriod(1, SubscriptionPeriod.Unit.week), SubscriptionPeriod.from("P7D"))
        assertEquals(SubscriptionPeriod(1, SubscriptionPeriod.Unit.month), SubscriptionPeriod.from("P1M"))
        assertEquals(SubscriptionPeriod(3, SubscriptionPeriod.Unit.month), SubscriptionPeriod.from("P3M"))
        assertEquals(SubscriptionPeriod(7, SubscriptionPeriod.Unit.month), SubscriptionPeriod.from("P7M"))
        assertEquals(SubscriptionPeriod(1, SubscriptionPeriod.Unit.year), SubscriptionPeriod.from("P12M"))
        assertEquals(SubscriptionPeriod(1, SubscriptionPeriod.Unit.year), SubscriptionPeriod.from("P1Y"))
        assertEquals(SubscriptionPeriod(13, SubscriptionPeriod.Unit.week), SubscriptionPeriod.from("P13W"))

        val thirtyDays = playProduct(phase(7_000_000, "P30D")).attributes
        assertEquals("day", thirtyDays["period"])
        assertEquals("daily", thirtyDays["periodly"])
        assertEquals("$7.09", thirtyDays["monthlyPrice"])
        assertEquals("30 days", thirtyDays["localizedPeriod"])

        val custom = apiProduct(subscription = """{"period":"week","period_count":13}""").attributes
        assertEquals("13 weeks", custom["localizedPeriod"])
        val customYear = apiProduct(subscription = """{"period":"month","period_count":12}""").attributes
        assertEquals("year", customYear["period"])
        assertEquals("365", customYear["periodDays"])
        assertEquals("1 year", customYear["localizedPeriod"])
    }

    // products-8: the device locale's medium date, not a fixed US pattern.
    @Test
    fun trial_end_date_uses_the_medium_date_style() {
        Locale.setDefault(Locale.GERMANY)
        val attributes = apiProduct(subscription = """{"period":"month","period_count":1,"trial_period_days":7}""").attributes
        val expected =
            DateFormat
                .getDateInstance(DateFormat.MEDIUM, Locale.GERMANY)
                .format(Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 7) }.time)
        assertEquals(expected, attributes["trialPeriodEndDate"])
    }

    // products-10: the trial counts come straight from the backend's days.
    @Test
    fun custom_trial_counts_are_not_normalised() {
        val year = apiProduct(subscription = """{"period":"month","period_count":1,"trial_period_days":360}""").attributes
        assertEquals("360", year["trialPeriodDays"])
        assertEquals("51", year["trialPeriodWeeks"])
        assertEquals("12", year["trialPeriodMonths"])
        assertEquals("0", year["trialPeriodYears"])
        val twentyEight = apiProduct(subscription = """{"period":"month","period_count":1,"trial_period_days":28}""").attributes
        assertEquals("0", twentyEight["trialPeriodMonths"])
        val negative = apiProduct(subscription = """{"period":"month","period_count":1,"trial_period_days":-3}""")
        assertEquals("0", negative.attributes["trialPeriodDays"])
        assertFalse(negative.hasFreeTrial)
    }

    // products-12: a free base plan isn't a free trial.
    @Test
    fun free_base_plan_is_not_a_trial() {
        val attributes = playProduct(phase(0, "P1M")).attributes
        assertEquals("0", attributes["trialPeriodDays"])
        assertEquals("", attributes["trialPeriodText"])
        assertEquals("", attributes["trialPeriodEndDate"])
    }

    // products-13: iOS's keys exist on Android too.
    @Test
    fun ios_only_keys_have_neutral_values() {
        val attributes = playProduct(phase(9_990_000, "P1M")).attributes
        assertEquals("", attributes["billingPlanType"])
        assertEquals("false", attributes["isBillingPlanAvailable"])
    }

    // products-14: raw prices print like iOS's Decimal.
    @Test
    fun raw_prices_have_no_trailing_zeros() {
        assertEquals("10", apiProduct(price = """{"amount":1000,"currency":"USD"}""").attributes["rawPrice"])
        assertEquals("0", apiProduct().attributes["rawTrialPeriodPrice"])
        assertEquals("9.99", playProduct(phase(9_990_000, "P1M")).attributes["rawPrice"])
    }

    // products-15: period_count 0 divided by zero.
    @Test
    fun zero_period_count_is_not_a_subscription_period() {
        val attributes = apiProduct(subscription = """{"period":"month","period_count":0}""").attributes
        assertEquals("n/a", attributes["dailyPrice"])
        assertEquals("n/a", attributes["yearlyPrice"])
        assertEquals("$9.99", attributes["price"])
    }
}
