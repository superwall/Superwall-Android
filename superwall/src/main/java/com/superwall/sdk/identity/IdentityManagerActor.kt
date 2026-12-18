package com.superwall.sdk.identity

import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.logger.LogLevel
import com.superwall.sdk.logger.LogScope
import com.superwall.sdk.logger.Logger
import com.superwall.sdk.misc.primitives.Reducer
import com.superwall.sdk.misc.primitives.TypedAction
import com.superwall.sdk.misc.sha256MappedToRange
import com.superwall.sdk.models.config.Config
import com.superwall.sdk.storage.AliasId
import com.superwall.sdk.storage.AppUserId
import com.superwall.sdk.storage.DidTrackFirstSeen
import com.superwall.sdk.storage.Seed
import com.superwall.sdk.storage.SeedAwaitsConfig
import com.superwall.sdk.storage.Storage
import com.superwall.sdk.storage.UserAttributes
import com.superwall.sdk.web.WebPaywallRedeemer
import kotlinx.coroutines.CancellationException

internal object Keys {
    const val APP_USER_ID = "appUserId"
    const val ALIAS_ID = "aliasId"
    const val SEED = "seed"
}

data class IdentityState(
    val appUserId: String? = null,
    val aliasId: String = IdentityLogic.generateAlias(),
    val seed: Int = IdentityLogic.generateSeed(),
    val userAttributes: Map<String, Any> = emptyMap(),
    val phase: Phase = Phase.Pending(setOf(Pending.Configuration)),
    val appInstalledAtString: String = "",
    /**
     * The logged-in user's seed waits for a config to say whether to derive it from their id.
     * Saved, so that a launch after the config failed or the process died asks again.
     */
    val seedAwaitsConfig: Boolean = false,
) {
    sealed class Pending {
        object Configuration : Pending()
        data class Identification(val id: String) : Pending()
        object Attributes : Pending()
        object Reset : Pending()
        object Seed : Pending()
        object Assignments : Pending()
    }

    sealed class Phase {
        data class Pending(val items: Set<IdentityState.Pending>) : Phase()
        object Ready : Phase()
    }

    val isReady: Boolean get() = phase is Phase.Ready

    val userId: String get() = appUserId ?: aliasId

    val isLoggedIn: Boolean get() = appUserId != null

    /**
     * User attributes enriched with the current identity fields.
     *
     * Matches iOS behavior: `appUserId` is only included when the user has
     * been explicitly identified via `identify()`. For anonymous users the
     * key is absent from the map — callers that need "some user identifier"
     * should use [userId] instead (which falls back to aliasId).
     *
     * `aliasId` is always present because every session has one.
     */
    val enrichedAttributes: Map<String, Any>
        get() =
            userAttributes.toMutableMap().apply {
                appUserId?.let { put(Keys.APP_USER_ID, it) }
                put(Keys.ALIAS_ID, aliasId)
            }

    val pending: Set<Pending>
        get() = (phase as? Phase.Pending)?.items ?: emptySet()

    val hasPendingIdentityResolution: Boolean
        get() =
            pending.any { pending ->
                pending is Pending.Identification ||
                        pending is Pending.Attributes ||
                        pending is Pending.Reset ||
                        pending is Pending.Seed ||
                        pending is Pending.Assignments
            }

    /**
     * Whether an action queued or running will clear this user's web access and replace them: a
     * reset, or an identify that logs in someone else. It's marked when the action is queued and
     * lifted once the identity has changed, so it covers the gap in which the action has cleared
     * access but the identity is still the old one.
     */
    internal val isReplacingUser: Boolean
        get() =
            pending.any { pending ->
                pending is Pending.Reset ||
                    (pending is Pending.Identification && appUserId != null && IdentityLogic.sanitize(pending.id) != appUserId)
            }

    /** Whether [userId] is logged in under [aliasId]: the same login, not a later one after a reset. */
    internal fun isSession(
        userId: String,
        aliasId: String,
    ): Boolean = appUserId == userId && this.aliasId == aliasId

    fun resolve(item: Pending): IdentityState {
        val current = (phase as? Phase.Pending)?.items ?: return this
        val next = current - item
        return copy(phase = if (next.isEmpty()) Phase.Ready else Phase.Pending(next))
    }

    internal sealed class Updates(
        override val reduce: (IdentityState) -> IdentityState,
    ) : Reducer<IdentityState> {
        /**
         * Logs in as [userId]. They take [seed] when the app's options derive seeds from user
         * ids. Without one they keep the current seed, which waits for the config to say whether
         * to derive it.
         */
        data class Identify(
            val userId: String,
            val restoreAssignments: Boolean,
            val seed: Int? = null,
        ) : Updates({ state ->

            if (userId == state.appUserId) {
                state
            } else {
                val base =
                    if (state.appUserId != null) {
                        IdentityState(
                            appInstalledAtString = state.appInstalledAtString,
                            phase = Phase.Ready,
                        )
                    } else {
                        state
                    }

                val merged =
                    IdentityLogic.mergeAttributes(
                        newAttributes =
                            mapOf(
                                Keys.APP_USER_ID to userId,
                                Keys.ALIAS_ID to base.aliasId,
                                Keys.SEED to (seed ?: base.seed),
                            ),
                        oldAttributes = base.userAttributes,
                        appInstalledAtString = state.appInstalledAtString,
                    )

                val existing = (state.phase as? Phase.Pending)?.items.orEmpty()
                base.copy(
                    appUserId = userId,
                    seed = seed ?: base.seed,
                    userAttributes = merged,
                    seedAwaitsConfig = seed == null,
                    // Not ready until the seed (and the assignments, when restoring) are in.
                    // An identify handled before `configure` keeps waiting for that too.
                    phase =
                        (existing + buildSet {
                            if (seed == null) add(Pending.Seed)
                            if (restoreAssignments) add(Pending.Assignments)
                        }).let { if (it.isEmpty()) Phase.Ready else Phase.Pending(it) },
                )
            }
        })

        /**
         * The seed derived from [userId], logged in under [aliasId]. It applies only while that
         * is still the session: a user who has since been reset or replaced keeps their own seed,
         * and their [Pending.Seed] (if any) is resolved by their own resolution. So does the same
         * user logged in again after a reset: a reset mints a new alias, so [aliasId] tells the
         * two sessions apart.
         */
        data class SeedResolved(
            val userId: String,
            val aliasId: String,
            val seed: Int,
        ) : Updates({ state ->
            if (!state.isSession(userId, aliasId)) {
                state
            } else {
                val merged =
                    IdentityLogic.mergeAttributes(
                        newAttributes =
                            mapOf(
                                Keys.APP_USER_ID to userId,
                                Keys.ALIAS_ID to state.aliasId,
                                Keys.SEED to seed,
                            ),
                        oldAttributes = state.userAttributes,
                        appInstalledAtString = state.appInstalledAtString,
                    )

                state
                    .copy(seed = seed, userAttributes = merged, seedAwaitsConfig = false)
                    .resolve(Pending.Seed)
            }
        })

        /** The config says not to derive [userId]'s seed from their id: their seed stays as it is. */
        data class SeedNotDerived(
            val userId: String,
            val aliasId: String,
        ) : Updates({ state ->
            if (!state.isSession(userId, aliasId)) {
                state
            } else {
                state.copy(seedAwaitsConfig = false).resolve(Pending.Seed)
            }
        })

        /**
         * No config to decide [userId]'s seed with: stop waiting, but leave [seedAwaitsConfig] for
         * the next launch. Like [SeedResolved], it concerns that session only: another user's seed,
         * or the same user's after a reset, may still be on its way.
         */
        data class SeedSkipped(
            val userId: String,
            val aliasId: String,
        ) : Updates({ state ->
            if (!state.isSession(userId, aliasId)) state else state.resolve(Pending.Seed)
        })

        data class AttributesMerged(
            val attrs: Map<String, Any?>,
        ) : Updates({ state ->
            val merged =
                IdentityLogic.mergeAttributes(
                    newAttributes = attrs,
                    oldAttributes = state.userAttributes,
                    appInstalledAtString = state.appInstalledAtString,
                )
            state.copy(userAttributes = merged)
        })

        /**
         * The assignments fetched for [userId] (null: anonymous) under [aliasId] are in. A fetch
         * for a user since replaced by another logged-in user doesn't end that user's wait:
         * their own fetch does. Nor does a fetch from before a reset, when the same user has
         * logged in again since: a reset mints a new alias, so [aliasId] tells the two apart.
         */
        data class AssignmentsCompleted(
            val userId: String?,
            val aliasId: String,
        ) : Updates({ state ->
            val sameSession = state.appUserId == userId && state.aliasId == aliasId
            if (sameSession || state.appUserId == null) {
                state.resolve(Pending.Assignments)
            } else {
                state
            }
        })

        data class BeginIdentify(val id: String) : Updates({ state ->
            val existing = (state.phase as? Phase.Pending)?.items ?: emptySet()
            state.copy(phase = Phase.Pending(existing + Pending.Identification(id)))
        })

        data class EndIdentify(val id: String) : Updates({ state ->
            state.resolve(Pending.Identification(id))
        })

        object BeginAttributes : Updates({ state ->
            val existing = (state.phase as? Phase.Pending)?.items ?: emptySet()
            state.copy(phase = Phase.Pending(existing + Pending.Attributes))
        })

        object EndAttributes : Updates({ state ->
            state.resolve(Pending.Attributes)
        })

        object BeginReset : Updates({ state ->
            val existing = (state.phase as? Phase.Pending)?.items ?: emptySet()
            state.copy(phase = Phase.Pending(existing + Pending.Reset))
        })

        object EndReset : Updates({ state ->
            state.resolve(Pending.Reset)
        })

        data class Configure(
            val needsAssignments: Boolean,
        ) : Updates({ state ->
            // Resolve the Configuration item, optionally add Assignments,
            // but preserve any existing pending items (e.g. Seed from a
            // concurrent identify() that started before config was fetched).
            val existing = (state.phase as? Phase.Pending)?.items ?: emptySet()
            val next =
                (existing - Pending.Configuration) +
                        (if (needsAssignments) setOf(Pending.Assignments) else emptySet())
            if (next.isEmpty()) {
                state.copy(phase = Phase.Ready)
            } else {
                state.copy(phase = Phase.Pending(next))
            }
        })

        object Reset : Updates({ state ->
            val fresh = IdentityState(appInstalledAtString = state.appInstalledAtString)
            val merged =
                IdentityLogic.mergeAttributes(
                    newAttributes =
                        mapOf(
                            Keys.ALIAS_ID to fresh.aliasId,
                            Keys.SEED to fresh.seed,
                        ),
                    oldAttributes = emptyMap(),
                    appInstalledAtString = state.appInstalledAtString,
                )
            // The anonymous user has no seed to wait for. A resolution still on its way for the
            // user being reset is ignored when it arrives (see SeedResolved).
            val existing = (state.phase as? Phase.Pending)?.items.orEmpty() - Pending.Seed
            val nextPhase =
                if (existing.isEmpty()) {
                    Phase.Ready
                } else {
                    Phase.Pending(existing)
                }
            fresh.copy(
                userAttributes = merged,
                phase = nextPhase,
            )
        })
    }

    internal sealed class Actions(
        override val execute: suspend IdentityContext.() -> Unit,
    ) : TypedAction<IdentityContext> {
        data class Configure(
            val neverCalledStaticConfig: Boolean,
        ) : Actions({
            val isFirstAppOpen = !(storage.read(DidTrackFirstSeen) ?: false)
            val needsAssignments =
                IdentityLogic.shouldGetAssignments(
                    isLoggedIn = actor.state.value.isLoggedIn,
                    neverCalledStaticConfig = neverCalledStaticConfig,
                    isFirstAppOpen = isFirstAppOpen,
                )
            update(Updates.Configure(needsAssignments = needsAssignments))
            if (needsAssignments) {
                effect(FetchAssignments)
            }
            // A seed an earlier launch left waiting for a config is asked for again.
            // A reset or identify handled before this has already dealt with it: reset
            // drops the wait, identify starts its own (a second one here is harmless).
            val current = state.value
            if (current.seedAwaitsConfig) {
                current.appUserId?.let { effect(ResolveSeed(it, current.aliasId)) }
            }
        })

        data class Identify(
            val userId: String,
            val options: IdentityOptions?,
        ) : Actions({
            val sanitized = IdentityLogic.sanitize(userId)
            if (sanitized.isNullOrEmpty()) {
                Logger.debug(
                    logLevel = LogLevel.error,
                    scope = LogScope.identityManager,
                    message = "The provided userId was null or empty.",
                )
            } else if (sanitized != state.value.appUserId) {
                val wasLoggedIn = state.value.appUserId != null

                // Reset other managers BEFORE updating state so storage.reset() doesn't wipe the new IDs
                if (wasLoggedIn) {
                    completeReset()
                    immediate(Reset)
                }

                // With the option on, the seed is known now. Otherwise the config decides,
                // and IdentityChanged asks for it.
                val seedFromOptions =
                    if (derivesSeedFromUserId()) {
                        try {
                            sanitized.sha256MappedToRange()
                        } catch (_: Exception) {
                            null
                        }
                    } else {
                        null
                    }

                // Update state (pure) — persistence handled by interceptor.
                // Adds Pending.Seed (and Pending.Assignments when restoring), so the identity
                // is not ready until IdentityChanged's off-queue work reports back.
                update(
                    Updates.Identify(
                        userId = sanitized,
                        restoreAssignments = options?.restorePaywallAssignments == true,
                        seed = seedFromOptions,
                    ),
                )

                val newState = state.value
                immediate(IdentityChanged(sanitized, newState.aliasId))
            }
        })

        data class IdentityChanged(
            val id: String,
            val alias: String,
        ) : Actions({
            track(InternalSuperwallEvent.IdentityAlias())

            // Track user_attributes after identity change.
            // Old code did this via saveIds() → _mergeUserAttributes(shouldTrackMerge=true).
            val current = state.value
            track(
                InternalSuperwallEvent.Attributes(
                    appInstalledAtString = current.appInstalledAtString,
                    audienceFilterParams = HashMap(current.userAttributes),
                ),
            )

            if (current.seedAwaitsConfig) effect(ResolveSeed(id, alias))
            effect(CheckWebEntitlements)
            sdkContext.reevaluateTestMode(id, alias)
            effect(FetchAssignments)
        })

        /**
         * Starts the wait for the config off the actor's queue; the result comes back as
         * [ApplyConfigToSeed]. Waiting inside the action would hold up every action queued
         * after it until the config arrived.
         */
        data class ResolveSeed(
            val userId: String,
            val aliasId: String,
        ) : Actions({
            if (derivesSeedFromUserId()) {
                // The app's options decide, so there is no config to wait for.
                effect(ApplyConfigToSeed(userId, aliasId, config = null))
            } else {
                sideEffect {
                    val config =
                        try {
                            sdkContext.awaitConfig()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                    effect(ApplyConfigToSeed(userId, aliasId, config))
                }
            }
        })

        data class ApplyConfigToSeed(
            val userId: String,
            val aliasId: String,
            val config: Config?,
        ) : Actions({
            val mapped =
                if (derivesSeedFromUserId() || config?.featureFlags?.enableUserIdSeed == true) {
                    try {
                        userId.sha256MappedToRange()
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    null
                }
            when {
                mapped != null -> {
                    // Unchanged for a user since reset or replaced (the reducer ignores those),
                    // for a second resolution of the same seed, and for a user whose seed
                    // already was the one derived from their id.
                    val seedBefore = state.value.seed
                    update(Updates.SeedResolved(userId, aliasId, mapped))
                    if (state.value.seed != seedBefore) {
                        // Track user_attributes after seed change.
                        // Old code did this via saveIds() → _mergeUserAttributes(shouldTrackMerge=true).
                        val current = state.value
                        track(
                            InternalSuperwallEvent.Attributes(
                                appInstalledAtString = current.appInstalledAtString,
                                audienceFilterParams = HashMap(current.userAttributes),
                            ),
                        )
                    }
                }
                config != null && !config.featureFlags.enableUserIdSeed -> update(Updates.SeedNotDerived(userId, aliasId))
                else -> update(Updates.SeedSkipped(userId, aliasId))
            }
        })

        /**
         * Starts the fetch off the actor's queue, for the same reason as [ResolveSeed];
         * its end comes back as [AssignmentsFetched].
         */
        object FetchAssignments : Actions({
            val current = state.value
            val userId = current.appUserId
            val aliasId = current.aliasId
            sideEffect {
                try {
                    sdkContext.fetchAssignments()
                } finally {
                    effect(AssignmentsFetched(userId, aliasId))
                }
            }
        })

        /** The fetch started for [userId] under [aliasId] has ended. */
        data class AssignmentsFetched(
            val userId: String?,
            val aliasId: String,
        ) : Actions({
            update(Updates.AssignmentsCompleted(userId, aliasId))
        })

        object CheckWebEntitlements : Actions({
            webPaywallRedeemer().redeem(WebPaywallRedeemer.RedeemType.Existing)
        })

        data class MergeAttributes(
            val attrs: Map<String, Any?>,
            val shouldTrackMerge: Boolean = true,
            val shouldNotify: Boolean = false,
        ) : Actions({
            update(Updates.AttributesMerged(attrs))
            if (shouldTrackMerge) {
                val current = state.value
                track(
                    InternalSuperwallEvent.Attributes(
                        appInstalledAtString = current.appInstalledAtString,
                        audienceFilterParams = HashMap(current.userAttributes),
                    ),
                )
            }
            if (shouldNotify) {
                effect(NotifyUserChange(state.value.userAttributes))
            }
        })

        data class NotifyUserChange(
            val attributes: Map<String, Any>,
        ) : Actions({
            notifyUserChange?.invoke(attributes)
        })

        object Reset : Actions({
            update(Updates.Reset)
            installScopedAttributes().takeIf { it.isNotEmpty() }?.let { update(Updates.AttributesMerged(it)) }
            // No user_attributes for this in-between anonymous user: IdentityChanged tracks the
            // new user's, as on iOS.
        })

        /** Matches iOS behavior where identitySubject is set to false during the reset window. */
        object FullReset : Actions({
            // Clean up storage, config and paywall cache BEFORE minting the new identity,
            // otherwise the user-scope wipe in storage.reset() would erase the fresh IDs.
            completeReset()
            update(Updates.Reset)
            installScopedAttributes().takeIf { it.isNotEmpty() }?.let { update(Updates.AttributesMerged(it)) }
            // Track user_attributes with the new (reset) identity.
            // Old code did this via _reset() → saveIds() → _mergeUserAttributes(shouldTrackMerge=true).
            val current = state.value
            track(
                InternalSuperwallEvent.Attributes(
                    appInstalledAtString = current.appInstalledAtString,
                    audienceFilterParams = HashMap(current.userAttributes),
                ),
            )
        })
    }
}

/**
 * Builds initial IdentityState from storage BEFORE the actor starts.
 * This is synchronous — same as the old IdentityManager constructor.
 */
internal fun createInitialIdentityState(
    storage: Storage,
    appInstalledAtString: String,
): IdentityState {
    val storedAliasId = storage.read(AliasId)
    val storedSeed = storage.read(Seed)

    val aliasId =
        storedAliasId ?: IdentityLogic.generateAlias().also {
            storage.write(AliasId, it)
        }
    val seed =
        storedSeed ?: IdentityLogic.generateSeed().also {
            storage.write(Seed, it)
        }
    val appUserId = storage.read(AppUserId)
    val userAttributes = storage.read(UserAttributes) ?: emptyMap()
    // Configure asks for the seed again, and the identity isn't ready until the config answers.
    val seedAwaitsConfig = appUserId != null && storage.read(SeedAwaitsConfig) == true

    // Merge when alias/seed are new OR when stored attributes are empty/missing
    // (e.g. deserialization failed but individual fields were intact).
    val needsMerge = storedAliasId == null || storedSeed == null || userAttributes.isEmpty()
    val finalAttributes =
        if (needsMerge) {
            val enriched =
                IdentityLogic.mergeAttributes(
                    newAttributes =
                        buildMap {
                            put(Keys.ALIAS_ID, aliasId)
                            put(Keys.SEED, seed)
                            appUserId?.let { put(Keys.APP_USER_ID, it) }
                        },
                    oldAttributes = userAttributes,
                    appInstalledAtString = appInstalledAtString,
                )
            if (enriched != userAttributes) {
                storage.write(UserAttributes, enriched)
            }
            enriched
        } else {
            userAttributes
        }

    return IdentityState(
        appUserId = appUserId,
        aliasId = aliasId,
        seed = seed,
        userAttributes = finalAttributes,
        appInstalledAtString = appInstalledAtString,
        seedAwaitsConfig = seedAwaitsConfig,
        phase =
            IdentityState.Phase.Pending(
                setOfNotNull(
                    IdentityState.Pending.Configuration,
                    IdentityState.Pending.Seed.takeIf { seedAwaitsConfig },
                ),
            ),
    )
}
