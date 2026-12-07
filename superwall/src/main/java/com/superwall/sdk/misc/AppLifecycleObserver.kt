package com.superwall.sdk.misc

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

class AppLifecycleObserver : DefaultLifecycleObserver {
    // Using MutableStateFlow to track the background state
    private val _isInBackground = MutableStateFlow(true)

    // Publicly exposed as a read-only StateFlow
    val isInBackground = _isInBackground.asStateFlow()

    private val hasBeenInForeground = MutableStateFlow(false)

    /**
     * Suspends until the app has been in the foreground at least once in this process.
     *
     * A process started for a service, a broadcast, a job or a push has no UI and may never get
     * one, so work that is only useful to show a paywall waits for this.
     */
    suspend fun awaitFirstForeground() {
        hasBeenInForeground.first { it }
    }

    override fun onStart(owner: LifecycleOwner) {
        super.onStart(owner)
        // App enters the foreground
        _isInBackground.value = false
        hasBeenInForeground.value = true
    }

    override fun onStop(owner: LifecycleOwner) {
        super.onStop(owner)
        // App enters the background
        _isInBackground.value = true
    }
}
