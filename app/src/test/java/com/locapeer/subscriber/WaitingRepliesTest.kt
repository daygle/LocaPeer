package com.locapeer.subscriber

import org.junit.Assert.assertEquals
import org.junit.Test

class WaitingRepliesTest {
    private fun link(reply: String, target: String = "t", group: String? = null) = ReplyLink("alex", group, reply, target)

    @Test fun `a link is handed out once, for either of its messages, in its own chat only`() {
        val waiting = WaitingReplies()
        waiting.hold(link("r"))
        assertEquals(emptyList<ReplyLink>(), waiting.take("circle", "t"))
        assertEquals(listOf(link("r")), waiting.take(null, "t"))
        assertEquals(emptyList<ReplyLink>(), waiting.take(null, "t"))
        waiting.hold(link("r"))
        assertEquals(listOf(link("r")), waiting.take(null, "r"))
    }

    @Test fun `the oldest links are dropped first`() {
        val waiting = WaitingReplies(maxLinks = 2)
        listOf("a", "b", "c").forEach { waiting.hold(link(it)) }
        assertEquals(listOf(link("b"), link("c")), waiting.take(null, "t"))
    }
}
