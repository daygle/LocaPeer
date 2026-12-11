package com.locapeer.settings

import com.locapeer.data.entity.PeerEntity
import com.locapeer.data.entity.PrecisionMode
import com.locapeer.sharing.ScheduleRule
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

    /** Same boundaries the geofence editor enforces, so a restored area behaves like one drawn in the app. */
    const val MIN_GEOFENCE_RADIUS_M = 50
    const val MAX_GEOFENCE_RADIUS_M = 50_000

    private const val MAX_ID_CHARS = 128
    private const val MAX_NAME_CHARS = 100
    /** Schedule rules are a handful of entries; anything larger is not a real schedule. */
    private const val MAX_SCHEDULE_JSON_CHARS = 8_192

    /**
     * Longest retention a restored contact may keep. The picker offers far less (the longest
     * choice is 90 days), so this only bounds absurd values from a hand-edited file.
     */
    const val MAX_RETENTION_DAYS = 3650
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
     * make every distance meaningless) and a radius outside the editor's range (a zero or
     * negative radius can never contain anyone, an enormous one contains everyone).
     */
    fun geofence(backup: GeofenceBackup): GeofenceBackup? {
        val id = backup.id.trim()
        if (id.isEmpty() || id.length > MAX_ID_CHARS) return null
        if (!backup.lat.isFinite() || backup.lat !in -90.0..90.0) return null
        if (!backup.lng.isFinite() || backup.lng !in -180.0..180.0) return null
        if (backup.radiusMetres !in MIN_GEOFENCE_RADIUS_M..MAX_GEOFENCE_RADIUS_M) return null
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
                radiusMetres = GeoMath.ringBoundingRadiusMetres(ring)
                    .toInt()
                    .coerceIn(MIN_GEOFENCE_RADIUS_M, MAX_GEOFENCE_RADIUS_M),
                polygon = GeofencePolygon.encode(ring)
            )
        } else {
            backup.copy(id = id, name = backup.name.trim().take(MAX_NAME_CHARS), polygon = null)
        }
        return normalized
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
     * Retention days for a restored contact: 0 (keep forever) up to [MAX_RETENTION_DAYS]. A
     * negative value would read as "off", and an absurd one would keep this device's history
     * far longer than any choice the picker offers.
     */
    fun retentionDays(raw: Int): Int = raw.coerceIn(0, MAX_RETENTION_DAYS)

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
        scheduleRulesJson = scheduleRules(backup.scheduleRulesJson),
        isMySupervised = locallySupervised,
        notifyOnMissedHeartbeat = backup.notifyOnMissedHeartbeat || locallySupervised,
        retentionDaysLocation = retentionDays(backup.retentionDaysLocation),
        retentionDaysMessages = retentionDays(backup.retentionDaysMessages),
        temporaryShareEndsAtEpochSeconds = temporaryShareEnd(
            backup.temporaryShareEndsAtEpochSeconds,
            nowMs
        )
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
}
