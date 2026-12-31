package com.locapeer.subscriber

private const val MAX_WAITING_REPLIES = 500

/**
 * [signer]'s message [replyId] quotes [targetId]. The reply is named by its event id. So is the
 * target of a 1:1 reply; a circle's is named by its author's logical id.
 */
internal data class ReplyLink(val signer: String, val groupId: String?, val replyId: String, val targetId: String)

/**
 * Reply links that wait for the reply, the message it quotes, or both. In memory only, and touched
 * only from the ordered event collector. Past [maxLinks] the oldest are dropped.
 */
internal class WaitingReplies(private val maxLinks: Int = MAX_WAITING_REPLIES) {
    private val links = LinkedHashSet<ReplyLink>()

    fun hold(link: ReplyLink) {
        links += link
        while (links.size > maxLinks) links -= links.first()
    }

    /** Hands out the links that name the message [storedId], which is stored now. */
    fun take(groupId: String?, storedId: String): List<ReplyLink> {
        val found = links.filter { it.groupId == groupId && (it.targetId == storedId || it.replyId == storedId) }
        links -= found.toSet()
        return found
    }
}
