package com.superwall.sdk.network

import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.misc.Either
import com.superwall.sdk.network.NetworkRequestData.HttpMethod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * The connect and read timeout of a request that sets none, as URLSession's default on iOS.
 * Without one, a server or middlebox that never answers would hold the request, and everything
 * waiting on it, forever.
 */
private val DEFAULT_TIMEOUT = 60.seconds

class RequestExecutor(
    // HttpURLConnection is blocking, so requests always run on this context regardless
    // of the caller's dispatcher. This keeps every network-backed suspend API main-safe.
    private val ioContext: CoroutineContext = Dispatchers.IO,
    val buildHeaders: suspend (isForDebugging: Boolean, requestId: String) -> Map<String, String>,
) {
    /**
     * Sends the request. Cancelling the calling coroutine disconnects the connection, so a
     * caller's `withTimeout` gives up on a server that doesn't answer when it expires, rather
     * than when the socket times out.
     */
    suspend fun execute(requestData: NetworkRequestData<*>): Either<RequestResult, NetworkError> =
        withContext(ioContext) {
            val activeConnection = AtomicReference<HttpURLConnection?>()
            // The request blocks this thread, so disconnecting from another one is the only way
            // to stop it. Disconnecting makes the blocked read throw. The watcher is unconfined,
            // so it disconnects on the thread that cancels: on ioContext it would wait behind the
            // blocked request for a free thread, which a single-thread or saturated context
            // never has before the socket times out.
            val disconnectOnCancel =
                launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        activeConnection.get()?.disconnect()
                    }
                }
            try {
                executeBlocking(requestData) { activeConnection.set(it) }
            } finally {
                activeConnection.set(null)
                disconnectOnCancel.cancel()
            }
        }

    private suspend fun executeBlocking(
        requestData: NetworkRequestData<*>,
        onConnection: (HttpURLConnection) -> Unit,
    ): Either<RequestResult, NetworkError> {
        try {
            val headers = buildHeaders(requestData.isForDebugging, requestData.requestId)
            // Read from the headers rather than the connection: some HttpURLConnection
            // implementations hide Authorization from getRequestProperty.
            val auth =
                headers["Authorization"]
                    ?: return Either.Failure(NetworkError.NotAuthenticated())
            val request =
                try {
                    requestData.buildRequest(headers)
                } catch (e: Throwable) {
                    return Either.Failure(NetworkError.Unknown(e))
                } ?: return Either.Failure(NetworkError.InvalidUrl())
            onConnection(request)
            // Cancelled before the connection was published: the watcher has already run and
            // found nothing to disconnect, so starting the request now would block this thread
            // until the socket times out.
            if (!currentCoroutineContext().isActive) {
                request.disconnect()
                return Either.Failure(NetworkError.Unknown(CancellationException("The request was cancelled")))
            }

            Logger.debug(
                LogLevel.debug,
                LogScope.network,
                "Request Started",
                mapOf(
                    "url" to (request.url?.toString() ?: "unknown"),
                ),
            )

            val startTime = System.currentTimeMillis()
            val responseCode: Int =
                try {
                    requestData.components?.bodyData?.let { body ->
                        request.outputStream.use { it.write(body) }
                    }
                    request.responseCode
                } catch (e: Throwable) {
                    Logger.debug(
                        LogLevel.error,
                        LogScope.network,
                        "Request failed - ${request.url?.toString()} - ${e.message}",
                        error = e,
                    )
                    request.disconnect()
                    return Either.Failure(NetworkError.Unknown(e))
                }

            val responseMessage: String
            when (responseCode) {
                in 200..299 -> {
                    responseMessage = request.inputStream.bufferedReader().use { it.readText() }
                    request.disconnect()
                }
                HttpURLConnection.HTTP_MOVED_PERM, HttpURLConnection.HTTP_MOVED_TEMP, HttpURLConnection.HTTP_SEE_OTHER -> {
                    val location = request.getHeaderField("Location")
                    request.disconnect()
                    if (location == null) {
                        return Either.Failure(NetworkError.fromStatusCode(responseCode))
                    }
                    return executeBlocking(requestData.copyWithUrl(URI(location)), onConnection)
                }
                else -> {
                    val requestId = request.getHeaderField("x-request-id") ?: "unknown"
                    Logger.debug(
                        LogLevel.error,
                        LogScope.network,
                        when (responseCode) {
                            HttpURLConnection.HTTP_UNAUTHORIZED -> "Unable to Authenticate"
                            HttpURLConnection.HTTP_NOT_FOUND -> "Not Found"
                            else -> "Request failed : $responseCode"
                        },
                        mapOf(
                            "request" to request.toString(),
                            "api_key" to auth,
                            "url" to (request.url?.toString() ?: "unknown"),
                            "request_id" to requestId,
                            "request_duration" to (System.currentTimeMillis() - startTime) / 1000.0,
                        ),
                    )
                    request.disconnect()
                    return Either.Failure(NetworkError.fromStatusCode(responseCode))
                }
            }

            val requestDuration = (System.currentTimeMillis() - startTime) / 1000.0
            val requestId = request.getHeaderField("x-request-id") ?: "unknown"

            Logger.debug(
                LogLevel.debug,
                LogScope.network,
                "Request Completed",
                mapOf(
                    "request" to request.toString(),
                    "api_key" to auth,
                    "url" to (request.url?.toString() ?: "unknown"),
                    "request_id" to requestId,
                    "request_duration" to requestDuration,
                ),
            )
            return Either.Success(
                RequestResult(
                    requestId,
                    responseCode,
                    responseMessage,
                    requestDuration,
                    headers,
                ),
            )
        } catch (e: Throwable) {
            return Either.Failure(NetworkError.Unknown(e))
        }
    }

    private fun <T : @Serializable Any> NetworkRequestData<T>.buildRequest(headers: Map<String, String>): HttpURLConnection? {
        val url: URL =
            if (components != null) {
                URL(UrlEncoding.url(components))
            } else if (this.url != null) {
                this.url.toURL()
            } else {
                return null
            }

        val connection = url.openConnection() as HttpURLConnection
        headers.forEach { header ->
            connection.setRequestProperty(header.key, header.value)
        }

        connection.doOutput = method.method == HttpMethod.POST.method
        if (components?.bodyData != null) {
            connection.doInput = true
        }
        // 0 would wait for a server that never answers forever, so a sub-millisecond timeout
        // is rounded up rather than down.
        val timeoutMillis =
            (timeout ?: DEFAULT_TIMEOUT).inWholeMilliseconds.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
        connection.connectTimeout = timeoutMillis
        connection.readTimeout = timeoutMillis
        connection.requestMethod = method.method

        return connection
    }
}
