package com.superwall.sdk.network

import com.superwall.sdk.Given
import com.superwall.sdk.Then
import com.superwall.sdk.When
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.Executors
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class)
class RequestExecutorTest {
    @Test
    fun `execute runs off the caller's dispatcher`() =
        runBlocking {
            Given("a request executor with a dedicated io context") {
                var ioThread: Thread? = null
                val ioDispatcher =
                    Executors
                        .newSingleThreadExecutor { Thread(it, "test-io").also { t -> ioThread = t } }
                        .asCoroutineDispatcher()
                var headersThread: Thread? = null
                val executor =
                    RequestExecutor(ioContext = ioDispatcher) { _, _ ->
                        headersThread = Thread.currentThread()
                        emptyMap()
                    }
                val requestData =
                    NetworkRequestData<Any>(
                        factory = { _, _ -> emptyMap() },
                        timeout = 1.seconds,
                    )

                When("execute is called from a caller dispatcher") {
                    val callerContext = newSingleThreadContext("caller")
                    val callerThread =
                        withContext(callerContext) {
                            executor.execute(requestData)
                            Thread.currentThread()
                        }

                    Then("the request work runs on the io context, not the caller's thread") {
                        assertNotNull(headersThread)
                        assertEquals(ioThread, headersThread)
                        assertNotEquals(callerThread, headersThread)
                    }
                    callerContext.close()
                    ioDispatcher.close()
                }
            }
        }

    @Test
    fun `a request cancelled before its connection exists doesn't wait for the socket timeout`() =
        runBlocking {
            Given("a server that accepts a connection and never answers") {
                ServerSocket(0).use { server ->
                    val executor =
                        RequestExecutor { _, _ ->
                            // The cancellation watcher is already running and the connection
                            // isn't made yet, so the watcher finds nothing to disconnect.
                            currentCoroutineContext().cancel()
                            mapOf("Authorization" to "Bearer test")
                        }
                    val requestData =
                        NetworkRequestData<Any>(
                            url = URI("http://127.0.0.1:${server.localPort}/"),
                            factory = { _, _ -> emptyMap() },
                            timeout = 10.seconds,
                        )

                    When("the request is cancelled while its headers are built") {
                        val started = System.nanoTime()
                        val result = runCatching { executor.execute(requestData) }
                        val elapsedMillis = (System.nanoTime() - started) / 1_000_000

                        Then("it ends as cancelled without sending the request") {
                            assertTrue(result.exceptionOrNull() is CancellationException)
                            assertTrue("Took $elapsedMillis ms, as long as the socket timeout", elapsedMillis < 5_000)
                        }
                    }
                }
            }
        }
}
