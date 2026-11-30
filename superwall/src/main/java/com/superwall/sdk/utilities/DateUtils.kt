package com.superwall.sdk.utilities

import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Locale

internal object DateUtils {
    val ISO_MILLIS = "yyyy-MM-dd'T'HH:mm:ss.SSS"
    val ISO_SECONDS = "yyyy-MM-dd'T'HH:mm:ss"
    val ISO_SECONDS_TIMEZONE = "yyyy-MM-dd'T'HH:mm:ss'Z'"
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
