package com.locapeer.nostr

/**
 * LocaPeer's wire protocol version: the format of the events inside a gift wrap. It goes up only
 * when older releases would miss something this one sends, never with ordinary app releases.
 *  - 2 is the gift-wrapped format; releases before it published unwrapped events and are found
 *    another way (see [com.locapeer.peer.OutdatedContacts]).
 *  - 3 puts a photo's or file's caption inside its message ([CAPTION_PROTOCOL]). Everything else
 *    is as in 2, so both read each other.
 *
 * The envelope must stay readable by every later release: the gift wrap, the seal, the rumor's
 * fields and the [PROTOCOL_TAG]. A breaking change goes into kinds and contents, so an older
 * release can still open the event, read the tag and tell its user who to update.
 */
const val LOCAPEER_PROTOCOL = 3

/** The first protocol that shows a caption sent inside a media message. */
const val CAPTION_PROTOCOL = 3

/** The oldest protocol this release can still read. */
const val LOCAPEER_MIN_READ_PROTOCOL = 2

/** Tag on every application event: `["lp", "<protocol spoken>", "<oldest protocol read>"]`. */
const val PROTOCOL_TAG = "lp"

/** What a sender says about its protocol: the one it speaks and the oldest it can read. */
data class ProtocolInfo(val speaks: Int, val minReads: Int) {
    /** Whether this release can read what the sender sends. */
    val readableByUs: Boolean get() = speaks >= LOCAPEER_MIN_READ_PROTOCOL
    /** Whether the sender can read what this release sends. */
    val readsUs: Boolean get() = minReads <= LOCAPEER_PROTOCOL
}

internal val OUR_PROTOCOL_TAG: List<String> =
    listOf(PROTOCOL_TAG, LOCAPEER_PROTOCOL.toString(), LOCAPEER_MIN_READ_PROTOCOL.toString())

/** Kinds that are not application events and never carry [PROTOCOL_TAG]. */
private val ENVELOPE_KINDS = setOf(
    NostrEventKind.SEAL,
    NostrEventKind.GIFT_WRAP,
    NostrEventKind.EPHEMERAL_GIFT_WRAP,
    NostrEventKind.CLIENT_AUTH,
)

/** [tags] with this release's protocol tag added, for an application event of [kind]. */
internal fun withProtocolTag(kind: Int, tags: List<List<String>>): List<List<String>> =
    if (kind in ENVELOPE_KINDS || tags.any { it.firstOrNull() == PROTOCOL_TAG }) tags
    else tags + listOf(OUR_PROTOCOL_TAG)

/**
 * The protocol an application event's sender declares. An event without the tag is protocol 2,
 * the first gift-wrapped one; a malformed tag is ignored the same way, so a bad value can never
 * cut a contact off. Later fields in the tag are ignored, so it can grow.
 */
fun protocolOf(event: NostrEvent): ProtocolInfo {
    val tag = event.tags.firstOrNull { it.firstOrNull() == PROTOCOL_TAG }
    val speaks = tag?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..MAX_PROTOCOL }
    val minReads = tag?.getOrNull(2)?.toIntOrNull()?.takeIf { it in 1..MAX_PROTOCOL }
    if (speaks == null || minReads == null || minReads > speaks) return DEFAULT_PROTOCOL
    return ProtocolInfo(speaks, minReads)
}

private const val MAX_PROTOCOL = 1_000_000
private val DEFAULT_PROTOCOL = ProtocolInfo(speaks = 2, minReads = 2)
