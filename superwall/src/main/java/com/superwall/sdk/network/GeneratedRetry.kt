// Generated from lean/SDKCore.lean by pnpm core:generate. Do not edit.
package com.superwall.sdk.network

internal object GeneratedRetry {
    private val clients = setOf(408, 425, 429, 499)

    fun isTransient(status: Int): Boolean = status in 500..599 || status in clients
}
