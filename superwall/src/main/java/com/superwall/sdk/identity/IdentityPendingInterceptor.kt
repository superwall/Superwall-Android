package com.superwall.sdk.identity

import com.superwall.sdk.misc.primitives.StateActor

internal object IdentityPendingInterceptor {
    fun install(actor: StateActor<IdentityContext, IdentityState>) {
        actor.onAction { action, next ->
            if (action is IdentityState.Actions.IdentityChanged) {
                actor.update(IdentityState.Updates.BeginIdentify(action.id))
            }
            next()
        }

        actor.onActionExecution { action, next ->
            try {
                next()
            } finally {
                if (action is IdentityState.Actions.IdentityChanged) {
                    actor.update(IdentityState.Updates.EndIdentify(action.id))
                }
            }
        }
    }
}
