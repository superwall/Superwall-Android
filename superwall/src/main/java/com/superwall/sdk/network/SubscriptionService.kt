package com.superwall.sdk.network

import com.superwall.sdk.dependencies.ApiFactory
import com.superwall.sdk.misc.Either
import com.superwall.sdk.models.entitlements.RedeemRequest
import com.superwall.sdk.models.entitlements.Redeemable
import com.superwall.sdk.models.entitlements.TransactionReceipt
import com.superwall.sdk.models.entitlements.WebEntitlements
import com.superwall.sdk.models.internal.DeviceVendorId
import com.superwall.sdk.models.internal.UserId
import com.superwall.sdk.models.internal.WebRedemptionResponse
import com.superwall.sdk.network.session.CustomHttpUrlConnection
import com.superwall.sdk.network.signing.ResponseVerifier
import com.superwall.sdk.network.signing.SignedResponse
import com.superwall.sdk.store.testmode.models.SuperwallProductsResponse
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlin.time.Duration.Companion.seconds

class SubscriptionService(
    override val host: String,
    override val version: String,
    val factory: ApiFactory,
    json: Json,
    override val customHttpUrlConnection: CustomHttpUrlConnection,
) : NetworkService() {
    override suspend fun makeHeaders(
        isForDebugging: Boolean,
        requestId: String,
    ): Map<String, String> = factory.makeHeaders(isForDebugging, requestId)

    private val json =
        Json(json) {
            namingStrategy = null
            explicitNulls = false
            ignoreUnknownKeys = true
            coerceInputValues = true
        }

    suspend fun redeemToken(
        codes: List<Redeemable>,
        userId: UserId?,
        aliasId: String?,
        vendorId: DeviceVendorId,
        transactionReceipt: List<TransactionReceipt>,
        externalAccountId: String,
        attributionProps: Map<String, JsonElement>?,
    ): Either<WebRedemptionResponse, NetworkError> {
        val body =
            json
                .encodeToString(
                    RedeemRequest(
                        vendorId.value,
                        userId?.value,
                        aliasId,
                        codes,
                        transactionReceipt,
                        externalAccountId,
                        attributionProps,
                    ),
                ).toByteArray()
        // Its customerInfo grants access like entitlements do, so the answer is signed for this body.
        return signedPost<WebRedemptionResponse>(
            "redeem",
            signedAs = SignedResponse.forRequestBody(ResponseVerifier.Endpoint.REDEEM, body),
            body = body,
            retryCount = 0,
            timeout = 10.seconds,
        )
    }

    suspend fun webEntitlementsByUserId(
        userId: UserId?,
        deviceId: DeviceVendorId,
    ) = signedGet<WebEntitlements>(
        entitlementsPath(userId?.value ?: deviceId.value),
        signedAs = entitlementsSignedAs(userId?.value ?: deviceId.value, deviceId),
        queryItems = listOf(URLQueryItem("deviceId", encodeUriComponent(deviceId.value))),
        timeout = 5.seconds,
    )

    suspend fun webEntitlementsByDeviceId(deviceId: DeviceVendorId) =
        signedGet<WebEntitlements>(
            entitlementsPath(deviceId.value),
            signedAs = entitlementsSignedAs(deviceId.value, deviceId),
            queryItems = listOf(URLQueryItem("deviceId", encodeUriComponent(deviceId.value))),
            timeout = 5.seconds,
        )

    private fun entitlementsSignedAs(
        subject: String,
        deviceId: DeviceVendorId,
    ) = SignedResponse(ResponseVerifier.Endpoint.ENTITLEMENTS, subject, deviceId.value)

    suspend fun getProducts() = get<SuperwallProductsResponse>("products")

}
