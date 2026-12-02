package com.superwall.sdk.identity

import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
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
        get() = pending.any { it !is Pending.Configuration }

    fun resolve(item: Pending): IdentityState {
        val current = (phase as? Phase.Pending)?.items ?: return this
        val next = current - item
        return copy(phase = if (next.isEmpty()) Phase.Ready else Phase.Pending(next))
    }

    internal sealed class Updates(
        override val reduce: (IdentityState) -> IdentityState,
    ) : Reducer<IdentityState> {
        /**
         * Logs in as [userId], keeping the alias. They take [seed] when the app's options derive
         * seeds from user ids; without one they keep the current seed, which waits for the config
         * to say whether to derive it.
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

                val pending =
                    (state.phase as? Phase.Pending)?.items.orEmpty() +
                        buildSet {
                            if (seed == null) add(Pending.Seed)
                            if (restoreAssignments) add(Pending.Assignments)
                        }
                base.copy(
                    appUserId = userId,
                    seed = seed ?: base.seed,
                    userAttributes = merged,
                    seedAwaitsConfig = seed == null,
                    phase = if (pending.isEmpty()) Phase.Ready else Phase.Pending(pending),
                )
            }
        })

        /**
         * The seed derived from [userId]. It applies only while [userId] is still the logged-in
         * user: a user who has since been reset or replaced keeps their own seed, and their
         * [Pending.Seed] (if any) is resolved by their own resolution.
         */
        data class SeedResolved(
            val userId: String,
            val seed: Int,
        ) : Updates({ state ->
            if (state.appUserId != userId) {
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
        ) : Updates({ state ->
            if (state.appUserId != userId) {
                state
            } else {
                state.copy(seedAwaitsConfig = false).resolve(Pending.Seed)
            }
        })

        /**
         * No config to decide [userId]'s seed with: stop waiting, but leave [seedAwaitsConfig] for
         * the next launch. Like [SeedResolved], it concerns that user only: another user's seed
         * may still be on its way.
         */
        data class SeedSkipped(
            val userId: String,
        ) : Updates({ state ->
            if (state.appUserId != userId) state else state.resolve(Pending.Seed)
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
         * The assignments fetched for [userId] (null: anonymous) are in. A fetch for a user since
         * replaced by another logged-in user doesn't end that user's wait: their own fetch does.
         */
        data class AssignmentsCompleted(
            val userId: String?,
        ) : Updates({ state ->
            if (state.appUserId == userId || state.appUserId == null) {
                state.resolve(Pending.Assignments)
            } else {
                state
            }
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
                current.appUserId?.let { effect(ResolveSeed(it)) }
            }
        })

        /**
         * Starts the wait for the config off the actor's queue; the result comes back as
         * [ApplyConfigToSeed]. Waiting inside the action would hold up every action queued
         * after it until the config arrived.
         */
        data class ResolveSeed(
            val userId: String,
        ) : Actions({
            sideEffect {
                val config =
                    try {
                        sdkContext.awaitConfig()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                effect(ApplyConfigToSeed(userId, config))
            }
        })

        data class ApplyConfigToSeed(
            val userId: String,
            val config: Config?,
        ) : Actions({
            val mapped =
                if (config?.featureFlags?.enableUserIdSeed == true) {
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
                    // for a second resolution of the same seed, and for a seed that already
                    // matched: user_attributes goes out only when the seed changes, as on iOS.
                    val seedBefore = state.value.seed
                    update(Updates.SeedResolved(userId, mapped))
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
                config != null && !config.featureFlags.enableUserIdSeed -> update(Updates.SeedNotDerived(userId))
                else -> update(Updates.SeedSkipped(userId))
            }
        })

        /**
         * Starts the fetch off the actor's queue, for the same reason as [ResolveSeed];
         * its end comes back as [AssignmentsFetched].
         */
        object FetchAssignments : Actions({
            val userId = state.value.appUserId
            sideEffect {
                try {
                    sdkContext.fetchAssignments()
                } finally {
                    effect(AssignmentsFetched(userId))
                }
            }
        })

        data class AssignmentsFetched(
            val userId: String?,
        ) : Actions({
            update(Updates.AssignmentsCompleted(userId))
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
    // A seed saved by an earlier version is kept as it is, even though seeds derived from user
    // ids are now worked out as on iOS: re-deriving it would move existing users between buckets.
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
