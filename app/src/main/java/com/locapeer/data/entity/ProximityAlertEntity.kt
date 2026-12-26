package com.locapeer.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/** The radii the contact settings offer for a proximity alert, in metres. */
val PROXIMITY_RADIUS_CHOICES = listOf(100, 250, 500, 1000, 2000, 5000, 10000)

@Entity(tableName = "proximity_alerts")
data class ProximityAlertEntity(
    @PrimaryKey val peerDeviceId: String,
    val radiusMetres: Int = 500,
    val active: Boolean = true,
    val scheduleRules: String = "[]",
    /** Whether a contact who is already there when the schedule starts is reported then. */
    @ColumnInfo(defaultValue = "0") val reportAtStart: Boolean = false
)
