package com.superwall.sdk.network

import com.superwall.sdk.models.events.EventData
import com.superwall.sdk.models.events.EventsRequest
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Date

class CollectorServiceTest {
    private val service =
        CollectorService(
            host = "collector.superwall.me",
            version = "/api/v1/",
            factory = mockk(relaxed = true),
            json = JsonFactory.JSON,
            customHttpUrlConnection = mockk(relaxed = true),
        )

    private fun event(
        name: String,
        value: Any,
    ) = EventData(name = name, parameters = mapOf("k" to value), createdAt = Date(0))

    @Test
    fun encodedEvents_dropsOnlyTheEventThatCantBeEncoded() {
        val request = EventsRequest(listOf(event("a", 1), event("b", Double.NaN), event("c", Double.NEGATIVE_INFINITY), event("d", "x")))

        val body = service.encodedEvents(request)!!

        val names =
            Json
                .parseToJsonElement(body)
                .jsonObject["events"]!!
                .jsonArray
                .map { it.jsonObject["event_name"]!!.jsonPrimitive.content }
        assertEquals(listOf("a", "d"), names)
    }

    @Test
    fun encodedEvents_returnsNullWhenNoEventCanBeEncoded() {
        assertNull(service.encodedEvents(EventsRequest(listOf(event("b", Double.NaN)))))
    }
}
