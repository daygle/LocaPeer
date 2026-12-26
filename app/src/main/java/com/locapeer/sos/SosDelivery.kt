package com.locapeer.sos

import android.os.SystemClock
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.util.backgroundScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/** [acceptedAtMs]: when a relay last took an SOS alert, on the clock that runs since boot. */
internal data class SosDeliveryState(val hasPosition: Boolean = true, val acceptedAtMs: Long? = null)

/** Whether this device's own SOS alerts really go out. */
@Singleton
class SosDelivery @Inject constructor(relayClient: NostrRelayClient) {
    /** Ids of the last alerts sent. One can be accepted long after, once there is a connection. */
    private val sent = object : LinkedHashMap<String, Unit>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Unit>) = size > MAX_SENT
    }
    private val _state = MutableStateFlow(SosDeliveryState())
    internal val state = _state.asStateFlow()

    init {
        relayClient.okEvents
            .onEach { id ->
                if (synchronized(sent) { id in sent }) {
                    _state.update { it.copy(acceptedAtMs = SystemClock.elapsedRealtime()) }
                }
            }
            .launchIn(backgroundScope("SosDelivery"))
    }

    /** An SOS alert is due, and there is a position to send or not. */
    internal fun onDue(hasPosition: Boolean) = _state.update { it.copy(hasPosition = hasPosition) }

    /** Call before the alert is published, so its answer can't come first. */
    internal fun onSending(eventId: String) = synchronized(sent) { sent[eventId] = Unit }

    private companion object {
        const val MAX_SENT = 600
    }
}
