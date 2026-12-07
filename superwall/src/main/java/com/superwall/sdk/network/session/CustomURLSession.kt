package com.superwall.sdk.network.session

import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.misc.Either
import com.superwall.sdk.misc.flatMap
import com.superwall.sdk.misc.map
import com.superwall.sdk.misc.retrying
import com.superwall.sdk.network.NetworkError
import com.superwall.sdk.network.NetworkRequestData
import com.superwall.sdk.network.RequestExecutor
import com.superwall.sdk.network.RequestResult
import com.superwall.sdk.network.authHeader
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class CustomHttpUrlConnection(
    val json: Json,
    val requestExecutor: RequestExecutor,
    val interceptors: List<(RequestResult) -> RequestResult> = emptyList(),
) {
    /**
     * Sends the request, retrying it up to [retryCount] times.
     *
     * [timeout] is a deadline over every attempt and the waits between them, as on iOS. When it
     * passes, the request in flight is disconnected and [NetworkError.Timeout] is returned. Each
     * attempt's own connect and read timeout is then a second longer than the deadline (at most
     * 60 s): one as long as the deadline would end the attempt at the same moment, and it would
     * fail with the socket's error or be retried; and a connect that disconnecting can't stop
     * still ends soon after the deadline.
     */
    @Throws(NetworkError::class)
    suspend inline fun <reified Response : @Serializable Any> request(
        crossinline buildRequestData: suspend () -> NetworkRequestData<Response>,
        retryCount: Int,
        noinline isRetryingCallback: (suspend () -> Unit)? = null,
        timeout: Duration? = null,
    ): Either<Response, NetworkError> {
        if (timeout == null) {
            return requestWithRetries(buildRequestData, retryCount, isRetryingCallback)
        }
        return withTimeoutOrNull(timeout) {
            requestWithRetries(
                { buildRequestData().withAttemptTimeout(attemptTimeoutUnder(timeout)) },
                retryCount,
                isRetryingCallback,
            )
        } ?: Either.Failure(NetworkError.Timeout)
    }

    /** The connect and read timeout of each attempt of a request with [deadline]. */
    @PublishedApi
    internal fun attemptTimeoutUnder(deadline: Duration): Duration = minOf(deadline + 1.seconds, 60.seconds)

    @PublishedApi
    internal suspend inline fun <reified Response : @Serializable Any> requestWithRetries(
        crossinline buildRequestData: suspend () -> NetworkRequestData<Response>,
        retryCount: Int,
        noinline isRetryingCallback: (suspend () -> Unit)?,
    ): Either<Response, NetworkError> =
        retrying(
            maxRetryCount = retryCount,
            isRetryingCallback = isRetryingCallback,
        ) {
            val requestData = buildRequestData()
            requestExecutor
                .execute(requestData)
                .map {
                    if (interceptors.isNotEmpty()) {
                        interceptors.fold(it, { res, interceptor -> interceptor(res) })
                    } else {
                        it
                    }
                }.flatMap {
                    try {
                        Either.Success(
                            this.json.decodeFromString<Response>(
                                // A UTF-8 byte order mark is valid before JSON, and iOS's
                                // decoder accepts one, but kotlinx.serialization doesn't.
                                it.responseMessage.removePrefix("\uFEFF"),
                            ),
                        )
                    } catch (e: Throwable) {
                        e.printStackTrace()
                        Logger.debug(
                            LogLevel.error,
                            LogScope.network,
                            "Request Error",
                            mapOf(
                                "request" to it.toString(),
                                "api_key" to it.authHeader(),
                                "url" to (requestData.url?.toString() ?: "unknown"),
                                "message" to "Unable to decode response to type ${Response::class.simpleName} - ${e.message}",
                                "info" to it.responseMessage,
                                "request_duration" to it.duration,
                            ),
                        )
                        Either.Failure(NetworkError.Decoding(e))
                    }
                }
        }
}
