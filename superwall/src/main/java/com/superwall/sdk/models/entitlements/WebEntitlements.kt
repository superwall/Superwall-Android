package com.superwall.sdk.models.entitlements

import com.superwall.sdk.models.customer.CustomerInfo
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class WebEntitlements(
    @SerialName("customerInfo")
    val customerInfo: CustomerInfo? = null,
    /**
     * The user's active entitlements. The server always sends `customerInfo` too; this is the
     * fallback for a response without it.
     */
    @SerialName("entitlements")
    val entitlements: List<Entitlement> = emptyList(),
)
