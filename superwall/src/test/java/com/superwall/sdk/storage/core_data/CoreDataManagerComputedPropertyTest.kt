package com.superwall.sdk.storage.core_data

import com.superwall.sdk.models.config.ComputedPropertyRequest.ComputedPropertyRequestType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.TimeZone

/**
 * Golden values shared with the iOS SDK, which counts with `Calendar.dateComponents`.
 */
class CoreDataManagerComputedPropertyTest {
    private lateinit var defaultTimeZone: TimeZone

    @Before
    fun setUp() {
        defaultTimeZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    @After
    fun tearDown() {
        TimeZone.setDefault(defaultTimeZone)
    }

    // Made after setUp has set the time zone.
    private val now by lazy { GregorianCalendar(2026, Calendar.NOVEMBER, 30, 12, 0, 0).time }

    private fun ago(millis: Long) = Date(now.time - millis)

    private fun timeSince(
        type: ComputedPropertyRequestType,
        millisAgo: Long,
    ) = CoreDataManager.timeSince(type, from = ago(millisAgo), to = now)

    private val minute = 60_000L
    private val hour = 60 * minute
    private val day = 24 * hour

    @Test
    fun minutesAndHoursAreTheTotalElapsed() {
        // These used to wrap at 60 minutes and 24 hours.
        assertEquals(61, timeSince(ComputedPropertyRequestType.MINUTES_SINCE, 61 * minute))
        assertEquals(1500, timeSince(ComputedPropertyRequestType.MINUTES_SINCE, 25 * hour))
        assertEquals(1440, timeSince(ComputedPropertyRequestType.MINUTES_SINCE, day))
        assertEquals(25, timeSince(ComputedPropertyRequestType.HOURS_SINCE, 25 * hour))
        assertEquals(49, timeSince(ComputedPropertyRequestType.HOURS_SINCE, 49 * hour))
        assertEquals(24, timeSince(ComputedPropertyRequestType.HOURS_SINCE, day))
        assertEquals(960, timeSince(ComputedPropertyRequestType.HOURS_SINCE, 40 * day))
        assertEquals(0, timeSince(ComputedPropertyRequestType.HOURS_SINCE, 59 * minute))
    }

    @Test
    fun monthsAndYearsAreElapsedCalendarUnits() {
        // 340 days ago is last calendar year, but not a whole year ago.
        assertEquals(0, timeSince(ComputedPropertyRequestType.YEARS_SINCE, 340 * day))
        assertEquals(1, timeSince(ComputedPropertyRequestType.YEARS_SINCE, 400 * day))
        assertEquals(11, timeSince(ComputedPropertyRequestType.MONTHS_SINCE, 340 * day))
        assertEquals(13, timeSince(ComputedPropertyRequestType.MONTHS_SINCE, 400 * day))
        // What Foundation's Calendar.dateComponents gives on iOS: a month from the
        // 31st ends on the last day of a shorter month.
        fun date(
            year: Int,
            month: Int,
            day: Int,
        ) = GregorianCalendar(year, month, day, 12, 0, 0).time
        val months = ComputedPropertyRequestType.MONTHS_SINCE
        val years = ComputedPropertyRequestType.YEARS_SINCE
        assertEquals(1, CoreDataManager.timeSince(months, date(2026, Calendar.OCTOBER, 31), date(2026, Calendar.NOVEMBER, 30)))
        assertEquals(1, CoreDataManager.timeSince(months, date(2026, Calendar.JANUARY, 31), date(2026, Calendar.FEBRUARY, 28)))
        assertEquals(0, CoreDataManager.timeSince(months, date(2026, Calendar.OCTOBER, 31), date(2026, Calendar.NOVEMBER, 29)))
        assertEquals(12, CoreDataManager.timeSince(months, date(2024, Calendar.FEBRUARY, 29), date(2025, Calendar.FEBRUARY, 28)))
        assertEquals(1, CoreDataManager.timeSince(years, date(2024, Calendar.FEBRUARY, 29), date(2025, Calendar.FEBRUARY, 28)))
        assertEquals(0, CoreDataManager.timeSince(years, date(2025, Calendar.DECEMBER, 31), date(2026, Calendar.JANUARY, 1)))
        assertEquals(40, timeSince(ComputedPropertyRequestType.DAYS_SINCE, 40 * day))
    }

    @Test
    fun daysAreCalendarDaysAcrossDaylightSaving() {
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
        val end = GregorianCalendar(2026, Calendar.NOVEMBER, 10, 12, 0, 0).time
        // Clocks went back on Oct 25, so that day was 25 hours long: 40 × 24 hours
        // plus a few seconds is less than 40 calendar days, as on iOS.
        val start = Date(end.time - 40 * day - 5_000)
        assertEquals(39, CoreDataManager.timeSince(ComputedPropertyRequestType.DAYS_SINCE, start, end))
        assertEquals(40, CoreDataManager.timeSince(ComputedPropertyRequestType.DAYS_SINCE, Date(start.time - hour), end))
    }

    @Test
    fun placementCountsAreNotTimes() {
        assertNull(timeSince(ComputedPropertyRequestType.PLACEMENTS_IN_DAY, day))
        assertEquals(PlacementCountWindow.Day, CoreDataManager.placementCountWindow(ComputedPropertyRequestType.PLACEMENTS_IN_DAY))
        assertNull(CoreDataManager.placementCountWindow(ComputedPropertyRequestType.HOURS_SINCE))
        assertEquals(Date(now.time - 7 * day), PlacementCountWindow.Week.startDate(now))
        assertEquals(Date(0), PlacementCountWindow.AllTime.startDate(now))
    }

    @Test
    fun loadingPlacementsAreNotSavedOrCounted() =
        runTest {
            assertFalse(CoreDataManager.isSaved("paywallWebviewLoad_complete"))
            assertFalse(CoreDataManager.isSaved("paywallPreload_start"))
            assertTrue(CoreDataManager.isSaved("paywall_open"))

            val storage = mockk<CoreDataManager>()
            coEvery { storage.countEventsByNameInPeriod(any(), any(), any()) } returns 7

            assertEquals(0, storage.countPlacement("paywallWebviewLoad_complete", PlacementCountWindow.Day, now))
            coVerify(exactly = 0) { storage.countEventsByNameInPeriod(any(), any(), any()) }
            assertEquals(7, storage.countPlacement("paywall_open", PlacementCountWindow.Day, now))
        }
}
