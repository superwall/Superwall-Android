package com.superwall.sdk.network

import kotlinx.serialization.Serializable
import java.net.URI
import java.util.*
import kotlin.time.Duration

data class URLQueryItem(
    val name: String,
    val value: String,
)

class NetworkRequestData<Response>(
    val components: Components? = null,
    val url: URI? = null,
    var method: HttpMethod = HttpMethod.GET,
    var requestId: String = UUID.randomUUID().toString(),
    var isForDebugging: Boolean = false,
    val factory: suspend (isForDebugging: Boolean, requestId: String) -> Map<String, String>,
    val timeout: Duration?,
) where Response : @Serializable Any {
    enum class HttpMethod(
        val method: String,
    ) {
        GET("GET"),
        POST("POST"),
    }

    data class Components(
        var scheme: String? = Api.scheme,
        val host: String? = null,
        val port: Int? = null,
        val path: String,
        var queryItems: List<URLQueryItem>? = null,
        var bodyData: ByteArray? = null,
    )

    /**
     * This request with [attemptTimeout] as each attempt's connect and read timeout. For a request
     * whose caller's deadline ends it: a second longer than the deadline (at most 60 s), so that
     * the deadline ends the attempt, and close to it, so that an attempt the deadline could not
     * disconnect ends soon after.
     */
    @PublishedApi
    internal fun withAttemptTimeout(attemptTimeout: Duration): NetworkRequestData<Response> =
        NetworkRequestData(
            components = components,
            url = url,
            method = method,
            requestId = requestId,
            isForDebugging = isForDebugging,
            factory = factory,
            timeout = attemptTimeout,
        )

    fun copyWithUrl(newUrl: URI) =
        NetworkRequestData<Response>(
            components =
                if (components == null) {
                    null
                } else {
                    components.copy(
                        scheme = newUrl.scheme,
                        host = newUrl.host,
                        port = newUrl.port.takeIf { it != -1 },
                        path = newUrl.path,
                        queryItems = components.queryItems,
                        bodyData = components.bodyData,
                    )
                },
            url = if (url == null) null else newUrl,
            method = method,
            requestId = requestId,
            isForDebugging = isForDebugging,
            factory = factory,
            timeout = timeout,
        )
}
