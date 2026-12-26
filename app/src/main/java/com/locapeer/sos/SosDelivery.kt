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

/** [sentAtMs] and [acceptedAtMs]: when an alert was sent and when a relay took it, on the clock that runs since boot. */
internal data class AcceptedAlert(val sentAtMs: Long, val acceptedAtMs: Long)

/** [accepted]: the newest alert that a relay took. */
internal data class SosDeliveryState(val hasPosition: Boolean = true, val accepted: AcceptedAlert? = null)

/** Whether this device's own SOS alerts really go out. */
@Singleton
class SosDelivery @Inject constructor(relayClient: NostrRelayClient) {
    /** The last alerts by id, with when each was sent. One can be accepted long after, once there
     *  is a connection, and even after another SOS has begun. */
    private val sent = object : LinkedHashMap<String, Long>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Long>) = size > MAX_SENT
    }
    private val _state = MutableStateFlow(SosDeliveryState())
    internal val state = _state.asStateFlow()

    init {
        relayClient.okEvents
            .onEach { id ->
                val sentAt = synchronized(sent) { sent[id] } ?: return@onEach
                _state.update { state ->
                    if (state.accepted != null && state.accepted.sentAtMs > sentAt) state
                    else state.copy(accepted = AcceptedAlert(sentAt, SystemClock.elapsedRealtime()))
                }
            }
            .launchIn(backgroundScope("SosDelivery"))
    }

    /** An SOS alert is due, and there is a position to send or not. */
    internal fun onDue(hasPosition: Boolean) = _state.update { it.copy(hasPosition = hasPosition) }

    /** Call before the alert is published, so its answer can't come first. */
    internal fun onSending(eventId: String) = synchronized(sent) { sent[eventId] = SystemClock.elapsedRealtime() }

    private companion object {
        const val MAX_SENT = 600
    }
}
