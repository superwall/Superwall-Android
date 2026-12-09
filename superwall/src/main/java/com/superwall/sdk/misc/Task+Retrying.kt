package com.superwall.sdk.misc

import com.superwall.sdk.network.NetworkError
import com.superwall.sdk.network.session.TaskRetryLogic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

suspend fun <T> retryOrNull(
    maxRetries: Int,
    delayMs: (attempt: Int) -> Long = { (it + 1) * 1000L },
    operation: suspend () -> T,
): T? {
    repeat(maxRetries) { attempt ->
        try {
            return operation()
        } catch (_: Throwable) {
            if (attempt < maxRetries - 1) delay(delayMs(attempt))
        }
    }
    return null
}

/**
 * Runs [operation], and runs it again after a backoff while it fails, up to [maxRetryCount]
 * more times. A failure that another attempt can't change (see [TaskRetryLogic.isTerminal]),
 * such as a 401 or a response that can't be decoded, is returned straight away, as on iOS.
 */
suspend fun <T> retrying(
    maxRetryCount: Int,
    isRetryingCallback: (suspend () -> Unit)?,
    operation: suspend () -> Either<T, NetworkError>,
): Either<T, NetworkError> {
    var attempt = 0
    while (true) {
        val result =
            try {
                operation()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Either.Failure(e as? NetworkError ?: NetworkError.Unknown(e))
            }
        if (result is Either.Success) return result
        val error = (result as Either.Failure).error
        if (attempt >= maxRetryCount || TaskRetryLogic.isTerminal(error)) return result
        currentCoroutineContext().ensureActive()
        isRetryingCallback?.invoke()
        val delayTime = TaskRetryLogic.delay(attempt, maxRetryCount) ?: return result
        delay(delayTime)
        attempt++
    }
}
