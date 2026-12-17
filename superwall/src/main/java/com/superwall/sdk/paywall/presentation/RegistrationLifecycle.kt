// Generated from lean/SDKCore.lean by pnpm core:generate. Do not edit.
package com.superwall.sdk.paywall.presentation

internal class RegistrationLifecycle(
    gated: Boolean,
    subscribed: Boolean = false,
    unlockSubscriber: Boolean = false,
) {
    enum class Phase { Waiting, Showing, Finished }
    enum class Signal { Present, Skip, Error, Decline, Purchased, Restored, Cancelled, Failed, Pending }
    enum class Callback(val wire: String) {
        OnPresent("onPresent"),
        OnSkip("onSkip"),
        Feature("feature"),
        OnError("onError"),
        OnWillDismissDeclined("onWillDismiss declined"),
        OnDismissDeclined("onDismiss declined"),
        OnWillDismissPurchased("onWillDismiss purchased"),
        OnDismissPurchased("onDismiss purchased"),
        OnWillDismissRestored("onWillDismiss restored"),
        OnDismissRestored("onDismiss restored"),
    }

    private data class Transition(val next: Phase, val callbacks: List<Callback>)

    var phase = Phase.Waiting
        private set
    private val grant = policies[(if (gated) 4 else 0) + (if (subscribed) 2 else 0) + (if (unlockSubscriber) 1 else 0)]

    fun receive(signal: Signal): List<Callback> {
        val transition = when (phase to signal) {
            Phase.Waiting to Signal.Present ->
                Transition(Phase.Showing, listOf(Callback.OnPresent))
            Phase.Waiting to Signal.Skip ->
                Transition(Phase.Finished, listOf(Callback.OnSkip, Callback.Feature))
            Phase.Waiting to Signal.Error ->
                Transition(Phase.Finished, listOf(Callback.OnError))
            Phase.Showing to Signal.Error ->
                Transition(Phase.Finished, listOf(Callback.OnError))
            Phase.Showing to Signal.Decline ->
                if (grant) Transition(Phase.Finished, listOf(Callback.OnWillDismissDeclined, Callback.OnDismissDeclined, Callback.Feature)) else Transition(Phase.Finished, listOf(Callback.OnWillDismissDeclined, Callback.OnDismissDeclined))
            Phase.Showing to Signal.Purchased ->
                Transition(Phase.Finished, listOf(Callback.OnWillDismissPurchased, Callback.OnDismissPurchased, Callback.Feature))
            Phase.Showing to Signal.Restored ->
                Transition(Phase.Finished, listOf(Callback.OnWillDismissRestored, Callback.OnDismissRestored, Callback.Feature))
            else -> return emptyList()
        }
        phase = transition.next
        return transition.callbacks
    }

    private companion object {
        val policies = booleanArrayOf(true, true, true, true, false, false, false, true)
    }
}
