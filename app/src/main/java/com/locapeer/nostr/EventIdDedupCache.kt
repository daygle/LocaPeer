package com.locapeer.nostr

/**
 * Bounded, per-sender cache of recently seen Nostr event ids, used by
 * [NostrRelayClient] to suppress duplicate deliveries (relay overlap, retransmits,
 * catch-up replay).
 *
 * The flat single-set FIFO this replaces had a fairness hole: with one shared
 * 2,000-id queue, a peer flooding signed events evicted *other peers'* entries, so
 * their redelivered events lost their suppression exactly when a flood was under way.
 *
 * Here each sender gets its own FIFO window capped at [senderCap], and the global
 * memory bound ([globalCap]) is enforced by trimming the *largest contributor first*
 * - so a flood from one peer can only evict that peer's own oldest entries, never
 * another peer's window. Ids restored from persistence (which can't be attributed to
 * a sender) live in a shared restored bucket that is trimmed first when the global
 * cap binds. Individual restored ids have no recorded insertion order.
 *
 * Not thread-safe by itself: [NostrRelayClient] serializes all access behind its own
 * lock.
 */
internal class EventIdDedupCache(
    private val senderCap: Int = 500,
    private val globalCap: Int = 2000,
) {
    init {
        require(senderCap > 0 && globalCap > 0) { "Dedup capacities must be positive" }
    }

    internal val senderCount: Int get() = bySender.size

    // Per-sender FIFO windows using LinkedHashSet for O(1) lookups and O(1) insertion/removal.
    private val bySender = HashMap<String, MutableSet<String>>()
    // Pre-restart ids restored from persistence; O(1) lookups, trimmed first.
    private val restored = HashSet<String>()
    /**
     * Running count of live ids ([restored] plus every [bySender] bucket), maintained
     * incrementally at each add/remove site. The per-record trim check used to re-sum all
     * buckets with `sumOf` on every inserted id - the inbound-event hot path paid an
     * O(total) scan even when nothing needed trimming. This counter makes the steady
     * state O(1); the O(senders) largest-bucket scan now runs only while the global cap
     * is actually exceeded (i.e. during a flood).
     */
    private var total = 0

    /** True if [eventId] from [sender] was already recorded, or is a restored pre-restart id. */
    fun isKnown(sender: String, eventId: String): Boolean =
        restored.contains(eventId) || bySender[sender]?.contains(eventId) == true

    /**
     * Record [eventId] as seen from [sender]. Returns true when it is new (the caller
     * should emit/process it), false for a duplicate. A sender at its [senderCap]
     * evicts only its own oldest entry; the global cap trims the largest contributor.
     */
    fun record(sender: String, eventId: String): Boolean {
        if (isKnown(sender, eventId)) return false
        val bucket = bySender.getOrPut(sender) { LinkedHashSet() }
        bucket.add(eventId)
        total++
        // Per-sender cap: the flooder's own window pays first.
        while (bucket.size > senderCap) {
            val it = bucket.iterator()
            if (it.hasNext()) {
                val _ = it.next()
                it.remove()
                total--
            }
        }
        trimToGlobalCap()
        return true
    }

    /** Seed ids restored from persistence (seen before this process started). */
    fun addRestored(eventIds: Collection<String>) {
        if (eventIds.isEmpty()) return
        // The socket may already have delivered some of the ids while storage loaded.
        val live = snapshot()
        var added = 0
        for (id in eventIds) if (id !in live && restored.add(id)) added++
        total += added
        trimToGlobalCap()
    }

    /**
     * Every *live* id as a flat set, for persistence. Restored pre-restart ids are
     * excluded: they were already persisted, and dropping them lets the persisted set
     * converge to recent live ids instead of staying anchored to the pre-restart set
     * forever. The in-memory [restored] bucket still suppresses redeliveries until the
     * global cap trims it.
     */
    fun snapshot(): Set<String> = buildSet {
        bySender.values.forEach { addAll(it) }
    }

    private fun trimToGlobalCap() {
        // O(1) fast path: nothing to do unless the cache is actually over the global bound.
        if (total <= globalCap) return
        while (total > globalCap) {
            // Trim the pre-restart bucket first. Order inside it is unspecified.
            if (restored.isNotEmpty()) {
                val it = restored.iterator()
                val _ = it.next()
                it.remove()
                total--
                continue
            }
            // Otherwise evict from the largest contributor so a flood can only shrink
            // its own window, not another sender's.
            val largest = bySender.maxByOrNull { it.value.size } ?: break
            val bucket = largest.value
            if (bucket.isNotEmpty()) {
                val it = bucket.iterator()
                val _ = it.next()
                it.remove()
                total--
                if (bucket.isEmpty()) bySender.remove(largest.key)
            } else {
                bySender.remove(largest.key)
            }
        }
    }
}
