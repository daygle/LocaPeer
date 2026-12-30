package com.locapeer.subscriber

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import com.locapeer.MainActivity
import com.locapeer.R
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.data.entity.PeerEntity
import com.locapeer.data.entity.scheduleRules
import com.locapeer.nostr.NostrEvent
import com.locapeer.settings.AppPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "LiveViewEvents"
private const val NOTIF_ID_LIVE_WATCH = 81000
/** Don't re-alert for the same watcher more often than this (re-selecting a pin, or a
 *  lease lapsing and returning, would otherwise buzz the user repeatedly). */
private const val LIVE_WATCH_ALERT_COOLDOWN_MS = 10 * 60_000L
// A retry should not revive a live-view request after the viewer has stopped watching.
private const val LIVE_VIEW_RETRY_MAX_AGE_MS = 30_000L
private const val MAX_PENDING_WATCH_ALERTS = 500

/** Handles a contact asking to watch our location live. */
@Singleton
class LiveViewEvents @Inject constructor(
    @ApplicationContext private val context: Context,
    private val peerDao: PeerDao,
    private val sharingConfigDao: PeerSharingConfigDao,
    private val prefs: AppPreferences,
    private val liveViewRegistry: com.locapeer.beacon.LiveViewRegistry,
    private val notificationHistory: com.locapeer.notifications.NotificationHistory
) {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * A contact has our pin selected and wants our location live. Grant a short lease (see
     * [com.locapeer.beacon.LiveViewRegistry]) so the heartbeat loop speeds up while they
     * watch. This is only a cadence hint: it is honoured strictly within the same
     * role/pause gates the normal heartbeat sender applies, so it can never leak location
     * to a contact we are not already sharing with.
     */
    suspend fun processLiveViewRequest(event: NostrEvent) {
        val settings = prefs.settings.first()
        // Not sharing at all right now (sharing off, or outside the global schedule): no
        // live updates can flow, so there is no lease to grant - and nothing to tell the
        // user ("watched live") that wouldn't be false.
        if (!settings.canShareRoutineLocation) return
        val peer = peerDao.getPeer(event.pubkey) ?: return
        // Only meaningful for a contact we send location to; boosting for anyone else
        // would change nothing they can see.
        if (peer.locationRole != PeerEntity.ROLE_SEND &&
            peer.locationRole != PeerEntity.ROLE_SEND_RECEIVE
        ) return
        // A per-contact pause or inactive per-contact schedule overrides everything, exactly
        // as it does for heartbeats (which would skip this contact anyway).
        val cfg = sharingConfigDao.getForPeer(peer.deviceId)
        // Outside the overall schedule only a running temporary share keeps location flowing
        // to this contact, matching the heartbeat sender.
        val nowSec = System.currentTimeMillis() / 1000
        val tempShareRunning = cfg?.temporaryShareEndsAtEpochSeconds?.let { it > nowSec } == true
        // The supervisor is exempt from the overall schedule and the per-contact controls below,
        // matching the heartbeat sender.
        val toSupervisor = com.locapeer.sharing.isActiveSupervisor(
            settings.supervisionActive, settings.supervisorPubkey, peer.publicKeyHex
        )
        if (!toSupervisor && !tempShareRunning &&
            !com.locapeer.sharing.SharingSchedule.isActive(settings.globalScheduleRules)
        ) return
        if (!toSupervisor && cfg?.sharingEnabled == false) return
        if (!toSupervisor && cfg != null) {
            val (dayIndex, minute) = com.locapeer.sharing.SharingSchedule.nowDayMinute()
            val active = com.locapeer.sharing.SharingSchedule.isPeerSharingActive(
                cfg.scheduleRules(), dayIndex, minute,
                cfg.temporaryShareEndsAtEpochSeconds, System.currentTimeMillis() / 1000
            )
            if (!active) return
        }

        val payload = try {
            json.decodeFromString<com.locapeer.beacon.LiveViewPayload>(event.content)
        } catch (e: IllegalArgumentException) { return }
        // Anti-spoof: the payload identity must match the signer.
        if (payload.deviceId != event.pubkey) return
        // A stale replay must not silently re-arm the fast broadcast cadence.
        val pending = pendingWatchAlerts[event.id]
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        if (pending != null && nowElapsed - pending.startedAtMs > LIVE_VIEW_RETRY_MAX_AGE_MS) {
            pendingWatchAlerts.remove(event.id)
            return
        }
        if (pending == null && !liveRequestFreshness.isFresh(
                event.pubkey, payload.sentAtMs, System.currentTimeMillis(), nowElapsed
            )
        ) return

        // Without Live Boost there is no lease to grant, but they are looking all the same.
        if (!settings.allowLiveBoost) {
            if (pending != null || startsViewing(event.pubkey)) {
                rememberPendingAlert(event.id, nowElapsed)
                alertNewWatcher(peer, live = false)
                pendingWatchAlerts.remove(event.id)
            }
            return
        }

        val grant = liveViewRegistry.grant(event.pubkey)
        if (grant == com.locapeer.beacon.LiveViewRegistry.Grant.REFUSED) {
            // Refused: this viewer's session reached LIVE_VIEW_MAX_SESSION_MS.
            Log.d(TAG, "Live-view request refused for ${event.pubkey}: session cap reached")
            return
        }
        // Only the first viewer: while already live the service re-reads the registry every 5s.
        if (grant == com.locapeer.beacon.LiveViewRegistry.Grant.FIRST_VIEWER) nudgeLiveView()
        if (pending != null || grant != com.locapeer.beacon.LiveViewRegistry.Grant.RENEWED) {
            rememberPendingAlert(event.id, nowElapsed)
            alertNewWatcher(peer, live = true)
            pendingWatchAlerts.remove(event.id)
        }
        Log.d(TAG, "Live-view request granted for ${event.pubkey}")
    }

    private val liveRequestFreshness = com.locapeer.beacon.LiveRequestFreshness()

    // A grant or viewing-session marker may already exist when the notification fails. Keep
    // the event eligible for its alert on replay without treating a renewal as a new viewing.
    // The ordered event collector is the sole caller. Expire and bound entries for dead relays.
    private data class PendingWatchAlert(val startedAtMs: Long)
    private val pendingWatchAlerts = LinkedHashMap<String, PendingWatchAlert>()

    private fun rememberPendingAlert(eventId: String, now: Long) {
        pendingWatchAlerts.entries.removeAll { now - it.value.startedAtMs > LIVE_VIEW_RETRY_MAX_AGE_MS }
        if (eventId !in pendingWatchAlerts && pendingWatchAlerts.size >= MAX_PENDING_WATCH_ALERTS) {
            pendingWatchAlerts.remove(pendingWatchAlerts.keys.first())
        }
        pendingWatchAlerts.putIfAbsent(eventId, PendingWatchAlert(now))
    }

    // viewer pubkey -> elapsedRealtime of the last "watching you" alert, for the cooldown.
    private val lastWatchAlertAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    // viewer pubkey -> elapsedRealtime of their last request while Live Boost is off.
    private val lastUnboostedRequestAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Whether this request begins a viewing session, as the registry tells them apart, rather than continuing one. */
    private fun startsViewing(viewer: String): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        val last = lastUnboostedRequestAt.put(viewer, now)
        return last == null || now - last > com.locapeer.beacon.LIVE_VIEW_SESSION_GAP_MS
    }

    /**
     * Tell the user a contact has just started watching them (selected their pin), if they opted
     * in. [live] is whether that speeds up their updates. Shares the gates of the other alerts (global alert switch, quiet hours)
     * and is rate-limited per contact by [LIVE_WATCH_ALERT_COOLDOWN_MS].
     */
    private suspend fun alertNewWatcher(peer: PeerEntity, live: Boolean) {
        val settings = prefs.settings.first()
        if (!settings.notifyWhenWatched || !settings.alertNotificationsEnabled) return
        if (com.locapeer.util.QuietHours.isQuietNow(settings.quietHoursEnabled, settings.quietStartMinute, settings.quietEndMinute)) return
        val now = android.os.SystemClock.elapsedRealtime()
        // Checked and set in one step, so two requests handled together can't both alert.
        var due = false
        lastWatchAlertAt.compute(peer.publicKeyHex) { _, last ->
            due = last == null || now - last >= LIVE_WATCH_ALERT_COOLDOWN_MS
            if (due) now else last
        }
        if (!due) return

        try {
            val name = peer.displayName.take(MAX_PEER_DISPLAY_NAME_CHARS)
                .ifBlank { context.getString(R.string.geo_unknown) }
            val intent = Intent(context, MainActivity::class.java).apply {
                setPackage(context.packageName)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            }
            val pi = PendingIntent.getActivity(context, NOTIF_ID_LIVE_WATCH, intent, PendingIntent.FLAG_IMMUTABLE)
            val notification = NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
                .setSmallIcon(R.drawable.ic_notif_location)
                .setContentTitle(
                    context.getString(if (live) R.string.notif_live_watch_title else R.string.notif_watch_title, name)
                )
                // Below 20% battery live mode is suppressed (battery protection wins), so don't
                // claim a real-time stream that isn't happening.
                .setContentText(
                    when {
                        !live -> null
                        isBatteryLow() -> context.getString(R.string.notif_live_watch_text_low_battery)
                        else -> context.getString(R.string.notif_live_watch_text)
                    }
                )
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pi)
                .setAutoCancel(true)
                // The watcher's name is hidden on a locked screen.
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .build()
            notificationHistory.post(peer.publicKeyHex, NOTIF_ID_LIVE_WATCH, notification, peer.publicKeyHex)
        } catch (e: Exception) {
            // A failed post must not leave a cooldown that suppresses the replay.
            lastWatchAlertAt.remove(peer.publicKeyHex, now)
            throw e
        }
    }

    /** Same threshold as [com.locapeer.beacon.AdaptiveIntervalManager.isLowBattery]. */
    private fun isBatteryLow(): Boolean {
        val level = context.getSystemService(android.os.BatteryManager::class.java)
            ?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: return false
        return level in 0 until 20
    }

    /**
     * Poke the running [com.locapeer.beacon.HeartbeatService] so it breaks out of any long
     * sleep and pulses at the live cadence immediately. If the service is not running (or a
     * background start is disallowed), the lease still stands and the service adopts live
     * mode on its next pulse whenever it is next sharing - so a failure here is harmless.
     */
    private fun nudgeLiveView() {
        try {
            context.startService(
                Intent(context, com.locapeer.beacon.HeartbeatService::class.java)
                    .setAction(com.locapeer.beacon.ACTION_LIVE_VIEW)
            )
        } catch (e: Exception) {
            Log.d(TAG, "Live-view service nudge skipped: ${e.message}")
        }
    }
}
