package com.locapeer.data.entity

import androidx.room.Entity
import androidx.room.Index

/**
 * Tells one contact when *this* device's user arrives at or leaves a [GeofenceEntity] area: the
 * opposite direction to [GeofenceAssignmentEntity], which watches a contact. One row per area and
 * contact; no rows for an area means nobody is told about it.
 */
@Entity(
    tableName = "geofence_announcements",
    primaryKeys = ["geofenceId", "recipientDeviceId"],
    indices = [Index(value = ["recipientDeviceId"])]
)
data class GeofenceAnnouncementEntity(
    val geofenceId: String,
    val recipientDeviceId: String,
    /** ENTER, EXIT, or BOTH */
    val triggerOn: String,
    val scheduleRules: String = "[]"
)
