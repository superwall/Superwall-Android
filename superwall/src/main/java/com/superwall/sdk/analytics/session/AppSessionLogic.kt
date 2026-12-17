package com.superwall.sdk.analytics.session

import java.util.*

object AppSessionLogic {
    /**
     * Tells you if the session started depending on when the app was last closed and the specified session timeout.
     *
     * @param lastAppClose The date when the app was last closed.
     * @param timeout The timeout for the session, as defined by the config, in milliseconds. By default, this value is 1 hour.
     */
    fun didStartNewSession(
        lastAppClose: Date?,
        timeout: Long? = GeneratedSession.defaultMs,
    ): Boolean {
        return GeneratedSession.starts(lastAppClose?.let { System.currentTimeMillis() - it.time }, timeout)
    }
}
