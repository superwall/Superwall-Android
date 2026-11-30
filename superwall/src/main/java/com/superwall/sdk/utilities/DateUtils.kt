package com.superwall.sdk.utilities

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal object DateUtils {
    val ISO_MILLIS = "yyyy-MM-dd'T'HH:mm:ss.SSS"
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

/**
 * [date] in UTC with millisecond precision and a `Z` designator, such as
 * `2025-11-30T12:00:00.000Z`: what iOS sends as `Date().isoString`.
 */
internal fun isoTimestampUtc(date: Date = Date()): String =
    dateFormat(DateUtils.ISO_MILLIS)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
        .format(date) + "Z"
