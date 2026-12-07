package com.superwall.sdk.utilities

import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal object DateUtils {
    val ISO_MILLIS = "yyyy-MM-dd'T'HH:mm:ss.SSS"
    val ISO_SECONDS = "yyyy-MM-dd'T'HH:mm:ss"
    val ISO_SECONDS_TIMEZONE = "yyyy-MM-dd'T'HH:mm:ss'Z'"

    /** ISO 8601 with milliseconds and the offset, as iOS's `Date.isoString`. Format in UTC. */
    val ISO_MILLIS_OFFSET = "yyyy-MM-dd'T'HH:mm:ss.SSSXXX"
    val SIMPLE = "yyyy-MM-dd HH:mm:ss"
    val yyyy_MM_dd = "yyyy-MM-dd"
    val HH_mm_ss = "HH:mm:ss"
}

internal fun dateFormat(format: String = DateUtils.ISO_MILLIS) = SimpleDateFormat(format, Locale.US)

/**
 * The device locale's medium date style ("Dec 7, 2026", "07.12.2026"), as iOS's
 * `DateFormatter.dateStyle = .medium`. Used for `trialPeriodEndDate`.
 */
internal fun localizedMediumDateFormat(): DateFormat = DateFormat.getDateInstance(DateFormat.MEDIUM, Locale.getDefault())

internal val DateFormatterUtil = dateFormat()

/**
 * The date as ISO 8601 in UTC with milliseconds, for example `2023-11-14T22:13:20.123Z`: the same
 * string iOS's `Date.isoString` gives.
 */
internal fun Date.isoUtcString(): String =
    dateFormat(DateUtils.ISO_MILLIS_OFFSET)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
        .format(this)
