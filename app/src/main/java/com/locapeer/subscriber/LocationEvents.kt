package com.locapeer.subscriber

import com.locapeer.util.backgroundScope
import com.locapeer.util.normalizeEmoji
import com.locapeer.util.normalizeHexColor
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import com.locapeer.MainActivity
import com.locapeer.R
import com.locapeer.beacon.HEARTBEAT_RELAY_TTL_S
import com.locapeer.beacon.HeartbeatPayload
import com.locapeer.beacon.PurgeRequestPayload
import com.locapeer.data.dao.HeartbeatDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.data.entity.PeerEntity
import com.locapeer.geofence.GeofenceEngine
import com.locapeer.notifications.alertsSilencedNow
import com.locapeer.proximity.ProximityEngine
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.settings.AppPreferences
import com.locapeer.sos.SosEndedPayload
import com.locapeer.util.DisplayFormat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "LocationEvents"
// Geofence and proximity alerts only fire for heartbeats this recent; older ones are history
// backfill and must not raise stale alerts. An SOS older than this still alerts, with its time.
private const val FRESH_HEARTBEAT_MS = 10 * 60_000L
// How far ahead of arrival a peer-supplied heartbeat timestamp may be. A normal heartbeat
// stamped later than this is dropped: it is clock skew at best and a poisoned "latest pin" at
// worst, and capping it would store "arrival + this", which differs on every redelivery and
// defeats duplicate detection. An SOS alert is capped instead (an emergency is never
// dropped for a bad clock), accepting a possible duplicate row. Within the limit the value is
// stored as sent, so a fast clock can show as the newest pin for up to this long.
private const val HEARTBEAT_FUTURE_SKEW_MS = 60 * 60_000L
// Ceiling for the sender-reported heartbeat interval (24h). Above this the value is
// meaningless for missed-alert timing and only useful for suppression, so it is capped.
private const val MAX_EXPECTED_INTERVAL_S = 24 * 60 * 60L
private const val MAX_HEARTBEAT_ACCURACY_M = 100_000f
private const val MAX_HEARTBEAT_SPEED_MPS = 1_000f
private const val MIN_HEARTBEAT_ALTITUDE_M = -1_000.0
private const val MAX_HEARTBEAT_ALTITUDE_M = 100_000.0
private const val MAX_MOTION_STATE_CHARS = 32
/** An SOS position at least this old is shown with its time. */
private const val SOS_POSITION_OLD_MS = 2 * 60_000L

/** [value] when it is finite and within [minimum]..[maximum], else [fallback]. Sensor fields in
 *  a heartbeat are peer-controlled, so implausible or non-finite readings are replaced instead of
 *  being persisted and later fed into distance/speed formatting. */
private fun finiteInRange(value: Float, minimum: Float, maximum: Float, fallback: Float = 0f): Float =
    value.takeIf { it.isFinite() && it in minimum..maximum } ?: fallback

private fun finiteInRange(value: Double, minimum: Double, maximum: Double, fallback: Double = 0.0): Double =
    value.takeIf { it.isFinite() && it in minimum..maximum } ?: fallback

/** The longest position age a sender may claim (their own limit is an hour while moving). */
private const val MAX_POSITION_AGE_S = 24 * 3600L

private const val NOTIF_ID_SOS = 1
private const val NOTIF_ID_TRACKING_ALERT = 80000
private const val NOTIF_ID_ARRIVAL = 82000
/** The notification shows a time without a date, so an older arrival would read as today's. */
private const val ARRIVAL_MAX_AGE_S = 6 * 3600L

/** SOS priority comes from the signed event kind, not the optional payload flag. */
internal fun isSosEvent(eventKind: Int): Boolean = eventKind == NostrEventKind.SOS_ALERT

/** The most trail positions taken from one heartbeat. Above what a sender adds, so it can add more later. */
private const val MAX_TRAIL_POINTS = 100

/**
 * The positions on the way to [heartbeat] as history rows. They are the contact's word, so what
 * can't be right is left out, above all a position newer than the heartbeat's own.
 */
internal fun trailRows(payload: HeartbeatPayload, heartbeat: HeartbeatEntity): List<HeartbeatEntity> =
    payload.trail.asSequence()
        .filter { it.ageSeconds in maxOf(1L, payload.positionAgeSeconds)..MAX_POSITION_AGE_S }
        .filter { it.lat in -90.0..90.0 && it.lng in -180.0..180.0 }
        .distinctBy { it.ageSeconds }
        .take(MAX_TRAIL_POINTS)
        .map {
            val at = heartbeat.timestamp - it.ageSeconds * 1000L
            heartbeat.copy(
                timestamp = at,
                lat = it.lat,
                lng = it.lng,
                accuracy = finiteInRange(it.accuracy, 0f, MAX_HEARTBEAT_ACCURACY_M),
                motionState = it.motionState?.take(MAX_MOTION_STATE_CHARS)?.ifBlank { null } ?: heartbeat.motionState,
                isSos = false,
                speed = finiteInRange(it.speed, 0f, MAX_HEARTBEAT_SPEED_MPS),
                bearing = finiteInRange(it.bearing, 0f, 360f),
                altitude = 0.0,
                capturedAt = at,
                fixAgeSeconds = 0L,
            )
        }
        .toList()

/** Handles what contacts send about where they are: positions, SOS alerts, arrivals, alerts and pauses. */
@Singleton
class LocationEvents @Inject constructor(
    @ApplicationContext private val context: Context,
    private val heartbeatDao: HeartbeatDao,
    private val peerDao: PeerDao,
    private val prefs: AppPreferences,
    private val geofenceEngine: GeofenceEngine,
    private val proximityEngine: ProximityEngine,
    private val notificationManager: NotificationManager,
    private val heartbeatStore: HeartbeatStore,
    private val notificationHistory: com.locapeer.notifications.NotificationHistory,
    private val notificationRecordDao: com.locapeer.data.dao.NotificationRecordDao
) {
    private val scope = backgroundScope(TAG)
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun processPurgeRequest(event: NostrEvent) {
        peerDao.getPeer(event.pubkey) ?: return
        val payload = try { json.decodeFromString<PurgeRequestPayload>(event.content) } catch (e: IllegalArgumentException) { return }
        if (payload.deviceId != event.pubkey) return
        DeletedLocations.record(context, payload.deviceId, payload.deleteOlderThanMs.coerceAtMost(System.currentTimeMillis()))
        heartbeatStore.discardPendingHeartbeats(payload.deviceId, payload.deleteOlderThanMs)
        heartbeatDao.deleteOlderThanForDevice(payload.deviceId, payload.deleteOlderThanMs)
        // Past alerts say where they were too.
        notificationRecordDao.deleteForContact(payload.deviceId, payload.deleteOlderThanMs)
        Log.d(TAG, "Purged ${payload.deviceId} heartbeats before ${payload.deleteOlderThanMs}ms")
    }

    suspend fun processEvent(event: NostrEvent) {
        if (event.kind != NostrEventKind.HEARTBEAT && event.kind != NostrEventKind.SOS_ALERT) return
        val broadcaster = peerDao.getPeer(event.pubkey) ?: return

        // Drop normal heartbeats from peers we are not configured to receive from.
        // SOS alerts bypass role checks - emergencies override access control.
        if (event.kind == NostrEventKind.HEARTBEAT &&
            broadcaster.locationRole != PeerEntity.ROLE_RECEIVE &&
            broadcaster.locationRole != PeerEntity.ROLE_SEND_RECEIVE) {
            Log.d(TAG, "Ignoring heartbeat from ${event.pubkey}: role is ${broadcaster.locationRole}")
            return
        }
        val payload = try {
            json.decodeFromString<HeartbeatPayload>(event.content)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Dropping malformed heartbeat", e)
            return
        }
        // The signed event kind is authoritative: a payload flag cannot elevate a normal
        // heartbeat to SOS, while older SOS senders may omit the optional flag.
        val isSos = isSosEvent(event.kind)
        // Reject out-of-range coordinates outright: the payload is peer-controlled,
        // and a lat/lng outside the valid range feeds NaN-free but nonsensical values
        // into the geofence/proximity distance math and the map. (kotlinx blocks
        // NaN/Infinity already; this covers merely-implausible finite values.)
        if (payload.lat !in -90.0..90.0 || payload.lng !in -180.0..180.0) {
            Log.w(TAG, "Dropping heartbeat from ${event.pubkey}: out-of-range coords")
            return
        }
        // Use event.pubkey (canonical 64-char Nostr pubkey) so the heartbeat always
        // matches the peer row regardless of what the payload.deviceId contains.
        val canonicalDeviceId = event.pubkey
        // Bound a future-dated timestamp (see HEARTBEAT_FUTURE_SKEW_MS). Queries order by the
        // sender-controlled timestamp, so a far-future value would pin as the
        // permanent "latest" position and re-pass the isFresh gate on every relay
        // redelivery, re-firing SOS/geofence alerts. Past timestamps are fine -
        // they are exactly how catch-up backfill lands as history.
        val now = System.currentTimeMillis()
        val rawTimestampMs = try {
            Instant.parse(payload.timestamp).toEpochMilli()
        } catch (e: java.time.DateTimeException) {
            Log.w(TAG, "Dropping heartbeat with an invalid timestamp", e)
            return
        } catch (e: ArithmeticException) {
            Log.w(TAG, "Dropping heartbeat with an out-of-range timestamp", e)
            return
        }
        if (!isSos && rawTimestampMs > now + HEARTBEAT_FUTURE_SKEW_MS) {
            Log.w(TAG, "Dropping heartbeat stamped more than an hour ahead from ${canonicalDeviceId.take(8)}")
            return
        }
        val timestampMs = rawTimestampMs.coerceAtMost(now + HEARTBEAT_FUTURE_SKEW_MS)
        // Keep contacts who raise a verified SOS visible in the contacts UI. Like a message, an
        // SOS from before the contact was archived doesn't undo that when it is replayed.
        if (isSos && broadcaster.isArchived && timestampMs > broadcaster.archivedAt) {
            peerDao.unarchive(event.pubkey)
        }
        // Catch-up subscriptions can replay events already stored (relay overlap,
        // dedupe-cache eviction across restarts) - never insert the same ping twice.
        // Also drops duplicates still sitting in the un-flushed batch buffer.
        if (heartbeatStore.isDuplicateHeartbeat(canonicalDeviceId, timestampMs)) {
            heartbeatStore.advanceHeartbeatBaseline(event.createdAt)
            return
        }
        val positionAgeSeconds = payload.positionAgeSeconds.coerceIn(0L, MAX_POSITION_AGE_S)
        val entity = HeartbeatEntity(
            deviceId = canonicalDeviceId,
            displayName = payload.displayName.take(MAX_PEER_DISPLAY_NAME_CHARS),
            timestamp = timestampMs,
            lat = payload.lat,
            lng = payload.lng,
            accuracy = finiteInRange(payload.accuracy, 0f, MAX_HEARTBEAT_ACCURACY_M),
            battery = payload.battery.coerceIn(0, 100),
            motionState = payload.motionState.take(MAX_MOTION_STATE_CHARS).ifBlank { "UNKNOWN" },
            isSos = isSos,
            // Peer-supplied: a malformed colour would crash toColorInt() on the map.
            pinColor = normalizeHexColor(payload.pinColor),
            // Shown large on the map and in lists, so not just any text a contact sends.
            pinEmoji = normalizeEmoji(payload.pinEmoji),
            speed = finiteInRange(payload.speed, 0f, MAX_HEARTBEAT_SPEED_MPS),
            bearing = finiteInRange(payload.bearing, 0f, 360f),
            altitude = finiteInRange(payload.altitude, MIN_HEARTBEAT_ALTITUDE_M, MAX_HEARTBEAT_ALTITUDE_M),
            // Bound the sender-reported interval to a sane range. The missed-heartbeat
            // watchdog multiplies this by 1000 then ×2; an unbounded value would either
            // overflow or push the alert threshold so far out that a peer could silently
            // suppress their own missed-location alerts by claiming a huge interval.
            expectedIntervalSeconds = payload.expectedIntervalSeconds.coerceIn(0L, MAX_EXPECTED_INTERVAL_S),
            // Quality metadata for a received reading: the sender stamps the send time and
            // says how old the position was then (0 from older senders and at rest).
            // Provider and device offset are not part of the wire payload and stay empty.
            capturedAt = timestampMs - positionAgeSeconds * 1000L,
            fixAgeSeconds = ((now - timestampMs) / 1000L).coerceAtLeast(0L) + positionAgeSeconds
        )
        // Replayed (old) heartbeats are history backfill: recording them is correct,
        // but alerting on them is not - the situation they describe is long over.
        // The bulk of a catch-up burst is stale, so this side-effect path (and its
        // extra DB read for the previous position) is skipped for the common case.
        val isFresh = System.currentTimeMillis() - timestampMs < FRESH_HEARTBEAT_MS
        // A live-only pulse replayed later (catch-up from a relay that ignored its
        // NIP-40 expiry) has no use: the live moment is over and the sender's cadence
        // heartbeats already cover the history. Drop it.
        if (payload.live && !isFresh && !isSos) {
            heartbeatStore.advanceHeartbeatBaseline(event.createdAt)
            return
        }
        // Only an old one: a contact whose clock is slow must not lose their next positions.
        if (!isFresh && DeletedLocations.covers(context, canonicalDeviceId, timestampMs)) {
            heartbeatStore.advanceHeartbeatBaseline(event.createdAt)
            return
        }
        // Read the previous position BEFORE buffering this one: a size-triggered flush
        // inside enqueueHeartbeat would otherwise make this very ping the "previous"
        // one, and the geofence engine would then never see the transition.
        val prevHeartbeat = if (isFresh) {
            val buffered = heartbeatStore.latestPending(canonicalDeviceId)
            val stored = heartbeatDao.getLatestHeartbeat(canonicalDeviceId)
            listOfNotNull(buffered, stored).maxByOrNull { it.timestamp }
        } else null
        val liveOnly = payload.live && !isSos
        // An older live point has no history value. Keep older cadence and SOS rows.
        if (liveOnly && prevHeartbeat != null && timestampMs <= prevHeartbeat.timestamp) {
            heartbeatStore.advanceHeartbeatBaseline(event.createdAt)
            return
        }
        // A planned gap the sender announced (0 = none, also from older senders), for the
        // missed-update alert. Older catch-up heartbeats can't overwrite a newer entry.
        PeerQuietPeriods.record(context, canonicalDeviceId, payload.quietUntilMs, timestampMs)
        // Relays don't guarantee order: a cadence pulse can land after the newer live
        // pulses sent around it. That older fix is history, not where the contact is now,
        // so it must not drive area or proximity alerts: placed between two newer fixes it
        // flips the inside/outside state back and forth and reports a crossing that never
        // happened (an "entered" right after the real "left").
        val outOfOrder = prevHeartbeat != null && entity.isSentBefore(prevHeartbeat)
        // They're updating again: a "hasn't updated" alert for them is now wrong.
        if (isFresh) notificationManager.cancel(canonicalDeviceId, NOTIF_ID_MISSED_HEARTBEAT)
        // Not one from before the contact was archived, nor one that a newer SOS has overtaken, nor
        // one of an SOS that is known to be over: its end was announced.
        if (isSos && (isFresh || !broadcaster.isArchived || timestampMs > broadcaster.archivedAt) &&
            !(outOfOrder && prevHeartbeat.isSos) &&
            SosEnds.get(context, canonicalDeviceId)?.covers(timestampMs, now) != true
        ) {
            val alert = SosAlerts.next(context, canonicalDeviceId, timestampMs, now, isFresh)
            if (alert != null) {
                sendSosNotification(broadcaster.displayName, entity, isFresh, alert.remember)
                SosAlerts.shown(context, canonicalDeviceId, timestampMs, now)
            }
        }
        // Buffer the insert; the batch flusher persists it transactionally so a
        // catch-up burst produces a handful of Room invalidations, not hundreds.
        // Only after the SOS alert: if that failed, the event is replayed, and a buffered
        // position would make the replay look like a duplicate.
        heartbeatStore.enqueueHeartbeat(
            entity, liveOnly, trailRows(payload, entity).filterNot { DeletedLocations.covers(context, canonicalDeviceId, it.timestamp) }
        )
        // An old position sent just now is as stale as one that arrived late: it says where
        // they were. The next real fix decides, so a crossing is reported then, not lost.
        val positionFresh = System.currentTimeMillis() - entity.positionTimeMs < FRESH_HEARTBEAT_MS
        if (isFresh && positionFresh && !outOfOrder) {
            // Alerts name the contact as saved locally, not by the payload's
            // self-reported (peer-controlled) display name.
            // A contact with no name at all reads "Unknown", not "  is nearby".
            val alertEntity = entity.copy(
                displayName = broadcaster.displayName.ifBlank { entity.displayName }
                    .ifBlank { context.getString(R.string.fallback_unknown) }
            )
            // A failed alert must not cost the position, which is buffered above. The engines record
            // a crossing only once it was reported, so the contact's next position tries it again.
            try {
                geofenceEngine.evaluate(alertEntity, prevHeartbeat)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Geofence evaluation failed", e)
            }
            // Proximity may wait up to half a minute for an own-location fix; run it beside the
            // event pipeline so it can't stall every other incoming event, an SOS among them.
            scope.launch {
                try {
                    proximityEngine.evaluate(alertEntity, positionAgeSeconds * 1000L, prevHeartbeat)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Proximity evaluation failed", e)
                }
            }
        }
        heartbeatStore.advanceHeartbeatBaseline(event.createdAt)
    }

    /** Kind 1078: the contact switched their SOS off. */
    suspend fun processSosEnded(event: NostrEvent) {
        val peer = peerDao.getPeer(event.pubkey) ?: return
        val payload = try { json.decodeFromString<SosEndedPayload>(event.content) } catch (e: IllegalArgumentException) { return }
        if (payload.deviceId != event.pubkey) return
        val now = System.currentTimeMillis()
        // Bounded like the SOS alerts it is compared with.
        val endedAt = payload.endedAtMs.coerceIn(0L, now + HEARTBEAT_FUTURE_SKEW_MS)
        val end = SosEnd(endedAt, now, payload.expectedIntervalSeconds.coerceIn(0L, MAX_EXPECTED_INTERVAL_S))
        if (SosEnds.contains(context, event.pubkey, end)) return
        // Record the end only after the alert is handled. Otherwise a failed post makes replay
        // look like a duplicate and leaves the old SOS notification visible.
        // The SOS alerts said that updates continue. After it, sharing may be off or paused again.
        PeerQuietPeriods.record(context, event.pubkey, payload.quietUntilMs, endedAt, explicit = true)

        if (now - endedAt > HEARTBEAT_RELAY_TTL_S * 1000L ||
            (peer.isArchived && endedAt <= peer.archivedAt) ||
            (SosAlerts.lastShown(context, event.pubkey)?.sentAtMs ?: Long.MIN_VALUE) > endedAt
        ) {
            SosEnds.record(context, event.pubkey, end)
            return
        }

        val name = peer.displayName.ifBlank { context.getString(R.string.fallback_unknown) }
        val text = context.getString(R.string.notif_sos_ended_text)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
            .setSmallIcon(R.drawable.ic_notif_alert)
            .setContentTitle(context.getString(R.string.notif_sos_ended_title, name))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setWhen(minOf(endedAt, now))
            .setShowWhen(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openOnMap(event.pubkey))
            .setAutoCancel(true)
            // No position in it, and the SOS alert it replaces showed the name on a locked screen too.
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        notificationHistory.post(event.pubkey, NOTIF_ID_SOS, notification, event.pubkey)
        // Their next one is a new SOS, however soon it comes.
        SosAlerts.clear(context, event.pubkey)
        SosEnds.record(context, event.pubkey, end)
    }

    /** Opens the map on the person in trouble, not the app's start screen. The unique data URI keeps
     *  each sender's PendingIntent separate (extras don't take part in matching). */
    private fun openOnMap(senderPubkey: String): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            setPackage(context.packageName)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            data = "locapeer-notif://sos/$senderPubkey".toUri()
            putExtra("navigateTo", "map")
            putExtra("highlightPeer", senderPubkey)
        }
        return PendingIntent.getActivity(
            context, "sos:$senderPubkey".hashCode(), intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun sendSosNotification(savedName: String, sos: HeartbeatEntity, isFresh: Boolean, remember: Boolean) {
        // The signer (see processEvent), not the payload's own claim.
        val senderPubkey = sos.deviceId
        // A contact saved with no name would otherwise read "SOS from !".
        val name = savedName.ifBlank { context.getString(R.string.fallback_unknown) }
        // Shown when it was sent, so one that arrives late doesn't read as happening now.
        val sentAt = minOf(sos.timestamp, System.currentTimeMillis())
        val positionAt = minOf(sos.positionTimeMs, sentAt)
        val activated = context.getString(R.string.notif_sos_text, name, sos.lat.toString(), sos.lng.toString())
        val text = if (isFresh && System.currentTimeMillis() - positionAt < SOS_POSITION_OLD_MS) activated else {
            activated + "\n" + context.getString(R.string.contacts_last_seen, DisplayFormat.dateAndTime(positionAt))
        }
        // Public (device-lock-screen) version: keep the urgency - who is in trouble - but
        // drop the raw coordinates from the private text, which the full notification below
        // still carries once the phone is unlocked.
        val publicVersion = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
            .setSmallIcon(R.drawable.ic_notif_alert)
            .setContentTitle(context.getString(R.string.notif_sos_title, name))
            .setWhen(sentAt)
            .setShowWhen(true)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        val notification = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
            .setSmallIcon(R.drawable.ic_notif_alert)
            .setContentTitle(context.getString(R.string.notif_sos_title, name))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setWhen(sentAt)
            .setShowWhen(true)
            // Several late ones can arrive together: one sound for them all.
            .setOnlyAlertOnce(!isFresh)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(openOnMap(senderPubkey))
            .setAutoCancel(true)
            // Redact the coordinate-bearing text on a locked screen; show publicVersion instead.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .build()
        // Tag by the signer, never the payload's self-declared deviceId: a contact could
        // otherwise name another contact's id and replace that contact's live SOS alert.
        notificationHistory.post(senderPubkey, NOTIF_ID_SOS, notification, senderPubkey, remember = remember)
    }

    /** Kind 1072: the contact stopped (or resumed) sending us their location on purpose. */
    suspend fun processSharingPaused(event: NostrEvent) {
        peerDao.getPeer(event.pubkey) ?: return
        val payload = try {
            json.decodeFromString<com.locapeer.sharing.SharingPausePayload>(event.content)
        } catch (e: IllegalArgumentException) { return }
        if (payload.deviceId != event.pubkey) return
        // The signed created_at orders this against heartbeats; clamped like other sender clocks.
        val announcedAtMs = minOf(event.createdAt * 1000L, System.currentTimeMillis())
        PeerQuietPeriods.record(context, event.pubkey, payload.quietUntilMs, announcedAtMs, explicit = true)
    }

    suspend fun processTrackingAlert(event: NostrEvent) {
        // Replayed old alerts must not re-notify; bound both age and future skew.
        if (outsideFreshnessWindow(event.createdAt, SUPERVISION_EVENT_MAX_AGE_S)) return
        peerDao.getPeer(event.pubkey) ?: return
        val payload = try { json.decodeFromString<TrackingAlertPayload>(event.content) } catch (e: IllegalArgumentException) { return }
        // Before the switches below, as for arrivals: a relay repeats a day's alerts after a restart.
        if (!SeenArrivals.acceptTrackingAlert(context, event.pubkey, event.id, event.createdAt)) return
        try {
            // Same gates as the local geofence/proximity/missed-location alerts: the global
            // alert switch and quiet hours (Settings -> Privacy).
            val settings = prefs.settings.first()
            if (!settings.notifyOnTrackingAlerts || settings.alertsSilencedNow()) return

            val title = context.getString(R.string.notif_tracking_alert_title)
            val triggerName = payload.triggerName.take(MAX_PEER_DISPLAY_NAME_CHARS)
            // Current senders omit the fence name (it is the watcher's private label), and any
            // sender may omit it: a missing name must not render as the literal "null".
            val fenceName = payload.alertName?.take(MAX_CIRCLE_NAME_CHARS)?.takeIf { it.isNotBlank() }
            val message = when (payload.type) {
                "PROXIMITY" -> context.getString(R.string.notif_tracking_proximity, triggerName)
                "GEOFENCE" -> if (fenceName != null)
                    context.getString(R.string.notif_tracking_geofence, triggerName, fenceName)
                else
                    context.getString(R.string.notif_tracking_geofence_unnamed, triggerName)
                else -> context.getString(R.string.notif_tracking_generic, triggerName)
            }

            val intent = Intent(context, MainActivity::class.java).apply {
                setPackage(context.packageName)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            }
            val pi = PendingIntent.getActivity(context, NOTIF_ID_TRACKING_ALERT, intent, PendingIntent.FLAG_IMMUTABLE)

            val notification = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
                .setSmallIcon(R.drawable.ic_notif_location)
                .setContentTitle(title)
                .setContentText(message)
                // A phone that was offline can get this up to a day late: show when it happened,
                // so it doesn't read as something happening now.
                .setWhen(minOf(event.createdAt * 1000L, System.currentTimeMillis()))
                .setShowWhen(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pi)
                .setAutoCancel(true)
                // Names in the body are hidden on a locked screen.
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .build()
            notificationHistory.post(event.pubkey, NOTIF_ID_TRACKING_ALERT, notification, event.pubkey)
        } catch (e: Exception) {
            SeenArrivals.forget(context, event.pubkey, event.id, tracking = true)
            throw e
        }
    }

    /** A contact chose to tell this user that they arrived at or left a place (kind 1077). */
    suspend fun processArrival(event: NostrEvent) {
        if (outsideFreshnessWindow(event.createdAt, ARRIVAL_MAX_AGE_S)) return
        val peer = peerDao.getPeer(event.pubkey) ?: return
        val payload = try {
            json.decodeFromString<com.locapeer.geofence.ArrivalPayload>(event.content)
        } catch (e: IllegalArgumentException) { return }
        val areaName = payload.areaName.trim().take(com.locapeer.geofence.MAX_AREA_NAME_CHARS)
        if (areaName.isEmpty()) return
        // Before the switches below: an arrival held back by quiet hours must not alert when a
        // relay repeats it later.
        if (!SeenArrivals.accept(context, event.pubkey, event.id, areaName, event.createdAt)) return
        try {
            if (prefs.settings.first().alertsSilencedNow()) return

            // The name this user knows the contact by, not one the sender supplies.
            val name = peer.displayName.take(MAX_PEER_DISPLAY_NAME_CHARS)
                .ifBlank { context.getString(R.string.fallback_unknown) }
            val title = context.getString(
                if (payload.arrived) R.string.notif_arrived_title else R.string.notif_geofence_left_title,
                name, areaName
            )
            val time = DisplayFormat.timeFormat()
                .format(java.util.Date(arrivalTimeMs(payload.atMs, event.createdAt)))
            val intent = Intent(context, MainActivity::class.java).apply {
                setPackage(context.packageName)
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                data = "locapeer-notif://arrival/${peer.deviceId}".toUri()
                putExtra("navigateTo", "chat")
                putExtra("openChat", peer.deviceId)
                putExtra("peerName", name)
            }
            val pi = PendingIntent.getActivity(
                context, "arrival:${peer.deviceId}".hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
                .setSmallIcon(R.drawable.ic_notif_location)
                .setContentTitle(title)
                .setContentText(context.getString(R.string.notif_geofence_subtitle, time))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pi)
                .setAutoCancel(true)
                // Who arrived where is location data: redact it on a locked screen.
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .build()
            // One per place, so "left Home" replaces "arrived at Home".
            notificationHistory.post("${areaName.hashCode()}:${event.pubkey}", NOTIF_ID_ARRIVAL, notification, event.pubkey)
        } catch (e: Exception) {
            SeenArrivals.forget(context, event.pubkey, event.id)
            throw e
        }
    }
}
