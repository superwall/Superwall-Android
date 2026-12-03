package com.superwall.sdk.network.device

import org.junit.Assert.assertEquals
import org.junit.Test

/** `appVersionPadded` and `sdkVersionPadded`, which must match iOS's `makePaddedVersion`. */
class PaddedVersionTest {
    @Test
    fun `versions are padded as on iOS`() {
        val cases =
            mapOf(
                "1.2.3" to "001.002.003",
                "1.2.3-beta.4" to "001.002.003-beta.004",
                "10.12345.0" to "010.12345.000",
                "" to "",
                "-" to "",
                "-beta" to "000",
                "1..2" to "001.002",
                ".1" to "001",
                "1." to "001",
                "1--2" to "001-2",
                "1.2.3-" to "001.002.003",
                "1.2.3-.1" to "001.002.003-1",
                "-1.2" to "001.002",
                "1.-2.3" to "001-2.003",
                "0-.10" to "000-10",
                "99..2.99" to "099.002.099",
                "1-." to "001",
                // Numbers that don't fit in 32 bits keep their value, as iOS now does.
                "2147483648.0.0" to "2147483648.000.000",
                "1.2.3-beta.99999999999" to "001.002.003-beta.99999999999",
                // Only ASCII digits are numbers, as in Swift's `Int(_:)`.
                "١.٢.٣" to "000.000.000",
                // Too big for 64 bits.
                "99999999999999999999.1" to "000.001",
            )
        for ((version, padded) in cases) {
            assertEquals("\"$version\"", padded, version.asPadded())
        }
    }
}
