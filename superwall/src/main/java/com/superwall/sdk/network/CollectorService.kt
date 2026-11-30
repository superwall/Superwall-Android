package com.superwall.sdk.network

import com.superwall.sdk.dependencies.ApiFactory
import com.superwall.sdk.models.events.EventsRequest
import com.superwall.sdk.models.events.EventsResponse
import com.superwall.sdk.network.session.CustomHttpUrlConnection
import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class CollectorService(
    override val host: String,
    override val version: String,
    val factory: ApiFactory,
    private val json: Json,
    override val customHttpUrlConnection: CustomHttpUrlConnection,
) : NetworkService() {
    override suspend fun makeHeaders(
        isForDebugging: Boolean,
        requestId: String,
    ): Map<String, String> = factory.makeHeaders(isForDebugging, requestId)

    suspend fun events(eventsRequest: EventsRequest) =
        post<EventsResponse>(
            "events",
            body = encodeEvents(eventsRequest, json).toByteArray(),
        )
}

/**
 * Encodes the batch, leaving out any event that can't be encoded (such as one holding a
 * value JSON can't represent) rather than losing every event in the batch with it.
 */
internal fun encodeEvents(
    eventsRequest: EventsRequest,
    json: Json,
): String =
    try {
        json.encodeToString(eventsRequest)
    } catch (e: SerializationException) {
        val encodable =
            eventsRequest.events.filter { event ->
                try {
                    json.encodeToString(event)
                    true
                } catch (e: SerializationException) {
                    Logger.debug(
                        LogLevel.warn,
                        LogScope.network,
                        // Only the name: the error can quote the event's parameters.
                        "Dropped event ${event.name} that couldn't be encoded",
                    )
                    false
                }
            }
        json.encodeToString(EventsRequest(encodable))
    }
