package com.locapeer.proximity

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Storage for [ProximityStateCache]; [ProximityStateStore] is the production implementation. */
internal interface ProximityStatePersistence {
    suspend fun read(peerId: String): ProximityPeerState?
    suspend fun save(peerId: String, state: ProximityPeerState)
    suspend fun clear(peerId: String)
}

/** A peer's state at the moment an evaluation began, plus the generation it belongs to. */
internal data class ProximityStateSnapshot(
    val generation: Long,
    val nearby: Boolean?,
    val lastNotifiedAtMs: Long,
    /** False when the last save failed and the state is only in memory. */
    val stored: Boolean = true
)

/**
 * Per-peer proximity state, serialized against removal.
 *
 * [remove] awaits the persisted clear and bumps the peer's generation. A save from an
 * evaluation that started before the removal still carries the old generation and is
 * refused, so a fire-and-forget clear can't be overtaken by stale nearby state; an
 * evaluation that starts after the removal seeds again, from nothing.
 */
internal class ProximityStateCache(private val persistence: ProximityStatePersistence) {

    private val mutex = Mutex()
    private val states = mutableMapOf<String, ProximityPeerState?>()
    private val generations = mutableMapOf<String, Long>()
    /** Peers whose last save failed. */
    private val unsaved = mutableSetOf<String>()

    suspend fun snapshot(peerId: String): ProximityStateSnapshot = mutex.withLock {
        if (!states.containsKey(peerId)) states[peerId] = persistence.read(peerId)
        val saved = states[peerId]
        ProximityStateSnapshot(
            generation = generations[peerId] ?: 0L,
            nearby = saved?.nearby,
            lastNotifiedAtMs = saved?.lastNotifiedAtMs ?: 0L,
            stored = peerId !in unsaved
        )
    }

    suspend fun isCurrent(peerId: String, snapshot: ProximityStateSnapshot): Boolean = mutex.withLock {
        (generations[peerId] ?: 0L) == snapshot.generation
    }

    /**
     * Persists [state] unless the peer was removed after [snapshot] was taken. It counts from now
     * on even if storing it fails: otherwise the next position would raise the same alert again.
     */
    suspend fun save(peerId: String, snapshot: ProximityStateSnapshot, state: ProximityPeerState) {
        mutex.withLock {
            if ((generations[peerId] ?: 0L) != snapshot.generation) return@withLock
            states[peerId] = state
            unsaved += peerId
            persistence.save(peerId, state)
            unsaved -= peerId
        }
    }

    /** Forgets the peer in memory and awaits the persisted clear, refusing older saves. */
    suspend fun remove(peerId: String) {
        mutex.withLock {
            generations[peerId] = (generations[peerId] ?: 0L) + 1
            // Known to be empty rather than unknown: if the clear below fails, the old state is still
            // in the store and must not be read back.
            states[peerId] = null
            unsaved -= peerId
            persistence.clear(peerId)
        }
    }
}
