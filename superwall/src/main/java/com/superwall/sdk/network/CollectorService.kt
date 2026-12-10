package com.superwall.sdk.network

import com.superwall.sdk.dependencies.ApiFactory
import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.misc.Either
import com.superwall.sdk.models.events.EventsRequest
import com.superwall.sdk.models.events.EventsResponse
import com.superwall.sdk.network.session.CustomHttpUrlConnection
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class CollectorService(
    override val host: String,
    override val version: String,
    val factory: ApiFactory,
    private val json: Json,
    override val customHttpUrlConnection: CustomHttpUrlConnection,
    override val scheme: String = Api.scheme,
    override val port: Int? = null,
) : NetworkService() {
    override suspend fun makeHeaders(
        isForDebugging: Boolean,
        requestId: String,
    ): Map<String, String> = factory.makeHeaders(isForDebugging, requestId)

    suspend fun events(eventsRequest: EventsRequest): Either<EventsResponse, NetworkError> {
        val body =
            encodedEvents(eventsRequest)
                ?: return Either.Failure(NetworkError.Unknown(SerializationException("No event in the batch could be encoded")))
        return post<EventsResponse>(
            "events",
            body = body.toByteArray(),
        )
    }

    /**
     * Encodes the batch, leaving out any event that can't be encoded rather than losing every
     * event in the batch with it. Returns null when no event is left.
     */
    internal fun encodedEvents(eventsRequest: EventsRequest): String? {
        try {
            return json.encodeToString(eventsRequest)
        } catch (e: SerializationException) {
            // Find the events that can't be encoded below.
        }
        val encodable =
            eventsRequest.events.filter { event ->
                try {
                    json.encodeToString(EventsRequest(listOf(event)))
                    true
                } catch (e: SerializationException) {
                    Logger.debug(
                        logLevel = LogLevel.warn,
                        scope = LogScope.network,
                        message = "Dropped an event that couldn't be encoded",
                        info = mapOf("event_name" to event.name),
                    )
                    false
                }
            }
        if (encodable.isEmpty()) return null
        return json.encodeToString(EventsRequest(encodable))
    }
}
