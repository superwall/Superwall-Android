package com.superwall.sdk.web

import kotlinx.serialization.json.JsonPrimitive

/**
 * The page functions the SDK calls around a teleport. They were first named
 * `showCheckoutWaitingScreen` and `hideCheckoutWaitingScreen`; pages built before the rename
 * only have the old names, so each call falls back to them. Each script picks the function
 * before calling it, so a page with both names only has one called.
 */
internal object TeleportScripts {
    /** How long opening the browser waits for the page to start drawing its waiting screen. */
    const val DRAW_WAIT_MS = 500L

    /** Draws the waiting screen at once, without its entrance. */
    const val SHOW_WAITING_SCREEN = """
        (function() {
          const app = window.app;
          const show = app?.showTeleportWaitingScreen ?? app?.showCheckoutWaitingScreen;
          show?.call(app);
        })();
    """

    /**
     * Tells the page a return link brought the user back, for [reason] when the link gave one:
     * the waiting screen comes down at once and the page checks its teleport.
     */
    fun handleReturn(reason: String?): String {
        // Encoded as a JSON string, so a reason from the link can't run as script.
        val options = reason?.let { "{ reason: ${JsonPrimitive(it)} }" } ?: "{}"
        return """
        (function() {
          const app = window.app;
          const handleReturn = app?.handleTeleportReturn ?? app?.hideCheckoutWaitingScreen;
          handleReturn?.call(app, $options);
        })();
        """
    }
}
