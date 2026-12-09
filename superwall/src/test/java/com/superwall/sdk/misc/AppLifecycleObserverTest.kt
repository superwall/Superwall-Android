package com.superwall.sdk.misc

import androidx.lifecycle.LifecycleOwner
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppLifecycleObserverTest {
    private val owner = mockk<LifecycleOwner>()

    @Test
    fun `awaitFirstForeground suspends until the app is started`() =
        runTest {
            val observer = AppLifecycleObserver()

            val waiting = async { observer.awaitFirstForeground() }
            runCurrent()
            assertFalse(waiting.isCompleted)

            observer.onStart(owner)
            runCurrent()
            assertTrue(waiting.isCompleted)
        }

    @Test
    fun `awaitFirstForeground returns at once after the app has gone back to the background`() =
        runTest {
            val observer = AppLifecycleObserver()
            observer.onStart(owner)
            observer.onStop(owner)

            val waiting = async { observer.awaitFirstForeground() }
            runCurrent()

            assertTrue(waiting.isCompleted)
            assertTrue(observer.isInBackground.value)
        }
}
