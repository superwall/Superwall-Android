package com.superwall.sdk.network

sealed class NetworkError(
    message: String,
    cause: Throwable? = null,
) : Throwable(message, cause) {
    data class Unknown(
        override val cause: Throwable? = null,
    ) : NetworkError(cause?.localizedMessage ?: cause?.message ?: "Unknown error occurred.", cause)

    class NotAuthenticated : NetworkError("Unauthorized.")

    object Timeout : NetworkError("Timeout occured.")

    class Decoding(
        cause: Throwable? = null,
    ) : NetworkError("Decoding error ${cause?.message}", cause)

    class NotFound : NetworkError("Not found.")

    class InvalidUrl : NetworkError("URL invalid.")

    /** The server answered with [statusCode], which isn't a success, 401 or 404. */
    class Http(
        val statusCode: Int,
    ) : NetworkError("Request failed with HTTP status $statusCode.")

    internal companion object {
        /** The error for a response with a status code outside 2xx, as iOS maps it. */
        fun fromStatusCode(statusCode: Int): NetworkError =
            when (statusCode) {
                401 -> NotAuthenticated()
                404 -> NotFound()
                else -> Http(statusCode)
            }
    }
}
