package com.superwall.sdk.analytics.attribution

import com.superwall.sdk.Given
import com.superwall.sdk.Then
import com.superwall.sdk.When
import com.superwall.sdk.analytics.AttributionManager
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.models.attribution.AttributionProvider
import com.superwall.sdk.models.internal.VendorId
import com.superwall.sdk.storage.Storable
import com.superwall.sdk.storage.Storage
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Superwall's integrations read identifiers such as `appsflyerId` from user attributes, so
 * setting them as integration attributes has to put them there too.
 */
class AttributionManagerTest {
    private class FakeStorage : Storage {
        private val values = mutableMapOf<String, Any>()

        @Suppress("UNCHECKED_CAST")
        override fun <T> read(storable: Storable<T>): T? = values[storable.key] as T?

        override fun <T : Any> write(
            storable: Storable<T>,
            data: T,
        ) {
            values[storable.key] = data
        }

        override fun clean() = values.clear()
    }

    /** User attributes as the identity manager keeps them: a null removes the key. */
    private class Fixture(
        scope: TestScope,
        initialUserAttributes: Map<String, Any> = emptyMap(),
    ) {
        val userAttributes = initialUserAttributes.toMutableMap()
        val writes = mutableListOf<Map<String, Any?>>()
        val manager =
            AttributionManager(
                storage = FakeStorage(),
                track = {},
                ioScope = IOScope(StandardTestDispatcher(scope.testScheduler)),
                redeemAfterSetting = {},
                vendorId = { VendorId("vendor") },
                userAttributes = { userAttributes.toMap() },
                setUserAttributes = { changes ->
                    writes.add(changes)
                    changes.forEach { (key, value) ->
                        if (value == null) userAttributes.remove(key) else userAttributes[key] = value
                    }
                },
            )
    }

    @Test
    fun `identifiers are saved as user attributes`() =
        runTest {
            Given("no identifiers set") {
                val fixture = Fixture(this@runTest)

                When("the app sets an AppsFlyer and a Firebase identifier") {
                    fixture.manager.setIntegrationAttributes(
                        mapOf(
                            AttributionProvider.APPSFLYER_ID to "af-1",
                            AttributionProvider.FIREBASE_APP_INSTANCE_ID to "fb-1",
                        ),
                    )
                    advanceUntilIdle()
                }

                Then("both are user attributes under the names the integrations read") {
                    assertEquals(
                        mapOf<String, Any>("appsflyerId" to "af-1", "firebaseAppInstanceId" to "fb-1"),
                        fixture.userAttributes,
                    )
                }
            }
        }

    @Test
    fun `setting the same identifiers again writes nothing`() =
        runTest {
            Given("an AppsFlyer identifier already set") {
                val fixture = Fixture(this@runTest)
                fixture.manager.setIntegrationAttributes(mapOf(AttributionProvider.APPSFLYER_ID to "af-1"))
                advanceUntilIdle()

                When("the app sets it again, as on every launch") {
                    fixture.manager.setIntegrationAttributes(mapOf(AttributionProvider.APPSFLYER_ID to "af-1"))
                    advanceUntilIdle()
                }

                Then("user attributes were written once") {
                    assertEquals(listOf(mapOf<String, Any?>("appsflyerId" to "af-1")), fixture.writes)
                }
            }
        }

    @Test
    fun `an identifier the user attributes lack is written even when it was set before`() =
        runTest {
            Given("an identifier set, then the user's attributes cleared by a reset") {
                val fixture = Fixture(this@runTest)
                fixture.manager.setIntegrationAttributes(mapOf(AttributionProvider.APPSFLYER_ID to "af-1"))
                advanceUntilIdle()
                fixture.userAttributes.clear()

                When("the app sets it again") {
                    fixture.manager.setIntegrationAttributes(mapOf(AttributionProvider.APPSFLYER_ID to "af-1"))
                    advanceUntilIdle()
                }

                Then("the new user has it") {
                    assertEquals(mapOf<String, Any>("appsflyerId" to "af-1"), fixture.userAttributes)
                }
            }
        }

    @Test
    fun `an identifier left out of a later call is cleared`() =
        runTest {
            Given("an AppsFlyer and an Adjust identifier set") {
                val fixture = Fixture(this@runTest)
                fixture.manager.setIntegrationAttributes(
                    mapOf(
                        AttributionProvider.APPSFLYER_ID to "af-1",
                        AttributionProvider.ADJUST_ID to "adj-1",
                    ),
                )
                advanceUntilIdle()

                When("the app sets only the AppsFlyer identifier") {
                    fixture.manager.setIntegrationAttributes(mapOf(AttributionProvider.APPSFLYER_ID to "af-1"))
                    advanceUntilIdle()
                }

                Then("the Adjust identifier is gone from user attributes") {
                    assertEquals(mapOf<String, Any>("appsflyerId" to "af-1"), fixture.userAttributes)
                }
            }
        }

    @Test
    fun `a value the app put there itself is not cleared`() =
        runTest {
            Given("an Adjust identifier set, then overwritten by the app's own user attribute") {
                val fixture = Fixture(this@runTest)
                fixture.manager.setIntegrationAttributes(mapOf(AttributionProvider.ADJUST_ID to "adj-1"))
                advanceUntilIdle()
                fixture.userAttributes["adjustId"] = "set-by-the-app"

                When("the app sets integration attributes without it") {
                    fixture.manager.setIntegrationAttributes(mapOf(AttributionProvider.APPSFLYER_ID to "af-1"))
                    advanceUntilIdle()
                }

                Then("the app's value stays") {
                    assertEquals("set-by-the-app", fixture.userAttributes["adjustId"])
                }
            }
        }

    @Test
    fun `providers named with a plain word are not copied`() =
        runTest {
            Given("a user with an attribute of their own called custom") {
                val fixture = Fixture(this@runTest, initialUserAttributes = mapOf("custom" to "the app's own"))

                When("the app sets the plain-word providers") {
                    fixture.manager.setIntegrationAttributes(
                        mapOf(
                            AttributionProvider.CUSTOM to "c",
                            AttributionProvider.META to "m",
                            AttributionProvider.AMPLITUDE to "a",
                            AttributionProvider.MIXPANEL to "x",
                            AttributionProvider.GOOGLE_ADS to "gaid",
                        ),
                    )
                    advanceUntilIdle()
                }

                Then("user attributes are untouched") {
                    assertEquals(mapOf<String, Any>("custom" to "the app's own"), fixture.userAttributes)
                    assertEquals(emptyList<Map<String, Any?>>(), fixture.writes)
                }
            }
        }
}
