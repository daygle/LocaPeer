package com.locapeer.messaging

import com.locapeer.crypto.CryptoUtils
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import java.util.UUID

/**
 * Builds the gift-wrapped application event for a reaction to [recipientPubkey].
 *
 * Event times are whole seconds, so without the random nonce tag changing a reaction away and
 * back within one second would produce the same event id, and the second change would be
 * dropped as a copy. The nonce differs for each sent event without changing older readers.
 *
 * [createdAt] is the second in which the reaction was chosen, not sent: the receiver only trusts
 * the payload's milliseconds near it (see [reactionOrderingTime]), so a slow send would otherwise
 * be ordered after a later choice that went out faster.
 */
internal fun buildReactionEvent(
    pubKeyHex: String,
    recipientPubkey: String,
    content: String,
    crypto: CryptoUtils,
    createdAt: Long,
): NostrEvent = NostrEvent.rumor(
    pubKeyHex = pubKeyHex,
    kind = NostrEventKind.MESSAGE_REACTION,
    content = content,
    tags = listOf(listOf("p", recipientPubkey), listOf("nonce", UUID.randomUUID().toString())),
    crypto = crypto,
    createdAt = createdAt,
)
