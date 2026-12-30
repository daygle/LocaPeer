package com.locapeer.settings

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

val HARDCODED_RELAYS = listOf(
    "wss://relay.daygle.net",
    "wss://nos.lol",
    "wss://relay.damus.io",
    "wss://relay.snort.social",
)

/**
 * The app's own relay: the one relay we control and the safe default rendezvous. The remaining
 * [HARDCODED_RELAYS] are large public Nostr relays: encrypted payloads are safe on them, but the
 * event envelope (recipient `p` tags, kinds, timing) is not. Every relay can be switched off on
 * its own (see [AppPreferences.setRelayEnabled]), so a privacy-conscious user can rely on the
 * primary plus their own custom relays. Peers' invite supplied relays are always honoured so
 * contacts can still connect.
 */
val PRIMARY_RELAY: String = HARDCODED_RELAYS.first()
val PUBLIC_RELAYS: List<String> = HARDCODED_RELAYS.drop(1)

internal fun isStorableRelay(url: String): Boolean =
    ',' !in url && url.none(Char::isWhitespace) && com.locapeer.nostr.isValidRelayUrl(url)

internal fun cleanRelayUrls(urls: Collection<String>): List<String> =
    urls.map { it.trim() }.filter(::isStorableRelay).distinct()
