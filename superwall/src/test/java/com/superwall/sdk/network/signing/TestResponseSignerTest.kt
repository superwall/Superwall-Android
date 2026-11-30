package com.superwall.sdk.network.signing

import com.superwall.sdk.Given
import com.superwall.sdk.Then
import org.junit.Assert.assertEquals
import org.junit.Test

class TestResponseSignerTest {
    @Test
    fun `the test signer signs what the verifier accepts, and nothing else`() {
        Given("a response signed by the test signer") {
            val signer = TestResponseSigner()
            val context = ResponseVerifier.Context(ResponseVerifier.Endpoint.REDEEM, "pk_1", "abc", "", "n")
            val body = "{}".toByteArray()
            val header = signer.header(context, body)
            val verifier = ResponseVerifier(listOf(ResponseVerifier.TrustedRoot(signer.rootPoint)))
            val now = System.currentTimeMillis() / 1000
            Then("it verifies for that request") {
                assertEquals(ResponseVerifier.Result.Verified, verifier.verify(header, context, body, now))
            }
            Then("and not for another") {
                assertEquals(
                    ResponseVerifier.Result.Failed(ResponseVerifier.Failure.INVALID_SIGNATURE),
                    verifier.verify(header, context.copy(subject = "abd"), body, now),
                )
            }
        }
    }
}
