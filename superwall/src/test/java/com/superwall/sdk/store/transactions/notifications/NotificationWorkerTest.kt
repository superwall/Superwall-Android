package com.superwall.sdk.store.transactions.notifications

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class NotificationWorkerTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val notificationManager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @Before
    fun setup() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @Test
    fun `notifications with different IDs are shown side by side`() {
        // Given two trial reminders, e.g. from two paywalls
        // When both fire
        assertEquals(ListenableWorker.Result.success(), fire(id = "car_trial", title = "Car trial ends tomorrow"))
        assertEquals(ListenableWorker.Result.success(), fire(id = "moto_trial", title = "Moto trial ends tomorrow"))

        // Then both stay in the notification shade
        val shown = shadowOf(notificationManager).allNotifications
        assertEquals(2, shown.size)
    }

    @Test
    fun `notification posted again with the same ID replaces itself`() {
        // Given a reminder that was shown
        fire(id = "trial", title = "Trial ends tomorrow")

        // When it fires again
        fire(id = "trial", title = "Trial ends tomorrow")

        // Then it is shown once
        assertEquals(1, shadowOf(notificationManager).allNotifications.size)
    }

    @Test
    fun `nothing is shown without the permission`() {
        // Given the notification permission is denied
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        // When a reminder fires
        val result = fire(id = "trial", title = "Trial ends tomorrow")

        // Then the work fails and nothing is shown
        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals(0, shadowOf(notificationManager).allNotifications.size)
    }

    private fun fire(
        id: String,
        title: String,
    ): ListenableWorker.Result {
        val params =
            mockk<WorkerParameters>(relaxed = true) {
                every { inputData } returns workDataOf("id" to id, "title" to title, "body" to "Reminder")
            }
        return NotificationWorker(app, params).doWork()
    }
}
