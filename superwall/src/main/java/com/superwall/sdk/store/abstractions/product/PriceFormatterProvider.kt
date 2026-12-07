package com.superwall.sdk.store.abstractions.product

import java.text.DecimalFormat
import java.text.NumberFormat
import java.util.*

class PriceFormatterProvider {
    private var cachedPriceFormatter: NumberFormat? = null
    private var cachedKey: Pair<Locale, String>? = null

    /**
     * A currency formatter for the device locale that shows as many decimal places as the
     * currency has (USD 2, JPY 0, KWD 3), as Play's own `formattedPrice` and iOS do.
     *
     * The code is upper-cased first, so `"usd"` formats as USD. A code the platform does not know
     * (`"ZZ9"`, and on the JVM any code outside ISO 4217) is written as given in place of a symbol,
     * with 2 decimal places (`"ZZ9\u00A09.99"` on en_US), and an empty code with no symbol at all: a price is
     * never shown in another currency than its own.
     */
    fun priceFormatter(currencyCode: String): NumberFormat {
        val code = currencyCode.trim().uppercase(Locale.ROOT)
        val currency = currency(code)
        val key = Locale.getDefault() to (currency?.currencyCode ?: "unknown:$code")
        cachedPriceFormatter?.takeIf { cachedKey == key }?.let { return it }
        val formatter = if (currency != null) makePriceFormatter(currency) else makeUnknownCurrencyFormatter(code)
        return formatter.also {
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

    // The locale's currency pattern with the code itself as the symbol, so the amount is placed
    // as the locale places a price, but no currency's symbol is borrowed for it. Where the code
    // would touch the amount ("ZZ99.99"), a no-break space keeps them apart, as iOS writes it.
    private fun makeUnknownCurrencyFormatter(code: String): NumberFormat =
        DecimalFormat.getCurrencyInstance().also {
            it.minimumFractionDigits = 2
            it.maximumFractionDigits = 2
            if (it !is DecimalFormat) return@also
            val symbols = it.decimalFormatSymbols
            // The international symbol first: setting it resets the symbol for a code it knows.
            symbols.internationalCurrencySymbol = code
            symbols.currencySymbol = code
            it.decimalFormatSymbols = symbols
            if (code.isEmpty()) return@also
            val sample = it.format(1)
            val end = sample.indexOf(code) + code.length
            if (end >= code.length && end < sample.length && Character.isDigit(sample[end])) {
                if (it.positivePrefix.endsWith(code)) it.positivePrefix += NO_BREAK_SPACE
                if (it.negativePrefix.endsWith(code)) it.negativePrefix += NO_BREAK_SPACE
            }
        }

    private fun currency(code: String): Currency? = knownCurrency(code)

    private companion object {
        const val NO_BREAK_SPACE = "\u00A0"
    }
}

/**
 * The currency for `code`, or null when the platform doesn't know it. A code that isn't three
 * characters is never a currency: on API 23 `Currency.getInstance` reads only the first three
 * characters, so `"EURO"` would be taken for EUR and shown as euros.
 */
internal fun knownCurrency(code: String): Currency? =
    if (code.length != 3) {
        null
    } else {
        try {
            platformCurrency(code)
        } catch (e: Throwable) {
            null
        }
    }

/** The platform's currency lookup; a test replaces it to stand in for another runtime's. */
internal var platformCurrency: (String) -> Currency = { Currency.getInstance(it) }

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
