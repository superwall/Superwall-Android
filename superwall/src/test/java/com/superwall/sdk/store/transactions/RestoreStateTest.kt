package com.superwall.sdk.store.transactions

import com.superwall.sdk.R
import com.superwall.sdk.billing.PurchaseOwner
import com.superwall.sdk.delegate.RestorationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoreStateTest {
    @Test
    fun `a displaced restore cannot advance or release its replacement`() {
        val first = RestoreState.Reservation(PurchaseOwner("test", "one"), automatic = true)
        val second = RestoreState.Reservation(PurchaseOwner("test", "two"), automatic = true)
        val reserved = RestoreState.Updates.Reserve(first, null).reduce(RestoreState.Idle)
        val verifying = RestoreState.Updates.Advance(first, RestoreState.Phase.Verifying).reduce(reserved)
        val replacement = RestoreState.Updates.Reserve(second, first).reduce(verifying)
        assertEquals(RestoreState.Restoring(second, previous = first.finished), replacement)
        assertEquals(replacement, RestoreState.Updates.Advance(first, RestoreState.Phase.Settling).reduce(replacement))
        assertEquals(replacement, RestoreState.Updates.Release(first).reduce(replacement))
        assertEquals(RestoreState.Idle, RestoreState.Updates.Release(second).reduce(replacement))
    }

    private fun outcome(
        result: RestorationResult = RestorationResult.Restored(),
        active: Set<String> = emptySet(),
        paywall: Set<String>? = setOf("pro"),
        offersWebRestore: Boolean = false,
    ) = RestoreOutcome.of(result, active, paywall, offersWebRestore)

    @Test
    fun `a restore must cover the paywall entitlement`() {
        assertEquals(RestoreOutcome.Restored, outcome(active = setOf("pro"), offersWebRestore = true))
        assertTrue(outcome(active = setOf("basic")) is RestoreOutcome.Failed)
        assertEquals(RestoreOutcome.Restored, outcome(active = setOf("basic"), paywall = null, offersWebRestore = true))
    }

    @Test
    fun `restored but missing the paywall's entitlements asks about the web only when it's offered`() {
        assertEquals(
            RestoreOutcome.MissingWebEntitlements(hasEntitlements = true),
            outcome(active = setOf("basic"), offersWebRestore = true),
        )
        assertEquals(RestoreOutcome.MissingWebEntitlements(hasEntitlements = false), outcome(offersWebRestore = true))
    }

    @Test
    fun `a paywall offering no entitlements needs an active entitlement to be restored`() {
        assertTrue(outcome(paywall = emptySet(), offersWebRestore = true) is RestoreOutcome.Failed)
        assertEquals(RestoreOutcome.Restored, outcome(active = setOf("pro"), paywall = emptySet(), offersWebRestore = true))
    }

    @Test
    fun `a failed restore fails even when the web restore is offered`() {
        assertTrue(
            outcome(result = RestorationResult.Failed(null), active = setOf("pro"), offersWebRestore = true) is RestoreOutcome.Failed,
        )
        assertTrue(outcome(result = RestorationResult.Failed(null), active = setOf("pro")) is RestoreOutcome.Failed)
    }

    @Test
    fun `restored with nothing active fails outside a web restore`() {
        val failed = outcome() as RestoreOutcome.Failed
        assertEquals(
            "Transactions Failed to Restore. The restoration result is \"restored\" but there are no active " +
                "entitlements. Ensure the active entitlements are set before confirming successful restoration.",
            failed.message,
        )
        assertEquals(
            "Transactions Failed to Restore.",
            (outcome(result = RestorationResult.Failed(null), active = setOf("pro")) as RestoreOutcome.Failed).message,
        )
    }

    @Test
    fun `the web prompt is worded for whether Play restored anything`() {
        val string: (Int) -> String = { "string:$it" }
        assertEquals("string:${R.string.superwall_restore_web_has_subs_title}", webRestorePrompt(true, string) {}.title)
        assertEquals("string:${R.string.superwall_restore_web_no_subs_title}", webRestorePrompt(false, string) {}.title)
        assertEquals("string:${R.string.superwall_restore_web_action_cancel}", webRestorePrompt(false, string) {}.closeActionTitle)
    }
}
