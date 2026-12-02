package com.superwall.sdk.analytics.session

import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.config.ConfigManager
import com.superwall.sdk.config.ConfigState
import com.superwall.sdk.misc.IOScope
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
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
}
