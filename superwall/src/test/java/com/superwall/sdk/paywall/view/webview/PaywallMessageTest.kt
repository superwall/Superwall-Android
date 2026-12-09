package com.superwall.sdk.paywall.view.webview

import com.superwall.sdk.Given
import com.superwall.sdk.Then
import com.superwall.sdk.When
import com.superwall.sdk.paywall.view.webview.messaging.PaywallMessage
import com.superwall.sdk.paywall.view.webview.messaging.parseWrappedPaywallMessages
import com.superwall.sdk.store.ProductReplacement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.URI

class PaywallMessageTest {
    private fun parsePurchase(extraFields: String): PaywallMessage.Purchase {
        val message =
            """
            {"version":1,"payload":{"events":[{"event_name":"purchase","product":"primary",
            "product_identifier":"annual","should_dismiss":true$extraFields}]}}
            """.trimIndent()
        return parseWrappedPaywallMessages(message)
            .getOrThrow()
            .payload.messages
            .single() as PaywallMessage.Purchase
    }

    @Test
    fun purchase_withReplacement_parsesMode() {
        Given("a purchase message that asks to replace the existing subscription") {
            When("it is parsed") {
                val purchase = parsePurchase(""","replacement":{"mode":"charge_full_price"}""")

                Then("the replacement mode is set") {
                    assertEquals("annual", purchase.productId)
                    assertEquals(ProductReplacement.Mode.CHARGE_FULL_PRICE, purchase.replacementMode)
                }
            }
        }
    }

    @Test
    fun purchase_withoutReplacement_hasNoMode() {
        Given("a purchase message from a paywall that doesn't replace subscriptions") {
            When("it is parsed") {
                val purchase = parsePurchase("")

                Then("there is no replacement mode") {
                    assertNull(purchase.replacementMode)
                }
            }
        }
    }

    @Test
    fun purchase_withUnknownReplacementMode_hasNoMode() {
        Given("a purchase message with a replacement mode this SDK doesn't know") {
            When("it is parsed") {
                val purchase = parsePurchase(""","replacement":{"mode":"charge_later"}""")

                Then("it is parsed as a normal purchase") {
                    assertNull(purchase.replacementMode)
                }
            }
        }
    }

    @Test
    fun purchase_withoutProductIdentifier_parsesWithNullId() {
        Given("a purchase message for a product the page has no id for") {
            val message =
                """{"version":1,"payload":{"events":[{"event_name":"purchase","product":"productLeft"}]}}"""

            When("it is parsed") {
                val purchase =
                    parseWrappedPaywallMessages(message)
                        .getOrThrow()
                        .payload.messages
                        .single() as PaywallMessage.Purchase

                Then("the reference name is kept and the id is null") {
                    assertEquals("productLeft", purchase.product)
                    assertNull(purchase.productId)
                }
            }
        }
    }

    @Test
    fun malformedMessage_doesNotDropTheRestOfTheBatch() {
        Given("a batch with a malformed message followed by a close") {
            val message =
                """{"version":1,"payload":{"events":[{"event_name":"open_url"},{"event_name":"close"}]}}"""

            When("it is parsed") {
                val messages =
                    parseWrappedPaywallMessages(message)
                        .getOrThrow()
                        .payload.messages

                Then("the close message is still parsed") {
                    assertEquals(listOf(PaywallMessage.Close), messages)
                }
            }
        }
    }

    //    private val jsonFormat = Json { ignoreUnknownKeys = true }
//
//    @Test
//    fun testOnReadySerialization() {
//        val onReadyMessage = PaywallMessage.OnReady(version = "1.0.0")
//        val expectedJson = """{
//            "event_name": "ping",
//            "version": "1.0.0"
//        }"""
//
//
//        val actualJson = jsonFormat.encodeToString(onReadyMessage)
//        assertEquals(expectedJson, actualJson)
//
//        val actualMessage = jsonFormat.decodeFromString<PaywallMessage.OnReady>(expectedJson)
//        assertEquals(onReadyMessage, actualMessage)
//    }
//
//    @Test
//    fun testOpenUrlSerialization() {
//        val openUrlMessage = PaywallMessage.OpenUrl(url = "https://example.com")
//        val expectedJson = """{"url":"https://example.com"}"""
//
//        val actualJson = jsonFormat.encodeToString(openUrlMessage)
//        assertEquals(expectedJson, actualJson)
//
//        val actualMessage = jsonFormat.decodeFromString<PaywallMessage.OpenUrl>(expectedJson)
//        assertEquals(openUrlMessage, actualMessage)
//    }

    // Similar tests for other types...

    private fun parseEvent(event: String): PaywallMessage =
        parseWrappedPaywallMessages("""{"version":1,"payload":{"events":[$event]}}""")
            .getOrThrow()
            .payload.messages
            .single()

    @Test
    fun openUrlExternal_withoutTeleport_isAPlainLink() {
        Given("an external link message from a paywall that isn't teleporting") {
            val message =
                When("it is parsed") {
                    parseEvent("""{"event_name":"open_url_external","url":"https://example.com"}""")
                }

            Then("it is not a teleport") {
                assertEquals(PaywallMessage.OpenUrlInBrowser(URI("https://example.com")), message)
            }
        }
    }

    @Test
    fun openUrlExternal_withTeleport_parsesTheTeleport() {
        Given("an external link message that opens a teleport and says what it knows of it") {
            val message =
                When("it is parsed") {
                    parseEvent(
                        """{"event_name":"open_url_external","url":"https://pay.example.com/sw-teleport/abc",
                        "teleport":true,"waiting_screen":true,"teleport_id":"tp_1",
                        "product_identifier":"pro","should_dismiss":false}""",
                    )
                }

            Then("the teleport, its waiting screen and its details are set") {
                assertEquals(
                    PaywallMessage.OpenUrlInBrowser(
                        url = URI("https://pay.example.com/sw-teleport/abc"),
                        isTeleport = true,
                        drawsWaitingScreen = true,
                        teleport =
                            PaywallMessage.TeleportOpening(
                                teleportId = "tp_1",
                                productId = "pro",
                                shouldDismiss = false,
                            ),
                    ),
                    message,
                )
            }
        }
    }

    @Test
    fun openUrlExternal_withTeleportAlone_hasNoDetails() {
        Given("a teleport link message that says nothing more about the teleport") {
            val message =
                When("it is parsed") {
                    parseEvent("""{"event_name":"open_url_external","url":"https://pay.example.com","teleport":true}""")
                } as PaywallMessage.OpenUrlInBrowser

            Then("it is a teleport without details or a waiting screen to draw") {
                assertEquals(true, message.isTeleport)
                assertEquals(false, message.drawsWaitingScreen)
                assertNull(message.teleport)
            }
        }
    }

    @Test
    fun stripeCheckoutMessages_areParsed() {
        Given("the web checkout messages of a paywall page") {
            When("they are parsed") {
                val start =
                    parseEvent("""{"event_name":"stripe_checkout_start","checkout_context_id":"tp_1","product_identifier":"pro"}""")
                val complete =
                    parseEvent(
                        """{"event_name":"stripe_checkout_complete","checkout_context_id":"cc_1",
                        "product_identifier":"pro","should_dismiss":false}""",
                    )
                val completeWithoutDismissal =
                    parseEvent(
                        """{"event_name":"stripe_checkout_complete","checkout_context_id":"cc_1","product_identifier":"pro"}""",
                    )
                val abandon =
                    parseEvent("""{"event_name":"stripe_checkout_abandon","checkout_context_id":"tp_1","product_identifier":"pro"}""")

                Then("each carries its checkout and product") {
                    assertEquals(PaywallMessage.StripeCheckoutStart("tp_1", "pro"), start)
                    assertEquals(PaywallMessage.StripeCheckoutComplete("cc_1", "pro", false), complete)
                    assertEquals(PaywallMessage.StripeCheckoutComplete("cc_1", "pro", null), completeWithoutDismissal)
                    assertEquals(PaywallMessage.StripeCheckoutAbandon("tp_1", "pro"), abandon)
                }
            }
        }
    }

    @Test
    fun teleportWatchMessages_areParsed() {
        Given("the teleport watch messages of a paywall page") {
            When("they are parsed") {
                val start =
                    parseEvent(
                        """{"event_name":"teleport_watch_start","teleport_id":"tp_1",
                        "teleport_status_url":"https://example.com/a","checkout_status_url":"https://example.com/b",
                        "public_api_key":"pk"}""",
                    )
                val end = parseEvent("""{"event_name":"teleport_watch_end"}""")

                Then("they are known messages") {
                    assertEquals(
                        PaywallMessage.TeleportWatchStart(
                            teleportId = "tp_1",
                            teleportStatusUrl = URI("https://example.com/a"),
                            checkoutStatusUrl = URI("https://example.com/b"),
                            publicApiKey = "pk",
                        ),
                        start,
                    )
                    assertEquals(PaywallMessage.TeleportWatchEnd, end)
                }
            }
        }
    }

    @Test
    fun openUrlInBrowser_keepsTheConstructorItWasPublishedWith() {
        Given("code compiled against the SDK before teleports, which builds the message from a link alone") {
            val constructor = PaywallMessage.OpenUrlInBrowser::class.java.getConstructor(URI::class.java)

            When("it does so") {
                val message = constructor.newInstance(URI("https://example.com"))

                Then("the message is a plain link") {
                    assertEquals(PaywallMessage.OpenUrlInBrowser(URI("https://example.com")), message)
                    assertEquals(false, message.isTeleport)
                }
            }
        }
    }

    @Test
    fun teleportCallbacks_areNotOnThePublicDelegates() {
        Given("the public interfaces apps and wrappers may implement") {
            val delegateMethods =
                com.superwall.sdk.paywall.view.webview.messaging.PaywallMessageHandlerDelegate::class.java.methods.map { it.name }
            val factoryMethods = com.superwall.sdk.web.WebPaywallRedeemer.Factory::class.java.methods.map { it.name }

            Then("teleports added no methods to them") {
                assertEquals(emptyList<String>(), delegateMethods.filter { it.contains("teleport", ignoreCase = true) })
                assertEquals(
                    emptyList<String>(),
                    factoryMethods.filter { it == "completeWebPurchaseInPaywall" || it == "setPaywallPurchaseLoading" },
                )
            }
        }
    }
}
