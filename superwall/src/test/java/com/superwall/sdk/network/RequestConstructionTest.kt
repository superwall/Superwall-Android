package com.superwall.sdk.network

import com.superwall.sdk.config.options.SuperwallOptions
import com.superwall.sdk.dependencies.ApiFactory
import com.superwall.sdk.misc.Either
import com.superwall.sdk.models.config.Config
import com.superwall.sdk.models.config.LocalizationConfig
import com.superwall.sdk.models.entitlements.Entitlement
import com.superwall.sdk.models.entitlements.SubscriptionStatus
import com.superwall.sdk.models.entitlements.headerValue
import com.superwall.sdk.network.device.identifier
import com.superwall.sdk.network.session.CustomHttpUrlConnection
import com.superwall.sdk.utilities.isoTimestampUtc
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The parts of a request that must match what iOS sends. The expected values are what iOS's
 * SDK produces for the same input, taken from the cross-platform parity harness.
 */
class RequestConstructionTest {
    private fun components(
        path: String,
        vararg query: Pair<String, String>,
    ) = NetworkRequestData.Components(
        host = "subscriptions-api.superwall.com",
        path = path,
        queryItems = query.map { URLQueryItem(it.first, it.second) },
    )

    @Test
    fun `ids are percent-encoded as iOS's URLComponents encodes them`() {
        val base = "https://subscriptions-api.superwall.com/subscriptions-api/public/v1/users/"
        val cases =
            listOf(
                "a#b" to "${base}a%23b/entitlements?deviceId=a%23b",
                "%20" to "${base}%2520/entitlements?deviceId=%2520",
                "a b" to "${base}a%20b/entitlements?deviceId=a%20b",
                "\$SuperwallDevice:a&b=c" to "${base}\$SuperwallDevice:a&b=c/entitlements?deviceId=\$SuperwallDevice:a%26b%3Dc",
                "a+b" to "${base}a+b/entitlements?deviceId=a+b",
                ";/x@#/7$%" to "${base};/x@%23/7$%25/entitlements?deviceId=;/x@%23/7$%25",
                "😀" to "${base}%F0%9F%98%80/entitlements?deviceId=%F0%9F%98%80",
                "a\tb" to "${base}a%09b/entitlements?deviceId=a%09b",
                "a\"b[c]" to "${base}a%22b%5Bc%5D/entitlements?deviceId=a%22b%5Bc%5D",
            )
        for ((id, expected) in cases) {
            val url =
                UrlEncoding.url(
                    components("/subscriptions-api/public/v1/users/$id/entitlements", "deviceId" to id),
                )
            assertEquals(id, expected, url)
        }
    }

    @Test
    fun `a custom environment's scheme and port are used`() {
        val url =
            UrlEncoding.url(
                NetworkRequestData.Components(scheme = "http", host = "localhost", port = 9909, path = "/api/v1/static_config"),
            )
        assertEquals("http://localhost:9909/api/v1/static_config", url)
    }

    @Test
    fun `X-Current-Time is UTC with a zone designator in every time zone`() {
        val instant = Date(1_764_504_000_000L) // 2025-11-30T12:00:00.000Z
        val previous = TimeZone.getDefault()
        try {
            for (zone in listOf("UTC", "America/Los_Angeles", "Asia/Kolkata")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone))
                assertEquals(zone, "2025-11-30T12:00:00.000Z", isoTimestampUtc(instant))
            }
        } finally {
            TimeZone.setDefault(previous)
        }
    }

    @Test
    fun `locale identifiers use the form iOS sends`() {
        assertEquals("en_US", Locale.US.identifier())
        assertEquals("zh-Hans_CN", Locale.Builder().setLanguage("zh").setScript("Hans").setRegion("CN").build().identifier())
        assertEquals("sr-Latn_RS", Locale.forLanguageTag("sr-Latn-RS").identifier())
        assertEquals("zh-Hant", Locale.forLanguageTag("zh-Hant").identifier())
        assertEquals("he_IL", Locale("iw", "IL").identifier())
        assertEquals("id", Locale("in").identifier())
        assertEquals("de_DE_POSIX", Locale("de", "DE", "POSIX").identifier())
    }

    @Test
    fun `release candidates use the production hosts`() {
        val rc = SuperwallOptions.NetworkEnvironment.ReleaseCandidate()
        assertEquals("subscriptions-api.superwall.com", rc.subscriptionHost)
        assertEquals("enrichment-api.superwall.com", rc.enrichmentHost)
        assertEquals("subscriptions-api.superwall.dev", SuperwallOptions.NetworkEnvironment.Developer().subscriptionHost)
    }

    @Test
    fun `X-Entitlement-Status has a fixed format`() {
        assertEquals("Active", SubscriptionStatus.Active(setOf(Entitlement("pro"))).headerValue)
        assertEquals("Inactive", SubscriptionStatus.Inactive.headerValue)
        assertEquals("Unknown", SubscriptionStatus.Unknown.headerValue)
    }

    @Test
    fun `maxConfigRetryCount can't be negative`() {
        val options = SuperwallOptions()
        assertEquals(6, options.maxConfigRetryCount)
        options.maxConfigRetryCount = -1
        assertEquals(0, options.maxConfigRetryCount)
    }

    private fun paywallRequest(
        locale: String,
        configLocales: List<String>,
    ): NetworkRequestData<*> {
        val captured = mutableListOf<NetworkRequestData<*>>()
        val executor = mockk<RequestExecutor>()
        coEvery { executor.execute(any()) } answers {
            captured.add(firstArg())
            Either.Failure(NetworkError.NotFound())
        }
        val factory = mockk<ApiFactory>(relaxed = true)
        every { factory.storage.apiKey } returns "pk_test"
        every { factory.configManager.config } returns
            Config.stub().copy(localizationConfig = LocalizationConfig(configLocales.map { LocalizationConfig.LocaleConfig(it) }))
        every { factory.deviceHelper.locale } returns locale
        val service =
            BaseHostService("api.superwall.me", Api.version1, factory, JsonFactory.JSON, CustomHttpUrlConnection(JsonFactory.JSON, executor))
        runBlocking { service.paywall("pw") }
        return captured.single()
    }

    @Test
    fun `paywall requests are sent with the API key, not the debug key`() {
        assertFalse(paywallRequest("en_US", listOf("en_US")).isForDebugging)
    }

    @Test
    fun `the short locale is the first non-empty part, as Swift's split gives`() {
        fun query(
            locale: String,
            configLocales: List<String>,
        ) = paywallRequest(locale, configLocales).components!!.queryItems!!.associate { it.name to it.value }

        assertEquals("en", query("en_GB", listOf("en"))["locale"])
        assertEquals(null, query("_US", listOf("", "en_GB"))["locale"])
        assertEquals(null, query("", listOf("en"))["locale"])
        assertEquals(null, query("_", listOf("", "en"))["locale"])
    }

    @Test
    fun `a locale with a script falls back to its language`() {
        fun query(
            locale: String,
            configLocales: List<String>,
        ) = paywallRequest(locale, configLocales).components!!.queryItems!!.associate { it.name to it.value }

        assertEquals("sr", query("sr-Latn_RS", listOf("sr"))["locale"])
        assertEquals("sr-Latn", query("sr-Latn_RS", listOf("sr", "sr-Latn"))["locale"])
        assertEquals("sr-Latn_RS", query("sr-Latn_RS", listOf("sr", "sr-Latn", "sr-Latn_RS"))["locale"])
        assertEquals("zh", query("zh-Hans_CN", listOf("zh", "en"))["locale"])
        assertEquals(null, query("zh-Hans_CN", listOf("en"))["locale"])
    }
}
