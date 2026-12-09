package com.superwall.sdk.paywall.view.webview.messaging

import android.app.Activity
import com.superwall.sdk.Given
import com.superwall.sdk.Then
import com.superwall.sdk.When
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent
import com.superwall.sdk.config.options.SuperwallOptions
import com.superwall.sdk.dependencies.OptionsFactory
import com.superwall.sdk.dependencies.VariablesFactory
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.misc.MainScope
import com.superwall.sdk.models.config.ComputedPropertyRequest
import com.superwall.sdk.models.events.EventData
import com.superwall.sdk.models.paywall.LocalNotificationType
import com.superwall.sdk.models.paywall.Paywall
import com.superwall.sdk.models.product.ProductVariable
import com.superwall.sdk.paywall.presentation.CustomCallbackRegistry
import com.superwall.sdk.paywall.view.PaywallViewState
import com.superwall.sdk.paywall.view.webview.templating.models.JsonVariables
import com.superwall.sdk.paywall.view.webview.templating.models.Variables
import com.superwall.sdk.permissions.PermissionStatus
import com.superwall.sdk.permissions.PermissionType
import com.superwall.sdk.permissions.UserPermissions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The paywall bridge behaves as the iOS SDK's does (parity audit of 2026-11-30): what the page's
 * messages decode to, and what the page and the delegate hear back.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PaywallBridgeIosParityTest {
    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(testDispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    // region Decoding

    private fun parse(vararg events: String): List<PaywallMessage> =
        parseWrappedPaywallMessages("""{"version":1,"payload":{"events":[${events.joinToString(",")}]}}""")
            .getOrThrow()
            .payload.messages

    @Test
    fun checkoutAndTeleportMessagesAreDecoded() {
        Given("the checkout and teleport messages a paywall sends") {
            When("they are parsed") {
                val messages =
                    parse(
                        """{"event_name":"stripe_checkout_start","checkout_context_id":"ctx","product_identifier":"p"}""",
                        """{"event_name":"stripe_checkout_complete","checkout_context_id":"ctx","product_identifier":"p","should_dismiss":false}""",
                        """{"event_name":"custom_checkout_abandon","product_identifier":"p","reason":"later"}""",
                        """{"event_name":"teleport_watch_end"}""",
                        """{"event_name":"initiate_web_checkout","checkout_context_id":"ctx"}""",
                        """{"event_name":"open_url_external","url":"https://pay.example.com","teleport":true,"teleport_id":"t1","waiting_screen":true}""",
                    )

                Then("each is kept, as on iOS") {
                    assertEquals(
                        listOf(
                            PaywallMessage.StripeCheckoutStart("ctx", "p"),
                            PaywallMessage.StripeCheckoutComplete("ctx", "p", shouldDismiss = false),
                            // An unknown reason counts as the buyer's.
                            PaywallMessage.CustomCheckoutAbandon("p", "buyer"),
                            PaywallMessage.TeleportWatchEnd,
                            PaywallMessage.InitiateWebCheckout("ctx"),
                            PaywallMessage.OpenUrlInBrowser(
                                java.net.URI("https://pay.example.com"),
                                drawsWaitingScreen = true,
                                isTeleport = true,
                                teleport = PaywallMessage.TeleportOpening("t1", null, null),
                            ),
                        ),
                        messages,
                    )
                }
            }
        }
    }

    @Test
    fun unknownPermissionIsKeptToBeAnsweredUnsupported() {
        Given("a request for App Tracking Transparency, which Android doesn't have") {
            When("it is parsed") {
                val messages = parse("""{"event_name":"request_permission","permission_type":"tracking","request_id":"r1"}""")

                Then("it is kept with its raw type") {
                    assertEquals(listOf(PaywallMessage.RequestUnsupportedPermission("tracking", "r1")), messages)
                }
            }
        }
    }

    @Test
    fun linksAreParsedLikeIos() {
        Given("links with characters a URL can't hold") {
            When("they are parsed") {
                val messages =
                    parse(
                        """{"event_name":"open_url","url":"https://example.com/a b"}""",
                        """{"event_name":"open_deep_link","link":"myapp://日本"}""",
                        """{"event_name":"open_url_external","url":"https://example.com/?q=%41%zz"}""",
                        """{"event_name":"open_url","url":"https://例え.jp/パス"}""",
                        """{"event_name":"open_url","url":""}""",
                        """{"event_name":"open_url","url":"https://exa mple.com"}""",
                        """{"event_name":"open_url","url":"https://my_host.example/path"}""",
                        """{"event_name":"open_url","url":"https://%65xample.com/path"}""",
                        """{"event_name":"open_url","url":"https:///path"}""",
                    )

                Then("they are encoded as iOS does instead of dropped, and an empty link or a broken host is dropped") {
                    assertEquals(
                        listOf(
                            "https://example.com/a%20b",
                            "myapp://%E6%97%A5%E6%9C%AC",
                            "https://example.com/?q=%41%25zz",
                            "https://xn--r8jz45g.jp/%E3%83%91%E3%82%B9",
                            "https://my_host.example/path",
                            "https://%65xample.com/path",
                        ),
                        messages.map {
                            when (it) {
                                is PaywallMessage.OpenUrl -> it.url.toString()
                                is PaywallMessage.OpenDeepLink -> it.url.toString()
                                is PaywallMessage.OpenUrlInBrowser -> it.url.toString()
                                else -> error("unexpected $it")
                            }
                        },
                    )
                }
            }
        }
    }

    @Test
    fun internationalizedHostsKeepTheirDomainAsOnIos() {
        Given("links whose host holds characters IDNA 2003 would map to another domain") {
            // Expected values are what Foundation's URL(string:) gives (UTS #46, non-transitional).
            val cases =
                listOf(
                    "https://faß.de/x" to "https://xn--fa-hia.de/x",
                    "https://Faß.DE/" to "https://xn--fa-hia.de/",
                    "https://straße.de/" to "https://xn--strae-oqa.de/",
                    "https://βόλος.gr/" to "https://xn--nxasmm1c.gr/",
                    "https://ΒΌΛΟΣ.gr/" to "https://xn--nxasmq6b.gr/",
                    "https://ς.gr/" to "https://xn--3xa.gr/",
                    "https://xς.Gr/" to "https://xn--x-ymb.gr/",
                    "https://\u0646\u0627\u0645\u0647\u200C\u0627\u06CC.com/" to "https://xn--mgba3gch31f060k.com/",
                    "https://Bücher.de/" to "https://xn--bcher-kva.de/",
                    "https://例え。jp/" to "https://xn--r8jz45g.jp/",
                    "https://faß.de:8080/p?q=ß#ß" to "https://xn--fa-hia.de:8080/p?q=%C3%9F#%C3%9F",
                    // A deviation character next to letters that plain lowercasing maps differently
                    // from UTS #46. Expected values are what a WHATWG URL parser gives.
                    "https://\u0130ß.de/" to "https://xn--i-qfa96n.de/",
                    "https://\uFF26\uFF41ß.de/" to "https://xn--fa-hia.de/",
                    "https://\u338Fß.de/" to "https://xn--kg-hia.de/",
                    "https://\u212Bß.de/" to "https://xn--zcal.de/",
                    "https://ΒΌΛΟΣß.gr/" to "https://xn--zca95l1aqu5c.gr/",
                    // Characters UTS #46 drops from a label: a soft hyphen, a zero width space
                    // and a variation selector.
                    "https://fa\u00ADß.de/" to "https://xn--fa-hia.de/",
                    "https://fa\u200Bß.de/" to "https://xn--fa-hia.de/",
                    "https://fa\uFE0Fß.de/" to "https://xn--fa-hia.de/",
                    "https://ß\u1E9E.de/" to "https://xn--ss-fia.de/",
                )

            When("they are parsed") {
                val messages = parse(*cases.map { """{"event_name":"open_url","url":"${it.first}"}""" }.toTypedArray())

                Then("the host is converted without changing which domain it names") {
                    assertEquals(cases.map { it.second }, messages.map { (it as PaywallMessage.OpenUrl).url.toString() })
                }
            }
        }
    }

    @Test
    fun malformedFieldsAreRejectedAsOnIos() {
        Given("messages with nulls, numbers or unknown values where a string or known value belongs") {
            When("they are parsed") {
                val messages =
                    parse(
                        """{"event_name":"open_url","url":null}""",
                        """{"event_name":"custom","data":null}""",
                        """{"event_name":"custom","data":0}""",
                        """{"event_name":"ping","version":0}""",
                        """{"event_name":"request_store_review","review_type":"later"}""",
                        """{"event_name":"purchase","product":"primary","should_dismiss":1.5}""",
                        """{"event_name":"schedule_notification","id":"pw_TRIAL_STARTED","type":"OTHER","title":"T","body":"B","delay":1}""",
                        """{"event_name":"schedule_notification","id":"pw_TRIAL_STARTED","type":"TRIAL_STARTED","subtitle":"S","body":"B","delay":1}""",
                        """{"event_name":"close"}""",
                    )

                Then("only the well-formed message is kept") {
                    assertEquals(listOf(PaywallMessage.Close), messages)
                }
            }
        }
    }

    @Test
    fun notificationWithoutStringIdIsSkipped() {
        Given("notifications whose id is missing, null, a number or a list, and one with a string id") {
            When("they are parsed") {
                val notification = """"type":"TRIAL_STARTED","title":"T","body":"B","delay":1"""
                val messages =
                    parse(
                        """{"event_name":"schedule_notification",$notification}""",
                        """{"event_name":"schedule_notification","id":null,$notification}""",
                        """{"event_name":"schedule_notification","id":0,$notification}""",
                        """{"event_name":"schedule_notification","id":[],$notification}""",
                        """{"event_name":"schedule_notification","id":{},$notification}""",
                        """{"event_name":"schedule_notification","id":"pw_TRIAL_STARTED",$notification}""",
                    )

                Then("only the notification with a string id is kept") {
                    assertEquals(
                        listOf(
                            PaywallMessage.ScheduleNotification(
                                id = "pw_TRIAL_STARTED",
                                type = LocalNotificationType.TrialStarted,
                                title = "T",
                                subtitle = "",
                                body = "B",
                                delay = 1L,
                            ),
                        ),
                        messages,
                    )
                }
            }
        }
    }

    @Test
    fun fractionalNotificationDelayIsKept() {
        Given("a notification with a fractional delay") {
            When("it is parsed") {
                val message =
                    parse(
                        """{"event_name":"schedule_notification","id":"pw_TRIAL_STARTED","type":"TRIAL_STARTED","title":"T","body":"B","delay":86400000.5}""",
                    ).single() as PaywallMessage.ScheduleNotification

                Then("the delay is the whole milliseconds, not zero") {
                    assertEquals(86_400_000L, message.delay)
                    assertEquals(LocalNotificationType.TrialStarted, message.type)
                }
            }
        }
    }

    @Test
    fun userAttributesKeepIntegersNullsAndTheGoodEntries() {
        Given("attributes with a whole number, a missing value and a broken entry") {
            When("they are parsed") {
                val message =
                    parse(
                        """{"event_name":"user_attribute_updated","attributes":[{"key":"age","value":30},"junk",{"value":1},{"key":"gone"},{"key":"ratio","value":1.5}]}""",
                    ).single() as PaywallMessage.UserAttributesUpdated

                Then("the whole number stays an Int, the missing value is null and the broken entries are skipped") {
                    assertEquals(mapOf("age" to 30, "gone" to null, "ratio" to 1.5), message.data)
                }
            }
        }
    }

    @Test
    fun placementWithoutObjectParamsAndUpdateWithoutAttributeListAreSkipped() {
        Given("a placement whose params aren't an object and attribute updates whose attributes aren't a list") {
            When("they are parsed") {
                val messages =
                    parse(
                        """{"event_name":"custom_placement","name":"p","params":"x"}""",
                        """{"event_name":"custom_placement","name":"p","params":1}""",
                        """{"event_name":"custom_placement","name":"p","params":[]}""",
                        """{"event_name":"custom_placement","name":"p","params":null}""",
                        """{"event_name":"custom_placement","name":"p","params":{"a":1}}""",
                        """{"event_name":"user_attribute_updated","attributes":{"key":"a","value":1}}""",
                        """{"event_name":"user_attribute_updated","attributes":0}""",
                        """{"event_name":"user_attribute_updated","attributes":null}""",
                        """{"event_name":"user_attribute_updated","attributes":[]}""",
                    )

                Then("only the placement with object params and the update with a list are kept") {
                    assertEquals(
                        listOf(
                            PaywallMessage.CustomPlacement("p", Json.parseToJsonElement("""{"a":1}""").jsonObject),
                            PaywallMessage.UserAttributesUpdated(emptyMap()),
                        ),
                        messages,
                    )
                }
            }
        }
    }

    @Test
    fun pageViewWithATimeAnIntCannotHoldIsKeptWithoutIt() {
        Given("page views whose time on the previous page is past 32 bits, and one whose time is text") {
            When("they are parsed") {
                val pageView =
                    """"event_name":"page_view","page_node_id":"p2","flow_position":1,"page_name":"Plans",""" +
                        """"navigation_node_id":"n1","type":"forward","previous_flow_position":0"""
                val messages =
                    parse(
                        """{$pageView,"time_on_previous_page_ms":2147483648}""",
                        """{$pageView,"time_on_previous_page_ms":-2147483649}""",
                        """{$pageView,"time_on_previous_page_ms":"long"}""",
                        """{$pageView,"time_on_previous_page_ms":1500}""",
                    )

                Then("the page views with a number are kept, without a time an Int can't hold") {
                    assertEquals(
                        listOf(null, null, 1500),
                        messages.map { (it as PaywallMessage.PageView).data.timeOnPreviousPageMs },
                    )
                    assertTrue(messages.all { (it as PaywallMessage.PageView).data.previousFlowPosition == 0 })
                }
            }
        }
    }

    @Test
    fun callbackVariablesKeepIntegers() {
        Given("a callback request with a whole-number variable") {
            When("it is parsed") {
                val message =
                    parse(
                        """{"event_name":"request_callback","request_id":"r","name":"n","behavior":"blocking","variables":{"x":1}}""",
                    ).single() as PaywallMessage.RequestCallback

                Then("the variable is an Int") {
                    assertEquals(1, message.variables?.get("x"))
                }
            }
        }
    }

    @Test
    fun templatesKeepNullsInsideListsAndMaps() {
        Given("user attributes holding a list and a map with nulls in them") {
            val variables =
                Variables(
                    user = mapOf("list" to listOf(1, null, 2), "map" to mapOf("a" to null, "b" to 1)),
                    device = emptyMap(),
                    params = emptyMap(),
                )

            When("they are encoded for the paywall") {
                val user =
                    Json
                        .parseToJsonElement(Json.encodeToString(variables))
                        .jsonObject["user"]!!
                        .jsonObject

                Then("the nulls are kept, as on iOS") {
                    assertEquals("[1,null,2]", user["list"].toString())
                    assertEquals("""{"a":null,"b":1}""", user["map"].toString())
                }
            }
        }
    }

    // endregion

    // region Handling

    private class Recorder(
        initial: PaywallViewState,
    ) : PaywallMessageHandlerDelegate {
        private var _state = initial
        override val state get() = _state
        val evaluations = mutableListOf<String>()
        val events = mutableListOf<PaywallWebEvent>()
        val sheets = mutableListOf<String>()

        override fun updateState(update: PaywallViewState.Updates) {
            _state = update.transform(_state)
        }

        override fun eventDidOccur(paywallWebEvent: PaywallWebEvent) {
            events.add(paywallWebEvent)
        }

        override fun openDeepLink(url: String) {}

        override fun presentBrowserInApp(url: String) {}

        override fun presentBrowserExternal(url: String) {}

        override fun evaluate(
            code: String,
            resultCallback: ((String?) -> Unit)?,
        ) {
            evaluations.add(code)
            resultCallback?.invoke(null)
        }

        override fun presentPaymentSheet(url: String) {
            sheets.add(url)
        }

        /** Every event the page received through accept64 (encodeToB64 is the identity). */
        fun pageEvents(): List<JsonObject> =
            evaluations.flatMap { script ->
                Regex("accept64\\('(.*?)'\\)").findAll(script).flatMap { match ->
                    runCatching {
                        Json.parseToJsonElement(match.groupValues[1]).jsonArray.map { it.jsonObject }
                    }.getOrDefault(emptyList())
                }
            }

        fun pageEvents(name: String) = pageEvents().filter { it["event_name"]?.jsonPrimitive?.content == name }
    }

    private val tracked = mutableListOf<TrackableSuperwallEvent>()

    private fun handler() =
        PaywallMessageHandler(
            factory =
                object : VariablesFactory {
                    override suspend fun makeJsonVariables(
                        products: List<ProductVariable>?,
                        computedPropertyRequests: List<ComputedPropertyRequest>,
                        event: EventData?,
                    ) = JsonVariables("template_variables", Variables(emptyMap(), emptyMap(), emptyMap()))
                },
            options =
                object : OptionsFactory {
                    override fun makeSuperwallOptions() = SuperwallOptions()
                },
            track = { tracked.add(it) },
            setAttributes = { },
            getView = { null },
            mainScope = MainScope(testDispatcher),
            ioScope = IOScope(testDispatcher),
            encodeToB64 = { it },
            userPermissions =
                object : UserPermissions {
                    override fun hasPermission(permission: PermissionType) = PermissionStatus.GRANTED

                    override suspend fun requestPermission(
                        activity: Activity,
                        permission: PermissionType,
                    ) = PermissionStatus.GRANTED
                },
            getActivity = { null },
            customCallbackRegistry = CustomCallbackRegistry(),
        )

    private fun presentedState() =
        PaywallViewState(paywall = Paywall.stub().copy(paywalljsVersion = null), locale = "en-US")
            .let { PaywallViewState.Updates.SetPresentedAndFinished.transform(it) }

    @Test
    fun paywallOpenCarriesThePresentation() =
        runTest(testDispatcher) {
            Given("an open paywall whose page is ready") {
                val recorder = Recorder(presentedState())
                val handler = handler().also { it.messageHandler = recorder }
                handler.handle(PaywallMessage.OnReady("4.0.0"))
                advanceUntilIdle()

                When("the paywall opens") {
                    handler.handle(PaywallMessage.PaywallOpen)
                    advanceUntilIdle()

                    Then("paywall_open says how it was presented") {
                        val open = recorder.pageEvents("paywall_open").single()
                        assertEquals(recorder.state.info.presentedBy, open["presented_by"]?.jsonPrimitive?.content)
                    }
                }
            }
        }

    @Test
    fun anUnknownPermissionIsAnsweredUnsupported() =
        runTest(testDispatcher) {
            Given("a ready paywall") {
                val recorder = Recorder(presentedState())
                val handler = handler().also { it.messageHandler = recorder }

                When("the page asks for a permission Android doesn't have") {
                    handler.handle(PaywallMessage.RequestUnsupportedPermission("tracking", "r1"))
                    advanceUntilIdle()

                    Then("it is answered right away with unsupported") {
                        val result = recorder.pageEvents("permission_result").single()
                        assertEquals("tracking", result["permission_type"]?.jsonPrimitive?.content)
                        assertEquals("r1", result["request_id"]?.jsonPrimitive?.content)
                        assertEquals("unsupported", result["status"]?.jsonPrimitive?.content)
                    }
                }
            }
        }

    @Test
    fun thePaymentSheetIsNotReportedAsAnOpenedUrl() =
        runTest(testDispatcher) {
            Given("a presented paywall") {
                val recorder = Recorder(presentedState())
                val handler = handler().also { it.messageHandler = recorder }

                When("the page opens web checkout in the payment sheet") {
                    handler.handle(
                        PaywallMessage.OpenUrl(
                            java.net.URI("https://checkout.example.com"),
                            PaywallMessage.OpenUrl.BrowserType.PAYMENT_SHEET,
                        ),
                    )
                    advanceUntilIdle()

                    Then("the sheet opens and the delegate isn't told a URL opened") {
                        assertEquals(listOf("https://checkout.example.com"), recorder.sheets)
                        assertTrue(recorder.events.none { it is PaywallWebEvent.OpenedURL })
                    }
                }
            }
        }

    @Test
    fun stripeCheckoutAndTeleportsAreTracked() =
        runTest(testDispatcher) {
            Given("a presented paywall") {
                val recorder = Recorder(presentedState())
                val handler = handler().also { it.messageHandler = recorder }

                When("the page runs a Stripe checkout and opens a teleport") {
                    handler.handle(PaywallMessage.StripeCheckoutStart("ctx", "p"))
                    handler.handle(PaywallMessage.StripeCheckoutSubmit("ctx", "p"))
                    handler.handle(PaywallMessage.StripeCheckoutComplete("ctx", "p", null))
                    handler.handle(PaywallMessage.StripeCheckoutFail("ctx", "p"))
                    handler.handle(PaywallMessage.StripeCheckoutAbandon("ctx", "p"))
                    handler.handle(PaywallMessage.OpenUrlInBrowser(java.net.URI("https://pay.example.com"), isTeleport = true))
                    handler.handle(PaywallMessage.OpenUrlInBrowser(java.net.URI("https://example.com")))
                    advanceUntilIdle()

                    Then("the same events as iOS are tracked") {
                        assertEquals(
                            listOf(
                                "stripeCheckout_start",
                                "stripeCheckout_submit",
                                "stripeCheckout_complete",
                                "stripeCheckout_fail",
                                "teleport_open",
                            ),
                            tracked.map { it.rawName },
                        )
                        val start = tracked.first() as InternalSuperwallEvent.StripeCheckout
                        val params = start.getSuperwallParameters()
                        assertEquals("STRIPE", params["store"])
                        assertEquals("p", params["product_identifier"])
                        assertNull(params["checkout_context_id"])
                    }
                }
            }
        }

    // endregion
}
