package com.superwall.sdk.models.customer

import com.superwall.sdk.models.entitlements.Entitlement
import com.superwall.sdk.models.product.Store

/**
 * Merges this CustomerInfo (device) with web CustomerInfo, as iOS's `merging(with:)` does.
 *
 * - Transactions start from the device's, and a web transaction is added only when no
 *   transaction already in the list has its `transactionId`, so the device copy wins a clash.
 *   Both lists are sorted by purchase date.
 * - Entitlements sharing an id are merged with the priority rules of
 *   [EntitlementPriorityComparator], and the result is sorted by id, in Unicode code point
 *   order as on iOS.
 * - The result is a placeholder only while both sides are.
 *
 * @param other The CustomerInfo from web2app endpoints containing web purchases/redemptions
 * @return A new CustomerInfo with merged data from both sources
 */
fun CustomerInfo.merge(other: CustomerInfo): CustomerInfo {
    val mergedSubscriptions =
        this.subscriptions
            .appendingNew(other.subscriptions) { it.transactionId }
            .sortedBy { it.purchaseDate }

    val mergedNonSubscriptions =
        this.nonSubscriptions
            .appendingNew(other.nonSubscriptions) { it.transactionId }
            .sortedBy { it.purchaseDate }

    val mergedEntitlements =
        mergeEntitlements(
            this.entitlements,
            other.entitlements,
        ).sortedById()

    // Prefer device userId over web userId
    // Device user ID takes precedence when both are non-blank
    val mergedUserId =
        when {
            this.userId.isNotBlank() -> this.userId
            other.userId.isNotBlank() -> other.userId
            else -> ""
        }

    return CustomerInfo(
        subscriptions = mergedSubscriptions,
        nonSubscriptions = mergedNonSubscriptions,
        userId = mergedUserId,
        entitlements = mergedEntitlements,
        // Stays a placeholder until real data has arrived from either side. Having no purchases
        // is real data, so it isn't a placeholder.
        isPlaceholder = this.isPlaceholder && other.isPlaceholder,
    )
}

/**
 * These entitlements sorted by id in Unicode code point order, as iOS sorts them. Kotlin's
 * `String.compareTo` compares UTF-16 code units, which puts an id starting with a character
 * outside the Basic Multilingual Plane (an emoji, say) before one starting with U+E000–U+FFFF.
 */
internal fun List<Entitlement>.sortedById(): List<Entitlement> = sortedWith { a, b -> compareByCodePoint(a.id, b.id) }

/** Compares two strings by Unicode code point, not by UTF-16 code unit. */
internal fun compareByCodePoint(
    a: String,
    b: String,
): Int {
    var i = 0
    var j = 0
    while (i < a.length && j < b.length) {
        val ca = a.codePointAt(i)
        val cb = b.codePointAt(j)
        if (ca != cb) return ca.compareTo(cb)
        i += Character.charCount(ca)
        j += Character.charCount(cb)
    }
    return (a.length - i).compareTo(b.length - j)
}

/** This list, then each of [others] whose key no item already in the list has. */
private fun <T> List<T>.appendingNew(
    others: List<T>,
    key: (T) -> String,
): List<T> {
    val merged = toMutableList()
    val keys = mapTo(HashSet(), key)
    others.forEach { if (keys.add(key(it))) merged += it }
    return merged
}

fun mergeEntitlements(
    first: Collection<Entitlement>,
    second: Collection<Entitlement>,
): List<Entitlement> =
    mergeEntitlementsPrioritized(
        buildList {
            addAll(first)
            addAll(second)
        },
    )

fun List<Entitlement>.toSet() =
    setOf(
        *mergeEntitlementsPrioritized(this).toTypedArray(),
    )

operator fun Collection<Entitlement>.plus(second: Collection<Entitlement>) = mergeEntitlements(this, second)

/**
 * Merges a list of entitlements, keeping the highest priority entitlement for each ID.
 * Uses EntitlementPriorityComparator to determine priority.
 * When merging, productIds from all entitlements with the same ID are combined.
 */
fun mergeEntitlementsPrioritized(entitlements: List<Entitlement>): List<Entitlement> =
    entitlements
        .groupBy { it.id }
        .map { (_, group) ->
            val winner = group.maxWithOrNull(EntitlementPriorityComparator) ?: group.first()
            // Merge productIds from all entitlements in the group
            val mergedProductIds = group.flatMap { it.productIds }.toSet()
            if (mergedProductIds != winner.productIds) {
                winner.copy(productIds = mergedProductIds)
            } else {
                winner
            }
        }

/**
 * Orders entitlements that share an id by iOS's priority rules (`shouldTakePriorityOver`).
 * The higher priority entitlement compares greater.
 *
 * Priority order (highest to lowest):
 * 1. Active entitlements (isActive = true)
 * 2. Has transaction history (latestProductId != null, or store == SUPERWALL, which is granted
 *    manually)
 * 3. Lifetime entitlements (isLifetime = true)
 * 4. Non-revoked entitlements (isRevoked = false)
 * 5. Latest expiry time; when only one has an expiry, that one
 * 6. Known willRenew over null, then willRenew = true
 * 7. Known state over null, then not in a grace period
 */
internal object EntitlementPriorityComparator : Comparator<Entitlement> {
    override fun compare(
        a: Entitlement,
        b: Entitlement,
    ): Int =
        when {
            a.shouldTakePriorityOver(b) -> 1
            b.shouldTakePriorityOver(a) -> -1
            else -> 0
        }

    private fun Entitlement.shouldTakePriorityOver(other: Entitlement): Boolean {
        if (isActive != other.isActive) return isActive

        val hasHistory = latestProductId != null || store == Store.SUPERWALL
        val otherHasHistory = other.latestProductId != null || other.store == Store.SUPERWALL
        if (hasHistory != otherHasHistory) return hasHistory

        val lifetime = isLifetime ?: false
        val otherLifetime = other.isLifetime ?: false
        if (lifetime != otherLifetime) return lifetime

        val revoked = isRevoked ?: false
        val otherRevoked = other.isRevoked ?: false
        if (revoked != otherRevoked) return !revoked

        val expiry = expiresAt
        val otherExpiry = other.expiresAt
        if (expiry != null && otherExpiry != null) {
            if (expiry != otherExpiry) return expiry > otherExpiry
        } else if (expiry != null || otherExpiry != null) {
            return expiry != null
        }

        if ((willRenew == null) != (other.willRenew == null)) return willRenew != null
        val renews = willRenew ?: false
        val otherRenews = other.willRenew ?: false
        if (renews != otherRenews) return renews

        if ((state == null) != (other.state == null)) return state != null
        val inGrace = isInGracePeriod ?: false
        val otherInGrace = other.isInGracePeriod ?: false
        if (inGrace != otherInGrace) return !inGrace

        return false
    }
}
