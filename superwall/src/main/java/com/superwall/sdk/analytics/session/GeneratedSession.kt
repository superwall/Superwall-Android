// Generated from lean/SDKCore.lean by pnpm core:generate. Do not edit.
package com.superwall.sdk.analytics.session

internal object GeneratedSession {
    const val defaultMs = 3600000L

    fun starts(elapsedMs: Long?, timeoutMs: Long?): Boolean =
        elapsedMs == null || elapsedMs > (timeoutMs ?: defaultMs)
}
