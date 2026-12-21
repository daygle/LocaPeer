package com.locapeer.nostr

/**
 * The contacts the user removed while this process has been running, so an event for one of them
 * cannot be written to their relay afterwards.
 *
 * The outbox takes an event back in three ways: a live send that fails, a tracked send that the
 * socket loses, and a transient rejection from the relay. Each runs in its own coroutine, so one
 * can still hold an event for a contact the user removes a moment later, and its insert would put
 * the row back after the purge. Queuing checks this set for that reason.
 *
 * The three control kinds are exempt: the removal notice and the two deletion requests are how the
 * contact learns the relationship ended, and they are queued around the purge itself.
 *
 * Not thread-safe: the caller holds the outbox lock.
 */
internal class RemovedRecipients(private val exemptKinds: Set<Int>) {

    private val removed = mutableSetOf<String>()

    /** The user removed [pubkey]: queuing for them is refused until they are added again. */
    fun remove(pubkey: String) {
        removed += pubkey.lowercase()
    }

    /** An event can be queued only once every removed recipient it names is present again. */
    suspend fun blocks(message: String, contactExists: suspend (String) -> Boolean): Boolean {
        for (pubkey in matchedIn(message)) {
            if (!contactExists(pubkey)) return true
            removed.remove(pubkey)
        }
        return false
    }

    /** The removed recipients [message] is addressed to, lower case. Empty when there are none. */
    fun matchedIn(message: String): Set<String> {
        if (removed.isEmpty()) return emptySet()
        if (kindOf(message) in exemptKinds) return emptySet()
        return PEER_TAG.findAll(message)
            .map { it.groupValues[1].lowercase() }
            .filter { it in removed }
            .toSet()
    }

    private fun kindOf(message: String): Int? =
        KIND.find(message)?.groupValues?.get(1)?.toIntOrNull()

    private companion object {
        // The stored frame is compact JSON, so a recipient tag is exactly ["p","<64 hex>"]. The
        // content is a JSON string, so every quote inside it is escaped as \" and a match can
        // only land on a tag.
        val PEER_TAG = Regex("""\["p","([0-9a-fA-F]{64})"\]""")
        val KIND = Regex(""""kind":(\d+)""")
    }
}
