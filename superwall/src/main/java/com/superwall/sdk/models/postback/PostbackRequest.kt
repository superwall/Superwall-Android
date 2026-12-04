package com.superwall.sdk.models.postback

import com.superwall.sdk.models.SerializableEntity
import com.superwall.sdk.models.serialization.decodeOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.random.Random

@Serializable
data class PostBackResponse(
    val status: String,
) : SerializableEntity

@Serializable
data class PostbackRequest(
    @SerialName("products")
    val products: List<PostbackProductIdentifier> = emptyList(),
    @SerialName("delay")
    val delay: Int? = null,
) {
    val postbackDelay: Double
        get() = delay?.let { it.toDouble() / 1000 } ?: Random.nextDouble(2.0, 10.0)

    val productsToPostBack: List<PostbackProductIdentifier>
        get() = products.filter { it.isiOS }

    companion object {
        fun stub() =
            PostbackRequest(
                products =
                    listOf(
                        PostbackProductIdentifier(
                            identifier = "123",
                            platform = "ios",
                        ),
                    ),
            )
    }
}

@Serializable
data class PostbackProductIdentifier(
    @SerialName("identifier")
    val identifier: String,
    @SerialName("platform")
    val platform: String,
) {
    val isiOS: Boolean
        get() = platform.lowercase() == "ios"
}

/**
 * Decodes the config's postback, which Android doesn't use, falling back to an empty one when
 * it's missing, `null` or can't be decoded rather than failing the config.
 */
internal object LenientPostbackRequestSerializer : kotlinx.serialization.KSerializer<PostbackRequest> {
    override val descriptor = PostbackRequest.serializer().descriptor

    override fun serialize(
        encoder: kotlinx.serialization.encoding.Encoder,
        value: PostbackRequest,
    ) = PostbackRequest.serializer().serialize(encoder, value)

    override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): PostbackRequest {
        val jsonDecoder =
            decoder as? kotlinx.serialization.json.JsonDecoder
                ?: return PostbackRequest.serializer().deserialize(decoder)
        val element = jsonDecoder.decodeJsonElement()
        return jsonDecoder.json.decodeOrNull(PostbackRequest.serializer(), element)
            ?: PostbackRequest(products = emptyList())
    }
}
