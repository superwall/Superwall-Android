package com.superwall.sdk.network

import com.superwall.sdk.misc.Either
import com.superwall.sdk.misc.retrying
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GeneratedRetryTest {
    @Test
    fun terminalAndTransientStatuses() = runTest {
        for (status in listOf(401, 403, 404, 408, 409, 425, 429, 499, 500, 599, 600)) {
            var attempts = 0
            var retries = 0
            val result = retrying<Int>(2, { retries++ }) {
                attempts++
                if (attempts == 2) Either.Success(200)
                else Either.Failure(NetworkError.fromStatusCode(status))
            }
            val recover = status in setOf(408, 425, 429, 499, 500, 599)
            assertEquals(if (recover) 2 else 1, attempts)
            assertEquals(attempts - 1, retries)
            assertTrue((result is Either.Success) == recover)
        }
    }
}
