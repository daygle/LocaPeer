package com.locapeer.beacon

import android.content.Context
import android.os.PowerManager
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.locapeer.util.backgroundScope
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.entity.PeerEntity
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrRelayClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "LiveViewSender"

/** How often, while a contact's pin is selected, this device re-announces it. Shorter
 *  than [LIVE_VIEW_LEASE_MS] so a single dropped announce doesn't lapse the recipient's
 *  live mode mid-view. */
const val LIVE_VIEW_RESEND_MS = 20_000L

/**
 * Viewer half of live tracking: while a contact's pin is selected on the map, periodically
 * tells *that contact* to broadcast at a live cadence (see [LiveViewRegistry] for the
 * recipient half). Contacts merely visible on the map are never boosted. Reduces to a no-op
 * the moment the pin is deselected or the screen closes, so nobody is boosted longer than
 * they are actually being watched.
 *
 * The request is a rate hint only. It is sent to peers with a RECEIVE / SEND_RECEIVE role;
 * whether the recipient honours it is still gated entirely by *their* role and pause
 * settings, so this can never coax location out of someone who isn't already sharing it.
 */
@Singleton
class LiveViewSender @Inject constructor(
    @ApplicationContext private val context: Context,
    private val relayClient: NostrRelayClient,
    private val keyManager: KeyManager,
    private val crypto: CryptoUtils,
    private val peerDao: PeerDao,
    private val prefs: com.locapeer.settings.AppPreferences
) {
    private val scope = backgroundScope(TAG)
    private val json = Json { ignoreUnknownKeys = true }

    // Non-null while any screen is watching a contact. Targets are keyed by the owning
    // screen so overlapping screen lifecycles (e.g. a second map entry on the back stack)
    // can't tear down the loop while another still wants it, or unbalance each other.
    private var loopJob: Job? = null
    private val targets = HashMap<Any, String>()
    private val lock = Any()
    // When the running loop last tried to announce, and - once a session hit the cap - the
    // last announce of that session, so a quick reselect waits out the session gap.
    @Volatile private var lastAnnounceAt = 0L
    private var cappedLastAnnounceAt: Long? = null

    private val _sessionEnded = MutableStateFlow(false)
    /**
     * True once the current viewing session reached [LIVE_VIEW_MAX_SESSION_MS] after having
     * actually asked for live updates, so the map can say why the pin stopped updating live
     * and offer to resume. Cleared when a new session starts or viewing stops.
     */
    val sessionEnded: StateFlow<Boolean> = _sessionEnded.asStateFlow()

    /**
     * [owner] (a screen) is now watching [targetPubkey]. A new or changed target restarts
     * the loop so the request goes out immediately instead of up to [LIVE_VIEW_RESEND_MS]
     * later, making the selected contact go live right away.
     */
    fun startViewing(owner: Any, targetPubkey: String) {
        synchronized(lock) {
            val changed = targets.put(owner, targetPubkey) != targetPubkey
            if (!changed && loopJob?.isActive == true) return
            loopJob?.cancel()
            loopJob = scope.launch { announceLoop() }
        }
    }

    /** [owner] stopped watching anyone. Balanced against [startViewing]. */
    fun stopViewing(owner: Any) {
        synchronized(lock) {
            targets.remove(owner)
            if (targets.isEmpty()) {
                loopJob?.cancel()
                loopJob = null
                _sessionEnded.value = false
            }
        }
    }

    /** Start a new session for the current targets after one reached its cap. */
    fun resumeViewing() {
        synchronized(lock) {
            if (targets.isEmpty() || loopJob?.isActive == true) return
            loopJob = scope.launch { announceLoop() }
        }
    }

    private suspend fun announceLoop() {
        _sessionEnded.value = false
        // Cancellation (stopViewing) surfaces as a CancellationException from delay() or a
        // suspend call inside announceOnce; it must propagate to end the loop rather than
        // be swallowed as an ordinary failure.
        // Each loop is one viewing session: it starts when a pin is selected (a changed
        // target restarts it) and ends at LIVE_VIEW_MAX_SESSION_MS, after which the contact
        // falls back to their normal cadence until the pin is selected again.
        // Reselecting right after a capped session: hold the first request until the
        // contact's device has seen a long enough pause to start a new session (see
        // LIVE_VIEW_SESSION_GAP_MS); sooner, it would count as the capped session going on.
        val resumeAt = synchronized(lock) { cappedLastAnnounceAt }?.plus(LIVE_VIEW_SESSION_GAP_MS + 5_000L)
        if (resumeAt != null) {
            val wait = resumeAt - android.os.SystemClock.elapsedRealtime()
            if (wait > 0) delay(wait)
        }
        val sessionStart = android.os.SystemClock.elapsedRealtime()
        var requestedAny = false
        while (true) {
            if (android.os.SystemClock.elapsedRealtime() - sessionStart >= LIVE_VIEW_MAX_SESSION_MS) {
                Log.d(TAG, "Live-view session reached its cap; no longer requesting live updates")
                synchronized(lock) { cappedLastAnnounceAt = lastAnnounceAt }
                // Only a session that really asked for live updates has anything to report
                // ending (live requests off, or a contact who doesn't share with us).
                if (requestedAny) _sessionEnded.value = true
                return
            }
            try {
                if (announceOnce()) requestedAny = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Live-view announce failed", e)
            }
            lastAnnounceAt = android.os.SystemClock.elapsedRealtime()
            delay(LIVE_VIEW_RESEND_MS)
        }
    }

    /**
     * True only while the app is in the foreground with the screen on. The map screen
     * starts and stops viewing from its own lifecycle, but this is checked again before
     * every announce so that a viewing session left running by mistake (a missed lifecycle
     * callback, an undisposed screen) can never keep a contact in live mode while nobody is
     * actually looking: a backgrounded app or a dark screen is never "viewing".
     */
    private fun isUserActuallyViewing(): Boolean {
        val foreground = ProcessLifecycleOwner.get().lifecycle.currentState
            .isAtLeast(Lifecycle.State.RESUMED)
        val screenOn = context.getSystemService(PowerManager::class.java)?.isInteractive ?: false
        return foreground && screenOn
    }

    /** Sends one round of live-view requests; returns whether any recipient was asked. */
    private suspend fun announceOnce(): Boolean {
        if (!isUserActuallyViewing()) {
            Log.d(TAG, "Live-view announce skipped: app not in foreground or screen off")
            return false
        }
        if (!prefs.settings.first().requestLiveBoost) return false
        val watched = synchronized(lock) { targets.values.toSet() }
        if (watched.isEmpty()) return false
        val (privHex, pubHex) = keyManager.ensureKeypair()
        val recipients = peerDao.getAllPeers().first().filter {
            (it.publicKeyHex in watched || it.deviceId in watched) &&
                (it.locationRole == PeerEntity.ROLE_RECEIVE || it.locationRole == PeerEntity.ROLE_SEND_RECEIVE)
        }
        if (recipients.isEmpty()) return false

        val payloadJson = json.encodeToString(
            LiveViewPayload(deviceId = pubHex, sentAtMs = System.currentTimeMillis())
        )
        // Decode once: the same key is used for every recipient in the loop.
        val privBytes = crypto.hexToBytes(privHex)
        recipients.forEach { recipient ->
            try {
                val encrypted = crypto.nip44Encrypt(
                    senderPrivKey = privBytes,
                    recipientXOnlyHex = recipient.publicKeyHex,
                    plaintext = payloadJson
                )
                val event = NostrEvent.build(
                    privKeyHex = privHex,
                    pubKeyHex = pubHex,
                    kind = NostrEventKind.LIVE_VIEW_REQUEST,
                    content = encrypted,
                    tags = listOf(
                        listOf("p", recipient.publicKeyHex),
                        // Stale within a minute; let NIP-40 relays discard it.
                        listOf("expiration", (System.currentTimeMillis() / 1000 + LIVE_EVENT_RELAY_TTL_S).toString())
                    ),
                    crypto = crypto
                )
                // A live-view request expires within a minute; never queue it for later.
                relayClient.publishEvent(event, queueIfUndelivered = false)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to send live-view request to ${recipient.deviceId}", e)
            }
        }
        Log.d(TAG, "Live-view request sent to ${recipients.size} contact(s)")
        return true
    }
}
