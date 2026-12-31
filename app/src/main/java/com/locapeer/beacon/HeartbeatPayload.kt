package com.locapeer.beacon

import com.locapeer.data.entity.HeartbeatEntity
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@Serializable
data class HeartbeatPayload(
    val deviceId: String,
    val displayName: String,
    val timestamp: String,
    val lat: Double,
    val lng: Double,
    val accuracy: Float,
    val battery: Int,
    val motionState: String,
    val isSos: Boolean = false,
    /** Hex colour string chosen by the sender for their map pin (e.g. "#1565C0"). Empty = auto. */
    val pinColor: String = "",
    /** The emoji the sender chose for their map pin. Empty, and absent from older senders = their initial. */
    val pinEmoji: String = "",
    /** Speed in m/s from GPS. 0 when stationary or unavailable. */
    val speed: Float = 0f,
    /** Bearing in degrees (0-360) from GPS. 0 when stationary or unavailable. */
    val bearing: Float = 0f,
    /** Altitude in metres from GPS. 0 when unavailable. */
    val altitude: Double = 0.0,
    /**
     * The sender's current heartbeat interval in seconds (SOS/battery/motion aware),
     * so receivers know exactly when the next beat is due instead of guessing from
     * their own settings.
     */
    val expectedIntervalSeconds: Long,
    /**
     * True for a live-only pulse: an extra update sent to a contact watching live, between
     * the sender's normal-cadence heartbeats. Receivers keep only the latest such point per
     * contact, so a watched stretch doesn't fill history with a point every few seconds.
     * Absent (false) from older senders and on every cadence heartbeat.
     */
    val live: Boolean = false,
    /**
     * Set when sending to this recipient stops on purpose before the next heartbeat is due
     * (outside the sender's schedule): the epoch ms it resumes, or
     * [com.locapeer.sharing.SharingSchedule.QUIET_INDEFINITELY]. 0 (and absent, from older
     * senders) means updates continue. Lets the recipient hold back a missed-update alert.
     */
    val quietUntilMs: Long = 0L,
    /**
     * How old the position already was when this heartbeat was sent, in seconds. [timestamp] is
     * the send time, so without this a moving contact's older fix would read as current. 0 for a
     * device at rest, whose held fix still describes where it is, and absent from older senders.
     */
    val positionAgeSeconds: Long = 0L,
    /**
     * Where the sender passed since the last regular heartbeat (see [TrailRecorder]), oldest first.
     * History only: it draws the way here and raises no alert. Absent on a straight way, from older
     * senders, and for a contact who gets only the approximate area.
     */
    val trail: List<TrailPoint> = emptyList()
)

/** One position of [HeartbeatPayload.trail]. Short names, since one heartbeat can carry many. */
@Serializable
data class TrailPoint(
    /** How long before [HeartbeatPayload.timestamp] the sender was there, in seconds. */
    @SerialName("t") val ageSeconds: Long,
    val lat: Double,
    val lng: Double,
    @SerialName("a") val accuracy: Float,
    /** Speed in m/s. */
    @SerialName("s") val speed: Float = 0f,
    /** Bearing in degrees. */
    @SerialName("b") val bearing: Float = 0f,
    /** Null = the same as [HeartbeatPayload.motionState]. */
    @SerialName("m") val motionState: String? = null,
)

/** [row] as part of a heartbeat sent at [sentAtMs] in [motionState], rounded to what a map can show. */
internal fun trailPoint(row: HeartbeatEntity, sentAtMs: Long, motionState: String) = TrailPoint(
    ageSeconds = ((sentAtMs - row.timestamp) / 1000.0).roundToLong(),
    // About a metre.
    lat = (row.lat * 1e5).roundToLong() / 1e5,
    lng = (row.lng * 1e5).roundToLong() / 1e5,
    accuracy = row.accuracy.roundToInt().toFloat(),
    speed = (row.speed * 10).roundToInt() / 10f,
    bearing = row.bearing.roundToInt().toFloat(),
    motionState = row.motionState.takeIf { it != motionState },
)
