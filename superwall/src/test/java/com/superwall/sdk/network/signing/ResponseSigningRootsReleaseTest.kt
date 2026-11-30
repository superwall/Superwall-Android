package com.superwall.sdk.network.signing

import com.superwall.sdk.Given
import com.superwall.sdk.Then
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Run by the release workflow with `REQUIRE_RESPONSE_SIGNING_ROOTS=1`: a release must embed both
 * response-signing roots, or no signed response can verify. Skipped otherwise, since the roots
 * don't exist until the backend's KMS keys do.
 */
class ResponseSigningRootsReleaseTest {
    @Test
    fun `a release embeds two distinct roots the SDK trusts`() {
        assumeTrue(
            "Only for releases (REQUIRE_RESPONSE_SIGNING_ROOTS=1)",
            System.getenv("REQUIRE_RESPONSE_SIGNING_ROOTS") == "1",
        )
        Given("the embedded roots") {
            Then("both are set, decode as the SDK decodes them, and differ") {
                assertEquals(
                    emptyList<String>(),
                    ResponseSigningRoots.releaseProblems(ResponseSigningRoots.ACTIVE, ResponseSigningRoots.STANDBY),
                )
                assertEquals(2, ResponseSigningRoots.all.size)
            }
        }
    }
}
