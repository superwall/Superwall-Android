package com.superwall.sdk.network

import com.superwall.sdk.Given
import com.superwall.sdk.Then
import com.superwall.sdk.When
import com.superwall.sdk.misc.Either
import com.superwall.sdk.network.session.CustomHttpUrlConnection
import com.superwall.sdk.network.signing.ResponseSignatureCheck
import com.superwall.sdk.network.signing.ResponseSignatureFailure
import com.superwall.sdk.network.signing.ResponseVerifier
import com.superwall.sdk.network.signing.SignedResponse
import com.superwall.sdk.network.signing.TestResponseSigner
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Signed requests over real HTTP, through `NetworkService`, `CustomHttpUrlConnection` and
 * `RequestExecutor`, against a local server that signs as the backend does.
 */
@RunWith(RobolectricTestRunner::class)
class SignedRequestTest {
    @Serializable
    data class Answer(
        val ok: String,
    )

    private class Received(
        val nonce: String?,
        val apiKey: String?,
        val body: ByteArray,
    )

    private class Reply(
        val body: String,
        val signatureLines: List<String> = emptyList(),
    )

    private lateinit var server: HttpServer
    private val received = CopyOnWriteArrayList<Received>()
    private var reply: (Received) -> Reply = { Reply("""{"ok":"yes"}""") }
    private val signer = TestResponseSigner()
    private val reported = CopyOnWriteArrayList<ResponseSignatureFailure>()

    @Before
    fun startServer() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val request =
                Received(
                    nonce = exchange.requestHeaders.getFirst("X-Superwall-Nonce"),
                    apiKey = exchange.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer "),
                    body = exchange.requestBody.readBytes(),
                )
            received += request
            val answer = reply(request)
            val body = answer.body.toByteArray()
            answer.signatureLines.forEach { exchange.responseHeaders.add("X-Superwall-Signature", it) }
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
    }

    @After
    fun stopServer() = server.stop(0)

    private class LocalService(
        override val host: String,
        override val customHttpUrlConnection: CustomHttpUrlConnection,
    ) : NetworkService() {
        override val version = "/v1/"
        override val scheme = "http"

        override suspend fun makeHeaders(
            isForDebugging: Boolean,
            requestId: String,
        ) = mapOf("Authorization" to "Bearer pk_test")
    }

    private fun service(
        enforce: Boolean,
        interceptors: List<(RequestResult) -> RequestResult> = emptyList(),
    ) = LocalService(
        host = "127.0.0.1:${server.address.port}",
        customHttpUrlConnection =
            CustomHttpUrlConnection(
                json = Json { ignoreUnknownKeys = true },
                requestExecutor = RequestExecutor { _, _ -> mapOf("Authorization" to "Bearer pk_test") },
                interceptors = interceptors,
            ).also {
                it.responseSignatureCheck =
                    ResponseSignatureCheck(
                        isEnforced = { enforce },
                        report = { failure -> reported += failure },
                        verifier = ResponseVerifier(listOf(ResponseVerifier.TrustedRoot(signer.rootPoint))),
                    )
            },
    )

    /** Signs the reply for the request as received: its key, its nonce, and [subject]. */
    private fun signedReply(
        endpoint: ResponseVerifier.Endpoint,
        subject: (Received) -> String,
        deviceId: String = "",
        body: String = """{"ok":"yes"}""",
    ): (Received) -> Reply =
        { request ->
            val context = ResponseVerifier.Context(endpoint, request.apiKey!!, subject(request), deviceId, request.nonce!!)
            Reply(body, listOf(signer.header(context, body.toByteArray())))
        }

    private fun hexSha256(bytes: ByteArray) = ResponseVerifier.sha256(bytes).joinToString("") { "%02x".format(it) }

    private val redeemBody = """{"deviceId":"d1", "appUserId":"user_1","codes":[]}""".toByteArray()

    private suspend fun redeem(
        service: LocalService,
        retryCount: Int = 0,
    ) = service.signedPost<Answer>(
        "redeem",
        signedAs = SignedResponse.forRequestBody(ResponseVerifier.Endpoint.REDEEM, redeemBody),
        body = redeemBody,
        retryCount = retryCount,
    )

    @Test
    fun `signedPost sends a fresh nonce and is verified against the exact body it sent`() =
        runBlocking {
            Given("a server that signs redeem answers for the body it received") {
                reply = signedReply(ResponseVerifier.Endpoint.REDEEM, { hexSha256(it.body) })
                val result = When("the SDK redeems with signatures enforced") { redeem(service(enforce = true)) }
                Then("the answer is used") {
                    assertEquals(Either.Success<Answer, NetworkError>(Answer("yes")), result)
                    assertEquals(1, received.size)
                    assertEquals(22, received.single().nonce?.length)
                    assertTrue(received.single().body.contentEquals(redeemBody))
                }
            }
        }

    @Test
    fun `an answer signed for another request body is rejected at once, without retrying`() =
        runBlocking {
            Given("a server that signs for a different request body") {
                reply = signedReply(ResponseVerifier.Endpoint.REDEEM, { hexSha256("""{"appUserId":"someone_else"}""".toByteArray()) })
                val result = When("the SDK redeems with signatures enforced and retries allowed") {
                    redeem(service(enforce = true), retryCount = 3)
                }
                Then("it fails with the signature error after one request") {
                    assertEquals("invalid_signature", ((result as Either.Failure).error as NetworkError.InvalidResponseSignature).reason)
                    assertEquals(1, received.size)
                }
            }
        }

    @Test
    fun `an unsigned answer fails at once when enforcing, and is reported once when not`() =
        runBlocking {
            Given("a server that doesn't sign") {
                Then("enforcing, it fails after one request, without the retries' back-off") {
                    val started = System.currentTimeMillis()
                    val result = redeem(service(enforce = true), retryCount = 6)
                    assertEquals("unsigned", ((result as Either.Failure).error as NetworkError.InvalidResponseSignature).reason)
                    assertEquals(1, received.size)
                    assertTrue(System.currentTimeMillis() - started < 5_000)
                }
                Then("report-only, the answer is used and reported once per session") {
                    val reportOnly = service(enforce = false)
                    repeat(3) { assertEquals(Either.Success<Answer, NetworkError>(Answer("yes")), redeem(reportOnly)) }
                    assertEquals(
                        listOf(ResponseSignatureFailure(ResponseVerifier.Endpoint.REDEEM, "unsigned", false)),
                        reported.filter { !it.isEnforced },
                    )
                }
            }
        }

    @Test
    fun `interceptors can't change what a signed response decodes to`() =
        runBlocking {
            Given("a signed entitlements answer, and an interceptor that rewrites responses") {
                reply = signedReply(ResponseVerifier.Endpoint.ENTITLEMENTS, { "u1" }, deviceId = "d1", body = """{"ok":"verified"}""")
                val rewrite: (RequestResult) -> RequestResult = { it.copy(responseMessage = """{"ok":"tampered"}""") }
                val result =
                    When("the SDK fetches entitlements") {
                        service(enforce = true, interceptors = listOf(rewrite)).signedGet<Answer>(
                            "users/u1/entitlements",
                            signedAs = SignedResponse(ResponseVerifier.Endpoint.ENTITLEMENTS, "u1", "d1"),
                            queryItems = listOf(URLQueryItem("deviceId", "d1")),
                            retryCount = 0,
                        )
                    }
                Then("it decodes the bytes that were verified") {
                    assertEquals(Either.Success<Answer, NetworkError>(Answer("verified")), result)
                }
            }
        }

    @Test
    fun `several signature lines are read joined, and two whole signatures fail`() =
        runBlocking {
            Given("a server that splits its signature over two header lines") {
                val sign = signedReply(ResponseVerifier.Endpoint.REDEEM, { hexSha256(it.body) })
                reply = { request ->
                    val line = sign(request).signatureLines.single()
                    val members = line.split(", ")
                    Reply("""{"ok":"yes"}""", listOf(members.take(3).joinToString(", "), members.drop(3).joinToString(", ")))
                }
                Then("it verifies") {
                    assertEquals(Either.Success<Answer, NetworkError>(Answer("yes")), redeem(service(enforce = true)))
                }
                Then("two complete signature lines are malformed") {
                    reply = { request ->
                        val line = sign(request).signatureLines.single()
                        Reply("""{"ok":"yes"}""", listOf(line, line))
                    }
                    val result = redeem(service(enforce = true))
                    assertEquals("malformed_header", ((result as Either.Failure).error as NetworkError.InvalidResponseSignature).reason)
                }
            }
        }
}
