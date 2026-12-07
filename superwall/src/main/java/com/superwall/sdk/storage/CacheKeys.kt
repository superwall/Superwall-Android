package com.superwall.sdk.storage

import android.content.Context
import com.superwall.sdk.models.config.Config
import com.superwall.sdk.models.customer.CustomerInfo
import com.superwall.sdk.models.enrichment.Enrichment
import com.superwall.sdk.models.entitlements.Entitlement
import com.superwall.sdk.models.entitlements.SubscriptionStatus
import com.superwall.sdk.models.internal.WebRedemptionResponse
import com.superwall.sdk.models.serialization.AnySerializer
import com.superwall.sdk.models.serialization.UserAttributesSerializer
import com.superwall.sdk.models.triggers.Experiment
import com.superwall.sdk.models.triggers.ExperimentID
import com.superwall.sdk.notifications.NotificationTokenLastSent
import com.superwall.sdk.notifications.NotificationTokenState
import com.superwall.sdk.store.abstractions.transactions.StoreTransaction
import com.superwall.sdk.store.testmode.FreeTrialOverride
import com.superwall.sdk.store.testmode.ui.EntitlementSelection
import com.superwall.sdk.utilities.DateUtils
import com.superwall.sdk.utilities.ErrorTracking
import com.superwall.sdk.utilities.dateFormat
import com.superwall.sdk.web.PendingTeleport
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonElement
import java.io.File
import java.security.MessageDigest
import java.util.Date
import java.util.TimeZone

enum class SearchPathDirectory {
    // / Saves to the caches directory, which can be cleared by the system at any time.
    CACHE,

    // / Specific to the user.
    USER_SPECIFIC_DOCUMENTS,

    // / Specific to the app as a whole.
    APP_SPECIFIC_DOCUMENTS,

    ;

    fun fileDirectory(context: Context): File =
        when (this) {
            CACHE -> context.cacheDir
            USER_SPECIFIC_DOCUMENTS ->
                context.getDir(
                    "user_specific_document_dir",
                    Context.MODE_PRIVATE,
                )

            APP_SPECIFIC_DOCUMENTS ->
                context.getDir(
                    "app_specific_document_dir",
                    Context.MODE_PRIVATE,
                )
        }
}

interface Storable<T> {
    val key: String
    val directory: SearchPathDirectory
    val serializer: KSerializer<T>

    fun file(context: Context): File =
        File(
            directory.fileDirectory(context).also {
                if (!it.exists()) {
                    it.mkdir()
                }
            },
            key.toMD5(),
        )
}

fun String.toMD5(): String {
    val md5 = MessageDigest.getInstance("MD5")
    md5.update(this.toByteArray(Charsets.UTF_8))
    val digest = md5.digest()
    return digest.fold("", { str, it -> str + "%02x".format(it) })
}

//region Cache Keys

object AppUserId : Storable<String> {
    override val key: String
        get() = "store.appUserId"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.USER_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<String>
        get() = String.serializer()
}

object AliasId : Storable<String> {
    override val key: String
        get() = "store.aliasId"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.USER_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<String>
        get() = String.serializer()
}

object Seed : Storable<Int> {
    override val key: String
        get() = "store.seed"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.USER_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<Int>
        get() = Int.serializer()
}

/** The logged-in user's seed still waits for a config to say whether to derive it from their id. */
object SeedAwaitsConfig : Storable<Boolean> {
    override val key: String
        get() = "store.seedAwaitsConfig"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.USER_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<Boolean>
        get() = Boolean.serializer()
}

object DidTrackAppInstall : Storable<Boolean> {
    override val key: String
        get() = "store.didTrackAppInstall"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.APP_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<Boolean>
        get() = Boolean.serializer()
}

object DidCompleteMMPInstallAttributionRequest : Storable<Boolean> {
    override val key: String
        get() = "store.didCompleteMMPInstallAttributionRequest"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.APP_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<Boolean>
        get() = Boolean.serializer()
}

/**
 * The teleport the paywall last opened in the browser, until its purchase is redeemed or it
 * can no longer be paid. User-specific: its checkout is redeemed for whoever is logged in, so
 * it's forgotten on reset rather than credited to the next user.
 */
internal object PendingTeleportStorage : Storable<PendingTeleport> {
    override val key: String
        get() = "store.pendingTeleport"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.USER_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<PendingTeleport>
        get() = PendingTeleport.serializer()
}

/** The install-referrer redemption code already handed to the redeemer, so it's redeemed once per install. */
object RedeemedInstallReferrerCode : Storable<String> {
    override val key: String
        get() = "store.redeemedInstallReferrerCode"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.APP_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<String>
        get() = String.serializer()
}

/**
 * The decoded MMP `acquisition_*` payload from the last successful install match,
 * cached so it can be re-applied to a new user's attributes after [com.superwall.sdk.Superwall.reset].
 *
 * Install-scoped: the install source doesn't change when one user logs out and another logs in
 * on the same device. The backend match only runs within the 7-day install window, so re-matching
 * after a reset can't be relied on — caching the resolved payload lets us repopulate the new user
 * deterministically, without re-hitting the backend.
 */
object MMPAcquisitionData : Storable<Map<String, JsonElement>> {
    override val key: String
        get() = "store.mmpAcquisitionData"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.APP_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<Map<String, JsonElement>>
        get() = MapSerializer(String.serializer(), JsonElement.serializer())
}

object IsEligibleForMMPInstallAttributionMatch : Storable<Boolean> {
    override val key: String
        get() = "store.isEligibleForMMPInstallAttributionMatch"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.APP_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<Boolean>
        get() = Boolean.serializer()
}

/**
 * The device's latest push token, its notification permission and whether the app has
 * opted it out of Superwall notifications.
 *
 * Device-scoped, so it survives [com.superwall.sdk.Superwall.reset]: the token belongs to
 * the install, and the opt-out is the app's choice for the device. It's only ever sent in a
 * `notification_token` event, never as a user or device attribute.
 */
internal object StoredNotificationTokenState : Storable<NotificationTokenState> {
    override val key: String
        get() = "store.notificationTokenState"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.APP_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<NotificationTokenState>
        get() = NotificationTokenState.serializer()
}

/** The last `notification_token` sent, so an unchanged state is only re-sent once a day. */
internal object StoredNotificationTokenLastSent : Storable<NotificationTokenLastSent> {
    override val key: String
        get() = "store.notificationTokenLastSent"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.APP_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<NotificationTokenLastSent>
        get() = NotificationTokenLastSent.serializer()
}

object DidTrackFirstSeen : Storable<Boolean> {
    override val key: String
        get() = "store.didTrackFirstSeen.v2"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.USER_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<Boolean>
        get() = Boolean.serializer()
}

object DidTrackFirstSession : Storable<Boolean> {
    override val key: String
        get() = "store.didTrackFirstSession"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.APP_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<Boolean>
        get() = Boolean.serializer()
}

object UserAttributes : Storable<
    Map<
        String,
        @kotlinx.serialization.Serializable(with = AnySerializer::class)
        Any,
    >,
> {
    override val key: String
        get() = "store.userAttributes"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.USER_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<Map<String, Any>>
        get() = UserAttributesSerializer
}

object IntegrationAttributes : Storable<Map<com.superwall.sdk.models.attribution.AttributionProvider, String>> {
    override val key: String
        get() = "store.integrationAttributes"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.USER_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<Map<com.superwall.sdk.models.attribution.AttributionProvider, String>>
        get() =
            MapSerializer(
                com.superwall.sdk.models.attribution.AttributionProvider
                    .serializer(),
                String.serializer(),
            )
}

object Transactions : Storable<StoreTransaction> {
    override val key: String
        get() = "store.transactions.v2"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.CACHE

    override val serializer: KSerializer<StoreTransaction>
        get() = StoreTransaction.serializer()
}

object LastPaywallView : Storable<Date> {
    override val key: String
        get() = "store.lastPaywallView"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.USER_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<Date>
        get() = DateSerializer
}

object TotalPaywallViews : Storable<Int> {
    override val key: String
        get() = "store.totalPaywallViews"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.USER_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<Int>
        get() = Int.serializer()
}

/** Variants the user was given whose confirmation hasn't reached the server yet. */
object UnconfirmedAssignments : Storable<Map<ExperimentID, Experiment.Variant>> {
    override val key: String
        get() = "store.unconfirmedAssignments"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.USER_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<Map<ExperimentID, Experiment.Variant>>
        get() = MapSerializer(ExperimentID.serializer(), Experiment.Variant.serializer())
}

object ConfirmedAssignments : Storable<Map<ExperimentID, Experiment.Variant>> {
    override val key: String
        get() = "store.confirmedAssignments"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.USER_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<Map<ExperimentID, Experiment.Variant>>
        get() = MapSerializer(ExperimentID.serializer(), Experiment.Variant.serializer())
}

object SdkVersion : Storable<String> {
    override val key: String
        get() = "store.sdkVersion"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.APP_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<String>
        get() = String.serializer()
}

object StoredSubscriptionStatus : Storable<SubscriptionStatus> {
    override val key: String
        get() = "store.entitlementStatus"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.APP_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<SubscriptionStatus>
        get() = SubscriptionStatus.serializer()
}

object StoredEntitlementsByProductId : Storable<Map<String, Set<Entitlement>>> {
    override val key: String
        get() = "store.entitlementByProductId"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.APP_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<Map<String, Set<Entitlement>>>
        get() = MapSerializer(String.serializer(), SetSerializer(Entitlement.serializer()))
}

object SurveyAssignmentKey : Storable<String> {
    override val key: String
        get() = "store.surveyAssignmentKey"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.USER_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<String>
        get() = String.serializer()
}

object DisableVerboseEvents : Storable<Boolean> {
    override val key: String
        get() = "store.disableVerboseEvents"

    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.APP_SPECIFIC_DOCUMENTS

    override val serializer: KSerializer<Boolean>
        get() = Boolean.serializer()
}

internal object ErrorLog : Storable<ErrorTracking.ErrorOccurence> {
    override val key: String
        get() = "store.errorLog"
    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.CACHE
    override val serializer: KSerializer<ErrorTracking.ErrorOccurence>
        get() = ErrorTracking.ErrorOccurence.serializer()
}

internal object LatestConfig : Storable<Config> {
    override val key: String
        get() = "store.configCache"
    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.CACHE
    override val serializer: KSerializer<Config>
        get() = Config.serializer()
}

internal object LatestEnrichment : Storable<Enrichment> {
    override val key: String
        get() = "store.enrichmentCache"
    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.CACHE
    override val serializer: KSerializer<Enrichment>
        get() = Enrichment.serializer()
}

internal object PurchasingProductdIds : Storable<Set<String>> {
    override val key: String
        get() = "store.purchasingProductIds"
    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.APP_SPECIFIC_DOCUMENTS
    override val serializer: KSerializer<Set<String>>
        get() = SetSerializer(String.serializer())
}

internal object TrackedWebTrialCodes : Storable<Set<String>> {
    override val key = "store.trackedWebTrialCodes"
    override val directory = SearchPathDirectory.APP_SPECIFIC_DOCUMENTS
    override val serializer = SetSerializer(String.serializer())
}

internal object LatestRedemptionResponse : Storable<WebRedemptionResponse> {
    override val key: String
        get() = "store.latestRedemptionResponse"
    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.APP_SPECIFIC_DOCUMENTS
    override val serializer: KSerializer<WebRedemptionResponse>
        get() = WebRedemptionResponse.serializer()
}

object ReviewData : Storable<ReviewCount> {
    override val key: String
        get() = "store.reviewData"
    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.USER_SPECIFIC_DOCUMENTS
    override val serializer: KSerializer<ReviewCount>
        get() = ReviewCount.serializer()
}

internal object LatestCustomerInfo : Storable<CustomerInfo> {
    override val key: String
        get() = "store.latestCustomerInfo"
    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.USER_SPECIFIC_DOCUMENTS
    override val serializer: KSerializer<CustomerInfo>
        get() = CustomerInfo.serializer()
}

internal object LatestDeviceCustomerInfo : Storable<CustomerInfo> {
    override val key: String
        get() = "store.latestDeviceCustomerInfo"
    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.USER_SPECIFIC_DOCUMENTS
    override val serializer: KSerializer<CustomerInfo>
        get() = CustomerInfo.serializer()
}

internal object LatestWebCustomerInfo : Storable<CustomerInfo> {
    override val key: String
        get() = "store.latestWebCustomerInfo"
    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.APP_SPECIFIC_DOCUMENTS
    override val serializer: KSerializer<CustomerInfo>
        get() = CustomerInfo.serializer()
}

internal object IsTestModeActiveSubscription : Storable<Boolean> {
    override val key: String
        get() = "store.isTestModeActiveSubscription"
    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.APP_SPECIFIC_DOCUMENTS
    override val serializer: KSerializer<Boolean>
        get() = Boolean.serializer()
}

@Serializable
data class TestModeSettings(
    val entitlementSelections: List<EntitlementSelection> = emptyList(),
    val freeTrialOverride: FreeTrialOverride = FreeTrialOverride.UseDefault,
)

internal object StoredTestModeSettings : Storable<TestModeSettings> {
    override val key: String
        get() = "store.testModeSettings"
    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.APP_SPECIFIC_DOCUMENTS
    override val serializer: KSerializer<TestModeSettings>
        get() = TestModeSettings.serializer()
}

/**
 * For each Play entitlement Play last reported as active: the latest time it can still be
 * active without Play saying so again (when Play last confirmed it, plus one subscription period).
 *
 * Play gives the client no expiry date, so this only bounds how long a subscriber stays active
 * through a failed read. It is never shown as the entitlement's expiry.
 */
internal object PlayEntitlementHoldDates : Storable<Map<String, Long>> {
    override val key: String
        get() = "store.playEntitlementHoldDates"
    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.USER_SPECIFIC_DOCUMENTS
    override val serializer: KSerializer<Map<String, Long>>
        get() = MapSerializer(String.serializer(), Long.serializer())
}

internal object LastWebEntitlementsFetchDate : Storable<Long> {
    override val key: String
        get() = "store.lastWebEntitlementsFetchDate"
    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.USER_SPECIFIC_DOCUMENTS
    override val serializer: KSerializer<Long>
        get() = Long.serializer()
}

/**
 * The full product ID bought with each Play purchase token. Play's `Purchase` only names the
 * subscription, so this is how a purchase keeps its base plan. It's app-specific because the
 * purchase outlives the current user.
 */
internal object PurchasedProductIdsByToken : Storable<Map<String, String>> {
    override val key: String
        get() = "store.purchasedProductIdsByToken"
    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.APP_SPECIFIC_DOCUMENTS
    override val serializer: KSerializer<Map<String, String>>
        get() = MapSerializer(String.serializer(), String.serializer())
}

internal object StoredTransactionHistory : Storable<com.superwall.sdk.store.abstractions.product.receipt.UserTransactionHistory> {
    override val key: String
        get() = "store.userTransactionHistory"
    override val directory: SearchPathDirectory
        get() = SearchPathDirectory.USER_SPECIFIC_DOCUMENTS
    override val serializer: KSerializer<com.superwall.sdk.store.abstractions.product.receipt.UserTransactionHistory>
        get() =
            com.superwall.sdk.store.abstractions.product.receipt.UserTransactionHistory
                .serializer()
}

//endregion

// region Serializers

@Serializer(forClass = Date::class)
object DateSerializer : KSerializer<Date> {
    private val format =
        dateFormat(DateUtils.ISO_SECONDS_TIMEZONE).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("Date", PrimitiveKind.STRING)

    override fun serialize(
        encoder: Encoder,
        value: Date,
    ) {
        val formattedDate = format.format(value)
        encoder.encodeString(formattedDate)
    }

    override fun deserialize(decoder: Decoder): Date {
        val dateString = decoder.decodeString()
        return format.parse(dateString)
            ?: throw SerializationException("Invalid date format: $dateString")
    }
}

@Serializable
data class ReviewCount(
    @SerialName("times_queried")
    val timesQueried: Int = 0,
    val timestamp: Long = Date().time,
) {
    val date: Date?
        get() = timestamp?.let { Date(it) }
}

// endregion
