// Generated from lean/SDKCore.lean by pnpm core:generate. Do not edit.
package com.superwall.sdk.models.customer

import com.superwall.sdk.models.entitlements.Entitlement
import com.superwall.sdk.models.product.Store
import com.superwall.sdk.store.abstractions.product.receipt.LatestSubscriptionState

internal object EntitlementPriorityComparator : Comparator<Entitlement> {
    override fun compare(a: Entitlement, b: Entitlement): Int {
        a.isActive.compareTo(b.isActive).let { if (it != 0) return it }
        (a.latestProductId != null || a.store == Store.SUPERWALL).compareTo((b.latestProductId != null || b.store == Store.SUPERWALL)).let { if (it != 0) return it }
        (a.isLifetime == true).compareTo((b.isLifetime == true)).let { if (it != 0) return it }
        (a.state != LatestSubscriptionState.REVOKED).compareTo((b.state != LatestSubscriptionState.REVOKED)).let { if (it != 0) return it }
        (a.expiresAt != null).compareTo((b.expiresAt != null)).let { if (it != 0) return it }
        (a.expiresAt?.time ?: 0L).compareTo((b.expiresAt?.time ?: 0L)).let { if (it != 0) return it }
        (a.willRenew != null).compareTo((b.willRenew != null)).let { if (it != 0) return it }
        (a.willRenew == true).compareTo((b.willRenew == true)).let { if (it != 0) return it }
        (a.state != null).compareTo((b.state != null)).let { if (it != 0) return it }
        (a.state != LatestSubscriptionState.GRACE_PERIOD).compareTo((b.state != LatestSubscriptionState.GRACE_PERIOD)).let { if (it != 0) return it }
        return 0
    }
}
