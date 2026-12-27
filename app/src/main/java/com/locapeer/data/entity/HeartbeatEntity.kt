package com.locapeer.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlin.math.abs

/** A send time this far past the time of receipt means that the sender's clock was ahead. */
private const val CLOCK_AHEAD_MS = 2 * 60_000L
/** A send time this close to the time of receipt means that the sender's clock is right. */
private const val CLOCK_RIGHT_MS = 60_000L

@Entity(
    tableName = "heartbeats",
    // (deviceId, timestamp) serves the per-contact lookups (duplicate check, latest position,
    // day history) and plain deviceId filters alike; timestamp alone serves retention deletes.
    // (status, deviceId, timestamp) is the covering index for the latest-accepted-reading-per-
    // contact query (LATEST_HEARTBEAT_PER_DEVICE_SQL): without it that query reads every stored
    // heartbeat row on every ping.
    indices = [
        Index("deviceId", "timestamp"),
        Index("timestamp"),
        Index("status", "deviceId", "timestamp")
    ]
)
data class HeartbeatEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val deviceId: String,
    val displayName: String,
    val timestamp: Long,
    val lat: Double,
    val lng: Double,
    val accuracy: Float,
    val battery: Int,
    val motionState: String,
    val isSos: Boolean = false,
    val receivedAt: Long = System.currentTimeMillis(),
    /** Hex colour string the sender chose for their map pin. Empty = use auto colour. */
    val pinColor: String = "",
    /** The emoji the sender chose for their map pin. Empty = the initial of their name. */
    @ColumnInfo(defaultValue = "") val pinEmoji: String = "",
    /** Speed in m/s from GPS. 0 when stationary or unavailable. */
    val speed: Float = 0f,
    /** Bearing in degrees (0-360) from GPS. 0 when stationary or unavailable. */
    val bearing: Float = 0f,
    /** Altitude in metres from GPS. 0 when unavailable. */
    val altitude: Double = 0.0,
    /** Sender's heartbeat interval in seconds when this ping was sent. */
    val expectedIntervalSeconds: Long,
    /**
     * UTC epoch millis at which the provider captured the fix. [timestamp] is the moment
     * the attempt was ingested, which can differ by up to [fixAgeSeconds]. 0 on rows
     * written before v18, where the capture time was not recorded.
     */
    val capturedAt: Long = 0L,
    /**
     * The device's UTC offset in minutes at [capturedAt], so the stored UTC instant can be
     * rendered in the wall-clock time the wearer actually saw.
     */
    val capturedAtOffsetMinutes: Int = 0,
    /** Provider that produced the fix (e.g. "gps", "network", "fused"); empty if unknown. */
    val source: String = "",
    /** receivedAt - capturedAt in seconds. How old the fix already was when it arrived. */
    val fixAgeSeconds: Long = 0L,
    /**
     * [ReadingStatus.dbValue] assigned at ingest. Received peer heartbeats are always
     * accepted; only this device's own attempts can be rejected.
     */
    val status: String = ReadingStatus.ACCEPTED.dbValue,
    /** [RejectReason.code] when [status] is rejected, null otherwise. */
    val rejectReason: String? = null
) {
    /** True when this reading passed the sharing quality gate. */
    val isAccepted: Boolean get() = status == ReadingStatus.ACCEPTED.dbValue

    /** When the person was at this position, as far as known: [timestamp] is when it was sent. */
    val positionTimeMs: Long get() = if (capturedAt > 0L) capturedAt else timestamp

    /**
     * Whether this was sent before [other], from the same contact. The sender's clock decides, unless
     * it ran ahead for one of the two and was right for the other: until it had caught up with the time
     * that one claims, everything since would count as older. It was sent by the time it was received.
     */
    fun isSentBefore(other: HeartbeatEntity): Boolean {
        val sentBy = if (clockWasAhead && other.clockWasRight) receivedAt else timestamp
        val otherSentBy = if (other.clockWasAhead && clockWasRight) other.receivedAt else other.timestamp
        return sentBy < otherSentBy
    }

    private val clockWasAhead: Boolean get() = timestamp - receivedAt > CLOCK_AHEAD_MS
    private val clockWasRight: Boolean get() = abs(timestamp - receivedAt) <= CLOCK_RIGHT_MS

    /** The parsed reject reason, or null for an accepted/legacy row. */
    val parsedRejectReason: RejectReason? get() = RejectReason.fromCode(rejectReason)
}
