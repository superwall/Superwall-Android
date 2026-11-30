package com.superwall.sdk.identity

import com.superwall.sdk.misc.primitives.StateActor
import com.superwall.sdk.storage.AliasId
import com.superwall.sdk.storage.AppUserId
import com.superwall.sdk.storage.Seed
import com.superwall.sdk.storage.SeedAwaitsConfig
import com.superwall.sdk.storage.Storage
import com.superwall.sdk.storage.UserAttributes

/**
 * Auto-persists identity fields to storage whenever state changes.
 *
 * Only writes fields that actually changed, so reducers that only
 * touch `pending`/`isReady` (e.g. Configure, AssignmentsCompleted)
 * produce zero storage writes. Updates are applied and saved one at a time, so an older update
 * can't save over a newer one.
 */
internal object IdentityPersistenceInterceptor {
    fun install(
        actor: StateActor<IdentityContext, IdentityState>,
        storage: Storage,
    ) {
        val lock = Any()
        actor.onUpdate { reducer, next ->
            synchronized(lock) {
                val before = actor.state.value
                next(reducer)
                val after = actor.state.value

                if (after.aliasId != before.aliasId) storage.write(AliasId, after.aliasId)
                if (after.seed != before.seed) storage.write(Seed, after.seed)
                if (after.seedAwaitsConfig != before.seedAwaitsConfig) {
                    if (after.seedAwaitsConfig) {
                        storage.write(SeedAwaitsConfig, true)
                    } else {
                        storage.delete(SeedAwaitsConfig)
                    }
                }
                if (after.userAttributes != before.userAttributes) storage.write(UserAttributes, after.userAttributes)
                if (after.appUserId != before.appUserId) {
                    if (after.appUserId != null) {
                        storage.write(AppUserId, after.appUserId)
                    } else {
                        storage.delete(AppUserId)
                    }
                }
            }
        }
    }
}
