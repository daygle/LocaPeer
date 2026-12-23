package com.locapeer.invite

import com.locapeer.nostr.canonicalRelayUrl
import com.locapeer.nostr.isValidRelayUrl
import kotlinx.serialization.Serializable

/**
 * Longest invite JSON accepted. A real invite holds one key, one name and one relay URL, so it
 * stays well under 1 KiB; the cap exists because a `locapeer://invite?data=` link is triggered by
 * any app or web page and must not buy a large allocation and parse on the main thread.
 */
internal const val MAX_INVITE_JSON_CHARS = 4_096

/** Longest `data` parameter accepted: Base64 grows the payload by 4/3, plus padding slack. */
internal const val MAX_INVITE_LINK_DATA_CHARS = MAX_INVITE_JSON_CHARS / 3 * 4 + 8

/** True when [raw] is short enough to hand to the JSON parser. */
internal fun isAcceptableInviteLength(raw: CharSequence): Boolean = raw.length <= MAX_INVITE_JSON_CHARS

/**
 * The relay URL to store for a parsed invite, or null when the invite must be refused.
 *
 * The relay decides where the new contact is reachable, and it is peer-controlled: a link with a
 * `http://`, hostless or over-long URL would create a contact row that can never connect, because
 * [com.locapeer.nostr.NostrRelayClient.connect] refuses exactly the same URLs.
 */
internal fun inviteRelayUrlOrNull(relayUrl: String): String? {
    if (!isValidRelayUrl(relayUrl.trimEnd('/'))) return null
    return canonicalRelayUrl(relayUrl)
}

/**
 * The peer relay URL to store from an inbound request: the usable URL, or an empty string when
 * the peer sent one the client cannot open (an `http://` or over-long URL). Empty means "no
 * direct relay": nothing is stored that can never connect, and replies are still published to
 * every live relay, so the peer is reached on a shared one.
 */
internal fun peerRelayUrlOrEmpty(relayUrl: String): String = inviteRelayUrlOrNull(relayUrl) ?: ""

/**
 * The relay to store for an accepted request: the request's own usable URL, else the relay the
 * contact is already reached on. A request without a usable URL (an `http://` one, or an older
 * sender) must not erase a working relay: that contact would lose connectivity though nothing
 * about them changed. Empty only when neither side has a usable URL.
 */
internal fun resolvedPeerRelayUrl(requestRelay: String, existingRelay: String?): String {
    val requested = peerRelayUrlOrEmpty(requestRelay)
    val existing = existingRelay?.takeIf { isValidRelayUrl(it) }.orEmpty()
    // The same relay spelled differently keeps its stored spelling, and with it its queued messages.
    return if (requested.isBlank() || requested == canonicalRelayUrl(existing)) existing else requested
}

@Serializable
data class InviteData(
    @kotlinx.serialization.SerialName("p") val publicKeyHex: String,
    @kotlinx.serialization.SerialName("n") val displayName: String,
    @kotlinx.serialization.SerialName("r") val relayUrl: String,
    @kotlinx.serialization.SerialName("d") val deviceId: String
)

/** Sent by the scanner to the scannee asking to track them back. */
@Serializable
data class TrackRequestPayload(
    val senderPublicKeyHex: String,
    val senderDisplayName: String,
    val senderDeviceId: String,
    val senderRelayUrl: String,
    val isRoleChange: Boolean = false,
    val requestedRole: String? = null
)

/** Sent back when the recipient accepts a track request. */
@Serializable
data class TrackAcceptPayload(
    val acceptorPublicKeyHex: String,
    val acceptorDisplayName: String,
    val acceptorDeviceId: String,
    val acceptorRelayUrl: String,
    val acceptedRole: String? = null
)

/** Sent back when the recipient declines a track request. */
@Serializable
data class TrackDeclinePayload(
    val declinerPublicKeyHex: String,
    val declinerDisplayName: String,
    val declinerDeviceId: String,
    val isRoleChange: Boolean = false
)
