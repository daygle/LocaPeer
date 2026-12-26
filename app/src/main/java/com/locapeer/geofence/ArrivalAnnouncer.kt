package com.locapeer.geofence

import android.os.SystemClock
import android.util.Log
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.AnnouncedArea
import com.locapeer.data.dao.GeofenceAnnouncementDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.settings.AppPreferences
import com.locapeer.sharing.SharingSchedule
import com.locapeer.sharing.toSharingRules
import com.locapeer.util.backgroundScope
import com.locapeer.util.retryOnFailure
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Kind 1077 payload: the sender arrived at or left one of their own areas. It names the area as
 * the sender does and never carries its position, so a contact who is not sent the sender's
 * location learns only what the sender chose to announce.
 */
@Serializable
data class ArrivalPayload(
    val areaName: String,
    /** True on arrival, false on departure. */
    val arrived: Boolean,
    /** When it happened (UTC epoch ms). */
    val atMs: Long
)

/**
 * Tells chosen contacts when this device's user arrives at or leaves an area ("Notify
 * contacts"). The location service feeds it every accepted fix while location sharing is on and inside
 * the overall schedule, and calls [reset] when that stops.
 */
@Singleton
class ArrivalAnnouncer @Inject constructor(
    announcementDao: GeofenceAnnouncementDao,
    private val peerDao: PeerDao,
    private val sharingConfigDao: PeerSharingConfigDao,
    private val prefs: AppPreferences,
    private val keyManager: KeyManager,
    private val crypto: CryptoUtils,
    private val relayClient: NostrRelayClient
) {
    private val scope = backgroundScope(TAG)
    private val lock = Any()
    private val tracker = OwnAreaTracker()
    private var areas: List<AnnouncedArea> = emptyList()

    init {
        scope.launch {
            announcementDao.observeAnnouncedAreas().retryOnFailure(TAG).collect { rows ->
                synchronized(lock) {
                    areas = rows
                    tracker.setAreas(rows)
                }
            }
        }
    }

    fun onOwnFix(lat: Double, lng: Double, accuracy: Float, elapsedRealtimeNanos: Long) {
        val elapsedMs = elapsedRealtimeNanos / 1_000_000L
        val ageMs = SystemClock.elapsedRealtime() - elapsedMs
        // A cached fix says where the device was, not where it is.
        if (ageMs > MAX_FIX_AGE_MS) return
        val fix = OwnFix(lat, lng, accuracy, elapsedMs, System.currentTimeMillis() - ageMs)
        val due = synchronized(lock) {
            if (areas.isEmpty()) return
            tracker.onFix(fix).flatMap { crossing -> announcementsFor(crossing, areas).map { it to crossing } }
        }
        if (due.isEmpty()) return
        scope.launch {
            due.forEach { (area, crossing) ->
                try {
                    send(area, crossing)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to announce an area crossing", e)
                }
            }
        }
    }

    /** Location stopped being collected: don't compare the next fix with one from before the gap. */
    fun reset() = synchronized(lock) { tracker.reset() }

    private suspend fun send(area: AnnouncedArea, crossing: AreaCrossing) {
        val peer = peerDao.getPeer(area.recipientDeviceId) ?: return
        // A pause is the user's "nothing about where I am goes to this contact". As for location
        // itself, it does not apply to the supervisor of a supervised device.
        val settings = prefs.settings.first()
        val toSupervisor = settings.supervisionActive && settings.supervisorPubkey == peer.publicKeyHex
        if (!toSupervisor && sharingConfigDao.getForPeer(peer.deviceId)?.sharingEnabled == false) return
        val (_, pubHex) = keyManager.ensureKeypair()
        relayClient.publishEvent(
            NostrEvent.rumor(
                pubKeyHex = pubHex,
                kind = NostrEventKind.ARRIVAL,
                content = Json.encodeToString(ArrivalPayload(area.name, crossing.entered, crossing.atMs)),
                tags = listOf(listOf("p", peer.publicKeyHex)),
                crypto = crypto
            )
        )
    }

    private companion object {
        const val TAG = "ArrivalAnnouncer"
        const val MAX_FIX_AGE_MS = 2 * 60_000L
    }
}

/** The rows of [areas] that announce [crossing] at the given time of the week. */
internal fun announcementsFor(
    crossing: AreaCrossing,
    areas: List<AnnouncedArea>,
    now: Pair<Int, Int> = SharingSchedule.nowDayMinute()
): List<AnnouncedArea> = areas.filter { area ->
    area.geofenceId == crossing.geofenceId &&
        (area.triggerOn == "BOTH" || area.triggerOn == if (crossing.entered) "ENTER" else "EXIT") &&
        SharingSchedule.isActive(area.scheduleRules.toSharingRules(), now.first, now.second)
}
