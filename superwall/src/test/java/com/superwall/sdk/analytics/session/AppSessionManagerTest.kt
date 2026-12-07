package com.superwall.sdk.analytics.session

import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.config.ConfigManager
import com.superwall.sdk.config.ConfigState
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.storage.LocalStorage
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppSessionManagerTest {
    @Test
    fun onStop_flushesTheEventsQueueAfterTrackingAppClose() {
        val calls = mutableListOf<String>()
        val configManager = mockk<ConfigManager>(relaxed = true)
        every { configManager.configState } returns MutableStateFlow(ConfigState.None)
        val scope = IOScope(Dispatchers.Unconfined)
        val manager =
            AppSessionManager(
                configManager = configManager,
                storage = mockk(relaxed = true),
                delegate = mockk(relaxed = true),
                backgroundScope = scope,
                track = { calls += it.rawName },
                republishAdConsentIfChanged = {},
                flushEvents = { calls += "flush" },
            )

        manager.onStop(mockk(relaxed = true))

        assertEquals(listOf(InternalSuperwallEvent.AppClose().rawName, "flush"), calls)
        scope.cancel()
    }

    @Test
    fun onStop_endsTheFirstAppOpen() {
        val storage = mockk<LocalStorage>(relaxed = true)
        val configManager = mockk<ConfigManager>(relaxed = true)
        every { configManager.configState } returns MutableStateFlow(ConfigState.None)
        val scope = IOScope(Dispatchers.Unconfined)
        val manager =
            AppSessionManager(
                configManager = configManager,
                storage = storage,
                delegate = mockk(relaxed = true),
                backgroundScope = scope,
                track = {},
                republishAdConsentIfChanged = {},
                flushEvents = {},
            )

        manager.onStop(mockk(relaxed = true))

        // isFirstAppOpen becomes false after the first background, as on iOS.
        verify(exactly = 1) { storage.recordFirstSessionTracked() }
        assertTrue(manager.appSession.endAt != null)
        scope.cancel()
    }
}
