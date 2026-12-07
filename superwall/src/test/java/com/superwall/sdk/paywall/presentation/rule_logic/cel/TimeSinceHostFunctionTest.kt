package com.superwall.sdk.paywall.presentation.rule_logic.cel

import com.superwall.sdk.models.config.ComputedPropertyRequest
import com.superwall.sdk.models.events.EventData
import com.superwall.sdk.paywall.presentation.rule_logic.cel.models.PassableValue
import com.superwall.sdk.storage.core_data.CoreDataManager
import com.superwall.supercel.ResultCallback
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.ClassDiscriminatorMode
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Date

class TimeSinceHostFunctionTest {
    @OptIn(ExperimentalSerializationApi::class)
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            classDiscriminatorMode = ClassDiscriminatorMode.ALL_JSON_OBJECTS
            classDiscriminator = "type"
        }
    private val storage = mockk<CoreDataManager>()

    private fun call(
        name: String,
        placement: String,
        evaluating: EventData?,
    ): String {
        val callback = mockk<ResultCallback>(relaxed = true)
        val result = slot<String>()
        SuperscriptHostContext(json, storage, evaluating)
            .deviceProperty(name, json.encodeToString(listOf(PassableValue.StringValue(placement))), callback)
        verify { callback.onResult(capture(result)) }
        return result.captured
    }

    private fun encoded(value: PassableValue) = json.encodeToString(value)

    @Test
    fun placementThatNeverHappenedIsNull() {
        coEvery { storage.getComputedPropertySinceEvent(any(), any()) } returns null

        // It used to be 0, so `device.daysSince("never") < 3` matched.
        assertEquals(encoded(PassableValue.NullValue), call("daysSince", "never", evaluating = null))
    }

    @Test
    fun samePlacementIsMeasuredFromTheOneBeforeIt() {
        val evaluating = EventData(name = "self", parameters = emptyMap(), createdAt = Date())
        val request = slot<ComputedPropertyRequest>()
        coEvery { storage.getComputedPropertySinceEvent(evaluating, capture(request)) } returns 3

        assertEquals(encoded(PassableValue.IntValue(3)), call("hoursSince", "self", evaluating))
        assertEquals("self", request.captured.eventName)
    }

    @Test
    fun firstOccurrenceOfTheEvaluatedPlacementIsZero() {
        val evaluating = EventData(name = "self", parameters = emptyMap(), createdAt = Date())
        coEvery { storage.getComputedPropertySinceEvent(evaluating, any()) } returns null

        assertEquals(encoded(PassableValue.IntValue(0)), call("hoursSince", "self", evaluating))
        assertEquals(encoded(PassableValue.NullValue), call("hoursSince", "other", evaluating))
    }

    @Test
    fun yearsSinceIsAvailable() {
        val request = slot<ComputedPropertyRequest>()
        coEvery { storage.getComputedPropertySinceEvent(any(), capture(request)) } returns 1

        // It used to answer `false` for every name.
        assertEquals(encoded(PassableValue.IntValue(1)), call("yearsSince", "d400", evaluating = null))
        assertEquals(ComputedPropertyRequest.ComputedPropertyRequestType.YEARS_SINCE, request.captured.type)
    }
}
