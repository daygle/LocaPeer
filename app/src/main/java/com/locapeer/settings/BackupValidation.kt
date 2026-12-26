package com.locapeer.settings

import com.locapeer.data.entity.GeofenceAnnouncementEntity
import com.locapeer.data.entity.PROXIMITY_RADIUS_CHOICES
import com.locapeer.data.entity.PeerEntity
import com.locapeer.data.entity.PrecisionMode
import com.locapeer.data.entity.ProximityAlertEntity
import com.locapeer.geofence.GeofenceColor
import com.locapeer.geofence.MAX_AREA_RADIUS_M
import com.locapeer.geofence.MIN_AREA_RADIUS_M
import com.locapeer.geofence.areaRadiusMetres
import com.locapeer.sharing.ScheduleRule
import com.locapeer.sharing.toSharingRules
import com.locapeer.util.GeoMath
import com.locapeer.util.GeofencePolygon
import kotlinx.serialization.json.Json
import java.util.Locale

/**
 * Validation and normalisation for values read out of a backup file.
 *
 * A backup is untrusted input: it can be hand-edited, produced by another app version, or
 * corrupted in transit. Restore writes those values straight into Room, so impossible ones
 * (a fence with a negative radius, a contact with a made-up role, schedule JSON that would
 * throw inside the alert engine) have to be rejected or normalised here rather than left to
 * fail somewhere without a user-visible error.
 */
internal object BackupValidation {

    private const val MAX_ID_CHARS = 128
    private const val MAX_NAME_CHARS = 100
    /** Schedule rules are a handful of entries; anything larger is not a real schedule. */
    private const val MAX_SCHEDULE_JSON_CHARS = 8_192

    /**
     * Longest temporary share a restore may start, from now. The picker's longest chip is
     * "until tomorrow 8am" (at most ~32 hours away), so 48 hours covers any clock offset.
     */
    const val MAX_TEMP_SHARE_SECONDS = 48L * 60 * 60

    private const val TRIGGER_ENTER = "ENTER"
    private const val TRIGGER_EXIT = "EXIT"
    private const val TRIGGER_BOTH = "BOTH"
    private val TRIGGERS = setOf(TRIGGER_ENTER, TRIGGER_EXIT, TRIGGER_BOTH)
    private val PUBKEY_REGEX = Regex("^[0-9a-f]{64}$")
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * An area that can actually be evaluated, with trimmed id/name. Returns null for anything
     * the geofence engine could not use: non-finite or out-of-range coordinates (which would
     * make every distance meaningless) and a circle radius outside the editor's range (a zero or
     * negative radius can never contain anyone, an enormous one contains everyone).
     */
    fun geofence(backup: GeofenceBackup): GeofenceBackup? {
        val id = backup.id.trim()
        if (id.isEmpty() || id.length > MAX_ID_CHARS) return null
        if (!backup.lat.isFinite() || backup.lat !in -90.0..90.0) return null
        if (!backup.lng.isFinite() || backup.lng !in -180.0..180.0) return null
        // A polygon must be a usable ring. An invalid one would make the engine fall
        // back to a circle around its centroid, silently changing the area the user
        // drew, so the whole fence is rejected instead.
        val ring = backup.polygon?.let { GeofencePolygon.decode(it) }
        if (backup.polygon != null && ring == null) return null
        val normalized = if (ring != null) {
            val (lat, lng) = GeoMath.ringCentroid(ring)
            backup.copy(
                id = id,
                name = backup.name.trim().take(MAX_NAME_CHARS),
                lat = lat,
                lng = lng,
                radiusMetres = areaRadiusMetres(GeoMath.ringBoundingRadiusMetres(ring)),
                polygon = GeofencePolygon.encode(ring)
            )
        } else {
            // A polygon's radius is derived from its ring; only a circle's own radius is checked.
            if (backup.radiusMetres !in MIN_AREA_RADIUS_M..MAX_AREA_RADIUS_M) return null
            backup.copy(id = id, name = backup.name.trim().take(MAX_NAME_CHARS), polygon = null)
        }
        return normalized.copy(color = GeofenceColor.fromId(backup.color).id)
    }

    /**
     * An assignment whose area exists and whose contact is a real pubkey. [knownGeofenceIds]
     * must include both restored and already-present areas, since restore merges rather than
     * replaces. Returns null for orphans, malformed device ids, and unknown triggers - the
     * engine treats an unknown trigger as "never notify", so keeping it would silently
     * disable the fence.
     */
    fun assignment(
        backup: GeofenceAssignmentBackup,
        knownGeofenceIds: Set<String>
    ): GeofenceAssignmentBackup? {
        val id = backup.id.trim()
        val geofenceId = backup.geofenceId.trim()
        val trackedDeviceId = backup.trackedDeviceId.trim().lowercase(Locale.ROOT)
        if (id.isEmpty() || id.length > MAX_ID_CHARS) return null
        if (geofenceId !in knownGeofenceIds) return null
        if (!PUBKEY_REGEX.matches(trackedDeviceId)) return null
        val triggerOn = backup.triggerOn.trim().uppercase(Locale.ROOT)
        if (triggerOn !in TRIGGERS) return null
        return backup.copy(
            id = id,
            geofenceId = geofenceId,
            trackedDeviceId = trackedDeviceId,
            triggerOn = triggerOn,
            scheduleRules = scheduleRules(backup.scheduleRules)
        )
    }

    /** An arrival announcement for an area and a contact that both exist, or null. */
    fun announcement(
        backup: GeofenceAnnouncementBackup,
        knownGeofenceIds: Set<String>,
        knownPeerIds: Set<String>
    ): GeofenceAnnouncementEntity? {
        val geofenceId = backup.geofenceId.trim()
        val recipient = backup.recipientDeviceId.trim().lowercase(Locale.ROOT)
        val triggerOn = backup.triggerOn.trim().uppercase(Locale.ROOT)
        if (geofenceId !in knownGeofenceIds || recipient !in knownPeerIds || triggerOn !in TRIGGERS) return null
        // Like a sharing schedule, an unreadable one stays closed: it says when others may be told.
        return GeofenceAnnouncementEntity(
            geofenceId, recipient, triggerOn, json.encodeToString(backup.scheduleRules.toSharingRules())
        )
    }

    /**
     * A restored contact's proximity alert. The radius lands on one the contact settings offer: the
     * slider would show any other as 100 m. It rounds down, so an alert never reaches further than
     * the file asked.
     */
    fun proximityAlert(backup: ProximityAlertBackup, peerDeviceId: String) = ProximityAlertEntity(
        peerDeviceId = peerDeviceId,
        radiusMetres = choiceAtMost(PROXIMITY_RADIUS_CHOICES, backup.radiusMetres),
        active = backup.active,
        scheduleRules = scheduleRules(backup.scheduleRules),
        reportAtStart = backup.reportAtStart
    )

    /**
     * Display name for a restored contact: trimmed and bounded like one typed in the app, so a
     * file cannot store a huge name that every contact list and notification would carry.
     */
    fun contactName(raw: String): String = raw.trim().take(MAX_NAME_CHARS)

    /**
     * Relay URL to store for a restored contact, in the form the relay client keys on. The file's
     * URL wins when the client can open it. Otherwise the relay the contact is already reached on
     * is kept: restoring over a working contact must not erase it, which is the same rule an
     * accepted request applies (see `resolvedPeerRelayUrl`). Empty only when neither is usable -
     * "no direct relay", never a URL that can never connect.
     */
    fun contactRelayUrl(raw: String, existingRelay: String?): String =
        com.locapeer.invite.resolvedPeerRelayUrl(raw, existingRelay)

    /**
     * Sharing precision for a restored contact. An unrecognised value falls back to SUBURB
     * (the coarser mode) rather than EXACT: a corrupted or forward-versioned backup must not
     * upgrade a contact from suburb-level to exact coordinates.
     */
    fun precisionMode(raw: String): String = when (raw.trim().uppercase(Locale.ROOT)) {
        PrecisionMode.EXACT.name -> PrecisionMode.EXACT.name
        else -> PrecisionMode.SUBURB.name
    }

    /**
     * Location role for a restored contact. An unrecognised value becomes NONE (messaging
     * only), so a corrupt role can never grant location sharing the user did not configure.
     */
    fun locationRole(raw: String, locallySupervised: Boolean = false): String {
        val role = when (val normalized = raw.trim().uppercase(Locale.ROOT)) {
            PeerEntity.ROLE_NONE,
            PeerEntity.ROLE_RECEIVE,
            PeerEntity.ROLE_SEND,
            PeerEntity.ROLE_SEND_RECEIVE -> normalized
            else -> PeerEntity.ROLE_NONE
        }
        // The local approval grants receive capability even if an older backup lacks it.
        return if (locallySupervised) PeerEntity.roleWithReceive(role) else role
    }

    /**
     * Role for a restored contact on a device that may be supervised. Only the current device's
     * settings and peer row ([existingRole]) decide who receives its location while it is: a file
     * must neither take that from the supervisor, nor give it to a contact who doesn't have it,
     * since adding a contact needs the supervisor's approval.
     */
    fun restoredRole(
        fileRole: String,
        existingRole: String?,
        supervisionActive: Boolean,
        activeSupervisor: Boolean,
    ): String {
        if (!supervisionActive) return fileRole
        val alreadySends = existingRole == PeerEntity.ROLE_SEND || existingRole == PeerEntity.ROLE_SEND_RECEIVE
        return when {
            activeSupervisor && alreadySends -> PeerEntity.roleWithSend(fileRole)
            activeSupervisor || alreadySends -> fileRole
            else -> PeerEntity.roleWithoutSend(fileRole)
        }
    }

    /** The fixed map start point, or null unless the file holds both coordinates and they are on Earth. */
    fun mapFixedLocation(lat: Double?, lng: Double?): Pair<Double, Double>? =
        if (lat != null && lng != null && lat in -90.0..90.0 && lng in -180.0..180.0) lat to lng else null

    /**
     * Retention days for a restored contact, kept exactly as written, like the local retention
     * (see [settings]). 0, and any negative value, means "keep forever". A shorter value would
     * let the cleanup delete that contact's history earlier than the backup asked.
     */
    fun retentionDays(raw: Int): Int = raw.coerceAtLeast(0)

    /**
     * A restored contact's added or archived time, never later than now. Requests from a contact
     * that are older than the contact are ignored, so a time in the future (a wrong clock, an edited
     * file) would ignore everything they ask until that day.
     */
    fun pastTime(rawMs: Long, nowMs: Long): Long = rawMs.coerceAtMost(nowMs)

    /**
     * End of a restored temporary share, in epoch seconds: null when the field is absent, the
     * share is already over, or the end is further away than [MAX_TEMP_SHARE_SECONDS]. A file
     * must not be able to start a share that never ends.
     */
    fun temporaryShareEnd(raw: Long?, nowMs: Long): Long? {
        if (raw == null) return null
        val nowSec = nowMs / 1000L
        return raw.takeIf { it > nowSec && it <= nowSec + MAX_TEMP_SHARE_SECONDS }
    }

    /**
     * Sharing configuration for a restored contact, normalised field by field. In particular
     * [SharingConfigBackup.isMySupervised] never comes from the file: that flag is the result of
     * a two-sided approval handshake, so a file must not be able to claim it (the claim skips
     * the approval dialogs on that path). [locallySupervised] keeps a relationship this device
     * already approved: the merge must not revoke it behind the other device's back, and its
     * forced missed-update alert stays on while it lasts.
     */
    fun sharingConfig(
        backup: SharingConfigBackup,
        nowMs: Long,
        locallySupervised: Boolean = false
    ): SharingConfigBackup = backup.copy(
        precisionMode = precisionMode(backup.precisionMode),
        // The backup reader already caps the file. The editor permits more rules
        // than the local alert limit, so never discard a long sharing schedule.
        scheduleRulesJson = json.encodeToString(backup.scheduleRulesJson.toSharingRules()),
        isMySupervised = locallySupervised,
        notifyOnMissedHeartbeat = backup.notifyOnMissedHeartbeat || locallySupervised,
        retentionDaysLocation = retentionDays(backup.retentionDaysLocation),
        retentionDaysMessages = retentionDays(backup.retentionDaysMessages),
        temporaryShareEndsAtEpochSeconds = if (backup.sharingEnabled) {
            temporaryShareEnd(backup.temporaryShareEndsAtEpochSeconds, nowMs)
        } else null
    )

    /**
     * Schedule rules re-encoded from [raw], or "[]" (always active) when the field is not a
     * readable rule list. Schedule JSON is parsed inside the geofence and proximity engines,
     * so a malformed restored value must not reach them.
     */
    fun scheduleRules(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return "[]"
        if (text.length > MAX_SCHEDULE_JSON_CHARS) return "[]"
        return try {
            val rules = json.decodeFromString(kotlinx.serialization.builtins.ListSerializer(ScheduleRule.serializer()), text)
            json.encodeToString(kotlinx.serialization.builtins.ListSerializer(ScheduleRule.serializer()), rules)
        } catch (_: Exception) {
            "[]"
        }
    }

    /** Cadence bounds in minutes, as the update-cadence dialog offers them. */
    private val STATIONARY_MINUTES = 5..60
    private val WALKING_MINUTES = 1..15
    private val RUNNING_MINUTES = 1..10
    private val CYCLING_MINUTES = 1..10
    private val DRIVING_MINUTES = 1..10
    private val LOW_BATTERY_MINUTES = 15..120

    /** Farthest value the distance and accuracy filter sliders offer, in metres. */
    private const val MAX_FILTER_METRES = 500

    /** Grace periods the Security screen offers, longest last. */
    private val APP_LOCK_TIMEOUT_CHOICES = listOf(0, 30, 60, 300)

    /** Last minute of a day, for the quiet-hours pickers. */
    private const val MAX_MINUTE_OF_DAY = 1439

    /**
     * The Settings section of a restore, normalised field by field.
     *
     * Every one of these settings is written by a manual editor with a fixed set of choices,
     * and these are those choices. A file must land in the same set, because a value outside
     * it is mislabelled on screen or acted on in a way the user cannot see: the app-lock row
     * shows anything but 0, 30 or 60 as five minutes. Retention is the exception. It is kept
     * exactly as written, because rounding a 60-day backup down to 30 lets the retention
     * worker delete history the backup said to keep; the selector shows the real value instead
     * (see [com.locapeer.ui.components.RetentionSelector]). The app-lock grace period rounds
     * down, where a shorter delay is the safer default.
     */
    fun settings(backup: SettingsBackup): SettingsBackup {
        val navIds = normalizedNavTabIds(backup.navTabIds)
        return backup.copy(
            navTabIds = navIds,
            startRoute = normalizeStartRoute(backup.startRoute, navIds),
            mapStartingPoint = backup.mapStartingPoint?.let(::normalizeMapStartingPoint),
            stationaryIntervalMinutes = backup.stationaryIntervalMinutes.coerceIn(STATIONARY_MINUTES),
            walkingIntervalMinutes = backup.walkingIntervalMinutes.coerceIn(WALKING_MINUTES),
            runningIntervalMinutes = backup.runningIntervalMinutes.coerceIn(RUNNING_MINUTES),
            cyclingIntervalMinutes = backup.cyclingIntervalMinutes.coerceIn(CYCLING_MINUTES),
            drivingIntervalMinutes = backup.drivingIntervalMinutes.coerceIn(DRIVING_MINUTES),
            lowBatteryIntervalMinutes = backup.lowBatteryIntervalMinutes.coerceIn(LOW_BATTERY_MINUTES),
            localLocationRetentionDays = localRetentionDays(backup.localLocationRetentionDays),
            localMessageRetentionDays = localRetentionDays(backup.localMessageRetentionDays),
            historyMinDistanceMeters = filterMetres(backup.historyMinDistanceMeters),
            historyMaxAccuracyMeters = filterMetres(backup.historyMaxAccuracyMeters),
            sendMaxAccuracyMeters = filterMetres(backup.sendMaxAccuracyMeters),
            appLockTimeoutSeconds = backup.appLockTimeoutSeconds
                ?.let { choiceAtMost(APP_LOCK_TIMEOUT_CHOICES, it) },
            quietStartMinute = backup.quietStartMinute?.coerceIn(0, MAX_MINUTE_OF_DAY),
            quietEndMinute = backup.quietEndMinute?.coerceIn(0, MAX_MINUTE_OF_DAY)
        )
    }

    private fun filterMetres(raw: Int): Int = raw.coerceIn(0, MAX_FILTER_METRES)

    /**
     * A restored retention, kept exactly as written: a shorter one would let the retention
     * worker delete history earlier than the backup asked. A negative value means "keep
     * forever", which is the same as 0.
     */
    private fun localRetentionDays(raw: Int): Int = raw.coerceAtLeast(0)

    /** The largest choice not above [raw], or the first choice when [raw] is below all of them. */
    private fun choiceAtMost(choices: List<Int>, raw: Int): Int =
        choices.lastOrNull { it <= raw } ?: choices.first()
}
