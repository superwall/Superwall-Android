package com.superwall.sdk.identity

import com.superwall.sdk.misc.primitives.Reducer
import com.superwall.sdk.misc.primitives.TypedAction
import com.superwall.sdk.storage.AliasId
import com.superwall.sdk.storage.AppUserId
import com.superwall.sdk.storage.DidTrackFirstSeen
import com.superwall.sdk.storage.Seed
import com.superwall.sdk.storage.SeedAwaitsConfig
import com.superwall.sdk.storage.Storage
import com.superwall.sdk.storage.UserAttributes

internal object Keys {
    const val APP_USER_ID = "appUserId"
    const val ALIAS_ID = "aliasId"
    const val SEED = "seed"
}

/** What's known about deriving a user's seed from their id, as on iOS. */
internal sealed class UserIdSeed {
    /** User id seeds are on, and this is the user's. */
    data class Derived(
        val seed: Int,
    ) : UserIdSeed()

    /** User id seeds are off, so the user keeps the seed they have. */
    object Off : UserIdSeed()

    /** The config didn't arrive, so it isn't known yet. */
    object Unknown : UserIdSeed()
}

data class IdentityState(
    val appUserId: String? = null,
    val aliasId: String = IdentityLogic.generateAlias(),
    val seed: Int = IdentityLogic.generateSeed(),
    val userAttributes: Map<String, Any> = emptyMap(),
    val phase: Phase = Phase.Pending(setOf(Pending.Configuration)),
    val appInstalledAtString: String = "",
    /**
     * Whether the logged in user's seed is still waiting on the config to say if it's derived
     * from their id. Saved, so that if the config doesn't arrive in this launch, the next one asks
     * again.
     */
    val seedAwaitsConfig: Boolean = false,
) {
    sealed class Pending {
        object Configuration : Pending()

        /** The seed for [userId] is waiting on the config. */
        data class Seed(
            val userId: String,
        ) : Pending()

        object Reset : Pending()

        /** Assignments being fetched for `configure()`. */
        object Assignments : Pending()

        /**
         * Assignments being restored for [userId] by an `identify` with
         * `restorePaywallAssignments`. Keyed by user, so an earlier identify's fetch can't end
         * a later one's, as on iOS.
         */
        data class RestoredAssignments(
            val userId: String,
        ) : Pending()
    }

    sealed class Phase {
        data class Pending(
            val items: Set<IdentityState.Pending>,
        ) : Phase()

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

    private fun begin(item: Pending): IdentityState = copy(phase = Phase.Pending(pending + item))

    /** Merges the current ids into [userAttributes]. `appUserId` only when logged in. */
    private fun mergingIds(): IdentityState =
        copy(
            userAttributes =
                IdentityLogic.mergeAttributes(
                    newAttributes =
                        buildMap {
                            appUserId?.let { put(Keys.APP_USER_ID, it) }
                            put(Keys.ALIAS_ID, aliasId)
                            put(Keys.SEED, seed)
                        },
                    oldAttributes = userAttributes,
                    appInstalledAtString = appInstalledAtString,
                ),
        )

    internal sealed class Updates(
        override val reduce: (IdentityState) -> IdentityState,
    ) : Reducer<IdentityState> {
        /**
         * Logs in as [userId], keeping the alias. They take [seed] when the app's options derive
         * seeds from user ids. Without one they keep the current seed, which is pending until the
         * config says whether to derive it.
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
                                phase = state.phase,
                            )
                        } else {
                            state
                        }
                    var next =
                        base.copy(
                            appUserId = userId,
                            seed = seed ?: base.seed,
                            seedAwaitsConfig = seed == null,
                        )
                    if (seed == null) next = next.begin(Pending.Seed(userId))
                    if (restoreAssignments) next = next.begin(Pending.RestoredAssignments(userId))
                    next.mergingIds()
                }
            })

        /**
         * Resolves [userId]'s pending seed. Applies what the config said only if [userId] is
         * still the logged in user. A seed that's still unknown keeps waiting on the config.
         */
        data class SeedResolved(
            val userId: String,
            val userIdSeed: UserIdSeed,
        ) : Updates({ state ->
                val resolved = state.resolve(Pending.Seed(userId))
                if (userId != resolved.appUserId) {
                    resolved
                } else {
                    when (userIdSeed) {
                        is UserIdSeed.Derived ->
                            if (userIdSeed.seed != resolved.seed) {
                                resolved.copy(seed = userIdSeed.seed, seedAwaitsConfig = false).mergingIds()
                            } else {
                                resolved.copy(seedAwaitsConfig = false)
                            }
                        UserIdSeed.Off -> resolved.copy(seedAwaitsConfig = false)
                        UserIdSeed.Unknown -> resolved
                    }
                }
            })

        /** Makes the logged in user's seed pending again, for a launch after one where it didn't resolve. */
        data class SeedResumed(
            val userId: String,
        ) : Updates({ state -> state.begin(Pending.Seed(userId)) })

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

        object AssignmentsCompleted : Updates({ state ->
            state.resolve(Pending.Assignments)
        })

        /** Ends the restore of [userId]'s assignments that an identify started. */
        data class AssignmentsRestored(
            val userId: String,
        ) : Updates({ state -> state.resolve(Pending.RestoredAssignments(userId)) })

        object BeginReset : Updates({ state -> state.begin(Pending.Reset) })

        object EndReset : Updates({ state ->
            state.resolve(Pending.Reset)
        })

        data class Configure(
            val needsAssignments: Boolean,
        ) : Updates({ state ->
                // Resolve the Configuration item, optionally add Assignments,
                // but preserve any existing pending items (e.g. Seed from a
                // concurrent identify() that started before config was fetched).
                val next =
                    (state.pending - Pending.Configuration) +
                        (if (needsAssignments) setOf(Pending.Assignments) else emptySet())
                if (next.isEmpty()) {
                    state.copy(phase = Phase.Ready)
                } else {
                    state.copy(phase = Phase.Pending(next))
                }
            })

        /** Replaces the user with a new anonymous one. Keeps any pending work. */
        object Reset : Updates({ state ->
            val fresh = IdentityState(appInstalledAtString = state.appInstalledAtString)
            val nextPhase = if (state.pending.isEmpty()) Phase.Ready else Phase.Pending(state.pending)
            fresh.copy(phase = nextPhase).mergingIds()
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
                    // Waits for the config with no deadline, so it runs outside the actor's
                    // queue: identity changes must never wait behind it.
                    sideEffect {
                        try {
                            sdkContext.fetchAssignments()
                        } finally {
                            update(Updates.AssignmentsCompleted)
                        }
                    }
                }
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
        seedAwaitsConfig = appUserId != null && storage.read(SeedAwaitsConfig) == true,
    )
}
