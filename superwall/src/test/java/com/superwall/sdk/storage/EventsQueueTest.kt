package com.superwall.sdk.storage

import android.content.Intent
import android.os.Looper
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.config.ConfigManager
import com.superwall.sdk.config.options.SuperwallOptions
import com.superwall.sdk.misc.Either
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.misc.MainScope
import com.superwall.sdk.models.events.EventData
import com.superwall.sdk.network.Network
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.util.Date

@RunWith(RobolectricTestRunner::class)
class EventsQueueTest {
    @Test
    fun screenOff_flushesTheQueue() {
        val context = RuntimeEnvironment.getApplication()
        val network = mockk<Network>()
        coEvery { network.sendEvents(any()) } returns Either.Success(Unit)
        val configManager = mockk<ConfigManager>(relaxed = true)
        every { configManager.options } returns SuperwallOptions()
        val ioScope = IOScope(Dispatchers.Unconfined)
        val mainScope = MainScope(Dispatchers.Unconfined)
        val queue =
            EventsQueue(
                context = context,
                network = network,
                ioScope = ioScope,
                mainScope = mainScope,
                configManager = configManager,
            )
        runBlocking {
            queue.enqueueAccepted(
                EventData(name = "app_open", parameters = emptyMap(), createdAt = Date()),
                InternalSuperwallEvent.AppOpen(),
            )
        }

        context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        shadowOf(Looper.getMainLooper()).idle()

        coVerify(timeout = 5_000) { network.sendEvents(match { it.events.map { e -> e.name } == listOf("app_open") }) }
        ioScope.cancel()
        mainScope.cancel()
    }
}
