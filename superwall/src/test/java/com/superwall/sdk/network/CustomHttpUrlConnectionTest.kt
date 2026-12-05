package com.superwall.sdk.network

import com.superwall.sdk.misc.Either
import com.superwall.sdk.network.session.CustomHttpUrlConnection
import com.superwall.sdk.network.session.TaskRetryLogic
import io.mockk.coEvery
import io.mockk.spyk
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class Probe(
    val ok: Boolean,
)

/**
 * Runs CustomHttpUrlConnection and RequestExecutor against a real local server: which failures
 * are retried, the deadline, and giving up on a server that doesn't answer.
 */
class CustomHttpUrlConnectionTest {
    private class Route(
        val status: Int,
        val body: String,
        val delayMs: Long,
    )

    private val routes = ConcurrentHashMap<String, Route>()
    private val hits = ConcurrentHashMap<String, AtomicInteger>()
    private lateinit var server: ServerSocket
    private val pool = Executors.newCachedThreadPool()

    private fun respond(
        path: String,
        status: Int,
        body: String,
        delayMs: Long = 0,
    ) {
        routes[path] = Route(status, body, delayMs)
    }

    // A minimal HTTP/1.1 server: one request per connection.
    private fun serve(socket: Socket) {
        socket.use {
            val reader = socket.getInputStream().bufferedReader()
            val requestLine = reader.readLine() ?: return
            while (reader.readLine()?.isNotEmpty() == true) {
                // Skip the headers.
            }
            val path = requestLine.split(" ")[1].removePrefix("/").substringBefore("?")
            hits.getOrPut(path) { AtomicInteger() }.incrementAndGet()
            val route = routes[path] ?: Route(404, "", 0)
            Thread.sleep(route.delayMs)
            val body = route.body.toByteArray()
            val head = "HTTP/1.1 ${route.status} X\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().apply {
                write(head.toByteArray())
                write(body)
                flush()
            }
        }
    }

    @Before
    fun startServer() {
        server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        pool.execute {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                pool.execute { runCatching { serve(socket) } }
            }
        }
        respond("unauthorized", 401, "")
        respond("not-found", 404, "")
        respond("forbidden", 403, "{}")
        respond("undecodable", 200, "{\"ok\":null}")
        respond("bom", 200, "\uFEFF{\"ok\":true}")
        respond("hang", 200, "{\"ok\":true}", delayMs = 3_000)
    }

    @After
    fun stopServer() {
        server.close()
        pool.shutdownNow()
    }

    private val connection =
        CustomHttpUrlConnection(
            json = JsonFactory.JSON,
            requestExecutor = RequestExecutor { _, _ -> mapOf("Authorization" to "Bearer pk_test") },
        )

    private suspend fun get(
        path: String,
        retryCount: Int = 2,
        timeout: Duration? = null,
        onRetry: () -> Unit = {},
    ): Either<Probe, NetworkError> =
        connection.request<Probe>(
            buildRequestData = {
                NetworkRequestData(
                    url = URI("http://127.0.0.1:${server.localPort}/$path"),
                    factory = { _, _ -> emptyMap() },
                    timeout = timeout,
                )
            },
            retryCount = retryCount,
            isRetryingCallback = { onRetry() },
            timeout = timeout,
        )

    @Test
    fun `requests that can't succeed fail after one attempt, with a typed error`() =
        runBlocking {
            val retries = AtomicInteger()
            val unauthorized = get("unauthorized") { retries.incrementAndGet() }
            val notFound = get("not-found") { retries.incrementAndGet() }
            val forbidden = get("forbidden") { retries.incrementAndGet() }
            val undecodable = get("undecodable") { retries.incrementAndGet() }

            assertTrue(unauthorized.getThrowable() is NetworkError.NotAuthenticated)
            assertTrue(notFound.getThrowable() is NetworkError.NotFound)
            assertEquals(403, (forbidden.getThrowable() as NetworkError.Http).statusCode)
            assertTrue(undecodable.getThrowable() is NetworkError.Decoding)
            for (path in listOf("unauthorized", "not-found", "forbidden", "undecodable")) {
                assertEquals("$path is sent once", 1, hits[path]?.get())
            }
            assertEquals(0, retries.get())
        }

    @Test
    fun `a body starting with a byte order mark decodes`() =
        runBlocking {
            assertEquals(Probe(true), get("bom").getSuccess())
        }

    @Test
    fun `a caller's withTimeout gives up on a server that doesn't answer`() =
        runBlocking {
            val start = System.nanoTime()
            val timedOut =
                try {
                    withTimeout(500) { get("hang", retryCount = 0) }
                    false
                } catch (_: TimeoutCancellationException) {
                    true
                }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            assertTrue(timedOut)
            assertTrue("Gave up after ${elapsedMs}ms, not when the server answered", elapsedMs < 2_000)
        }

    @Test
    fun `withTimeout gives up on a hanging server when the io context has one thread`() =
        runBlocking {
            val ioThread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val singleThreaded =
                CustomHttpUrlConnection(
                    json = JsonFactory.JSON,
                    requestExecutor =
                        RequestExecutor(ioContext = ioThread) { _, _ -> mapOf("Authorization" to "Bearer pk_test") },
                )
            val start = System.nanoTime()
            val timedOut =
                try {
                    withTimeout(500) {
                        singleThreaded.request<Probe>(
                            buildRequestData = {
                                NetworkRequestData(
                                    url = URI("http://127.0.0.1:${server.localPort}/hang"),
                                    factory = { _, _ -> emptyMap() },
                                    timeout = null,
                                )
                            },
                            retryCount = 0,
                        )
                    }
                    false
                } catch (_: TimeoutCancellationException) {
                    true
                }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            ioThread.close()
            assertTrue(timedOut)
            assertTrue("Gave up after ${elapsedMs}ms, not when the server answered", elapsedMs < 2_000)
        }

    @Test
    fun `timeout is one deadline over every attempt`() =
        runBlocking {
            val start = System.nanoTime()
            val result = get("hang", retryCount = 3, timeout = 400.milliseconds)
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            assertTrue(result.getThrowable() is NetworkError.Timeout)
            assertTrue("Took ${elapsedMs}ms", elapsedMs < 2_000)
        }

    @Test
    fun `under a deadline, an attempt's own timeout is longer than the deadline`() =
        runBlocking {
            // An attempt that timed out at the deadline would race it: the request would fail
            // with the socket's error, or be retried, instead of timing out.
            val sent = mutableListOf<Duration?>()
            val executor = spyk(RequestExecutor { _, _ -> mapOf("Authorization" to "Bearer pk_test") })
            coEvery { executor.execute(any()) } coAnswers {
                sent.add(firstArg<NetworkRequestData<*>>().timeout)
                callOriginal()
            }
            val connection = CustomHttpUrlConnection(json = JsonFactory.JSON, requestExecutor = executor)
            for ((deadline, attempt) in listOf(
                1.seconds to 2.seconds,
                10.seconds to 11.seconds,
                120.seconds to 60.seconds,
            )) {
                sent.clear()
                connection.request<Probe>(
                    buildRequestData = {
                        NetworkRequestData(
                            url = URI("http://127.0.0.1:${server.localPort}/forbidden"),
                            factory = { _, _ -> emptyMap() },
                            timeout = deadline,
                        )
                    },
                    retryCount = 0,
                    timeout = deadline,
                )
                assertEquals("deadline $deadline", listOf<Duration?>(attempt), sent)
            }
        }

    @Test
    fun `a response slower than the deadline times out after one attempt, with no retry`() =
        runBlocking {
            // The answer comes after 3 s, the deadline is 1 s and each attempt's own timeout 2 s.
            for (retryCount in listOf(0, 1)) {
                hits.clear()
                val retries = AtomicInteger()
                val result = get("hang", retryCount = retryCount, timeout = 1.seconds) { retries.incrementAndGet() }
                assertTrue("retryCount $retryCount: ${result.getThrowable()}", result.getThrowable() is NetworkError.Timeout)
                assertEquals("retryCount $retryCount: retry callbacks", 0, retries.get())
                assertEquals("retryCount $retryCount: sent once", 1, hits["hang"]?.get())
            }
        }

    @Test
    fun `only server errors, rate limits and transport failures are retried`() {
        val retryable = listOf(408, 425, 429, 499, 500, 502, 503, 599)
        val terminal = listOf(400, 401, 402, 403, 404, 405, 409, 410, 418, 422, 426, 451)
        retryable.forEach { assertFalse("$it", TaskRetryLogic.isTerminal(NetworkError.fromStatusCode(it))) }
        terminal.forEach { assertTrue("$it", TaskRetryLogic.isTerminal(NetworkError.fromStatusCode(it))) }
        assertTrue(TaskRetryLogic.isTerminal(NetworkError.Decoding()))
        assertFalse(TaskRetryLogic.isTerminal(NetworkError.Unknown(java.io.IOException("reset"))))
        assertFalse(TaskRetryLogic.isTerminal(NetworkError.Timeout))
    }
}
