package com.locapeer.geofence

import android.content.Context
import android.os.SystemClock
import com.locapeer.R
import com.locapeer.data.dao.ActiveGeofence
import com.locapeer.data.dao.GeofenceAssignmentDao
import com.locapeer.data.dao.GeofenceDao
import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.notifications.ContactAlerts
import com.locapeer.sharing.AlertScheduleStart
import com.locapeer.sharing.SharingSchedule
import com.locapeer.sharing.toScheduleRules
import com.locapeer.util.DisplayFormat
import com.locapeer.util.GeoMath
import com.locapeer.util.backgroundScope
import com.locapeer.util.retryOnFailure
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "GeofenceEngine"
private const val COOLDOWN_MS = 5 * 60 * 1000L // 5 minutes per fence
// Minimum hysteresis buffer past the fence radius before an exit counts.
private const val MIN_EXIT_BUFFER_M = 50.0
// How far back a stored heartbeat may be used to seed inside/outside state after a
// restart. Matches the receiver's fresh-heartbeat window: alerts only run for beats that
// recent, so an older "previous" means the engine was not watching for the whole gap and
// a transition between the two is an invention, not an observation.
private const val SEED_MAX_GAP_MS = 10 * 60 * 1000L
// ENTER fixes up to this multiple of the fence radius in accuracy are trusted (see
// evaluate): a fix within 2x the radius of the centre genuinely puts the person inside
// the fence, so waiting for a sharper one only delays the arrival alert. Small fences
// get a floor so tiny fences aren't unalertable, while the suburb-precision ~1.1km
// accuracy stays excluded unless the fence is genuinely district-sized.
private const val ENTER_ACCURACY_FACTOR = 2.0
private const val ENTER_ACCURACY_FLOOR_M = 100.0
// Paired with a per fence+person tag (notify(tag, id, ...)) since two peers/fences' hashCodes
// can collide and silently overwrite each other's notification.
const val NOTIF_ID_GEOFENCE = 60000

@Singleton
class GeofenceEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val geofenceAssignmentDao: GeofenceAssignmentDao,
    private val geofenceDao: GeofenceDao,
    private val contactAlerts: ContactAlerts
) {
    private val scope = backgroundScope(TAG)
    // Held while a position is judged and while a change to the alerts or areas is applied, so a
    // reading being judged can't write back state that the change has just dropped: a leftover
    // "inside" would later be reported as a crossing from days ago.
    private val stateMutex = Mutex()
    // Tracks the last time a notification was sent per fenceId to prevent GPS-jitter spam
    private val lastNotifiedAt = ConcurrentHashMap<String, Long>()
    // Inside/outside membership per fence+person, with hysteresis. In-memory: after a
    // process restart it re-seeds from the previous stored heartbeat, missing at most
    // one transition rather than inventing one.
    private val insideState = ConcurrentHashMap<String, Boolean>()
    /** Each area's shape as last seen, to notice when an edit moves or reshapes it. */
    private val savedShapes = ConcurrentHashMap<String, AreaShape>()

    // Cache of active geofences per tracked device ID.
    private val fencesCache = ConcurrentHashMap<String, List<ActiveGeofence>>()
    // Shapes per area id, so the stored polygon isn't parsed again on every heartbeat.
    private val shapeCache = ConcurrentHashMap<String, AreaShape>()
    // Bumped as soon as an assignment or area change is seen, before it is applied. A load that
    // started before the change may still hold an alert just switched off, so it reads again.
    private val cacheGeneration = AtomicLong()
    // Whether each fence+person assignment was on at the last DB emission, so an
    // assignment switched back on can report the visit already in progress.
    private val wasActiveAssignment = ConcurrentHashMap<String, Boolean>()
    // Fence+person pairs just switched back on: the next reliable evaluation reports
    // "inside" rather than seeding silently.
    private val announceOnNextEvaluation = ConcurrentHashMap.newKeySet<String>()
    // For alerts that report who is already inside when their schedule starts.
    private val scheduleStart = AlertScheduleStart()

    init {
        scope.launch {
            // Re-fetch everything whenever ANY assignment changes, and notice assignments
            // turned back on so their current state can be reported.
            geofenceAssignmentDao.observeAll().retryOnFailure(TAG).collect { assignments ->
                applyChange {
                    val present = assignments.mapTo(HashSet()) { stateKey(it.geofenceId, it.trackedDeviceId) }
                    assignments.forEach { a ->
                        val key = stateKey(a.geofenceId, a.trackedDeviceId)
                        val before = wasActiveAssignment.put(key, a.active)
                        if (before == false && a.active) announceOnNextEvaluation += key
                        if (!a.active) {
                            announceOnNextEvaluation -= key
                            // Nobody watches the person meanwhile. Compared with where they were
                            // now, switching it back on would report a crossing from days ago.
                            insideState.remove(key)
                            scheduleStart.forgetIf { it == key }
                        }
                    }
                    // Deleted assignments stop being tracked, so re-creating one never looks
                    // like a re-enable, nor compares with where the person was before.
                    wasActiveAssignment.keys.retainAll(present)
                    announceOnNextEvaluation.retainAll(present)
                    insideState.keys.retainAll(present)
                    scheduleStart.forgetIf { it !in present }
                    lastNotifiedAt.keys.removeIf { it.substringBeforeLast(':') !in present }
                }
            }
        }
        scope.launch {
            // Editing an area's centre or radius only touches the geofence row, so watch
            // that table too - and drop state for areas that no longer exist.
            geofenceDao.getAllGeofences().retryOnFailure(TAG).collect { fences ->
                applyChange {
                    val ids = fences.mapTo(HashSet()) { it.id }
                    // A moved or reshaped area: the old inside/outside state describes a different
                    // place, and comparing against it would report a "left" (or "entered") that
                    // never happened. Forget it so the next fix seeds the state afresh.
                    fences.forEach { fence ->
                        val shape = AreaShape(fence.lat, fence.lng, fence.radiusMetres, fence.polygon)
                        val before = savedShapes.put(fence.id, shape)
                        if (before != null && before != shape) {
                            insideState.keys.removeIf { areaIdOf(it) == fence.id }
                        }
                    }
                    savedShapes.keys.retainAll(ids)
                    insideState.keys.removeIf { areaIdOf(it) !in ids }
                    lastNotifiedAt.keys.removeIf { areaIdOf(it.substringBeforeLast(':')) !in ids }
                    announceOnNextEvaluation.removeIf { areaIdOf(it) !in ids }
                }
            }
        }
    }

    private suspend fun applyChange(change: () -> Unit) {
        cacheGeneration.incrementAndGet()
        stateMutex.withLock {
            fencesCache.clear()
            shapeCache.clear()
            change()
        }
    }

    private fun stateKey(areaId: String, deviceId: String) = "$areaId:$deviceId"

    /** From a [stateKey]. A device id never holds a colon, but an area id from an edited backup can. */
    private fun areaIdOf(key: String) = key.substringBeforeLast(':')

    private suspend fun activeGeofences(deviceId: String): List<ActiveGeofence> {
        fencesCache[deviceId]?.let { return it }
        while (true) {
            val generation = cacheGeneration.get()
            val loaded = geofenceAssignmentDao.getActiveGeofencesForDevice(deviceId)
            if (cacheGeneration.get() == generation) {
                fencesCache[deviceId] = loaded
                return loaded
            }
        }
    }

    suspend fun evaluate(current: HeartbeatEntity, previous: HeartbeatEntity?) = stateMutex.withLock {
        activeGeofences(current.deviceId).forEach { fence ->
            val key = stateKey(fence.id, current.deviceId)
            val shape = shapeCache.getOrPut(fence.id) {
                AreaShape(fence.lat, fence.lng, fence.radiusMetres, fence.polygon)
            }
            val nowMs = System.currentTimeMillis()
            scheduleStart.watch(key, previous?.timestamp, nowMs)
            val wasInside = insideState[key] ?: previous?.let { seedFrom(it, current, shape) }

            // A coarse fix cannot place the person outside the fence any more precisely
            // than inside it, so the exit boundary is buffered by the fix's accuracy (never
            // less than the minimum). The old minimum-only buffer for EXIT/BOTH fences
            // assumed the sender's accuracy gate withheld coarse fixes, but that gate is
            // opt-in and defaults off: a 500 m network fix could otherwise "leave" a 100 m
            // fence while the person was standing in it.
            val buffer = maxOf(MIN_EXIT_BUFFER_M, current.accuracy.toDouble())
            val metresOutside = shape.metresOutside(current.lat, current.lng)
            val inNow = metresOutside <= if (wasInside == true) buffer else 0.0

            // A fix coarser than the fence itself can't reliably tell inside from outside -
            // this keeps suburb-precision peers from tripping street-sized fences. Fences
            // large enough to accept a fix within ENTER_ACCURACY_FACTOR x the radius alert
            // on the arrival ping instead of waiting (possibly several heartbeats) for a
            // sharper fix. Only "inside" is gated; if a fix is far enough away to be
            // "outside" even with its accuracy buffer, it is accepted so EXIT alerts fire
            // even during poor GPS reception.
            val tooCoarse = current.accuracy > maxOf(shape.sizeMetres * ENTER_ACCURACY_FACTOR, ENTER_ACCURACY_FLOOR_M)
            if (inNow && wasInside != true && tooCoarse) {
                // Keep an "outside" seeded from the previous heartbeat. By the next one, this
                // coarse fix is the previous heartbeat and can't seed anything, so the sharper
                // fix would count as a first observation and the arrival would go unreported.
                if (wasInside == false) insideState[key] = false
                return@forEach
            }

            // A first look that could be wrong by more than the distance to the area can't say that
            // the person is outside: they may have been in it all along, and the next fix would be
            // reported as an arrival. Wait for one that can tell.
            if (wasInside == null && !inNow && metresOutside <= current.accuracy) return@forEach

            // An assignment switched back on reports the visit that is already happening;
            // a first-ever observation (restart, brand-new assignment) still seeds silently. One
            // whose schedule has started since the last look reports it too, if the user asked for that.
            val rules by lazy(LazyThreadSafetyMode.NONE) { fence.scheduleRules.toScheduleRules() }
            val pending = announceOnNextEvaluation.contains(key) ||
                (fence.reportAtStart && scheduleStart.isDue(key, rules, nowMs))
            // Someone who counts as inside only because this fix can't show that they left is not
            // reported as being there. The report waits for a fix that can tell.
            val canTell = !inNow || (metresOutside == 0.0 && !tooCoarse)
            val announce = pending && canTell
            // Commit this fence only after any notification succeeds. If that fails, the next
            // position reports this fence again, and the fences before it stay handled.
            fun commitDecision() {
                if (canTell) {
                    announceOnNextEvaluation -= key
                    scheduleStart.judged(key, nowMs)
                }
                insideState[key] = inNow
            }
            // First reliable observation for this fence+person: seed only - we don't
            // know where they came from, so neither entered nor exited can fire.
            if (wasInside == null && !announce) {
                commitDecision()
                return@forEach
            }

            val entered = wasInside == false && inNow
            val exited = wasInside == true && !inNow
            // Already inside when the assignment came back on or its schedule started: not a
            // crossing, so report "is inside" rather than claiming an arrival that never happened.
            val announceInside = announce && inNow && !entered

            val shouldNotify = when (fence.triggerOn) {
                "ENTER" -> entered || announceInside
                "EXIT" -> exited
                "BOTH" -> entered || exited || announceInside
                else -> false
            }
            // Only notify if the current time matches the assignment's schedule. An empty
            // schedule is active on all days, at all times.
            if (!shouldNotify || !SharingSchedule.isActive(rules)) {
                commitDecision()
                return@forEach
            }

            val cooldownKey = "$key:${if (exited) "exit" else "enter"}"
            val now = SystemClock.elapsedRealtime()
            val last = lastNotifiedAt[cooldownKey]
            if (last != null && now - last < COOLDOWN_MS) {
                commitDecision()
                return@forEach
            }

            val titleRes = when {
                exited -> R.string.notif_geofence_left_title
                entered -> R.string.notif_geofence_entered_title
                else -> R.string.notif_geofence_inside_title
            }
            val time = DisplayFormat.timeFormat().format(Date(current.positionTimeMs))
            // After a restart this came from the previous position. If the alert fails, the next look
            // must still know it, since this position is then the previous one.
            if (wasInside != null) insideState[key] = wasInside
            contactAlerts.show(
                source = "geofence/${fence.id}",
                tag = key,
                id = NOTIF_ID_GEOFENCE,
                icon = R.drawable.ic_notif_locapeer,
                title = context.getString(titleRes, current.displayName, fence.name),
                text = context.getString(R.string.notif_geofence_subtitle, time),
                personDeviceId = current.deviceId,
                personName = current.displayName
            )
            lastNotifiedAt[cooldownKey] = now
            commitDecision()
            // An "is inside" report follows a settings change or the clock, not a crossing, so the
            // peer's "you entered or exited a fence" alert would be false.
            //
            // The fence's name is the watcher's own label for that place ("Home", "Clinic"); it is
            // never shared with the tracked peer anywhere else. Tell them an alert fired, not what
            // the watcher calls the area. The name is sent empty rather than omitted: builds before
            // the unnamed-geofence string render a missing name as the literal "null", while
            // current builds treat blank as unnamed.
            if (!announceInside) contactAlerts.tellPeer(current.deviceId, type = "GEOFENCE", alertName = "")
        }
    }

    /**
     * Which side of the area [previous] puts the person on, for a first look after a restart. Null
     * when it is too old, or too coarse to tell: a coarse fix can't place anyone inside a smaller
     * area, and only one that is further away than it could be wrong places them outside.
     */
    private fun seedFrom(previous: HeartbeatEntity, current: HeartbeatEntity, shape: AreaShape): Boolean? {
        if (!GeoMath.canSeedFromPrevious(current.positionTimeMs, previous.positionTimeMs, SEED_MAX_GAP_MS)) return null
        val metresOutside = shape.metresOutside(previous.lat, previous.lng)
        return when {
            metresOutside == 0.0 && previous.accuracy <= shape.sizeMetres -> true
            metresOutside > previous.accuracy -> false
            else -> null
        }
    }

    /**
     * Drop this device's in-memory state (inside/outside + cooldowns) so a contact
     * removed and later re-added with the same pubkey starts from a clean seed instead
     * of inheriting pre-removal state - which would otherwise suppress their first
     * alert after re-add (the "first observation seeds only" rule would treat the
     * stale state as a real position and skip the transition). Called from
     * [com.locapeer.peer.PeerManager] on every removal path.
     */
    fun onPeerRemoved(deviceId: String) {
        insideState.keys.removeIf { it.endsWith(":$deviceId") }
        announceOnNextEvaluation.removeIf { it.endsWith(":$deviceId") }
        scheduleStart.forgetIf { it.endsWith(":$deviceId") }
        // Cooldown keys always carry the :enter/:exit suffix.
        lastNotifiedAt.keys.removeIf { it.endsWith(":$deviceId:enter") || it.endsWith(":$deviceId:exit") }
    }
}
