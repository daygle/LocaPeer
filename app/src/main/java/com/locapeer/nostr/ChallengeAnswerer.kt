package com.locapeer.nostr

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Answers a relay's NIP-42 challenges one at a time, at least [minIntervalMs] apart. Every answer
 * is a signature, so without this a hostile relay could send challenges without end and have each
 * one signed. Challenges that arrive meanwhile replace each other: only the newest one is valid.
 * One already answered on the same socket is ignored.
 *
 * [answer] returns whether the answer went out; if not, the same challenge may be tried again.
 */
internal class ChallengeAnswerer<S : Any>(
    private val scope: CoroutineScope,
    private val minIntervalMs: Long,
    private val answer: suspend (socket: S, challenge: String) -> Boolean,
) {
    private data class Challenge<S>(val socket: S, val text: String)

    private val lock = Any()
    private var waiting: Challenge<S>? = null
    private var answered: Challenge<S>? = null
    private var running = false

    fun onChallenge(socket: S, challenge: String) {
        val next = Challenge(socket, challenge)
        synchronized(lock) {
            if (next == answered) return
            waiting = next
            if (running) return
            running = true
        }
        scope.launch {
            while (true) {
                val current = take() ?: break
                if (answer(current.socket, current.text)) synchronized(lock) { answered = current }
                delay(minIntervalMs)
            }
        }
    }

    /** The next challenge to answer, or null when there is none and the loop is over. */
    private fun take(): Challenge<S>? = synchronized(lock) {
        val next = waiting.takeIf { it != answered }
        waiting = null
        if (next == null) running = false
        next
    }
}
