package com.superwall.sdk.network

import com.superwall.sdk.dependencies.ApiFactory
import com.superwall.sdk.models.entitlements.RedeemRequest
import com.superwall.sdk.models.entitlements.Redeemable
import com.superwall.sdk.models.entitlements.TransactionReceipt
import com.superwall.sdk.models.entitlements.WebEntitlements
import com.superwall.sdk.models.internal.DeviceVendorId
import com.superwall.sdk.models.internal.UserId
import com.superwall.sdk.models.internal.WebRedemptionResponse
import com.superwall.sdk.network.session.CustomHttpUrlConnection
import com.superwall.sdk.store.testmode.models.SuperwallProductsResponse
import com.superwall.sdk.web.CheckoutStatusRequest
import com.superwall.sdk.web.CheckoutStatusResponse
import com.superwall.sdk.web.PollRedemptionResultRequest
import com.superwall.sdk.web.PollRedemptionResultResponse
import com.superwall.sdk.web.TeleportStatusRequest
import com.superwall.sdk.web.TeleportStatusResponse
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
    ) = post<WebRedemptionResponse>(
        "redeem",
        retryCount = 0,
        body =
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
                ).toByteArray(),
        timeout = 10.seconds
    )

    suspend fun webEntitlementsByUserId(
        userId: UserId?,
        deviceId: DeviceVendorId,
    ) = get<WebEntitlements>(
        "users/${userId?.value ?: deviceId.value}/entitlements",
        queryItems = listOf(URLQueryItem("deviceId", deviceId.value)),
        timeout = 5.seconds
    )

    suspend fun webEntitlementsByDeviceId(deviceId: DeviceVendorId) =
        get<WebEntitlements>(
            "users/${deviceId.value}/entitlements",
            queryItems = listOf(URLQueryItem("deviceId", deviceId.value)),
            timeout = 5.seconds
        )

    // The foreground checks wait behind these two, so they give up sooner than the default.
    internal suspend fun teleportStatus(teleportId: String) =
        post<TeleportStatusResponse>(
            "checkout/teleport/status",
            retryCount = 2,
            body = json.encodeToString(TeleportStatusRequest(teleportId)).toByteArray(),
            timeout = 10.seconds,
        )

    internal suspend fun checkoutStatus(checkoutId: String) =
        post<CheckoutStatusResponse>(
            "checkout/status",
            retryCount = 2,
            body = json.encodeToString(CheckoutStatusRequest(checkoutId)).toByteArray(),
            timeout = 10.seconds,
        )

    internal suspend fun pollRedemptionResult(
        checkoutContextId: String,
        userId: UserId?,
        vendorId: DeviceVendorId,
    ) = post<PollRedemptionResultResponse>(
        "checkout/session/poll-redemption-result",
        retryCount = 0,
        body =
            json
                .encodeToString(
                    PollRedemptionResultRequest(
                        checkoutContextId = checkoutContextId,
                        deviceId = vendorId.value,
                        appUserId = userId?.value,
                    ),
                ).toByteArray(),
        timeout = 10.seconds,
    )

    suspend fun getProducts() = get<SuperwallProductsResponse>("products")
}
