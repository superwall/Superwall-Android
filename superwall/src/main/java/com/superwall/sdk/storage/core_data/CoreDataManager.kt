package com.superwall.sdk.storage.core_data

import android.content.Context
import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.models.config.ComputedPropertyRequest
import com.superwall.sdk.models.config.ComputedPropertyRequest.ComputedPropertyRequestType
import com.superwall.sdk.models.events.EventData
import com.superwall.sdk.models.triggers.TriggerRuleOccurrence
import com.superwall.sdk.storage.core_data.entities.ManagedEventData
import com.superwall.sdk.storage.core_data.entities.ManagedTriggerRuleOccurrence
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import kotlin.coroutines.CoroutineContext

// TODO: https://linear.app/superwall/issue/SW-2346/[android]-coredatamanager-implementation
class CoreDataManager(
    context: Context,
) : CoroutineScope {
    override val coroutineContext: CoroutineContext = Dispatchers.IO.limitedParallelism(1)

    // Event data inserts happen on every tracked event, so they get their own lane
    // to keep occurrence writes from queueing behind them.
    private val eventDataDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val eventDataScope = CoroutineScope(eventDataDispatcher)

    // Room's suspending calls give the lane up while they run, so the lane alone
    // doesn't keep a read behind a save queued before it. Each save, delete and
    // read of event data takes this lock first, in the order they reached the lane.
    private val eventDataLock = Mutex()
    private val superwallDatabase by lazy { SuperwallDatabase.getDatabase(context = context) }

    fun saveEventData(
        eventData: EventData,
        completion: ((ManagedEventData) -> Unit)? = null,
    ) {
        if (!isSaved(eventData.name)) {
            return
        }
        eventDataScope.launch {
            try {
                // Create a new EventData object
                val managedEventData =
                    ManagedEventData(
                        id = eventData.id,
                        createdAt = eventData.createdAt,
                        name = eventData.name,
                        parameters = eventData.parameters,
                    )

                // Insert the data into the Room database
                eventDataLock.withLock {
                    superwallDatabase.managedEventDataDao().insert(managedEventData)
                }

                // Call the completion (note: still on a bg thread)
                completion?.invoke(managedEventData)
            } catch (error: Throwable) {
                Logger.debug(
                    logLevel = LogLevel.error,
                    scope = LogScope.coreData,
                    message = "Error saving to Room database.",
                    error = error,
                )
            }
        }
    }

    fun save(
        triggerRuleOccurrence: TriggerRuleOccurrence,
        completion: ((ManagedTriggerRuleOccurrence) -> Unit)? = null,
    ) {
        launch {
            try {
                val managedRuleOccurrence =
                    ManagedTriggerRuleOccurrence(
                        occurrenceKey = triggerRuleOccurrence.key,
                    )

                // Insert the data into the Room database
                superwallDatabase.managedTriggerRuleOccurrenceDao().insert(managedRuleOccurrence)

                completion?.invoke(managedRuleOccurrence)
            } catch (error: Throwable) {
                Logger.debug(
                    logLevel = LogLevel.error,
                    scope = LogScope.coreData,
                    message = "Error saving to Room database.",
                    error = error,
                )
            }
        }
    }

    fun deleteAllEntities() {
        // Each delete stays on the lane that inserts into its table, so it runs
        // after any pending inserts for that table.
        launch {
            try {
                superwallDatabase.managedTriggerRuleOccurrenceDao().deleteAll()
            } catch (error: Throwable) {
                Logger.debug(
                    logLevel = LogLevel.error,
                    scope = LogScope.coreData,
                    message = "Could not delete entities in Room database.",
                    error = error,
                )
            }
        }
        eventDataScope.launch {
            try {
                eventDataLock.withLock {
                    superwallDatabase.managedEventDataDao().deleteAll()
                }
            } catch (error: Throwable) {
                Logger.debug(
                    logLevel = LogLevel.error,
                    scope = LogScope.coreData,
                    message = "Could not delete entities in Room database.",
                    error = error,
                )
            }
        }
    }

    /**
     * The value of a computed property for an audience filter: the time since the
     * last time a placement happened, or how many times it happened in a window.
     *
     * A time since is measured from the last saved placement. When [event] is the
     * placement being evaluated and the request asks about the same placement, it
     * has already been saved, so only the ones before it are looked at. `null`
     * when there is none to measure from.
     */
    suspend fun getComputedPropertySinceEvent(
        event: EventData?,
        request: ComputedPropertyRequest,
    ): Int? {
        placementCountWindow(request.type)?.let { window ->
            return countPlacement(request.eventName, window)
        }

        if (!isSaved(request.eventName)) {
            return null
        }

        val lastEventDate: Date? =
            event?.let {
                if (it.name == request.eventName) it.createdAt else null
            }

        try {
            val lastEvent =
                afterPendingEventWrites {
                    superwallDatabase.managedEventDataDao().getLastSavedEvent(
                        name = request.eventName,
                        date = lastEventDate,
                    )
                } ?: return null

            return timeSince(request.type, from = lastEvent.createdAt, to = Date())
        } catch (error: Throwable) {
            Logger.debug(
                logLevel = LogLevel.error,
                scope = LogScope.coreData,
                message = "Error getting last saved event from Room database.",
                error = error,
            )
            return null
        }
    }

    /**
     * Runs [read] on the lane that saves placements, after the saves already
     * queued. `track()` doesn't wait for its placement to be saved, so without
     * this an audience filter checked straight after could miss it, as iOS
     * avoids by reading on the context that saves.
     */
    private suspend fun <T> afterPendingEventWrites(read: suspend () -> T): T =
        withContext(eventDataDispatcher) {
            eventDataLock.withLock { read() }
        }

    suspend fun countTriggerRuleOccurrences(ruleOccurrence: TriggerRuleOccurrence): Int {
        val dao = superwallDatabase.managedTriggerRuleOccurrenceDao()

        return when (ruleOccurrence.interval) {
            is TriggerRuleOccurrence.Interval.Minutes -> {
                val calendar = Calendar.getInstance()
                calendar.add(Calendar.MINUTE, -(ruleOccurrence.interval).minutes)
                val date = calendar.time

                dao.countTriggerRuleOccurrencesSinceDate(
                    key = ruleOccurrence.key,
                    date = date,
                )
            }
            TriggerRuleOccurrence.Interval.Infinity ->
                dao.countTriggerRuleOccurrencesByKey(ruleOccurrence.key)
        }
    }

    suspend fun countEventsByNameInPeriod(
        name: String,
        startDate: Date,
        endDate: Date,
    ): Int =
        try {
            afterPendingEventWrites {
                superwallDatabase.managedEventDataDao().countEventsByNameInPeriod(
                    name = name,
                    startDate = startDate,
                    endDate = endDate,
                )
            }
        } catch (error: Throwable) {
            Logger.debug(
                logLevel = LogLevel.error,
                scope = LogScope.coreData,
                message = "Error counting events by name in period from Room database.",
                error = error,
            )
            0
        }

    companion object {
        /**
         * Preloading and loading placements aren't saved or counted. They follow what
         * the SDK does, not what the user does: the loading ones fire for every paywall
         * on every preload, the same as when a paywall is shown. Keep in step with the
         * iOS SDK's `CoreDataManager.unsavedPlacementNames`; the dashboard doesn't offer
         * them in audience filters.
         */
        val unsavedPlacementNames: Set<String> =
            setOf(
                "paywallPreload_start",
                "paywallPreload_complete",
                "paywallResponseLoad_start",
                "paywallResponseLoad_notFound",
                "paywallResponseLoad_fail",
                "paywallResponseLoad_complete",
                "paywallProductsLoad_start",
                "paywallProductsLoad_fail",
                "paywallProductsLoad_retry",
                "paywallProductsLoad_missingProducts",
                "paywallProductsLoad_complete",
                "paywallWebviewLoad_start",
                "paywallWebviewLoad_fail",
                "paywallWebviewLoad_complete",
                "paywallWebviewLoad_timeout",
                "paywallWebviewLoad_fallback",
                "paywallWebviewLoad_processTerminated",
                "shimmerView_start",
                "shimmerView_complete",
            )

        fun isSaved(placementName: String): Boolean = placementName !in unsavedPlacementNames

        /** The window a placement count covers, or `null` if [type] isn't a count. */
        internal fun placementCountWindow(type: ComputedPropertyRequestType): PlacementCountWindow? =
            when (type) {
                ComputedPropertyRequestType.PLACEMENTS_IN_HOUR -> PlacementCountWindow.Hour
                ComputedPropertyRequestType.PLACEMENTS_IN_DAY -> PlacementCountWindow.Day
                ComputedPropertyRequestType.PLACEMENTS_IN_WEEK -> PlacementCountWindow.Week
                ComputedPropertyRequestType.PLACEMENTS_IN_MONTH -> PlacementCountWindow.Month
                ComputedPropertyRequestType.PLACEMENTS_SINCE_INSTALL -> PlacementCountWindow.AllTime
                ComputedPropertyRequestType.MINUTES_SINCE,
                ComputedPropertyRequestType.HOURS_SINCE,
                ComputedPropertyRequestType.DAYS_SINCE,
                ComputedPropertyRequestType.MONTHS_SINCE,
                ComputedPropertyRequestType.YEARS_SINCE,
                -> null
            }

        /**
         * The time elapsed from [from] to [to] in the unit of [type], as the iOS SDK
         * counts it with `Calendar.dateComponents`: minutes and hours are the total
         * elapsed, and days, months and years are whole calendar units in the
         * device's time zone, so a day across a daylight saving change is 23 or 25
         * hours. `null` if [type] isn't a time since.
         */
        internal fun timeSince(
            type: ComputedPropertyRequestType,
            from: Date,
            to: Date,
        ): Int? =
            when (type) {
                ComputedPropertyRequestType.MINUTES_SINCE -> ((to.time - from.time) / MILLIS_PER_MINUTE).toInt()
                ComputedPropertyRequestType.HOURS_SINCE -> ((to.time - from.time) / MILLIS_PER_HOUR).toInt()
                ComputedPropertyRequestType.DAYS_SINCE -> calendarUnitsBetween(Calendar.DAY_OF_MONTH, from, to)
                ComputedPropertyRequestType.MONTHS_SINCE -> calendarUnitsBetween(Calendar.MONTH, from, to)
                ComputedPropertyRequestType.YEARS_SINCE -> calendarUnitsBetween(Calendar.YEAR, from, to)
                else -> null
            }

        /** Whole calendar [field] units from [from] to [to], negative if [to] is first. */
        private fun calendarUnitsBetween(
            field: Int,
            from: Date,
            to: Date,
        ): Int {
            if (to.before(from)) {
                return -calendarUnitsBetween(field, to, from)
            }
            val start = Calendar.getInstance().apply { time = from }
            val end = Calendar.getInstance().apply { time = to }

            fun reaches(units: Int): Boolean {
                val date = (start.clone() as Calendar).apply { add(field, units) }
                return !date.after(end)
            }

            var units =
                when (field) {
                    Calendar.YEAR -> end.get(Calendar.YEAR) - start.get(Calendar.YEAR)
                    Calendar.MONTH ->
                        (end.get(Calendar.YEAR) - start.get(Calendar.YEAR)) * 12 +
                            end.get(Calendar.MONTH) - start.get(Calendar.MONTH)
                    else -> ((to.time - from.time) / MILLIS_PER_DAY).toInt()
                }
            while (units > 0 && !reaches(units)) {
                units--
            }
            while (reaches(units + 1)) {
                units++
            }
            return units
        }

        private const val MILLIS_PER_MINUTE = 60_000L
        private const val MILLIS_PER_HOUR = 60 * MILLIS_PER_MINUTE
        private const val MILLIS_PER_DAY = 24 * MILLIS_PER_HOUR
    }
}

/**
 * How far back a placement count goes, ending now. The same windows as the iOS
 * SDK: an hour, 24 hours, 7 days, one Gregorian calendar month (28 to 31 days),
 * or every placement since install.
 */
internal enum class PlacementCountWindow {
    Hour,
    Day,
    Week,
    Month,
    AllTime,
    ;

    fun startDate(now: Date): Date =
        when (this) {
            Hour -> Date(now.time - HOUR_MILLIS)
            Day -> Date(now.time - 24 * HOUR_MILLIS)
            Week -> Date(now.time - 7 * 24 * HOUR_MILLIS)
            Month ->
                GregorianCalendar()
                    .apply {
                        time = now
                        add(Calendar.MONTH, -1)
                    }.time
            AllTime -> Date(0)
        }

    private companion object {
        const val HOUR_MILLIS = 60 * 60 * 1000L
    }
}

/**
 * How many times the placement was saved in [window], the evaluated placement
 * included, since it is saved before audience filters are checked.
 */
internal suspend fun CoreDataManager.countPlacement(
    name: String,
    window: PlacementCountWindow,
    now: Date = Date(),
): Int {
    if (!CoreDataManager.isSaved(name)) {
        return 0
    }
    return countEventsByNameInPeriod(
        name = name,
        startDate = window.startDate(now),
        endDate = now,
    )
}
