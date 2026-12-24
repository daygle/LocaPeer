package com.locapeer.beacon

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tracks which peers are currently *viewing* this device's location, so the heartbeat
 * loop can broadcast at a fast "live" cadence only while at least one contact is actually
 * watching us - has our pin selected on their map (see [LIVE_VIEW_INTERVAL_MS]).
 *
 * Each viewer's interest is a short, self-expiring lease: a viewer re-sends a
 * `LIVE_VIEW_REQUEST` every [LIVE_VIEW_RESEND_MS] while our pin is
 * selected, and each request grants a [LIVE_VIEW_LEASE_MS] lease keyed by the viewer's
 * pubkey. When a viewer deselects us or leaves the map (or goes offline) their re-sends stop, the lease
 * lapses, and this device falls back to its normal motion-adaptive cadence with no
 * explicit "stop" event required. Leases are keyed by pubkey so multiple viewers refresh
 * independently and one leaving doesn't cut short another's live view.
 *
 * A [Singleton] shared by the receiver (which grants leases) and the interval manager /
 * heartbeat service (which read them). All timing uses [SystemClock.elapsedRealtime] so
 * wall-clock adjustments can't extend or expire a lease.
 */
@Singleton
class LiveViewRegistry @Inject constructor() {

    /** What a request changed; see [grant]. */
    enum class Grant {
        /** The session reached its cap. A lease from before that may still be running out. */
        REFUSED,
        /** Someone already watching keeps watching. */
        RENEWED,
        /** Someone starts watching while others already are. */
        NEW_VIEWER,
        /** Someone starts watching and nobody else was, so the heartbeat service must be woken
         *  from its long sleep instead of noticing up to a full interval later. */
        FIRST_VIEWER,
    }

    // viewer pubkey -> lease expiry (elapsedRealtime millis). ConcurrentHashMap so the
    // grant path (relay IO thread) and the read path (heartbeat main-thread loop) never
    // need a shared lock.
    private val leases = ConcurrentHashMap<String, Long>()

    // Per-viewer session bookkeeping (elapsedRealtime millis), so one viewing session can be
    // capped at [LIVE_VIEW_MAX_SESSION_MS]. A session is an unbroken run of requests: a gap
    // longer than [LIVE_VIEW_SESSION_GAP_MS] (pin deselected, map left, screen off) ends it.
    private val sessionStarts = ConcurrentHashMap<String, Long>()
    private val lastRequests = ConcurrentHashMap<String, Long>()
    // Viewers whose current session reached the cap: refused until their requests pause.
    private val capped = ConcurrentHashMap.newKeySet<String>()

    // Bumped whenever a viewer starts watching (a lease appears for a pubkey that had none),
    // so observers such as the service notification can react at once instead of polling
    // while nobody is watching. Departures have no event: leases lapse silently, so an
    // observer that saw a viewer arrive re-reads [activeViewers] until the set is empty.
    private val _newViewerEvents = MutableStateFlow(0L)
    val newViewerEvents: StateFlow<Long> = _newViewerEvents.asStateFlow()

    /**
     * Record (or refresh) a live-view lease for [viewerPubkey], valid for [leaseMs], and say
     * what that changed (see [Grant]).
     *
     * A viewer's unbroken session is capped at [maxSessionMs]: live mode keeps GPS at high
     * accuracy and pulses every few seconds, so a map left open on our pin must not hold
     * this device there indefinitely. Past the cap the request is refused (the lease is
     * not extended and lapses on its own), and stays refused until the viewer's requests
     * pause for longer than [LIVE_VIEW_SESSION_GAP_MS].
     */
    fun grant(
        viewerPubkey: String,
        leaseMs: Long = LIVE_VIEW_LEASE_MS,
        now: Long = SystemClock.elapsedRealtime(),
        maxSessionMs: Long = LIVE_VIEW_MAX_SESSION_MS + LIVE_VIEW_SESSION_CAP_SLACK_MS,
    ): Grant {
        val wasActive = isActive(now)
        val last = lastRequests.put(viewerPubkey, now)
        val continuing = last != null && now - last in 0..LIVE_VIEW_SESSION_GAP_MS
        if (!continuing) capped.remove(viewerPubkey)
        if (viewerPubkey in capped) return Grant.REFUSED
        val sessionStart = if (continuing) sessionStarts[viewerPubkey] ?: now else now
        if (now - sessionStart >= maxSessionMs) {
            capped.add(viewerPubkey)
            sessionStarts.remove(viewerPubkey)
            return Grant.REFUSED
        }
        sessionStarts[viewerPubkey] = sessionStart
        // isActive() above pruned expired leases, so a null here means a genuinely new viewer.
        if (leases.put(viewerPubkey, now + leaseMs) != null) return Grant.RENEWED
        _newViewerEvents.update { it + 1 }
        return if (wasActive) Grant.NEW_VIEWER else Grant.FIRST_VIEWER
    }

    /**
     * The set of current viewers, emitted whenever it changes. Event-driven: a new viewer
     * wakes it at once, then - because departures have no event (leases lapse silently) -
     * it re-reads every [refreshMs] *only while someone is watching*, going quiet again
     * once the set is empty. So an unwatched device never polls.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun viewersFlow(refreshMs: Long = VIEWERS_REFRESH_MS): Flow<Set<String>> =
        newViewerEvents.transformLatest {
            while (true) {
                val viewers = activeViewers()
                emit(viewers)
                if (viewers.isEmpty()) break
                delay(refreshMs)
            }
        }.distinctUntilChanged()

    /**
     * Ends [viewerPubkey]'s lease at once, for when we stop sharing with them (pause, share
     * switched off): their live pulses would be withheld anyway, so the fast, high-accuracy
     * GPS profile must not keep running until the lease would have lapsed on its own.
     */
    fun revoke(viewerPubkey: String) {
        leases.remove(viewerPubkey)
        sessionStarts.remove(viewerPubkey)
        lastRequests.remove(viewerPubkey)
        capped.remove(viewerPubkey)
    }

    /** True when [viewerPubkey] holds an unexpired lease (is watching right now). */
    fun isViewing(viewerPubkey: String, now: Long = SystemClock.elapsedRealtime()): Boolean =
        (leases[viewerPubkey] ?: return false) > now

    /** Pubkeys of every viewer holding an unexpired lease right now. Prunes expired entries. */
    fun activeViewers(now: Long = SystemClock.elapsedRealtime()): Set<String> {
        isActive(now)
        return leases.keys.toSet()
    }

    /** True when at least one unexpired lease exists. Prunes expired entries as it scans. */
    fun isActive(now: Long = SystemClock.elapsedRealtime()): Boolean {
        var active = false
        val it = leases.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value <= now) it.remove() else active = true
        }
        return active
    }
}

/** How long a single `LIVE_VIEW_REQUEST` keeps this device in live mode for that viewer.
 *  Comfortably longer than the viewer's re-send period so one dropped request doesn't
 *  visibly stutter the cadence, yet short enough that live mode ends within seconds of the
 *  viewer deselecting us or leaving the map. */
const val LIVE_VIEW_LEASE_MS = 45_000L

/**
 * Longest unbroken live-view session. Live mode runs high-accuracy GPS and pulses every few
 * seconds, so a viewer's map left open on our pin (a phone in a car mount, say) must not
 * hold a device there for hours. The viewer's app stops asking at this point; the watched
 * device refuses requests past it too (plus [LIVE_VIEW_SESSION_CAP_SLACK_MS]), for viewers
 * on app versions without the viewer-side cap. Deselecting and reselecting the pin starts
 * a new session.
 */
const val LIVE_VIEW_MAX_SESSION_MS = 15 * 60_000L

/**
 * A pause in a viewer's requests longer than this ends their session. Above the viewer's
 * [LIVE_VIEW_RESEND_MS] (plus delivery jitter), so a viewer that keeps asking - including
 * one on an older app version without the viewer-side cap - stays in one session.
 */
const val LIVE_VIEW_SESSION_GAP_MS = 30_000L

/** Slack on the watched side's cap, so network delay can't refuse a viewer's last requests
 *  before the viewer's own cap has stopped them. */
const val LIVE_VIEW_SESSION_CAP_SLACK_MS = 60_000L

/** How often [LiveViewRegistry.viewersFlow] re-reads the leases while anyone is watching. */
const val VIEWERS_REFRESH_MS = 5_000L

/** NIP-40 expiry for events only useful in the moment (live-only pulses, live-view
 *  requests): relays that honour it drop them instead of storing a dense live trail. */
const val LIVE_EVENT_RELAY_TTL_S = 300L

/** NIP-40 expiry for regular (cadence) heartbeats and SOS fixes: as long as a contact's
 *  catch-up reaches back (see HeartbeatReceiver), after which relays that honour NIP-40 may
 *  drop them. NIP-44 has no forward secrecy, so a ciphertext a relay keeps can be read by
 *  anyone who later obtains either key; bounding storage bounds what such a leak exposes. */
const val HEARTBEAT_RELAY_TTL_S = 7L * 24 * 3600

/** The NIP-40 `expiration` (epoch seconds) for a heartbeat sent at [nowSec]: a live-only pulse
 *  matters for minutes, a cadence pulse for as long as a catch-up can still fetch it. */
internal fun heartbeatExpirationSec(nowSec: Long, cadencePulse: Boolean): Long =
    nowSec + if (cadencePulse) HEARTBEAT_RELAY_TTL_S else LIVE_EVENT_RELAY_TTL_S

/** Fastest broadcast interval while a viewer is actively watching (the default, and the
 *  shortest of [LIVE_UPDATE_INTERVAL_OPTIONS_S]). Matches the heartbeat loop's hard minimum. */
const val LIVE_VIEW_INTERVAL_MS = 5_000L

/** Fastest live interval while the device is still or Battery Saver is on. Below the time a
 *  viewer's Live badge outlasts a 5 s stream (20 s, see LivePinDetector), so slowing down when
 *  the device stops doesn't make the badge flicker. */
const val LIVE_VIEW_RELAXED_INTERVAL_MS = 15_000L

/** Live update intervals (seconds) the user can choose from; the first is the default. */
val LIVE_UPDATE_INTERVAL_OPTIONS_S = listOf(5, 10, 15, 30)

/** Slowest selectable live interval (the last of [LIVE_UPDATE_INTERVAL_OPTIONS_S]), which
 *  receivers must still recognise as live. A const so receivers can derive constants from it. */
const val MAX_LIVE_VIEW_INTERVAL_MS = 30_000L

/** Snap a stored or restored value onto the selectable options, defaulting to the fastest. */
fun normalizeLiveUpdateIntervalSeconds(seconds: Int?): Int =
    if (seconds != null && seconds in LIVE_UPDATE_INTERVAL_OPTIONS_S) seconds
    else LIVE_UPDATE_INTERVAL_OPTIONS_S.first()
