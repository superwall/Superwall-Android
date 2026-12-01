package com.superwall.sdk.storage

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import com.superwall.sdk.analytics.internal.trackable.InternalSuperwallEvent
import com.superwall.sdk.analytics.internal.trackable.Trackable
import com.superwall.sdk.analytics.internal.trackable.UserInitiatedEvent
import com.superwall.sdk.config.ConfigManager
import com.superwall.sdk.config.options.EventTrackingBehavior
import com.superwall.sdk.config.options.SuperwallOptions
import com.superwall.sdk.misc.IOScope
import com.superwall.sdk.misc.MainScope
import com.superwall.sdk.models.events.EventData
import com.superwall.sdk.models.events.EventsRequest
import com.superwall.sdk.network.Network
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.coroutines.CoroutineContext

class EventsQueue(
    private val context: Context,
    private val network: Network,
    private val ioScope: IOScope,
    private val mainScope: MainScope,
    private val configManager: ConfigManager,
) : BroadcastReceiver(),
    CoroutineScope {
    private val maxEventCount = 50
    private var elements = mutableListOf<EventData>()
    private val timer = MutableSharedFlow<Long>()
    private var job: Job? = null

    // Capture the configured behavior up front; updated at runtime via [setTrackingBehavior].
    private val _trackingBehavior =
        MutableStateFlow(configManager.options?.eventTrackingBehavior ?: EventTrackingBehavior.ALL)

    /**
     * The behavior [enqueue] applies. It changes after [SuperwallOptions.eventTrackingBehavior]
     * does, once [setTrackingBehavior] has run, so anything that must know whether an event
     * it tracks will be kept reads this rather than the options.
     */
    internal val trackingBehavior: StateFlow<EventTrackingBehavior> = _trackingBehavior.asStateFlow()
    override val coroutineContext: CoroutineContext = Dispatchers.IO.limitedParallelism(1)

    init {
        mainScope.launch {
            // Before setupTimer, which collects the timer for as long as the queue lives.
            addObserver()
            setupTimer()
        }
    }

    private suspend fun setupTimer() {
        val timeInterval =
            if (configManager.options?.networkEnvironment is SuperwallOptions.NetworkEnvironment.Release) 20L else 1L
        job =
            ioScope.launch {
                while (isActive) {
                    delay(timeInterval * 1000) // delay works in milliseconds
                    timer.emit(System.currentTimeMillis())
                }
            }
        timer.collect {
            flushInternal()
        }
    }

    private fun addObserver() {
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
            }
        context.registerReceiver(this, filter)
    }

    fun enqueue(
        data: EventData,
        event: Trackable,
    ) {
        launch { addIfAllowed(data, event) }
    }

    /**
     * Enqueues [data] and returns whether the queue kept it. The tracking check and the add run
     * together on the queue, so a [setTrackingBehavior] can't land between them.
     */
    internal suspend fun enqueueAccepted(
        data: EventData,
        event: Trackable,
    ): Boolean = withContext(this@EventsQueue.coroutineContext) { addIfAllowed(data, event) }

    private fun addIfAllowed(
        data: EventData,
        event: Trackable,
    ): Boolean {
        if (!trackingAllowed(event)) return false
        elements.add(data)
        return true
    }

    suspend fun setTrackingBehavior(behavior: EventTrackingBehavior) {
        withContext(this@EventsQueue.coroutineContext) {
            _trackingBehavior.value = behavior
            if (behavior != EventTrackingBehavior.ALL) {
                elements.clear()
            }
        }
    }

    private fun trackingAllowed(event: Trackable): Boolean =
        when (trackingBehavior.value) {
            EventTrackingBehavior.ALL -> true
            EventTrackingBehavior.SUPERWALL_ONLY ->
                when (event) {
                    is InternalSuperwallEvent.TriggerFire,
                    is InternalSuperwallEvent.Attributes,
                    is UserInitiatedEvent.Track,
                    -> false
                    else -> true
                }
            EventTrackingBehavior.NONE -> false
        }

    suspend fun flushInternal(depth: Int = 10) {
        launch {
            if (trackingBehavior.value == EventTrackingBehavior.NONE) {
                elements.clear()
                return@launch
            }
            val eventsToSend = mutableListOf<EventData>()
            var i = 0
            while (i < maxEventCount && elements.isNotEmpty()) {
                eventsToSend.add(elements.removeAt(0))
                i += 1
            }
            if (eventsToSend.isNotEmpty()) {
                // Send to network
                val events = EventsRequest(eventsToSend)
                ioScope.launch {
                    network.sendEvents(events)
                }
            }
            if (elements.isNotEmpty() && depth > 0) {
                flushInternal(depth - 1)
            }
        }
    }

    override fun onReceive(
        context: Context?,
        intent: Intent?,
    ) {
        when (intent?.action) {
            Intent.ACTION_SCREEN_OFF -> {
                // equivalent to "applicationWillResignActive"
                // your code here
                ioScope.launch {
                    flushInternal()
                }
            }
        }
    }
}
