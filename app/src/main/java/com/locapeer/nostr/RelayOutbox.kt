package com.locapeer.nostr

import android.util.Log
import com.locapeer.data.dao.PendingMessageDao
import com.locapeer.data.entity.PendingMessageEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// Handing events to a relay: wrapping them for their recipient, queueing and sending in order.

private const val TAG = "RelayOutbox"

/**
 * Queue [frames], then [flush] if the relay is connected. The connection must be checked after the
 * inserts: a relay marks itself connected before it flushes, so either that flush reads the new
 * rows or this check sees the connection. Checked earlier, a row could miss both and stay queued.
 */
internal suspend fun queueThenFlush(
    frames: List<String>,
    queue: suspend (String) -> Unit,
    isConnected: () -> Boolean,
    flush: () -> Unit
) {
    frames.forEach { queue(it) }
    if (isConnected()) flush()
}

/** Whether an unanswered event of this [kind] must still go out after the app died. A position is
 *  replaced by the next one, and storing each would write to the disk for every heartbeat. */
internal fun outlivesProcess(kind: Int): Boolean =
    kind != NostrEventKind.HEARTBEAT && kind != NostrEventKind.SOS_ALERT

/** What came of wrapping an event for its recipient; see [wrapOutcome]. */
internal sealed interface WrapOutcome {
    data class Ready(val wrap: NostrEvent) : WrapOutcome
    /** No later attempt can succeed either, so a queued row for the event can go. */
    data object Impossible : WrapOutcome
    /** The identity is intact but unreadable right now (a Keystore hiccup): try again later. */
    data object KeyUnavailable : WrapOutcome
}

/**
 * Wraps [event] with [wrap] (given its recipient and the private key), telling an event that can
 * never be sent from a [keypair] (private, public) that is only missing for now: treating the
 * second as the first deleted every queued message on one Keystore error.
 */
internal inline fun wrapOutcome(
    event: NostrEvent,
    keypair: Pair<String, String>?,
    wrap: (recipient: String, privHex: String) -> NostrEvent
): WrapOutcome {
    val recipient = GiftWrap.recipientOf(event)
    if (recipient == null) {
        Log.w(TAG, "Not sending kind ${event.kind}: it names no recipient to wrap it for")
        return WrapOutcome.Impossible
    }
    val (privHex, pubHex) = keypair ?: return WrapOutcome.KeyUnavailable
    // A row queued under an identity since replaced can't be sealed: the seal would be signed
    // by a key that is not the rumor's author, and the recipient rightly rejects that.
    if (pubHex != event.pubkey) {
        Log.w(TAG, "Not sending kind ${event.kind}: it was written by a previous identity")
        return WrapOutcome.Impossible
    }
    return try {
        WrapOutcome.Ready(wrap(recipient, privHex))
    } catch (e: Exception) {
        // Too large for NIP-44, or a recipient key that is not a real point.
        Log.w(TAG, "Not sending kind ${event.kind}: it can't be wrapped (${e.javaClass.simpleName})")
        WrapOutcome.Impossible
    }
}

/** Send rows in order, one in memory at a time, skipping any purged since [rowIds] was read. */
internal suspend fun PendingMessageDao.flushPendingBatch(
    rowIds: List<Long>,
    outboxMutex: Mutex,
    isInFlight: (Long) -> Boolean,
    beforeSend: suspend () -> Boolean = { true },
    send: suspend (PendingMessageEntity) -> Boolean
) {
    for (id in rowIds) {
        if (isInFlight(id)) continue
        // Flow control, outside the lock: stop when the connection can take no more now.
        if (!beforeSend()) break
        // A purge must be ordered against both the database check and the socket send.
        val canContinue = outboxMutex.withLock {
            // Checked again: a new event is stored and sent in one hold of this lock.
            if (isInFlight(id)) true else getById(id)?.let { send(it) } ?: true
        }
        if (!canContinue) break
    }
}
