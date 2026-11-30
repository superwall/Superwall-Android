package com.superwall.sdk.utilities

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal object DateUtils {
    val ISO_MILLIS = "yyyy-MM-dd'T'HH:mm:ss.SSS"

    /** UTC with a `Z` designator, as iOS formats dates: `2023-11-14T22:13:20.123Z`. */
    val ISO_MILLIS_UTC = "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'"
    val ISO_SECONDS = "yyyy-MM-dd'T'HH:mm:ss"
    val ISO_SECONDS_TIMEZONE = "yyyy-MM-dd'T'HH:mm:ss'Z'"
    val SIMPLE = "yyyy-MM-dd HH:mm:ss"
    val yyyy_MM_dd = "yyyy-MM-dd"
    val HH_mm_ss = "HH:mm:ss"
    val MMM_dd_yyyy = "MMM dd, yyyy"
}

internal fun dateFormat(format: String = DateUtils.ISO_MILLIS) = SimpleDateFormat(format, Locale.US)

internal fun localizedDateFormat(format: String = DateUtils.MMM_dd_yyyy) = SimpleDateFormat(format, Locale.getDefault())

internal val DateFormatterUtil = dateFormat()

private val isoUtcFormat =
    object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() =
            dateFormat(DateUtils.ISO_MILLIS_UTC).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
    }

/** Formats the date in UTC with milliseconds and a `Z`, the same string iOS's `isoString` gives. */
internal fun Date.isoString(): String = isoUtcFormat.get()!!.format(this)
