package com.superwall.sdk.storage.core_data

import android.content.Context
import com.superwall.sdk.models.config.ComputedPropertyRequest
import com.superwall.sdk.models.config.ComputedPropertyRequest.ComputedPropertyRequestType
import com.superwall.sdk.models.events.EventData
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * `track()` saves its placement without waiting, then audience filters are
 * checked. Reads must see a save that was queued before them.
 */
@RunWith(RobolectricTestRunner::class)
class CoreDataManagerPendingWritesTest {
    private lateinit var coreDataManager: CoreDataManager
    private val release = CountDownLatch(1)

    @Before
    fun setUp() {
        val context: Context = RuntimeEnvironment.getApplication()
        coreDataManager = CoreDataManager(context)
        coreDataManager.deleteAllEntities()
    }

    @After
    fun tearDown() {
        release.countDown()
    }

    /** Holds the lane that saves placements until the test releases it. */
    private fun holdTheSaveLane() {
        val holding = CountDownLatch(1)
        coreDataManager.saveEventData(EventData(name = "blocker", parameters = emptyMap(), createdAt = Date())) {
            holding.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        holding.await(5, TimeUnit.SECONDS)
    }

    private fun releaseAfter(millis: Long) {
        Thread {
            Thread.sleep(millis)
            release.countDown()
        }.start()
    }

    @Test
    fun countSeesAPlacementWhoseSaveIsStillQueued() {
        holdTheSaveLane()
        coreDataManager.saveEventData(EventData(name = "opened", parameters = emptyMap(), createdAt = Date()))
        releaseAfter(300)

        val count =
            runBlocking {
                coreDataManager.getComputedPropertySinceEvent(
                    null,
                    ComputedPropertyRequest(ComputedPropertyRequestType.PLACEMENTS_SINCE_INSTALL, "opened"),
                )
            }

        assertEquals(1, count)
    }

    @Test
    fun timeSinceSeesAPlacementWhoseSaveIsStillQueued() {
        holdTheSaveLane()
        coreDataManager.saveEventData(EventData(name = "opened", parameters = emptyMap(), createdAt = Date()))
        releaseAfter(300)

        val minutes =
            runBlocking {
                coreDataManager.getComputedPropertySinceEvent(
                    null,
                    ComputedPropertyRequest(ComputedPropertyRequestType.MINUTES_SINCE, "opened"),
                )
            }

        assertNotNull(minutes)
        assertEquals(0, minutes)
    }
}
