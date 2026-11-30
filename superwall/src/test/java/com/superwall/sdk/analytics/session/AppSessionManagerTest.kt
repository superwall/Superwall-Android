package com.superwall.sdk.analytics.session

import androidx.lifecycle.LifecycleOwner
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.analytics.internal.trackable.Trackable
import com.superwall.sdk.config.ConfigManager
import com.superwall.sdk.config.ConfigState
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.storage.LocalStorage
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppSessionManagerTest {
    private val storage = mockk<LocalStorage>(relaxed = true)
    private val events = mutableListOf<String>()

    private fun manager(): AppSessionManager {
        val configManager = mockk<ConfigManager>(relaxed = true)
        every { configManager.configState } returns MutableStateFlow<ConfigState>(ConfigState.None)
        return AppSessionManager(
            configManager = configManager,
            storage = storage,
            delegate = mockk(relaxed = true),
            backgroundScope = IOScope(Dispatchers.Unconfined),
            track = { event: Trackable -> events += event.rawName },
            republishAdConsentIfChanged = {},
            flushEvents = { events += "flush" },
        )
    }

    @Test
    fun onStop_tracksAppCloseThenFlushesTheQueue() {
        val manager = manager()

        manager.onStop(mockk<LifecycleOwner>(relaxed = true))

        // As iOS flushes on applicationWillResignActive: the queue is only in memory, so
        // events left in it when the process is frozen or killed are lost.
        assertEquals(listOf(InternalSuperwallEvent.AppClose().rawName, "flush"), events)
    }

    @Test
    fun onStop_endsTheFirstAppOpen() {
        val manager = manager()

        manager.onStop(mockk<LifecycleOwner>(relaxed = true))

        // isFirstAppOpen becomes false after the first background, as on iOS.
        verify(exactly = 1) { storage.recordFirstSessionTracked() }
        assertTrue(manager.appSession.endAt != null)
    }
}
