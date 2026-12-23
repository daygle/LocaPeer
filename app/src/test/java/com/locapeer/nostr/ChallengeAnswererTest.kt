package com.locapeer.nostr

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

class ChallengeAnswererTest {
    private val answers = mutableListOf<String>()

    private fun CoroutineScope.answerer(works: (String) -> Boolean = { true }) =
        ChallengeAnswerer<String>(this, minIntervalMs = 0) { socket, challenge ->
            answers += "$socket:$challenge"
            works(challenge)
        }

    private suspend fun ChallengeAnswerer<String>.send(socket: String, challenge: String) {
        onChallenge(socket, challenge)
        // One thread and no waiting: a few turns are enough for the answer.
        repeat(5) { yield() }
    }

    @Test fun `a challenge is answered once per socket`() {
        runBlocking {
            answerer().run { send("a", "x"); send("a", "x"); send("a", "y"); send("b", "y") }
        }
        assertEquals(listOf("a:x", "a:y", "b:y"), answers)
    }

    @Test fun `an answer that failed can be asked for again`() {
        runBlocking { answerer { false }.run { send("a", "x"); send("a", "x") } }
        assertEquals(listOf("a:x", "a:x"), answers)
    }

    @Test fun `of a flood only the newest challenge is answered`() {
        runBlocking {
            val signing = CompletableDeferred<Unit>()
            val answerer = ChallengeAnswerer<String>(this, minIntervalMs = 1) { _, challenge ->
                answers += challenge
                signing.await()
                true
            }
            answerer.onChallenge("a", "0")
            yield()
            (1..1_000).forEach { answerer.onChallenge("a", "$it") }
            signing.complete(Unit)
        }
        assertEquals(listOf("0", "1000"), answers)
    }
}
