package com.locapeer.beacon

import android.content.Context
import android.util.Log
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.HeartbeatDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.data.entity.PeerEntity
import com.locapeer.data.entity.PeerSharingConfig
import com.locapeer.data.entity.PrecisionMode
import com.locapeer.nostr.NostrEvent
import com.locapeer.data.entity.effectivePrecision
import com.locapeer.data.entity.scheduleRules
import com.locapeer.sharing.ScheduleRule
import com.locapeer.sharing.SharingSchedule
import com.locapeer.sharing.isActiveSupervisor
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.settings.AppPreferences
import com.locapeer.settings.AppSettings
import com.locapeer.sos.AlertedContacts
import com.locapeer.sos.SosDelivery
import com.locapeer.sos.SosEndedPayload
import com.locapeer.subscriber.DeletedLocations
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "HeartbeatSender"

/** One attempt to report where we are, taken from the service's state at a single moment. */
internal class HeartbeatReading(
    val lat: Double,
    val lng: Double,
    val accuracy: Float,
    val speed: Float,
    val bearing: Float,
    val altitude: Double,
    val capturedAt: Long,
    val provider: String,
    val fixAgeSeconds: Long,
    /** At rest: an old fix still describes where the device is. */
    val stationary: Boolean,
    /** False when there is no position at all; [lat] and [lng] are then 0. */
    val hasFix: Boolean,
    val motionStateLabel: String,
    val attemptTimeMs: Long,
    val captureOffsetMinutes: Int,
    val battery: Int,
    val isSos: Boolean,
    /** A regular update for everyone and for our own history, not only a live one for [liveViewers]. */
    val cadencePulse: Boolean,
    val livePulse: Boolean,
    val liveViewers: Set<String>,
    val verdict: QualityVerdict,
    /** During an SOS: a regular update is due too, for the contacts who are not SOS contacts, and
     *  this reading is good enough for one. */
    val regularDuringSos: Boolean = false,
    /** Where we passed since the last regular update, oldest first. */
    val trail: List<TrailReading> = emptyList(),
)

/** A position on the way to a [HeartbeatReading], and when we were there on the clock of
 *  [HeartbeatReading.attemptTimeMs]. */
internal class TrailReading(val timeMs: Long, val fix: ReportedFix, val motionState: String)

/** Stores a reading in our own history and sends it to the contacts who may have it now. */
@Singleton
class HeartbeatSender @Inject constructor(
    @ApplicationContext private val context: Context,
    private val keyManager: KeyManager,
    private val crypto: CryptoUtils,
    private val relayClient: NostrRelayClient,
    private val peerDao: PeerDao,
    private val sharingConfigDao: PeerSharingConfigDao,
    private val heartbeatDao: HeartbeatDao,
    private val prefs: AppPreferences,
    private val intervalManager: AdaptiveIntervalManager,
    private val sosDelivery: SosDelivery,
) {
    /** The last position in our own history, for an SOS when the system has none. */
    internal suspend fun lastOwnPosition(): ReportedFix? = try {
        heartbeatDao.getLatestHeartbeat(keyManager.ensureKeypair().second)?.let {
            ReportedFix(
                lat = it.lat, lng = it.lng, accuracy = it.accuracy, altitude = it.altitude,
                capturedAtMs = it.positionTimeMs, provider = it.source,
            )
        }?.takeIf { it.hasPosition }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Could not read our last position", e)
        null
    }

    /**
     * [awaitingFreshFix] and [tempShareRunning] are asked while sending, not read in advance: both
     * can change while the reading is being stored.
     */
    internal suspend fun send(
        reading: HeartbeatReading,
        awaitingFreshFix: () -> Boolean,
        tempShareRunning: () -> Boolean
    ) = sending.withLock { sendNow(reading, awaitingFreshFix, tempShareRunning) }

    /** One at a time, so no SOS alert is dated or sent after the notice that the SOS ended. */
    private val sending = Mutex()

    /**
     * Tells the SOS contacts that the SOS was switched off. With [onlyAlerted] just those who got an
     * alert and weren't told yet, if any: the app can restart, or be stopped, before they are.
     */
    internal suspend fun sendSosEnded(onlyAlerted: Boolean = false) = sending.withLock {
        try {
            val alerted = withContext(Dispatchers.IO) { AlertedContacts.get(context) }
            if (onlyAlerted && alerted.isEmpty()) return@withLock
            val configs = sharingConfigDao.getAll().associateBy { it.peerDeviceId }
            val told = if (onlyAlerted) alerted else {
                alerted + configs.values.filter { it.isSosContact }.map { it.peerDeviceId }
            }
            val peers = peerDao.getAllPeers().first().filter { it.deviceId in told }
            publishSosEnded(peers, configs, prefs.settings.first(), keyManager.ensureKeypair().second)
            AlertedContacts.remove(context, alerted)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to tell the SOS contacts that the SOS ended", e)
        }
    }

    private fun publishSosEnded(
        recipients: List<PeerEntity>, configs: Map<String, PeerSharingConfig>, settings: AppSettings, pubHex: String
    ) {
        val nowMs = System.currentTimeMillis()
        val intervalMs = intervalManager.cadenceIntervalMillis(settings)
        for (peer in recipients) try {
            val cfg = configs[peer.deviceId]
            val quietUntilMs = when {
                !settings.canShareRoutineLocation || !sharesRoutinely(peer, cfg, settings) ->
                    SharingSchedule.QUIET_INDEFINITELY
                isActiveSupervisor(settings.supervisionActive, settings.supervisorPubkey, peer.publicKeyHex) -> 0L
                else -> SharingSchedule.quietUntilMs(
                    settings.globalScheduleRules, cfg?.scheduleRules().orEmpty(),
                    cfg?.temporaryShareEndsAtEpochSeconds?.takeIf { it > nowMs / 1000L },
                    nowMs, quietHorizonMs(intervalMs), ZoneId.systemDefault()
                )
            }
            relayClient.publishEvent(
                NostrEvent.rumor(
                    pubKeyHex = pubHex,
                    kind = NostrEventKind.SOS_ENDED,
                    content = Json.encodeToString(SosEndedPayload(pubHex, nowMs, intervalMs / 1000L, quietUntilMs)),
                    tags = listOf(listOf("p", peer.publicKeyHex)),
                    crypto = crypto
                )
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to tell ${peer.publicKeyHex.take(8)} that the SOS ended", e)
        }
    }

    private suspend fun sendNow(
        reading: HeartbeatReading,
        awaitingFreshFix: () -> Boolean,
        tempShareRunning: () -> Boolean
    ) {
        try {
            val (_, pubHex) = keyManager.ensureKeypair()
            // Decoded once per pulse rather than once per recipient.
            val settings = prefs.settings.first()

            val nowMs = reading.attemptTimeMs
            // Every contact - watching or not - is told the normal cadence. Live pulses
            // are a bonus on top of it: once a watcher closes the map (or for contacts
            // who never get the live pulses), their overdue pin and missed-update alert
            // must wait for the next *cadence* pulse, not fire two minutes after the
            // last 5s pulse. Watchers detect live streaming from the arrival gaps.
            val cadenceIntervalSec = intervalManager.cadenceIntervalMillis(settings) / 1000
            val sosIntervalSec = intervalManager.getIntervalMillis(settings) / 1000
            val own = HeartbeatEntity(
                deviceId = pubHex,
                displayName = settings.displayName,
                timestamp = nowMs,
                lat = reading.lat,
                lng = reading.lng,
                accuracy = reading.accuracy,
                battery = reading.battery,
                motionState = reading.motionStateLabel,
                isSos = reading.isSos,
                receivedAt = nowMs,
                pinColor = settings.pinColor,
                pinEmoji = settings.pinEmoji,
                speed = reading.speed,
                bearing = reading.bearing,
                altitude = reading.altitude,
                expectedIntervalSeconds = if (reading.isSos) sosIntervalSec else cadenceIntervalSec,
                capturedAt = reading.capturedAt,
                capturedAtOffsetMinutes = reading.captureOffsetMinutes,
                source = reading.provider,
                fixAgeSeconds = reading.fixAgeSeconds,
                status = reading.verdict.status.dbValue,
                rejectReason = reading.verdict.rejectReason?.code
            )
            // Not what was deleted since: "Clear All Location Data" covers the way here too.
            val trail = reading.trail.filterNot { DeletedLocations.covers(context, pubHex, it.timeMs) }.map {
                own.copy(
                    timestamp = it.timeMs,
                    lat = it.fix.lat,
                    lng = it.fix.lng,
                    accuracy = it.fix.accuracy,
                    motionState = it.motionState,
                    speed = it.fix.speed,
                    bearing = it.fix.bearing,
                    altitude = it.fix.altitude,
                    capturedAt = it.timeMs,
                    source = it.fix.provider,
                    fixAgeSeconds = 0L,
                )
            }
            // Every cadence attempt is stored, including the rejected ones, so the
            // timeline has no hole and a gap can be explained from the stored reason.
            // Live-only pulses still do not add history rows, exactly as before.
            if (reading.cadencePulse) try {
                // Together, so a position from the way here is never taken for the latest one.
                heartbeatDao.insertAll(trail + own)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // A full disk costs our own history row, never the update (or SOS) to contacts.
                Log.e(TAG, "Could not store our own reading", e)
            }

            if (reading.isSos) sosDelivery.onDue(hasPosition = reading.hasFix && reading.verdict.accepted)
            // Egress gate: a rejected reading stays in history and logs, but must never
            // enter a contacts/live-sharing payload.
            if (!reading.verdict.accepted) return
            // No position to share (an SOS attempt can reach here with no fix at all);
            // broadcasting 0,0 would be worse than silence.
            if (!reading.hasFix) return
            // GPS just resumed after a schedule suspension: the cached position predates
            // the window and must not be shipped stamped as current. The reading above is
            // still kept, and the location callback pulses as soon as a live fix lands.
            // SOS bypasses the hold - stale beats silent in an emergency.
            val regular = (!reading.isSos || reading.regularDuringSos) && !awaitingFreshFix()
            if (!reading.isSos && !regular) return

            // A live-only pulse is useless once the network is back. Regular heartbeats and SOS
            // are not: the relay client queues them and sends them on reconnect, so contacts get
            // the part of the trail recorded in a dead zone, and an alert raised there still goes
            // out (receivers say when it was sent if that was a while ago).
            if (!reading.cadencePulse && !relayClient.isOnline) {
                Log.d(TAG, "Heartbeat broadcast skipped: no network connection")
                return
            }

            val (dayIndex, currentMinute) = SharingSchedule.nowDayMinute()

            // Outside the overall schedule only contacts with a running temporary share get
            // this heartbeat (a temporary share overrides the schedule; see tempShareEndsAtSec).
            val shareRegular = regular && settings.canShareRoutineLocation
            if (!reading.isSos && !shareRegular) {
                Log.d(TAG, "Heartbeat suppressed: location sharing is off or its settings are unavailable")
                return
            }
            val globalOpen = SharingSchedule.isActive(settings.globalScheduleRules, dayIndex, currentMinute)
            // The supervisor is exempt from the overall schedule (checked per recipient below).
            val supervised = supervisionOverridesSchedule(settings)
            if (!reading.isSos && !globalOpen && !tempShareRunning() && !supervised) {
                Log.d(TAG, "Heartbeat suppressed: outside global schedule")
                return
            }

            // Move peer fetching and target filtering to IO dispatcher to keep the
            // main thread free for UI and location processing.
            val (targetRecipients, configMap) = withContext(Dispatchers.IO) {
                val allPeers = peerDao.getAllPeers().first()
                val configs = sharingConfigDao.getAll().associateBy { it.peerDeviceId }
                // One who is no longer an SOS contact gets no more alerts, so for them the SOS is over.
                if (reading.isSos) {
                    val dropped = AlertedContacts.get(context)
                        .filterTo(HashSet()) { configs[it]?.isSosContact != true }
                    if (dropped.isNotEmpty()) {
                        publishSosEnded(allPeers.filter { it.deviceId in dropped }, configs, settings, pubHex)
                        AlertedContacts.remove(context, dropped)
                    }
                }
                val filtered = allPeers.filter { peer ->
                    val cfg = configs[peer.deviceId]
                    if (reading.isSos && cfg?.isSosContact == true) {
                        true
                    } else if (!shareRegular) {
                        false
                    } else {
                        sharesRoutinely(peer, cfg, settings)
                    }
                }
                // Between cadence pulses, only contacts actually watching get the
                // live update; everyone else waits for the next cadence pulse.
                val audience = if (reading.cadencePulse) filtered else filtered.filter { peer ->
                    peer.publicKeyHex in reading.liveViewers || peer.deviceId in reading.liveViewers
                }
                audience to configs
            }

            if (targetRecipients.isEmpty()) {
                Log.d(TAG, "No recipients for this heartbeat (isSos=${reading.isSos}, live=${reading.livePulse})")
                return
            }

            var sentCount = 0

            // Encode and hash each contact's event on the Default dispatcher
            // to avoid skipping frames on the main thread.
            val nowSec = nowMs / 1000L
            withContext(Dispatchers.Default) {
                // Contacts with the same schedule would otherwise repeat the same minute scan.
                val plannedPauses = mutableMapOf<Pair<List<ScheduleRule>, Long?>, Long>()
                val zone = ZoneId.systemDefault()
                val horizonMs = quietHorizonMs(cadenceIntervalSec * 1000L)
                targetRecipients.forEach { recipient ->
                    val cfg = configMap[recipient.deviceId]
                    // In an SOS the other contacts still get their regular update, not the alert.
                    val isSos = reading.isSos && cfg?.isSosContact == true
                    val tempShareEnd = cfg?.temporaryShareEndsAtEpochSeconds?.takeIf { it > nowSec }
                    val toSupervisor = isActiveSupervisor(
                        settings.supervisionActive, settings.supervisorPubkey, recipient.publicKeyHex
                    )
                    if (!isSos && !globalOpen && tempShareEnd == null && !toSupervisor) return@forEach

                    val peerRules = if (isSos || toSupervisor) emptyList() else cfg?.scheduleRules().orEmpty()
                    if (!isSos && cfg != null && !toSupervisor &&
                        !SharingSchedule.isPeerSharingActive(
                            peerRules, dayIndex, currentMinute,
                            tempShareEnd, nowSec
                        )
                    ) return@forEach

                    // Suburb precision deliberately shares only an approximate area. Coarsen the
                    // position AND drop the fine-grained fields that would otherwise undo it:
                    // exact altitude is a strong location discriminator, and exact speed/bearing
                    // let a recipient dead-reckon a finer track than the ~1 km grid implies.
                    // The supervisor always gets the exact position while supervised.
                    val suburb = cfg.effectivePrecision() == PrecisionMode.SUBURB && !isSos && !toSupervisor
                    // Tell the recipient if updates stop on purpose before the next one is due
                    // (see overdueAfterMs for when their missed-update alert fires), so a schedule
                    // window closing isn't mistaken for this device going dark.
                    val quietUntil = if (isSos || toSupervisor) 0L else {
                        plannedPauses.getOrPut(peerRules to tempShareEnd) {
                            SharingSchedule.quietUntilMs(
                                settings.globalScheduleRules, peerRules, tempShareEnd, nowMs, horizonMs, zone
                            )
                        }
                    }
                    val (sendLat, sendLng) = if (suburb) {
                        SharingSchedule.toSuburbPrecision(reading.lat, reading.lng)
                    } else {
                        reading.lat to reading.lng
                    }

                    val sentAt = Instant.now()
                    // The way here can lead through a time when this contact may not see us: only
                    // the part within their schedule is theirs. An SOS alert says where we are now.
                    val sharedTrail = if (suburb || isSos) emptyList() else trail.filter {
                        toSupervisor || SharingSchedule.sharesAt(
                            settings.globalScheduleRules, peerRules, tempShareEnd, it.timestamp, zone
                        )
                    }

                    val payload = HeartbeatPayload(
                        deviceId = pubHex,
                        displayName = settings.displayName,
                        timestamp = sentAt.toString(),
                        lat = sendLat,
                        lng = sendLng,
                        accuracy = if (suburb) 1100f else reading.accuracy,
                        battery = reading.battery,
                        motionState = reading.motionStateLabel,
                        isSos = isSos,
                        pinColor = settings.pinColor,
                        pinEmoji = settings.pinEmoji,
                        speed = if (suburb) 0f else reading.speed,
                        bearing = if (suburb) 0f else reading.bearing,
                        altitude = if (suburb) 0.0 else reading.altitude,
                        expectedIntervalSeconds = if (isSos) sosIntervalSec else cadenceIntervalSec,
                        live = !reading.cadencePulse,
                        quietUntilMs = quietUntil,
                        positionAgeSeconds = if (reading.stationary) 0L else reading.fixAgeSeconds,
                        trail = sharedTrail.map { trailPoint(it, sentAt.toEpochMilli(), reading.motionStateLabel) }
                    )
                    // One recipient's failure (a malformed key, an encryption error) must not
                    // stop the heartbeat reaching everyone after it in the list.
                    try {
                        val payloadJson = Json.encodeToString(payload)

                        val kind = if (isSos) NostrEventKind.SOS_ALERT else NostrEventKind.HEARTBEAT
                        val event = NostrEvent.rumor(
                            pubKeyHex = pubHex,
                            kind = kind,
                            content = payloadJson,
                            tags = buildList {
                                add(listOf("p", recipient.publicKeyHex))
                                add(listOf("t", "locapeer-heartbeat"))
                                // Let relays that honour NIP-40 drop it once it is no use:
                                // a live-only pulse after minutes (no dense live trail kept
                                // or replayed in catch-ups), a cadence pulse once it is past
                                // the 7-day catch-up window.
                                add(listOf("expiration", heartbeatExpirationSec(nowSec, reading.cadencePulse).toString()))
                            },
                            crypto = crypto
                        )
                        // A live-only pulse is replaced seconds later, so it is sent now or
                        // dropped. Queued for an offline relay, a watched drive would push
                        // the regular heartbeats out of that relay's capped queue.
                        if (isSos) {
                            sosDelivery.onSending(event.id)
                            AlertedContacts.add(context, recipient.deviceId)
                        }
                        relayClient.publishEvent(event, queueIfUndelivered = reading.cadencePulse)
                        sentCount++
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to send heartbeat to ${recipient.publicKeyHex.take(8)}", e)
                    }
                }
            }
            Log.d(TAG, "Heartbeat sent to $sentCount/${targetRecipients.size} recipients (isSos=${reading.isSos})")
        } catch (e: Exception) {
            // A cancelled scope must not look like a send failure.
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "Failed to send heartbeat", e)
        }
    }
}

/** Whether regular updates go to [peer] while sharing is on, schedules aside. */
private fun sharesRoutinely(peer: PeerEntity, cfg: PeerSharingConfig?, settings: AppSettings): Boolean {
    val roleAllows = peer.locationRole == PeerEntity.ROLE_SEND || peer.locationRole == PeerEntity.ROLE_SEND_RECEIVE
    // A pause can't cut off the supervisor while supervised.
    val toSupervisor = isActiveSupervisor(settings.supervisionActive, settings.supervisorPubkey, peer.publicKeyHex)
    return roleAllows && (toSupervisor || (cfg?.sharingEnabled ?: true))
}

/** How far ahead a planned pause is announced: past when the contact would call an update missed. */
private fun quietHorizonMs(intervalMs: Long): Long = 2 * intervalMs.coerceAtLeast(60_000L) + 60_000L

/**
 * While supervised, the overall schedule can't cut location off from the supervisor: a schedule set
 * before supervision began (or during an approved unlock) must not silently defeat it, the same as
 * the per-contact pause and schedule.
 */
internal fun supervisionOverridesSchedule(settings: AppSettings): Boolean =
    settings.supervisionActive && settings.supervisorPubkey.isNotEmpty()
