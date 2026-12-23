package com.locapeer.nostr

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// Which relays to connect to, and which of them an event goes to.

/**
 * Most relays this device keeps a socket open to at once. Every entry costs a socket, a TLS
 * handshake and its own keep-alive ping, and contact relay URLs arrive from invites and from
 * restored backups, so the number is peer-influenced rather than chosen by the user.
 */
internal const val MAX_LIVE_RELAYS = 32
/** Longest relay URL accepted: far past any real wss:// endpoint, and cheap to refuse. */
private const val MAX_RELAY_URL_CHARS = 2_048

/**
 * Relay URLs arrive from invites and peer-controlled payloads as well as our own hardcoded list,
 * and OkHttp's newWebSocket accepts http(s)/ws(s) targets alike. Only secure WebSocket endpoints
 * are acceptable here: rejecting everything else keeps a crafted invite from pointing the client
 * at a cleartext ws:// relay or an arbitrary http(s) host (with the reconnect loop hammering it)
 * on the victim's network. Over-long URLs are refused for the same reason: they cannot be a real
 * endpoint, and handing one to OkHttp throws on every reconnect attempt.
 *
 * A URL is accepted only when OkHttp's own parser accepts it too, so nothing stored or selected
 * here can fail later in [RelayConnection.connect]. java.net.URI alone is not enough: it accepts
 * an out-of-range port such as `wss://relay.example:65536`, which OkHttp rejects.
 */
internal fun isValidRelayUrl(url: String): Boolean {
    if (url.length > MAX_RELAY_URL_CHARS) return false
    val uri = try { java.net.URI(url) } catch (_: Exception) { return false }
    if (uri.rawUserInfo != null) return false
    // URI() accepts scheme-less strings (scheme == null), so the safe-call is load-bearing.
    if (uri.scheme?.equals("wss", ignoreCase = true) != true || uri.host.isNullOrBlank()) return false
    // OkHttp maps wss: to https: before parsing (Request.Builder.url), and that parser is the one
    // that decides whether the socket can open: it enforces the port range and legal characters.
    return ("https" + url.substring(3)).toHttpUrlOrNull() != null
}

/**
 * One spelling for the same relay: scheme and host in lower case, without the default port or a
 * trailing slash. Applied where a new address is stored, not where relays are matched: the outbox
 * is keyed by the stored spelling, so changing that would strand messages already queued.
 */
internal fun canonicalRelayUrl(url: String): String {
    val trimmed = url.trimEnd('/')
    val hostStart = trimmed.indexOf("://") + 3
    if (hostStart < 3) return trimmed
    val hostEnd = trimmed.indexOfAny(charArrayOf('/', '?', '#'), hostStart).let { if (it < 0) trimmed.length else it }
    return trimmed.substring(0, hostEnd).lowercase(java.util.Locale.ROOT).removeSuffix(":443") +
        trimmed.substring(hostEnd)
}

internal fun enabledOwnRelayUrls(own: List<String>, disabled: Set<String>): List<String> {
    val excluded = disabled.mapTo(mutableSetOf()) { it.trimEnd('/') }
    return wantedRelayUrls(own, emptyList()).filterNot { it in excluded }
}

/**
 * Every relay this device wants a socket to: our own enabled relays first, then the relays of our
 * contacts, with unusable URLs and duplicates removed. [selectLiveRelayUrls] is this list cut to
 * [MAX_LIVE_RELAYS], so a relay can be wanted and still have no slot.
 */
internal fun wantedRelayUrls(own: List<String>, peerRelays: List<String>): List<String> =
    (own.asSequence() + peerRelays.asSequence())
        .filter { isValidRelayUrl(it) }
        .map { it.trimEnd('/') }
        .distinct()
        .toList()

/**
 * The live relay set: [wantedRelayUrls] capped at [MAX_LIVE_RELAYS]. The user's own relays always
 * win a slot. Past the cap a relay is not connected until a slot frees up. Its queued events are
 * kept, not deleted, so they drain when it comes back.
 */
internal fun selectLiveRelayUrls(own: List<String>, peerRelays: List<String>): List<String> =
    wantedRelayUrls(own, peerRelays).take(MAX_LIVE_RELAYS)

/**
 * Whether a relay that is not live yet may open a socket, given [liveRelayCount] relays already
 * tracked. Direct `connect(url)` requests (invite replies, role changes, supervision notices) do
 * not come through [selectLiveRelayUrls], so the same cap is checked when the socket is added.
 */
internal fun hasRelaySlot(liveRelayCount: Int): Boolean = liveRelayCount < MAX_LIVE_RELAYS

/** The changes that make the live set equal [live]; [remove] is applied first, so the slots it
 *  frees are free for [add] in the same step. */
internal data class RelayReconcile(val remove: List<String>, val add: List<String>)

internal fun planRelayReconcile(current: Collection<String>, live: Collection<String>): RelayReconcile {
    val wanted = live.toSet()
    return RelayReconcile(
        remove = current.filterNot { it in wanted },
        add = live.filterNot { it in current },
    )
}

/** Which relays are whose: our own enabled ones, and each contact's (public key to relay URL). */
internal data class RelayOwners(
    val own: Set<String> = emptySet(),
    val byContact: Map<String, String> = emptyMap(),
)

/**
 * The [live] relays an event for [recipient] goes to: all of them except those that are only here for
 * another contact. Our own relays and the recipient's are the ones they read; any other contact's
 * relay would only learn that we are in touch with them. When the recipient's relay is not known or
 * not live, nothing is left out, since a relay the two share by chance may be the only way there.
 */
internal fun relaysFor(recipient: String?, live: Collection<String>, owners: RelayOwners): Set<String> {
    val theirs = owners.byContact[recipient]
    if (theirs == null || theirs !in live) return live.toSet()
    return live.toSet() - (owners.byContact.values.toSet() - owners.own - theirs)
}

/** Relays removed from configuration, including those already evicted from the live set. */
internal fun relaysToPrune(
    previouslyWanted: Set<String>, removedLive: Collection<String>, wanted: Set<String>
): Set<String> = (previouslyWanted + removedLive) - wanted

/** Paths and query strings may contain private relay tokens. */
internal fun relayLogHost(url: String): String =
    runCatching { java.net.URI(url).host }.getOrNull() ?: "invalid relay"
