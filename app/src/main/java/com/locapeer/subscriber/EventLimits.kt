package com.locapeer.subscriber

import java.time.Instant

// Shared by the classes that handle received events.
//
// Their notification ids are paired with a per-peer tag (notify(tag, id, ...)) instead of folding
// the peer/pubkey hashCode into the id, since two different peers' hashCodes can collide and
// silently overwrite each other's notification.

internal const val CHANNEL_ID_ALERTS = com.locapeer.util.AppNotifications.CHANNEL_ALERTS
// Stored gift wraps expire on relays after the same span (see STORED_EVENT_RELAY_TTL_S).
internal const val MAX_CATCHUP_SECONDS = com.locapeer.nostr.STORED_EVENT_RELAY_TTL_S  // 30 days
internal const val MAX_CIRCLE_NAME_CHARS = com.locapeer.messaging.GroupWire.MAX_CIRCLE_NAME_CHARS
// Cap on the self-reported device name a supervised-register request may carry (the same
// bound the invite scanner applies to display names).
internal const val MAX_PEER_DISPLAY_NAME_CHARS = 64
// Freshness window for supervision state-change kinds (invite, invite decline, supervisor
// end, wipe notice): older than a day is relay catch-up replay, not a fresh decision -
// the same window the register-decline handler uses.
internal const val SUPERVISION_EVENT_MAX_AGE_S = 86400L
// How far ahead of our clock a time-windowed control event may be stamped. The age windows
// above are only half a replay defence: an event stamped far in the future would otherwise
// stay "fresh" until long after it was issued.
internal const val MAX_FUTURE_SKEW_S = 300L

/** True when [createdAt] is older than [maxAgeS] seconds or more than [MAX_FUTURE_SKEW_S] ahead. */
internal fun outsideFreshnessWindow(createdAt: Long, maxAgeS: Long, nowSec: Long = Instant.now().epochSecond): Boolean =
    createdAt < nowSec - maxAgeS || createdAt > nowSec + MAX_FUTURE_SKEW_S
