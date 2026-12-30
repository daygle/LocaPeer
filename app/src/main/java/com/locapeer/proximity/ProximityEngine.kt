package com.locapeer.proximity

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.os.DeadObjectException
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.Task
import com.locapeer.R
import com.locapeer.data.dao.ProximityAlertDao
import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.data.entity.ProximityAlertEntity
import com.locapeer.notifications.ContactAlerts
import com.locapeer.sharing.AlertScheduleStart
import com.locapeer.sharing.SharingSchedule
import com.locapeer.sharing.toScheduleRules
import com.locapeer.util.DisplayFormat
import com.locapeer.util.GeoMath
import com.locapeer.util.backgroundScope
import com.locapeer.util.retryOnFailure
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

private const val TAG = "ProximityEngine"
/** Limits on waiting for Play services to answer. A request it never answers would otherwise hold
 *  [ProximityEngine]'s location lock, and with it every proximity alert, until the app restarts. */
private const val LAST_FIX_TIMEOUT_MS = 10_000L
/** Longer than the 15 s the request itself may take. */
private const val CURRENT_FIX_TIMEOUT_MS = 20_000L
private const val COOLDOWN_MS = 10 * 60 * 1000L // 10 minutes per peer
// Paired with a per-peer tag (notify(tag, id, ...)) since two peers' deviceId hashCodes can
// collide and silently overwrite each other's notification.
const val NOTIF_ID_PROXIMITY = 50000

@Singleton
class ProximityEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val proximityAlertDao: ProximityAlertDao,
    private val proximityStateStore: ProximityStateStore,
    private val contactAlerts: ContactAlerts
) {
    private val scope = backgroundScope(TAG)
    private var fusedLocation = LocationServices.getFusedLocationProviderClient(context)
    // Whether each peer is currently within their alert radius (with hysteresis), their
    // notification cooldown, and both values' persistence. Alerts fire on the outside→inside
    // transition only, so a peer who *stays* nearby doesn't re-alert every cooldown period;
    // leaving re-arms the alert. The cache serializes saves against contact removal.
    private val stateCache = ProximityStateCache(proximityStateStore)

    // Cache of proximity alerts per peer device ID. Wrapped because ConcurrentHashMap rejects
    // null values, and "this peer has no alert" (the common case) must be cached too.
    private class CachedAlert(val alert: ProximityAlertEntity?)
    private val alertsCache = ConcurrentHashMap<String, CachedAlert>()
    // Bumped before every cache clear. A lookup that started before an alert was switched
    // off, deleted or resized can finish after the clear; caching its result would keep the
    // old alert in force until an unrelated change. Results only stay cached if no clear
    // happened meanwhile.
    private val alertsCacheGeneration = AtomicLong()

    // Cache our own location to avoid redundant FusedLocation calls when multiple peers pulse at once.
    @Volatile private var cachedOwnLocation: Location? = null
    @Volatile private var lastOwnLocationFetchAt = 0L
    /** When the last attempt found no usable fix (elapsedRealtime); 0 = none pending. */
    @Volatile private var lastOwnLocationFailureAt = 0L
    /** When an active fetch last gave nothing as precise as needed (elapsedRealtime); 0 = never. */
    @Volatile private var lastImpreciseFetchAt = 0L
    private val ownLocationMutex = Mutex()
    // Serializes the nearby-state flip and the notification decision. Evaluations are
    // launched per heartbeat, and a live pulse can land while an earlier one is still
    // waiting on the own-location fetch; two interleaved evaluations would both read the
    // old state before either wrote, double-alerting one arrival.
    private val decisionMutex = Mutex()
    // A posted alert whose state save failed. Avoid posting it twice while the same beat retries.
    // Access only under decisionMutex.
    private val postedBeforeSave = mutableMapOf<String, Long>()
    // Whether each peer's alert was on at the last DB emission, so an alert switched back
    // on can report the visit already in progress.
    private val alertWasActive = ConcurrentHashMap<String, Boolean>()
    // Peers whose alert was just re-enabled: the next evaluation reports the current state
    // instead of seeding silently.
    private val announceOnNextEvaluation = ConcurrentHashMap.newKeySet<String>()
    // The newest heartbeat seen per peer. Evaluations run beside each other and can wait half a
    // minute for an own fix, so an older one may get to decide after its successor.
    private val newestHeartbeat = ConcurrentHashMap<String, HeartbeatEntity>()
    // For alerts that report who is already near when their schedule starts.
    private val scheduleStart = AlertScheduleStart()

    init {
        scope.launch {
            var prunedStoredState = false
            proximityAlertDao.getAll().retryOnFailure(TAG).collect { alerts ->
                alertsCacheGeneration.incrementAndGet()
                alertsCache.clear()
                val present = alerts.mapTo(mutableSetOf()) { it.peerDeviceId }
                // [alertWasActive] only knows alerts seen by this process, so state persisted for
                // an alert (or contact) deleted while the app was not running would never be
                // released - and would greet a later alert for that peer with a stale "already
                // nearby". Prune it once against the first full list.
                if (!prunedStoredState) {
                    prunedStoredState = true
                    runCatching { proximityStateStore.storedPeerIds() }
                        .getOrDefault(emptySet())
                        .filter { it !in present }
                        .forEach { peer -> forgetState(peer) }
                }
                // An alert deleted outright releases its peer's nearby/cooldown state, so it
                // can't leak into a later alert or accumulate for peers without one.
                val removed = alertWasActive.keys.filter { it !in present }
                removed.forEach { peer ->
                    alertWasActive.remove(peer)
                    announceOnNextEvaluation.remove(peer)
                }
                removed.forEach { peer -> forgetState(peer) }
                // Nothing is judged while an alert is off, and switching it back on reports by itself.
                val on = alerts.filter { it.active }.mapTo(HashSet()) { it.peerDeviceId }
                scheduleStart.forgetIf { it !in on }
                alerts.forEach { alert ->
                    val before = alertWasActive.put(alert.peerDeviceId, alert.active)
                    if (before == false && alert.active) announceOnNextEvaluation += alert.peerDeviceId
                    if (!alert.active) announceOnNextEvaluation -= alert.peerDeviceId
                }
                announceOnNextEvaluation.retainAll(present)
            }
        }
    }

    /** A failed write must not end the collector: later alert changes would then go unnoticed. */
    private suspend fun forgetState(peerId: String) {
        try {
            stateCache.remove(peerId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to clear a removed alert's state", e)
        }
    }

    /** The peer's alert as it is now, or null when they have none or it is switched off. */
    private suspend fun activeAlertFor(peerId: String): ProximityAlertEntity? {
        val generation = alertsCacheGeneration.get()
        val cached = alertsCache[peerId]
            ?: CachedAlert(proximityAlertDao.getForPeer(peerId)).also {
                // Put, then re-check: a clear between a check and the put would still let
                // the stale entry in.
                alertsCache[peerId] = it
                if (alertsCacheGeneration.get() != generation) alertsCache.remove(peerId, it)
            }
        return cached.alert?.takeIf { it.active }
    }

    /**
     * [positionAgeMs] is how old the peer's position already was when they sent it, and [previous]
     * their last position before this one.
     */
    suspend fun evaluate(peerHeartbeat: HeartbeatEntity, positionAgeMs: Long = 0L, previous: HeartbeatEntity? = null) {
        val peerId = peerHeartbeat.deviceId
        newestHeartbeat.merge(peerId, peerHeartbeat) { newest, beat -> if (beat.isSentBefore(newest)) newest else beat }
        // Without an alert there is no need for an own fix.
        val radiusMetres = activeAlertFor(peerId)?.radiusMetres ?: return
        scheduleStart.watch(peerId, previous?.timestamp, System.currentTimeMillis())

        fun metresFrom(own: Location) =
            GeoMath.haversineMetres(own.latitude, own.longitude, peerHeartbeat.lat, peerHeartbeat.lng)
        val ownLocation = getFreshOwnLocation { own ->
            isOwnFixPreciseEnough(
                own.accuracy.toDouble(), peerHeartbeat.accuracy.toDouble(), metresFrom(own), radiusMetres.toDouble()
            )
        } ?: return
        // Read again: the alert may have been switched off, resized or deleted while the
        // own-location fetch was suspended.
        val alert = activeAlertFor(peerId) ?: return

        // A stale own position only proves where we *were*; skip rather than raise or
        // re-arm an alert against it. getFreshOwnLocation already refuses fixes past
        // this age; the re-check covers the 30 s cache reuse window.
        if (!ownLocation.isFreshForProximity()) return
        // A peer fix is a position from the past, so its distance uncertainty grows with
        // age and with the speed the peer reported: a beat delayed by a relay backlog can't
        // assert a "nearby" that ended minutes ago. Both clock readings are used - the
        // sender's timestamp and our receive time - so clock skew can only make the
        // allowance larger, never smaller.
        val peerFixAgeMs = (System.currentTimeMillis() - minOf(peerHeartbeat.timestamp, peerHeartbeat.receivedAt))
            .coerceAtLeast(0L)
        // When the combined uncertainty exceeds the radius, "within radius" can't
        // be decided - this also keeps suburb-precision peers from false-alerting.
        val uncertainty = GeoMath.proximityUncertaintyM(
            ownAccuracyM = ownLocation.accuracy.toDouble(),
            peerAccuracyM = peerHeartbeat.accuracy.toDouble(),
            peerSpeedMps = peerHeartbeat.speed.toDouble(),
            peerFixAgeMs = peerFixAgeMs,
            peerPositionAgeMs = positionAgeMs,
            ownSpeedMps = if (ownLocation.hasSpeed()) ownLocation.speed.toDouble() else 0.0,
            ownFixAgeMs = ownLocation.ageMs()
        )

        val distanceMetres = metresFrom(ownLocation)

        decisionMutex.withLock {
            // A newer position arrived while this one waited; that one decides.
            if (newestHeartbeat[peerId]?.let(peerHeartbeat::isSentBefore) == true) return@withLock
            // Loading the persisted state here (not at process start) keeps a restart
            // from re-alerting an arrival that already fired or forgetting a cooldown.
            val snapshot = stateCache.snapshot(peerId)
            val wasInside = snapshot.nearby
            // Switching an existing alert back on shouldn't wait for the peer to leave and
            // return: report the visit that is already happening. A first-ever observation
            // (restart, brand-new alert) still seeds silently. An alert whose schedule has started
            // since the last look reports it too, if the user asked for that.
            val nowMs = System.currentTimeMillis()
            val rules = alert.scheduleRules.toScheduleRules()
            val announce = announceOnNextEvaluation.contains(peerId) ||
                (alert.reportAtStart && scheduleStart.isDue(peerId, rules, nowMs))
            val decision = ProximityDecisionPolicy.decide(
                distanceMetres = distanceMetres,
                radiusMetres = alert.radiusMetres.toDouble(),
                uncertaintyMetres = uncertainty,
                wasNearby = wasInside,
                announce = announce,
                lastNotifiedAtMs = snapshot.lastNotifiedAtMs,
                nowMs = nowMs,
                cooldownMs = COOLDOWN_MS,
                // Only notify if the current time matches the alert's schedule.
                // Empty schedule defaults to active (all days/times).
                scheduleActive = SharingSchedule.isActive(rules),
                travelMetres = GeoMath.peerTravelM(peerHeartbeat.speed.toDouble(), peerFixAgeMs)
            )
            // Hold: this reading can't decide, so keep the state (and any pending
            // re-enable announcement) for a sharper beat.
            val nearby = decision.nearby ?: return@withLock
            val notifiedAtMs = if (decision.notify) decision.notifiedAtMs else snapshot.lastNotifiedAtMs
            // The alert can change during the location lookup. Do not save or post an
            // obsolete decision; a later beat will evaluate the updated alert instead.
            if (decision.notify && activeAlertFor(peerId) != alert) return@withLock
            val stillWanted: suspend () -> Boolean = { stateCache.isCurrent(peerId, snapshot) }
            if (decision.notify && postedBeforeSave[peerId] != peerHeartbeat.timestamp) {
                contactAlerts.show(
                    source = "proximity",
                    tag = peerId,
                    id = NOTIF_ID_PROXIMITY,
                    icon = R.drawable.ic_notif_location,
                    title = context.getString(R.string.notif_person_nearby, peerHeartbeat.displayName),
                    text = context.getString(R.string.notif_distance_from_you, DisplayFormat.distanceValue(distanceMetres)),
                    personDeviceId = peerId,
                    personName = peerHeartbeat.displayName,
                    stillWanted = stillWanted
                )
                postedBeforeSave[peerId] = peerHeartbeat.timestamp
            }
            // A failed notification leaves the previous state in place for replay. If the
            // save fails after posting, the marker prevents a duplicate on the same retry.
            if (nearby != wasInside || decision.notify) {
                stateCache.save(peerId, snapshot, ProximityPeerState(nearby, notifiedAtMs))
            }
            postedBeforeSave.remove(peerId)
            if (announce) announceOnNextEvaluation.remove(peerId)
            scheduleStart.judged(peerId, nowMs)
            if (decision.notify) contactAlerts.tellPeer(peerId, type = "PROXIMITY", stillWanted = stillWanted)
        }
    }

    /**
     * Drop this peer's state so a contact removed and later re-added with the same
     * pubkey starts from a clean seed instead of inheriting pre-removal nearby/cooldown
     * state (which would suppress their first "nearby" alert after re-add). Awaits the
     * persisted clear, and [ProximityStateCache] refuses any save still in flight from an
     * evaluation that started before this, so stale state can't be resurrected. Called
     * from [com.locapeer.peer.PeerManager] on every removal path.
     */
    suspend fun onPeerRemoved(deviceId: String) {
        // Invalidate the generation before waiting for an active notification decision.
        // This lets stillWanted reject a post for a contact being removed.
        stateCache.remove(deviceId)
        decisionMutex.withLock { postedBeforeSave.remove(deviceId) }
        announceOnNextEvaluation.remove(deviceId)
        newestHeartbeat.remove(deviceId)
        scheduleStart.forgetIf { it == deviceId }
    }

    // Fused fixes and elapsedRealtimeNanos share the same boot-relative clock.
    private fun Location.ageMs(): Long =
        (SystemClock.elapsedRealtimeNanos() - elapsedRealtimeNanos) / 1_000_000L

    private fun Location.isFreshForProximity(): Boolean = isOwnFixFresh(ageMs())

    private suspend fun getFreshOwnLocation(preciseEnough: (Location) -> Boolean): Location? = ownLocationMutex.withLock {
        val now = SystemClock.elapsedRealtime()
        // A more precise fix was asked for just now and there was none.
        val refinedLately = lastImpreciseFetchAt != 0L && now - lastImpreciseFetchAt < OWN_FIX_REFINE_INTERVAL_MS
        val cached = cachedOwnLocation
        if (cached != null && now - lastOwnLocationFetchAt < OWN_FIX_CACHE_MS &&
            cached.isFreshForProximity() && (preciseEnough(cached) || refinedLately)
        ) {
            return@withLock cached
        }
        // A burst of peer pings queues here behind one bounded active fetch. When that fetch
        // just found nothing, the callers waiting behind it get the same answer instead of
        // each paying for another fetch in turn.
        if (lastOwnLocationFailureAt != 0L && now - lastOwnLocationFailureAt < OWN_FIX_FAILURE_BACKOFF_MS) {
            return@withLock null
        }

        // Passive fused cache first (free). A fix too old to say where we are now is
        // not a position at all: pay for one bounded active fetch, and if that fails
        // too, return null so this beat is skipped rather than measured from an old
        // place (which re-armed the alert while the user stood next to the peer).
        val passive = fetchLastLocation()?.takeIf { it.isFreshForProximity() }
        val location = if (passive != null && (preciseEnough(passive) || refinedLately)) {
            passive
        } else {
            // A fix too imprecise for this alert counts as none, but it is kept in case the
            // active fetch gives nothing better.
            val active = fetchCurrentLocation(maxAgeMs = if (passive == null) OWN_FIX_STALE_MS else 0L)
                ?.takeIf { it.isFreshForProximity() }
            listOfNotNull(active, passive).minByOrNull { it.accuracy }.also {
                lastImpreciseFetchAt =
                    if (it != null && !preciseEnough(it)) SystemClock.elapsedRealtime() else 0L
            }
        }
        cachedOwnLocation = location
        if (location != null) {
            lastOwnLocationFetchAt = now
            lastOwnLocationFailureAt = 0L
        } else {
            lastOwnLocationFailureAt = SystemClock.elapsedRealtime()
        }
        location
    }

    @SuppressLint("MissingPermission")
    private suspend fun fetchLastLocation(): Location? =
        awaitFix(LAST_FIX_TIMEOUT_MS) { it.lastLocation }

    /**
     * One bounded active fix for proximity judgements: balanced power (proximity is
     * a coarse-radius judgement, not a pin), accepts a system-cached fix up to
     * [maxAgeMs] old instantly, and gives up after 15s so a burst of peer
     * heartbeats can't hold the evaluation mutex waiting on a cold GPS. Null on any
     * failure; the caller only reaches this after the passive fix was absent, stale or imprecise.
     */
    @SuppressLint("MissingPermission")
    private suspend fun fetchCurrentLocation(maxAgeMs: Long): Location? = awaitFix(CURRENT_FIX_TIMEOUT_MS) {
        it.getCurrentLocation(
            CurrentLocationRequest.Builder()
                .setPriority(Priority.PRIORITY_BALANCED_POWER_ACCURACY)
                .setMaxUpdateAgeMillis(maxAgeMs)
                .setDurationMillis(15_000L)
                .build(),
            null
        )
    }

    /** The answer to [request], or null when it fails or takes longer than [timeoutMs]. */
    private suspend fun awaitFix(
        timeoutMs: Long,
        request: (FusedLocationProviderClient) -> Task<Location?>
    ): Location? = try {
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                request(fusedLocation)
                    .addOnSuccessListener { cont.resume(it) }
                    .addOnFailureListener {
                        reconnectIfDead(it)
                        cont.resume(null)
                    }
                    .addOnCanceledListener { cont.resume(null) }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        reconnectIfDead(e)
        null
    }

    /** Play services restarted: the old client would fail every later request too. */
    private fun reconnectIfDead(e: Throwable) {
        if (generateSequence(e) { it.cause }.any { it is DeadObjectException }) {
            fusedLocation = LocationServices.getFusedLocationProviderClient(context)
        }
    }
}
