package com.superwall.sdk.identity

import com.superwall.sdk.network.JsonFactory
import com.superwall.sdk.storage.UserAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.net.URL
import java.util.Date

/** `setUserAttributes` sanitising and saving attributes as iOS does. */
class CleanAttributesTest {
    private fun roundTrip(attributes: Map<String, Any>): Map<String, Any> {
        val json = JsonFactory.JSON
        return json.decodeFromString(UserAttributes.serializer, json.encodeToString(UserAttributes.serializer, attributes))
    }

    @Test
    fun `dates and urls become strings`() {
        val cleaned =
            cleanAttributes(
                mapOf(
                    "signedUpAt" to Date(1700000000123),
                    "site" to URL("https://superwall.com/a?b=c"),
                    "page" to URI("https://superwall.com/p"),
                ),
            )

        assertEquals("2023-11-14T22:13:20.123Z", cleaned["signedUpAt"])
        assertEquals("https://superwall.com/a?b=c", cleaned["site"])
        assertEquals("https://superwall.com/p", cleaned["page"])
    }

    @Test
    fun `values that can't be represented as JSON are dropped`() {
        val cleaned =
            cleanAttributes(
                mapOf(
                    "nan" to Double.NaN,
                    "inf" to Float.POSITIVE_INFINITY,
                    "object" to Any(),
                    "listWithObject" to listOf(1, Any()),
                    "ok" to 1.5,
                    "removed" to null,
                ),
            )

        assertEquals(setOf("ok", "removed"), cleaned.keys)
        assertNull(cleaned["removed"])
    }

    @Test
    fun `an invalid email is sent as null`() {
        assertNull(cleanAttributes(mapOf("email" to "none"))["email"])
        assertTrue(cleanAttributes(mapOf("email" to "none")).containsKey("email"))
        assertNull(cleanAttributes(mapOf("email" to "a@b.co\n"))["email"])
        assertEquals("a@b.co", cleanAttributes(mapOf("email" to "a@b.co"))["email"])
        assertEquals(42, cleanAttributes(mapOf("email" to 42))["email"])
    }

    @Test
    fun `attributes with a date survive a restart`() {
        val merged =
            IdentityLogic.mergeAttributes(
                cleanAttributes(mapOf("name" to "n", "signedUpAt" to Date(1700000000000))),
                mapOf("aliasId" to "a", "seed" to 1),
                "X",
            )

        val restored = roundTrip(merged)

        assertEquals(merged.keys, restored.keys)
        assertEquals("2023-11-14T22:13:20.000Z", restored["signedUpAt"])
    }

    @Test
    fun `nulls inside lists and maps are kept when saved`() {
        val restored = roundTrip(mapOf("list" to listOf(1, null), "map" to mapOf("a" to null, "b" to 2)))

        assertEquals(listOf(1, null), restored["list"])
        assertEquals(mapOf("a" to null, "b" to 2), restored["map"])
    }

    @Test
    fun `attributes saved with an unsupported value by an earlier version still load`() {
        val json = JsonFactory.JSON
        val saved = """{"name":"n","signedUpAt":null,"seed":3}"""

        val restored = json.decodeFromString(UserAttributes.serializer, saved)

        assertEquals(mapOf("name" to "n", "seed" to 3), restored)
    }

    @Test
    fun `an unsupported value is left out when saving instead of failing the write`() {
        val restored = roundTrip(mapOf("name" to "n", "nan" to Double.NaN, "date" to Date()))

        assertEquals(mapOf("name" to "n"), restored)
        assertFalse(restored.containsKey("nan"))
    }
}
