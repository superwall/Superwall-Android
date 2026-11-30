package com.superwall.sdk.store.abstractions.product

import java.text.DecimalFormat
import java.text.NumberFormat
import java.util.*

class PriceFormatterProvider {
    private var cachedPriceFormatter: NumberFormat? = null
    private var cachedKey: Pair<Locale, Currency>? = null

    /**
     * A currency formatter for the device locale that shows as many decimal places as the
     * currency has (USD 2, JPY 0, KWD 3), as Play's own `formattedPrice` and iOS do.
     *
     * The code is upper-cased first, so `"usd"` formats as USD. An invalid or empty code
     * formats as USD instead of throwing.
     */
    fun priceFormatter(currencyCode: String): NumberFormat {
        val currency = currency(currencyCode) ?: Currency.getInstance("USD")
        val key = Locale.getDefault() to currency
        cachedPriceFormatter?.takeIf { cachedKey == key }?.let { return it }
        return makePriceFormatter(currency).also {
            cachedPriceFormatter = it
            cachedKey = key
        }
    }

    private fun makePriceFormatter(currency: Currency): NumberFormat =
        DecimalFormat.getCurrencyInstance().also {
            it.currency = currency
            // Setting the currency keeps the locale's own currency's decimal places, so a
            // ja_JP device would show USD with none and an en_US one JPY with two.
            val digits = currency.defaultFractionDigits
            if (digits >= 0) {
                it.minimumFractionDigits = digits
                it.maximumFractionDigits = digits
            }
        }

    private fun currency(currencyCode: String): Currency? =
        try {
            Currency.getInstance(currencyCode.trim().uppercase(Locale.ROOT))
        } catch (e: Throwable) {
            null
        }
}

var NumberFormat.currencyCode: String?
    get() = this.currency?.currencyCode
    set(value) {
        // Leave the currency as it is for a null or invalid code: DecimalFormat.setCurrency(null)
        // throws a NullPointerException.
        val currency =
            try {
                value?.let { Currency.getInstance(it.trim().uppercase(Locale.ROOT)) }
            } catch (e: Throwable) {
                null
            } ?: return
        this.currency = currency
    }
