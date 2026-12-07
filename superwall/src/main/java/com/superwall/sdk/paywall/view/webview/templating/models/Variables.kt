package com.superwall.sdk.paywall.view.webview.templating.models

import com.superwall.sdk.models.customer.CustomerInfo
import com.superwall.sdk.models.product.ProductVariable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class Variables(
    val user: Map<
        String,
        @Serializable(with = TemplateValueSerializer::class)
        Any?,
    >,
    val device: Map<
        String,
        @Serializable(with = TemplateValueSerializer::class)
        Any?,
    >,
    val params: Map<
        String,
        @Serializable(with = TemplateValueSerializer::class)
        Any?,
    >,
    var products: List<ProductVariable> = emptyList(),
    var primary: Map<
        String,
        @Serializable(with = TemplateValueSerializer::class)
        Any?,
    > = emptyMap(),
    var secondary: Map<
        String,
        @Serializable(with = TemplateValueSerializer::class)
        Any?,
    > = emptyMap(),
    var tertiary: Map<
        String,
        @Serializable(with = TemplateValueSerializer::class)
        Any?,
    > = emptyMap(),
) {
    constructor(
        products: List<ProductVariable>?,
        params: Map<String, Any?>?,
        userAttributes: Map<String, Any?>,
        templateDeviceDictionary: Map<String, Any?>?,
    ) : this(
        user = userAttributes,
        device = templateDeviceDictionary ?: emptyMap(),
        params = params ?: emptyMap(),
    ) {
        products?.forEach { productVariable ->
            when (productVariable.name) {
                "primary" -> primary = productVariable.attributes
                "secondary" -> secondary = productVariable.attributes
                "tertiary" -> tertiary = productVariable.attributes
            }
        }
        products?.let {
            this.products = it
        }
    }

    fun templated(): JsonVariables =
        JsonVariables(
            eventName = "template_variables",
            variables = this,
        )
}

/**
 * The device variables the paywall page gets: the device attributes and the customer info, which
 * only the page gets, with the SDK's own objects as [withoutUnknownFieldsOfSdkObjects] leaves them.
 */
internal fun pageDeviceVariables(
    deviceAttributes: Map<String, Any?>,
    customerInfo: CustomerInfo,
): Map<String, Any?> = (deviceAttributes + ("customerInfo" to customerInfo.toTemplateParams())).withoutUnknownFieldsOfSdkObjects()

/**
 * The device variables as the paywall page gets them. The SDK's own entitlement and customer
 * info objects leave out a field that has no value, as they do on iOS: only an audience filter
 * reads such a field as `null`. A `null` the app or the server put inside a map stays.
 */
internal fun Map<String, Any?>.withoutUnknownFieldsOfSdkObjects(): Map<String, Any?> =
    mapValues { (key, value) -> if (key in SDK_OBJECT_KEYS) value.withoutNullFields() else value }

private val SDK_OBJECT_KEYS = setOf("activeEntitlementObjects", "customerInfo")

private fun Any?.withoutNullFields(): Any? =
    when (this) {
        is Map<*, *> -> entries.filter { it.value != null }.associate { it.key to it.value.withoutNullFields() }
        is List<*> -> map { it.withoutNullFields() }
        else -> this
    }

@Serializable
data class JsonVariables(
    @SerialName("event_name")
    val eventName: String,
    val variables: Variables,
)
