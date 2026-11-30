package com.superwall.sdk.identity

import com.superwall.sdk.SdkContext
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.analytics.internal.trackable.TrackableSuperwallEvent
import com.superwall.sdk.config.options.SuperwallOptions
import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.misc.primitives.StateActor
import com.superwall.sdk.misc.sha256MappedToRange
import com.superwall.sdk.storage.Storage
import com.superwall.sdk.web.WebPaywallRedeemer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * Facade over the identity state of the shared SDK actor.
 *
 * `identify`, `reset` and the attribute merges change the identity before they return, as on
 * iOS, so a read straight after one sees it, and a merge called after `identify` lands on the
 * identified user. They run one at a time on [userChangeLock]. Waiting on the config or on
 * assignments happens in side effects launched on [scope], tracked as pending work in the state,
 * so it never holds up later changes.
 *
 * Implements [IdentityContext] directly — actions receive `this` as
 * their context, eliminating the intermediate object.
 */
class IdentityManager internal constructor(
    override val storage: Storage,
    private val ioScope: IOScope,
    private val stringToSha: (String) -> String = { it },
    override val notifyUserChange: (change: Map<String, Any>) -> Unit,
    override val completeReset: () -> Unit,
    override val installScopedAttributes: () -> Map<String, Any?> = { emptyMap() },
    override val tracker: suspend (TrackableSuperwallEvent) -> Unit,
    private val options: () -> SuperwallOptions,
    override val webPaywallRedeemer: () -> WebPaywallRedeemer,
    override val actor: StateActor<IdentityContext, IdentityState>,
    @Suppress("EXPOSED_PARAMETER_TYPE")
    override val sdkContext: SdkContext,
) : IdentityContext {
    override val scope: CoroutineScope get() = ioScope

    /** Held while the identity changes, so changes on different threads run one after another. */
    private val userChangeLock = Any()

    private val identity get() = actor.state.value

    val appUserId: String? get() = identity.appUserId
    val aliasId: String get() = identity.aliasId
    val seed: Int get() = identity.seed
    val userId: String get() = identity.userId
    val userAttributes: Map<String, Any> get() = identity.enrichedAttributes
    val isLoggedIn: Boolean get() = identity.isLoggedIn

    val externalAccountId: String
        get() =
            if (options().passIdentifiersToPlayStore) {
                userId
            } else {
                stringToSha(userId)
            }

    val hasIdentity: Flow<Boolean>
        get() = actor.state.map { it.isReady }.filter { it }

    fun configure(neverCalledStaticConfig: Boolean) {
        resumeSeed()
        effect(
            IdentityState.Actions.Configure(
                neverCalledStaticConfig = neverCalledStaticConfig,
            ),
        )
    }

    fun identify(
        userId: String,
        options: IdentityOptions? = null,
    ) {
        val sanitized = IdentityLogic.sanitize(userId)
        if (sanitized == null) {
            Logger.debug(
                logLevel = LogLevel.error,
                scope = LogScope.identityManager,
                message = "The provided userId was null or empty.",
            )
            return
        }
        val restoreAssignments = options?.restorePaywallAssignments == true

        // Gathered before the identity is locked: the rest of the SDK reads them under its own locks.
        val switchesUser = identity.appUserId.let { it != null && it != sanitized }
        val keptAttributes = if (switchesUser) installScopedAttributes() else null

        val seedFromOptions: Int?
        val alias: String
        synchronized(userChangeLock) {
            if (sanitized == identity.appUserId) return
            val switchesUserNow = identity.appUserId != null
            try {
                if (switchesUserNow) {
                    // Reset the rest of the SDK BEFORE updating state so storage.reset() doesn't
                    // wipe the new ids.
                    replaceUser(keptAttributes ?: installScopedAttributes())
                }
                seedFromOptions = userIdSeedFromOptions(sanitized)
                update(IdentityState.Updates.Identify(sanitized, restoreAssignments, seedFromOptions))
            } finally {
                // Ended only once the new user is in place, so the in-between anonymous user is
                // never ready, as on iOS.
                if (switchesUserNow) update(IdentityState.Updates.EndReset)
            }
            alias = identity.aliasId

            track(InternalSuperwallEvent.IdentityAlias())
            trackUserAttributes()
        }

        if (seedFromOptions == null) resolveSeed(sanitized)
        sideEffect { webPaywallRedeemer().redeem(WebPaywallRedeemer.RedeemType.Existing) }
        sideEffect { sdkContext.reevaluateTestMode(sanitized, alias) }
        sideEffect {
            try {
                sdkContext.fetchAssignments()
            } finally {
                if (restoreAssignments) update(IdentityState.Updates.AssignmentsRestored(sanitized))
            }
        }
    }

    /** Replaces the user with a new anonymous one and resets the rest of the SDK, before returning. */
    fun reset() {
        val keptAttributes = installScopedAttributes()
        synchronized(userChangeLock) {
            try {
                replaceUser(keptAttributes)
            } finally {
                update(IdentityState.Updates.EndReset)
            }
            trackUserAttributes()
        }
    }

    fun mergeUserAttributes(
        newUserAttributes: Map<String, Any?>,
        shouldTrackMerge: Boolean = true,
    ) {
        mergeAttributes(newUserAttributes, shouldTrackMerge, shouldNotify = false)
    }

    internal fun mergeAndNotify(
        newUserAttributes: Map<String, Any?>,
        shouldTrackMerge: Boolean = true,
    ) {
        mergeAttributes(newUserAttributes, shouldTrackMerge, shouldNotify = true)
    }

    suspend fun awaitLatestIdentity(): IdentityState = actor.state.first { state -> !state.hasPendingIdentityResolution }

    private fun mergeAttributes(
        attributes: Map<String, Any?>,
        shouldTrack: Boolean,
        shouldNotify: Boolean,
    ) {
        val merged =
            synchronized(userChangeLock) {
                update(IdentityState.Updates.AttributesMerged(attributes))
                if (shouldTrack) trackUserAttributes()
                identity.userAttributes
            }
        if (shouldNotify) notifyUserChange(merged)
    }

    /**
     * Resets the rest of the SDK, then replaces the user with a new anonymous one who keeps
     * [keptAttributes]. Leaves `Pending.Reset` in place: the caller ends it with
     * `Updates.EndReset` once the identity has its final value. Call with [userChangeLock].
     */
    private fun replaceUser(keptAttributes: Map<String, Any?>) {
        update(IdentityState.Updates.BeginReset)
        completeReset()
        update(IdentityState.Updates.Reset)
        if (keptAttributes.isNotEmpty()) update(IdentityState.Updates.AttributesMerged(keptAttributes))
    }

    /** Asks the config again about a seed that an earlier launch left waiting on it. */
    private fun resumeSeed() {
        val userId =
            synchronized(userChangeLock) {
                val state = identity
                val userId = state.appUserId ?: return
                if (!state.seedAwaitsConfig || IdentityState.Pending.Seed(userId) in state.pending) return
                update(IdentityState.Updates.SeedResumed(userId))
                userId
            }
        resolveSeed(userId)
    }

    /** Waits for what the config says about [userId]'s seed, then applies it. */
    private fun resolveSeed(userId: String) {
        sideEffect {
            val userIdSeed =
                try {
                    userIdSeed(userId)
                } catch (e: Exception) {
                    UserIdSeed.Unknown
                }
            synchronized(userChangeLock) {
                val seedBefore = identity.seed
                update(IdentityState.Updates.SeedResolved(userId, userIdSeed))
                if (identity.seed != seedBefore) trackUserAttributes()
            }
        }
    }

    private fun userIdSeedFromOptions(userId: String): Int? =
        if (options().enableUserIdSeed) userId.sha256MappedToRange() else null

    private suspend fun userIdSeed(userId: String): UserIdSeed {
        userIdSeedFromOptions(userId)?.let { return UserIdSeed.Derived(it) }
        val config = sdkContext.awaitConfig() ?: return UserIdSeed.Unknown
        if (!config.featureFlags.enableUserIdSeed) return UserIdSeed.Off
        return userId.sha256MappedToRange()?.let { UserIdSeed.Derived(it) } ?: UserIdSeed.Off
    }

    private fun trackUserAttributes() {
        val current = identity
        track(
            InternalSuperwallEvent.Attributes(
                appInstalledAtString = current.appInstalledAtString,
                audienceFilterParams = HashMap(current.userAttributes),
            ),
        )
    }
}
