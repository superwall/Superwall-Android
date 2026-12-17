package com.superwall.sdk.network.session

import com.superwall.sdk.network.GeneratedRetry
import com.superwall.sdk.network.NetworkError
import kotlin.math.pow
import kotlin.random.Random

object TaskRetryLogic {
    fun delay(
        attempt: Int,
        maxRetries: Int,
    ): Long? {
        if (attempt > maxRetries) {
            return null
        }
        val jitter = Random.nextDouble(0.0, 1.0)
        val initialDelay = 5.0
        val multiplier = 1.0
        val attemptRatio = attempt.toDouble() / maxRetries.toDouble()
        val delay = initialDelay.pow(multiplier + attemptRatio) + jitter

        return (delay * 1000).toLong()
    }

    /**
     * Whether a status code can succeed when the request is sent again: a server error, or
     * 408, 425, 429 or 499. Matches iOS's `Task.retrying`.
     */
    fun isRetryableStatus(statusCode: Int): Boolean =
        GeneratedRetry.isTransient(statusCode)

    /**
     * Whether sending the request again can't change the result, so retrying it only delays
     * the failure: a status that isn't retryable (an invalid API key, a missing resource), or
     * a response that couldn't be decoded. Transport failures and timeouts are retried.
     */
    fun isTerminal(error: Throwable): Boolean =
        when (error) {
            is NetworkError.Http -> !isRetryableStatus(error.statusCode)
            is NetworkError.NotAuthenticated,
            is NetworkError.NotFound,
            is NetworkError.Decoding,
            is NetworkError.InvalidUrl,
            -> true
            else -> false
        }
}
