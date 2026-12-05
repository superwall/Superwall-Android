package com.superwall.sdk.paywall.view.webview.templating

import com.superwall.sdk.And
import com.superwall.sdk.Given
import com.superwall.sdk.Then
import com.superwall.sdk.When
import com.superwall.sdk.dependencies.VariablesFactory
import com.superwall.sdk.models.config.ComputedPropertyRequest
import com.superwall.sdk.models.customer.CustomerInfo
import com.superwall.sdk.models.customer.SubscriptionTransaction
import com.superwall.sdk.models.entitlements.Entitlement
import com.superwall.sdk.models.events.EventData
import com.superwall.sdk.models.paywall.Paywall
import com.superwall.sdk.models.product.CrossplatformProduct
import com.superwall.sdk.models.product.Offer
import com.superwall.sdk.models.product.PlayStoreProduct
import com.superwall.sdk.models.product.ProductItem
import com.superwall.sdk.models.product.ProductVariable
import com.superwall.sdk.models.triggers.Experiment
import com.superwall.sdk.paywall.view.webview.templating.models.JsonVariables
import com.superwall.sdk.paywall.view.webview.templating.models.Variables
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

class TemplateLogicTest {
    private val json =
        Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        }

    private class TestVariablesFactory(
        private val userAttributes: Map<String, Any?>,
        private val deviceAttributes: Map<String, Any?>,
        private val activeProductIds: Set<String> = emptySet(),
    ) : VariablesFactory {
        override suspend fun activePurchasedProductIds(): Set<String> = activeProductIds

        override suspend fun makeJsonVariables(
            products: List<ProductVariable>?,
            computedPropertyRequests: List<ComputedPropertyRequest>,
            event: EventData?,
        ): JsonVariables =
            Variables(
                products = products,
                params = event?.parameters,
                userAttributes = userAttributes,
                templateDeviceDictionary = deviceAttributes,
            ).templated()
    }

    private fun parseOutput(result: String): JsonArray = json.parseToJsonElement(result).jsonArray

    private fun variablesFromResult(result: String): JsonObject = parseOutput(result)[1].jsonObject["variables"]!!.jsonObject

    // region Variables / attribute mapping

    @Test
    fun `user attributes appear in output`() =
        runTest {
            Given("a paywall with user attributes name and age") {
                val factory =
                    TestVariablesFactory(
                        userAttributes = mapOf("name" to "John", "age" to 30),
                        deviceAttributes = emptyMap(),
                    )
                val paywall = Paywall.stub()

                val result =
                    When("getBase64EncodedTemplates is called") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("user map contains name and age") {
                    val variables = variablesFromResult(result)
                    val user = variables["user"]!!.jsonObject
                    assertEquals("John", user["name"]!!.jsonPrimitive.content)
                    assertEquals(30, user["age"]!!.jsonPrimitive.content.toInt())
                }
            }
        }

    @Test
    fun `device attributes appear in output`() =
        runTest {
            Given("a paywall with device attributes os and version") {
                val factory =
                    TestVariablesFactory(
                        userAttributes = emptyMap(),
                        deviceAttributes = mapOf("os" to "android", "version" to "14"),
                    )
                val paywall = Paywall.stub()

                val result =
                    When("getBase64EncodedTemplates is called") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("device map contains os and version") {
                    val variables = variablesFromResult(result)
                    val device = variables["device"]!!.jsonObject
                    assertEquals("android", device["os"]!!.jsonPrimitive.content)
                    assertEquals("14", device["version"]!!.jsonPrimitive.content)
                }
            }
        }

    @Test
    fun `event params appear in output`() =
        runTest {
            Given("an event with source=home parameter") {
                val factory =
                    TestVariablesFactory(
                        userAttributes = emptyMap(),
                        deviceAttributes = emptyMap(),
                    )
                val paywall = Paywall.stub()
                val event =
                    EventData(
                        name = "test_event",
                        parameters = mapOf("source" to "home"),
                        createdAt = Date(),
                    )

                val result =
                    When("getBase64EncodedTemplates is called with the event") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = event,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("params map contains source=home") {
                    val variables = variablesFromResult(result)
                    val params = variables["params"]!!.jsonObject
                    assertEquals("home", params["source"]!!.jsonPrimitive.content)
                }
            }
        }

    @Test
    fun `null event yields empty params`() =
        runTest {
            Given("no event data") {
                val factory =
                    TestVariablesFactory(
                        userAttributes = emptyMap(),
                        deviceAttributes = emptyMap(),
                    )
                val paywall = Paywall.stub()

                val result =
                    When("getBase64EncodedTemplates is called with null event") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("params map is empty") {
                    val variables = variablesFromResult(result)
                    val params = variables["params"]!!.jsonObject
                    assertTrue(params.isEmpty())
                }
            }
        }

    @Test
    fun `product variables map to primary secondary tertiary`() =
        runTest {
            Given("a paywall with primary, secondary, and tertiary product variables") {
                val factory =
                    TestVariablesFactory(
                        userAttributes = emptyMap(),
                        deviceAttributes = emptyMap(),
                    )
                val paywall =
                    Paywall.stub().apply {
                        productVariables =
                            listOf(
                                ProductVariable("primary", mapOf("price" to "9.99")),
                                ProductVariable("secondary", mapOf("price" to "19.99")),
                                ProductVariable("tertiary", mapOf("price" to "29.99")),
                            )
                    }

                val result =
                    When("getBase64EncodedTemplates is called") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("primary, secondary, tertiary contain the correct prices") {
                    val variables = variablesFromResult(result)
                    assertEquals("9.99", variables["primary"]!!.jsonObject["price"]!!.jsonPrimitive.content)

                    And("secondary has price 19.99") {
                        assertEquals("19.99", variables["secondary"]!!.jsonObject["price"]!!.jsonPrimitive.content)
                    }

                    And("tertiary has price 29.99") {
                        assertEquals("29.99", variables["tertiary"]!!.jsonObject["price"]!!.jsonPrimitive.content)
                    }
                }
            }
        }

    @Test
    fun `empty product variables yield empty primary secondary tertiary`() =
        runTest {
            Given("a paywall with no product variables") {
                val factory =
                    TestVariablesFactory(
                        userAttributes = emptyMap(),
                        deviceAttributes = emptyMap(),
                    )
                val paywall =
                    Paywall.stub().apply {
                        productVariables = emptyList()
                    }

                val result =
                    When("getBase64EncodedTemplates is called") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("primary, secondary, tertiary are empty objects") {
                    val variables = variablesFromResult(result)
                    assertTrue(variables["primary"]!!.jsonObject.isEmpty())
                    assertTrue(variables["secondary"]!!.jsonObject.isEmpty())
                    assertTrue(variables["tertiary"]!!.jsonObject.isEmpty())
                }
            }
        }

    @Test
    fun `empty user and device attributes produce empty maps`() =
        runTest {
            Given("empty user and device attribute maps") {
                val factory =
                    TestVariablesFactory(
                        userAttributes = emptyMap(),
                        deviceAttributes = emptyMap(),
                    )
                val paywall = Paywall.stub()

                val result =
                    When("getBase64EncodedTemplates is called") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("user and device maps are empty") {
                    val variables = variablesFromResult(result)
                    assertTrue(variables["user"]!!.jsonObject.isEmpty())
                    assertTrue(variables["device"]!!.jsonObject.isEmpty())
                }
            }
        }

    // endregion

    // region TemplateLogic orchestration

    @Test
    fun `products mapped correctly from productItemsV3`() =
        runTest {
            Given("a paywall with a PlayStore product in productItemsV3") {
                val factory =
                    TestVariablesFactory(
                        userAttributes = emptyMap(),
                        deviceAttributes = emptyMap(),
                    )
                val crossplatformProduct =
                    CrossplatformProduct(
                        compositeId = "com.test:monthly:sw-auto",
                        storeProduct =
                            CrossplatformProduct.StoreProduct.PlayStore(
                                productIdentifier = "com.test",
                                basePlanIdentifier = "monthly",
                                offer = Offer.Automatic(),
                            ),
                        entitlements = listOf(Entitlement("pro")),
                        name = "primary",
                    )
                val paywall =
                    Paywall.stub().apply {
                        _productItemsV3 = listOf(crossplatformProduct)
                    }

                val result =
                    When("getBase64EncodedTemplates is called") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("products template contains the product with correct fields") {
                    val productsTemplate = parseOutput(result)[0].jsonObject
                    assertEquals("products", productsTemplate["event_name"]!!.jsonPrimitive.content)
                    val products = productsTemplate["products"]!!.jsonArray
                    assertEquals(1, products.size)
                    val product = products[0].jsonObject
                    assertEquals("primary", product["product"]!!.jsonPrimitive.content)
                    assertEquals("com.test:monthly:sw-auto", product["productId"]!!.jsonPrimitive.content)
                }
            }
        }

    @Test
    fun `custom store products are included with their product identifier`() =
        runTest {
            Given("a paywall with a PlayStore product and a custom store product") {
                val factory =
                    TestVariablesFactory(
                        userAttributes = emptyMap(),
                        deviceAttributes = emptyMap(),
                    )
                val paywall =
                    Paywall.stub().apply {
                        _productItemsV3 =
                            listOf(
                                CrossplatformProduct(
                                    compositeId = "com.test:monthly:sw-auto",
                                    storeProduct =
                                        CrossplatformProduct.StoreProduct.PlayStore(
                                            productIdentifier = "com.test",
                                            basePlanIdentifier = "monthly",
                                            offer = Offer.Automatic(),
                                        ),
                                    entitlements = listOf(Entitlement("pro")),
                                    name = "productRight",
                                ),
                                CrossplatformProduct(
                                    compositeId = "sw-composite-custom",
                                    storeProduct = CrossplatformProduct.StoreProduct.Custom("com.example.yearly"),
                                    entitlements = listOf(Entitlement("pro")),
                                    name = "productLeft",
                                ),
                            )
                    }

                val result =
                    When("getBase64EncodedTemplates is called") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("both products are sent, the custom one with its product identifier as productId") {
                    val products = parseOutput(result)[0].jsonObject["products"]!!.jsonArray
                    val idsByReference =
                        products.associate {
                            it.jsonObject["product"]!!.jsonPrimitive.content to it.jsonObject["productId"]!!.jsonPrimitive.content
                        }
                    assertEquals(
                        mapOf(
                            "productRight" to "com.test:monthly:sw-auto",
                            "productLeft" to "com.example.yearly",
                        ),
                        idsByReference,
                    )
                }
            }
        }

    @Test
    fun `free trial available sets prefix to freeTrial`() =
        runTest {
            Given("a paywall with isFreeTrialAvailable = true") {
                val factory =
                    TestVariablesFactory(
                        userAttributes = emptyMap(),
                        deviceAttributes = emptyMap(),
                    )
                val paywall =
                    Paywall.stub().apply {
                        isFreeTrialAvailable = true
                    }

                val result =
                    When("getBase64EncodedTemplates is called") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("free trial template has prefix=freeTrial") {
                    val freeTrialTemplate = parseOutput(result)[2].jsonObject
                    assertEquals("template_substitutions_prefix", freeTrialTemplate["event_name"]!!.jsonPrimitive.content)
                    assertEquals("freeTrial", freeTrialTemplate["prefix"]!!.jsonPrimitive.content)
                }
            }
        }

    @Test
    fun `free trial unavailable sets prefix to null`() =
        runTest {
            Given("a paywall with isFreeTrialAvailable = false") {
                val factory =
                    TestVariablesFactory(
                        userAttributes = emptyMap(),
                        deviceAttributes = emptyMap(),
                    )
                val paywall =
                    Paywall.stub().apply {
                        isFreeTrialAvailable = false
                    }

                val result =
                    When("getBase64EncodedTemplates is called") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("free trial template has null prefix") {
                    val freeTrialTemplate = parseOutput(result)[2].jsonObject
                    assertEquals("template_substitutions_prefix", freeTrialTemplate["event_name"]!!.jsonPrimitive.content)
                    assertEquals(
                        JsonPrimitive(null as String?),
                        freeTrialTemplate["prefix"],
                    )
                }
            }
        }

    @Test
    fun `experiment present maps fields correctly`() =
        runTest {
            Given("a paywall with an experiment") {
                val factory =
                    TestVariablesFactory(
                        userAttributes = emptyMap(),
                        deviceAttributes = emptyMap(),
                    )
                val paywall =
                    Paywall.stub().apply {
                        experiment =
                            Experiment(
                                id = "exp-123",
                                groupId = "group-456",
                                variant =
                                    Experiment.Variant(
                                        id = "variant-789",
                                        type = Experiment.Variant.VariantType.TREATMENT,
                                        paywallId = "paywall-abc",
                                    ),
                            )
                    }

                val result =
                    When("getBase64EncodedTemplates is called") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("experiment template has the correct fields") {
                    val experimentTemplate = parseOutput(result)[3].jsonObject
                    assertEquals("experiment", experimentTemplate["eventName"]!!.jsonPrimitive.content)
                    assertEquals("exp-123", experimentTemplate["experimentId"]!!.jsonPrimitive.content)
                    assertEquals("variant-789", experimentTemplate["variantId"]!!.jsonPrimitive.content)
                    assertEquals("group-456", experimentTemplate["campaignId"]!!.jsonPrimitive.content)
                }
            }
        }

    @Test
    fun `null experiment defaults all fields to empty strings`() =
        runTest {
            Given("a paywall with no experiment") {
                val factory =
                    TestVariablesFactory(
                        userAttributes = emptyMap(),
                        deviceAttributes = emptyMap(),
                    )
                val paywall =
                    Paywall.stub().apply {
                        experiment = null
                    }

                val result =
                    When("getBase64EncodedTemplates is called") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("experiment template fields default to empty strings") {
                    val experimentTemplate = parseOutput(result)[3].jsonObject
                    assertEquals("", experimentTemplate["experimentId"]!!.jsonPrimitive.content)
                    assertEquals("", experimentTemplate["variantId"]!!.jsonPrimitive.content)
                    assertEquals("", experimentTemplate["campaignId"]!!.jsonPrimitive.content)
                }
            }
        }

    @Test
    fun `output structure is a JSON array with 4 elements in correct order`() =
        runTest {
            Given("a standard paywall configuration") {
                val factory =
                    TestVariablesFactory(
                        userAttributes = mapOf("key" to "value"),
                        deviceAttributes = mapOf("platform" to "android"),
                    )
                val paywall = Paywall.stub()

                val result =
                    When("getBase64EncodedTemplates is called") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("output is an array of 4 elements") {
                    val array = parseOutput(result)
                    assertEquals(4, array.size)

                    And("elements are in order: products, variables, free trial, experiment") {
                        assertEquals("products", array[0].jsonObject["event_name"]!!.jsonPrimitive.content)
                        assertEquals("template_variables", array[1].jsonObject["event_name"]!!.jsonPrimitive.content)
                        assertEquals(
                            "template_substitutions_prefix",
                            array[2].jsonObject["event_name"]!!.jsonPrimitive.content,
                        )
                        assertEquals("experiment", array[3].jsonObject["eventName"]!!.jsonPrimitive.content)
                    }
                }
            }
        }

    // endregion

    // region User map serialization edge cases

    @Test
    fun `mixed primitive types in user map serialize correctly`() =
        runTest {
            Given("user attributes with String, Int, Boolean, Double, and Long values") {
                val factory =
                    TestVariablesFactory(
                        userAttributes =
                            mapOf(
                                "name" to "Jane",
                                "age" to 25,
                                "premium" to true,
                                "balance" to 99.95,
                                "loginCount" to 100_000_000_000L,
                            ),
                        deviceAttributes = emptyMap(),
                    )
                val paywall = Paywall.stub()

                val result =
                    When("getBase64EncodedTemplates is called") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("each value serializes with its correct JSON type") {
                    val user = variablesFromResult(result)["user"]!!.jsonObject
                    assertEquals("Jane", user["name"]!!.jsonPrimitive.content)
                    assertTrue(user["name"]!!.jsonPrimitive.isString)

                    And("age is a number") {
                        assertEquals(25, user["age"]!!.jsonPrimitive.content.toInt())
                    }

                    And("premium is a boolean") {
                        assertEquals("true", user["premium"]!!.jsonPrimitive.content)
                    }

                    And("balance is a double") {
                        assertEquals(99.95, user["balance"]!!.jsonPrimitive.content.toDouble(), 0.001)
                    }

                    And("loginCount is a long") {
                        assertEquals(100_000_000_000L, user["loginCount"]!!.jsonPrimitive.content.toLong())
                    }
                }
            }
        }

    @Test
    fun `null values in user map serialize as JSON null`() =
        runTest {
            Given("user attributes containing a null value") {
                val factory =
                    TestVariablesFactory(
                        userAttributes = mapOf("name" to "John", "email" to null),
                        deviceAttributes = emptyMap(),
                    )
                val paywall = Paywall.stub()

                val result =
                    When("getBase64EncodedTemplates is called") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("the null value is present as JSON null") {
                    val user = variablesFromResult(result)["user"]!!.jsonObject
                    assertEquals("John", user["name"]!!.jsonPrimitive.content)
                    assertTrue("email key should be present", user.containsKey("email"))
                    assertEquals(JsonPrimitive(null as String?), user["email"])
                }
            }
        }

    @Test
    fun `nested map in user attributes serializes correctly`() =
        runTest {
            Given("user attributes with a nested map") {
                val factory =
                    TestVariablesFactory(
                        userAttributes =
                            mapOf(
                                "name" to "Jane",
                                "address" to mapOf("city" to "NYC", "zip" to "10001"),
                            ),
                        deviceAttributes = emptyMap(),
                    )
                val paywall = Paywall.stub()

                val result =
                    When("getBase64EncodedTemplates is called") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("nested map is serialized as a JSON object") {
                    val user = variablesFromResult(result)["user"]!!.jsonObject
                    val address = user["address"]!!.jsonObject
                    assertEquals("NYC", address["city"]!!.jsonPrimitive.content)
                    assertEquals("10001", address["zip"]!!.jsonPrimitive.content)
                }
            }
        }

    @Test
    fun `list values in user attributes serialize correctly`() =
        runTest {
            Given("user attributes containing a list") {
                val factory =
                    TestVariablesFactory(
                        userAttributes =
                            mapOf(
                                "tags" to listOf("vip", "premium", "early_adopter"),
                            ),
                        deviceAttributes = emptyMap(),
                    )
                val paywall = Paywall.stub()

                val result =
                    When("getBase64EncodedTemplates is called") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("list is serialized as a JSON array") {
                    val user = variablesFromResult(result)["user"]!!.jsonObject
                    val tags = user["tags"]!!.jsonArray
                    assertEquals(3, tags.size)
                    assertEquals("vip", tags[0].jsonPrimitive.content)
                    assertEquals("premium", tags[1].jsonPrimitive.content)
                    assertEquals("early_adopter", tags[2].jsonPrimitive.content)
                }
            }
        }

    @Test
    fun `null values inside nested map are kept as JSON null`() =
        runTest {
            Given("user attributes with a nested map containing a null value") {
                val factory =
                    TestVariablesFactory(
                        userAttributes =
                            mapOf(
                                "prefs" to mapOf("theme" to "dark", "lang" to null),
                            ),
                        deviceAttributes = emptyMap(),
                    )
                val paywall = Paywall.stub()

                val result =
                    When("getBase64EncodedTemplates is called") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("the null entry stays in the nested map as JSON null") {
                    val user = variablesFromResult(result)["user"]!!.jsonObject
                    val prefs = user["prefs"]!!.jsonObject
                    assertEquals("dark", prefs["theme"]!!.jsonPrimitive.content)
                    assertTrue("lang key should be present", prefs.containsKey("lang"))
                    assertEquals(JsonPrimitive(null as String?), prefs["lang"])
                }
            }
        }

    @Test
    fun `null values inside list keep their place`() =
        runTest {
            Given("user attributes with a list containing null elements") {
                val factory =
                    TestVariablesFactory(
                        userAttributes =
                            mapOf(
                                "scores" to listOf(100, null, 200),
                            ),
                        deviceAttributes = emptyMap(),
                    )
                val paywall = Paywall.stub()

                val result =
                    When("getBase64EncodedTemplates is called") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("null elements stay where they were in the list") {
                    val user = variablesFromResult(result)["user"]!!.jsonObject
                    val scores = user["scores"]!!.jsonArray
                    assertEquals(3, scores.size)
                    assertEquals(100, scores[0].jsonPrimitive.content.toInt())
                    assertEquals(JsonNull, scores[1])
                    assertEquals(200, scores[2].jsonPrimitive.content.toInt())
                }
            }
        }

    @Test
    fun `unsupported type in user map serializes as null`() =
        runTest {
            Given("user attributes containing an unsupported type") {
                val factory =
                    TestVariablesFactory(
                        userAttributes =
                            mapOf(
                                "name" to "John",
                                "created" to Date(),
                            ),
                        deviceAttributes = emptyMap(),
                    )
                val paywall = Paywall.stub()

                val result =
                    When("getBase64EncodedTemplates is called") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("the unsupported value falls back to null") {
                    val user = variablesFromResult(result)["user"]!!.jsonObject
                    assertEquals("John", user["name"]!!.jsonPrimitive.content)
                    assertEquals(JsonPrimitive(null as String?), user["created"])
                }
            }
        }

    @Test
    fun `deeply nested structure serializes correctly`() =
        runTest {
            Given("user attributes with nested map containing a list of maps") {
                val factory =
                    TestVariablesFactory(
                        userAttributes =
                            mapOf(
                                "profile" to
                                    mapOf(
                                        "orders" to
                                            listOf(
                                                mapOf("id" to 1, "total" to 29.99),
                                                mapOf("id" to 2, "total" to 49.99),
                                            ),
                                    ),
                            ),
                        deviceAttributes = emptyMap(),
                    )
                val paywall = Paywall.stub()

                val result =
                    When("getBase64EncodedTemplates is called") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("the nested structure is fully preserved") {
                    val user = variablesFromResult(result)["user"]!!.jsonObject
                    val orders = user["profile"]!!.jsonObject["orders"]!!.jsonArray
                    assertEquals(2, orders.size)
                    assertEquals(
                        1,
                        orders[0]
                            .jsonObject["id"]!!
                            .jsonPrimitive.content
                            .toInt(),
                    )
                    assertEquals(
                        29.99,
                        orders[0]
                            .jsonObject["total"]!!
                            .jsonPrimitive.content
                            .toDouble(),
                        0.001,
                    )
                    assertEquals(
                        2,
                        orders[1]
                            .jsonObject["id"]!!
                            .jsonPrimitive.content
                            .toInt(),
                    )
                    assertEquals(
                        49.99,
                        orders[1]
                            .jsonObject["total"]!!
                            .jsonPrimitive.content
                            .toDouble(),
                        0.001,
                    )
                }
            }
        }

    @Test
    fun `top-level and nested map nulls are both preserved`() =
        runTest {
            Given("user attributes with null at top level and null inside a nested map") {
                val factory =
                    TestVariablesFactory(
                        userAttributes =
                            mapOf(
                                "email" to null,
                                "prefs" to mapOf("email" to null, "theme" to "dark"),
                            ),
                        deviceAttributes = emptyMap(),
                    )
                val paywall = Paywall.stub()

                val result =
                    When("getBase64EncodedTemplates is called") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = paywall,
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("top-level null is preserved as JSON null") {
                    val user = variablesFromResult(result)["user"]!!.jsonObject
                    assertTrue("email key exists at top level", user.containsKey("email"))
                    assertEquals(JsonPrimitive(null as String?), user["email"])

                    And("nested map null is preserved as JSON null") {
                        val prefs = user["prefs"]!!.jsonObject
                        assertTrue("nested email key exists", prefs.containsKey("email"))
                        assertEquals(JsonPrimitive(null as String?), prefs["email"])
                        assertEquals("dark", prefs["theme"]!!.jsonPrimitive.content)
                    }
                }
            }
        }

    // endregion

    // region Subscription state

    private fun playStoreProduct(
        name: String,
        productIdentifier: String,
        basePlanIdentifier: String,
    ) = CrossplatformProduct(
        compositeId = "$productIdentifier:$basePlanIdentifier:sw-auto",
        storeProduct =
            CrossplatformProduct.StoreProduct.PlayStore(
                productIdentifier = productIdentifier,
                basePlanIdentifier = basePlanIdentifier,
                offer = Offer.Automatic(),
            ),
        entitlements = listOf(Entitlement("pro")),
        name = name,
    )

    private fun subscriptionPaywall(basePlanIdentifier: String = "monthly") =
        Paywall.stub().apply {
            _productItemsV3 =
                listOf(
                    playStoreProduct("primary", "com.test.pro", basePlanIdentifier),
                    playStoreProduct("secondary", "com.test.plus", "annual"),
                )
            productVariables =
                listOf(
                    ProductVariable("primary", mapOf("price" to "9.99")),
                    ProductVariable("secondary", mapOf("price" to "19.99")),
                )
        }

    private suspend fun isSubscribedValues(
        paywall: Paywall,
        activeProductIds: Set<String>,
    ): Pair<Boolean?, Boolean?> {
        val result =
            TemplateLogic.getBase64EncodedTemplates(
                json = json,
                paywall = paywall,
                event = null,
                factory =
                    TestVariablesFactory(
                        userAttributes = emptyMap(),
                        deviceAttributes = emptyMap(),
                        activeProductIds = activeProductIds,
                    ),
                encodeToBase64 = { it },
            )
        val variables = variablesFromResult(result)
        fun isSubscribed(name: String) =
            variables[name]!!.jsonObject["isSubscribed"]?.jsonPrimitive?.content?.toBooleanStrict()
        return isSubscribed("primary") to isSubscribed("secondary")
    }

    @Test
    fun `isSubscribed is true only for the product with an active purchase`() =
        runTest {
            Given("an active purchase of the primary product's base plan") {
                val paywall = subscriptionPaywall()

                val (primary, secondary) =
                    When("the templates are built") {
                        isSubscribedValues(paywall, setOf("com.test.pro:monthly:sw-auto"))
                    }

                Then("primary is subscribed and secondary isn't") {
                    assertEquals(true, primary)
                    assertEquals(false, secondary)
                }
            }
        }

    @Test
    fun `isSubscribed is false for a different base plan of the same subscription`() =
        runTest {
            Given("an active purchase of another base plan") {
                val paywall = subscriptionPaywall()

                val (primary, _) =
                    When("the templates are built") {
                        isSubscribedValues(paywall, setOf("com.test.pro:annual"))
                    }

                Then("primary isn't subscribed") {
                    assertEquals(false, primary)
                }
            }
        }

    @Test
    fun `isSubscribed matches a purchase recorded without its base plan`() =
        runTest {
            Given("an active purchase known only by its subscription id") {
                val paywall = subscriptionPaywall()

                val (primary, secondary) =
                    When("the templates are built") {
                        isSubscribedValues(paywall, setOf("com.test.pro"))
                    }

                Then("primary is subscribed") {
                    assertEquals(true, primary)
                    assertEquals(false, secondary)
                }
            }
        }

    @Test
    fun `isSubscribed matches any base plan when the product lets the SDK pick one`() =
        runTest {
            Given("a primary product with an automatic base plan") {
                val paywall = subscriptionPaywall(basePlanIdentifier = "sw-auto")

                val (primary, _) =
                    When("the user has an active annual purchase") {
                        isSubscribedValues(paywall, setOf("com.test.pro:annual"))
                    }

                Then("primary is subscribed") {
                    assertEquals(true, primary)
                }
            }
        }

    @Test
    fun `isSubscribed is false for every product when nothing is active`() =
        runTest {
            Given("no active purchases") {
                val paywall = subscriptionPaywall()

                val (primary, secondary) =
                    When("the templates are built") {
                        isSubscribedValues(paywall, emptySet())
                    }

                Then("no product is subscribed") {
                    assertEquals(false, primary)
                    assertEquals(false, secondary)
                }
            }
        }

    // What a request with a product override leaves on a v3 paywall: the override in
    // productItems, the original still in _productItemsV3.
    private fun paywallWithPrimaryOverridden() =
        subscriptionPaywall().apply {
            productItems =
                productItems.map { item ->
                    if (item.name != "primary") return@map item
                    val override =
                        PlayStoreProduct(
                            productIdentifier = "com.test.override",
                            basePlanIdentifier = "monthly",
                            offer = Offer.Automatic(),
                        )
                    item.copy(
                        compositeId = override.fullIdentifier,
                        type = ProductItem.StoreProductType.PlayStore(override),
                    )
                }
        }

    @Test
    fun `isSubscribed is true for an active purchase of the product an override put in place`() =
        runTest {
            Given("a paywall whose primary product was overridden, and an active purchase of the override") {
                val paywall = paywallWithPrimaryOverridden()

                val (primary, secondary) =
                    When("the templates are built") {
                        isSubscribedValues(paywall, setOf("com.test.override:monthly:sw-auto"))
                    }

                Then("primary is subscribed and secondary isn't") {
                    assertEquals(true, primary)
                    assertEquals(false, secondary)
                }
            }
        }

    @Test
    fun `isSubscribed is false for an active purchase of a product an override replaced`() =
        runTest {
            Given("a paywall whose primary product was overridden, and an active purchase of the original") {
                val paywall = paywallWithPrimaryOverridden()

                val (primary, secondary) =
                    When("the templates are built") {
                        isSubscribedValues(paywall, setOf("com.test.pro:monthly:sw-auto"))
                    }

                Then("neither product is subscribed") {
                    assertEquals(false, primary)
                    assertEquals(false, secondary)
                }
            }
        }

    @Test
    fun `product variables without a Play Store product get no isSubscribed`() =
        runTest {
            Given("a product variable with no matching Play Store product") {
                val paywall =
                    Paywall.stub().apply {
                        productVariables = listOf(ProductVariable("primary", mapOf("price" to "9.99")))
                    }

                val (primary, _) =
                    When("the templates are built") {
                        isSubscribedValues(paywall, setOf("com.test.pro"))
                    }

                Then("primary has no isSubscribed") {
                    assertNull(primary)
                }
            }
        }

    @Test
    fun `customer info in the device variables reaches the page`() =
        runTest {
            Given("device variables holding the customer info") {
                val customerInfo =
                    CustomerInfo(
                        subscriptions =
                            listOf(
                                SubscriptionTransaction(
                                    transactionId = "t1",
                                    productId = "com.test.pro:monthly",
                                    purchaseDate = Date(0),
                                    willRenew = true,
                                    isRevoked = false,
                                    isInGracePeriod = false,
                                    isInBillingRetryPeriod = false,
                                    isActive = true,
                                    expirationDate = null,
                                ),
                            ),
                        nonSubscriptions = emptyList(),
                        userId = "user",
                        entitlements = listOf(Entitlement("pro")),
                    )
                val factory =
                    TestVariablesFactory(
                        userAttributes = emptyMap(),
                        deviceAttributes = mapOf("customerInfo" to customerInfo.toTemplateParams()),
                    )

                val result =
                    When("the templates are built") {
                        TemplateLogic.getBase64EncodedTemplates(
                            json = json,
                            paywall = Paywall.stub(),
                            event = null,
                            factory = factory,
                            encodeToBase64 = { it },
                        )
                    }

                Then("device.customerInfo has the subscription and entitlement") {
                    val info = variablesFromResult(result)["device"]!!.jsonObject["customerInfo"]!!.jsonObject
                    val subscription = info["subscriptions"]!!.jsonArray[0].jsonObject
                    assertEquals("com.test.pro:monthly", subscription["productId"]!!.jsonPrimitive.content)
                    assertEquals("true", subscription["isActive"]!!.jsonPrimitive.content)
                    assertEquals("pro", info["entitlements"]!!.jsonArray[0].jsonObject["identifier"]!!.jsonPrimitive.content)
                    assertEquals("user", info["userId"]!!.jsonPrimitive.content)
                }
            }
        }

    @Test
    fun `placeholder customer info is sent as an empty object`() =
        runTest {
            Given("customer info that hasn't loaded yet") {
                val params = CustomerInfo.empty().toTemplateParams()

                Then("it has no fields, so the page can't read stale data") {
                    assertTrue(params.isEmpty())
                    assertFalse(params.containsKey("subscriptions"))
                }
            }
        }

    // endregion
}
