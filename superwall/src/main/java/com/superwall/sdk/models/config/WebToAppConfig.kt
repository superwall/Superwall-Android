package com.superwall.sdk.models.config

import com.superwall.sdk.models.serialization.LenientLongSerializer
import com.superwall.sdk.models.serialization.decodeOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonNull

@Serializable
class WebToAppConfig {
    @SerialName("entitlements_max_age_ms")
    @Serializable(with = LenientLongSerializer::class)
    var entitlementsMaxAgeMs: Long = 0

    @SerialName("restore_access_url")
    var restoreAccesUrl: String? = null

    @SerialName("url_schema")
    var urlSchema: String? = null
}

/**
 * Decodes the config's web checkout settings, treating ones that can't be decoded as absent
 * rather than failing the config, as iOS does.
 */
internal object LenientWebToAppConfigSerializer : KSerializer<WebToAppConfig?> {
    private val delegate = WebToAppConfig.serializer().nullable

    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(
        encoder: Encoder,
        value: WebToAppConfig?,
    ) = delegate.serialize(encoder, value)

    override fun deserialize(decoder: Decoder): WebToAppConfig? {
        val jsonDecoder = decoder as? JsonDecoder ?: return delegate.deserialize(decoder)
        return when (val element = jsonDecoder.decodeJsonElement()) {
            is JsonNull -> null
            else -> jsonDecoder.json.decodeOrNull(WebToAppConfig.serializer(), element)
        }
    }
}
