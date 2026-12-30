package com.locapeer.nostr

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** Whether any relay is connected; emits the current state first, then each change. */
internal val NostrRelayClient.reachable: Flow<Boolean>
    get() = relayStatus
        .map { status -> status.values.any { connected -> connected } }
        .distinctUntilChanged()

/**
 * Runs [block] each time a relay becomes reachable, and at once when one already is, so work that
 * is still owed goes out at the start and after every outage. A failed run is logged and the next
 * reconnect tries again.
 */
internal fun CoroutineScope.onRelayReachable(
    relayClient: NostrRelayClient,
    tag: String,
    block: suspend () -> Unit
) = launch {
    try {
        relayClient.reachable.filter { it }.collect {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(tag, "Retry after a reconnect failed", e)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(tag, "Relay status observer failed", e)
    }
}

/**
 * Events owed to another device, stored from before they are published until the relay client has
 * taken them. That covers what the client's own outbox cannot: a process death before the
 * hand-over, or an event that could not be built (a key or encryption failure). No relay
 * acknowledgement is awaited here.
 *
 * Owners call [update] to record an item, then [deliver] or [retryAll], and [retryAll] again
 * whenever a relay becomes reachable (see [onRelayReachable]).
 *
 * @param read the stored JSON list, or null; [write] stores it, null when nothing is owed.
 * @param prune applied to each read list, with the time in ms: drops what is too old to be of use
 *   and bounds the list.
 * @param same whether two items are the same stored record.
 * @param relayUrl the relay to connect to first so that the item reaches its recipient, or blank.
 * @param onPublished runs once the event is handed over; a failure keeps the item for a retry.
 */
internal class DurableRelayQueue<T>(
    private val tag: String,
    private val relayClient: NostrRelayClient,
    serializer: KSerializer<T>,
    private val read: suspend () -> String?,
    private val write: suspend (String?) -> Unit,
    private val prune: (List<T>, Long) -> List<T> = { items, _ -> items },
    private val same: (T, T) -> Boolean = { a, b -> a == b },
    private val relayUrl: (T) -> String = { "" },
    private val onPublished: suspend (T) -> Unit = {},
    private val buildEvent: suspend (T) -> NostrEvent,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val listSerializer = ListSerializer(serializer)
    /** Guards the stored list. */
    private val mutex = Mutex()
    /** One retry pass at a time: the app start, a reconnect and a new item can coincide. */
    private val retryMutex = Mutex()

    /** Changes the stored list. Throws when it cannot be stored. */
    suspend fun update(change: (List<T>) -> List<T>) = mutex.withLock { save(change(load())) }

    /**
     * Publishes [item] if it is still stored, then removes it. False when it could not be sent,
     * in which case it stays stored, or when it was replaced or withdrawn meanwhile.
     */
    suspend fun deliver(item: T): Boolean = try {
        // Built before taking the lock. The check, the publish and the removal are then one step,
        // so an item replaced or withdrawn meanwhile is never sent.
        val event = buildEvent(item)
        mutex.withLock {
            val pending = load()
            if (pending.none { same(it, item) }) return@withLock false
            publish(item, event)
            save(pending.filterNot { same(it, item) })
            true
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(tag, "Not sent, kept for a retry", e)
        false
    }

    /** Delivers everything stored; an item [prepare] refuses is left for the next pass. */
    suspend fun retryAll(prepare: suspend (T) -> Boolean = { true }) = retryMutex.withLock {
        mutex.withLock { load() }.forEach { item -> if (prepare(item)) deliver(item) }
    }

    /** Sends [item] without storing it, for when the storage itself fails. */
    suspend fun sendUnstored(item: T) = publish(item, buildEvent(item))

    private suspend fun publish(item: T, event: NostrEvent) {
        relayUrl(item).takeIf { it.isNotBlank() }?.let(relayClient::connect)
        relayClient.publishEvent(event, trackHandoff = true)
        // Keep the stored item until the relay client has stored its outbox rows (or finished
        // sending it). A process death before that hand-off must not lose the item.
        relayClient.awaitPublished(event.id)
        onPublished(item)
    }

    /** Unreadable data is dropped, and a pruned list written back so it is not read again. */
    private suspend fun load(): List<T> {
        val raw = read() ?: return emptyList()
        val stored = runCatching { json.decodeFromString(listSerializer, raw) }.getOrDefault(emptyList())
        val kept = prune(stored, System.currentTimeMillis())
        if (kept != stored || stored.isEmpty()) save(kept)
        return kept
    }

    private suspend fun save(items: List<T>) =
        write(if (items.isEmpty()) null else json.encodeToString(listSerializer, items))
}

/**
 * The items recorded less than [maxAgeMs] ago, at most the newest [max]. One without a time comes
 * from an older version and is stamped now: it is still owed, just not forever.
 */
internal fun <T> List<T>.unexpired(
    now: Long,
    maxAgeMs: Long,
    max: Int,
    recordedAt: (T) -> Long,
    stamp: (T, Long) -> T
): List<T> = map { if (recordedAt(it) <= 0) stamp(it, now) else it }
    .filter { now - recordedAt(it) <= maxAgeMs }
    .takeLast(max)
