package com.superwall.sdk.models.paywall

import com.superwall.sdk.models.serialization.LenientIntSerializer
import com.superwall.sdk.models.serialization.LenientLongSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class PaywallWebviewUrl(
    @SerialName("url")
    val url: String,
    @SerialName("timeout_ms")
    @Serializable(with = LenientLongSerializer::class)
    val timeout: Long,
    // The backend types this as a float; a fraction is rounded.
    @SerialName("percentage")
    @Serializable(with = LenientIntSerializer::class)
    val score: Int,
) {
    @Serializable
    data class Config(
        @SerialName("max_attempts")
        val maxAttempts: Int,
        @SerialName("endpoints")
        val endpoints: List<PaywallWebviewUrl>,
    )
}
