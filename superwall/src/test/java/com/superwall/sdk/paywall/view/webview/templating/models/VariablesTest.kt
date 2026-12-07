package com.superwall.sdk.paywall.view.webview.templating.models

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertTrue
import org.junit.Test

class VariablesTest {
    @Test
    fun `the SDK's own objects leave out a field with no value and other nested nulls stay`() {
        val device =
            mapOf(
                "activeEntitlementObjects" to
                    listOf(mapOf("identifier" to "pro", "expiresAt" to null, "productIds" to listOf("a", null))),
                "customerInfo" to
                    mapOf("userId" to "u", "entitlements" to listOf(mapOf("identifier" to "pro", "willRenew" to null))),
                "fromTheServer" to mapOf("n" to null),
            )

        val variables =
            Variables(
                products = null,
                params = mapOf("m" to mapOf("n" to null)),
                userAttributes = mapOf("prefs" to mapOf("lang" to null)),
                templateDeviceDictionary = device.withoutUnknownFieldsOfSdkObjects(),
            )
        val encoded = Json.encodeToString(variables.templated())

        assertTrue(encoded, encoded.contains(""""activeEntitlementObjects":[{"identifier":"pro","productIds":["a",null]}]"""))
        assertTrue(encoded, encoded.contains(""""customerInfo":{"userId":"u","entitlements":[{"identifier":"pro"}]}"""))
        assertTrue(encoded, encoded.contains(""""fromTheServer":{"n":null}"""))
        assertTrue(encoded, encoded.contains(""""user":{"prefs":{"lang":null}}"""))
        assertTrue(encoded, encoded.contains(""""params":{"m":{"n":null}}"""))
    }
}
