package com.locapeer.settings

import com.locapeer.data.entity.PeerEntity
import com.locapeer.data.entity.PrecisionMode
import com.locapeer.sharing.ScheduleRule
import com.locapeer.util.GeofencePolygon
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupValidationTest {

    private fun area(
        id: String = "g1",
        name: String = "Home",
        lat: Double = 51.5,
        lng: Double = -0.1,
        radius: Int = 150,
        polygon: String? = null
    ) = GeofenceBackup(id, name, lat, lng, radius, polygon)

    private fun assignment(
        id: String = "a1",
        geofenceId: String = "g1",
        trackedDeviceId: String = "b".repeat(64),
        triggerOn: String = "BOTH",
        scheduleRules: String = "[]"
    ) = GeofenceAssignmentBackup(id, geofenceId, trackedDeviceId, triggerOn, true, scheduleRules)

    @Test
    fun `valid area is kept with trimmed id and name`() {
        val out = BackupValidation.geofence(area(id = " g1 ", name = "  Home  "))
        assertNotNull(out)
        assertEquals("g1", out!!.id)
        assertEquals("Home", out.name)
    }

    @Test
    fun `area with impossible coordinates or radius is dropped`() {
        assertNull(BackupValidation.geofence(area(lat = 91.0)))
        assertNull(BackupValidation.geofence(area(lat = -90.5)))
        assertNull(BackupValidation.geofence(area(lng = 180.1)))
        assertNull(BackupValidation.geofence(area(lat = Double.NaN)))
        assertNull(BackupValidation.geofence(area(radius = 0)))
        assertNull(BackupValidation.geofence(area(radius = -500)))
        assertNull(BackupValidation.geofence(area(radius = 50_001)))
        assertNotNull(BackupValidation.geofence(area(radius = 50)))
        assertNotNull(BackupValidation.geofence(area(radius = 50_000)))
        assertNull(BackupValidation.geofence(area(id = "   ")))
    }

    @Test
    fun `polygon area is normalised to its centroid and bounding radius`() {
        val ring = "0.0,0.0;0.0,0.01;0.01,0.01;0.01,0.0"
        val out = BackupValidation.geofence(area(lat = 0.0, lng = 0.0, polygon = ring))
        assertNotNull(out)
        assertEquals(0.005, out!!.lat, 1e-9)
        assertEquals(0.005, out.lng, 1e-9)
        assertTrue(out.radiusMetres in 50..50_000)
        assertEquals(GeofencePolygon.encode(GeofencePolygon.decode(ring)!!), out.polygon)
    }

    @Test
    fun `invalid polygon is dropped rather than becoming a circle`() {
        assertNull(BackupValidation.geofence(area(polygon = "0,0;0,1")))
        assertNull(BackupValidation.geofence(area(polygon = "0,0;1,1;1,0;0,1")))
        assertNull(BackupValidation.geofence(area(polygon = "junk")))
    }

    @Test
    fun `assignment needs an existing area and a real pubkey`() {
        val known = setOf("g1")
        assertNotNull(BackupValidation.assignment(assignment(), known))
        assertNull(BackupValidation.assignment(assignment(geofenceId = "missing"), known))
        assertNull(BackupValidation.assignment(assignment(trackedDeviceId = "not-a-key"), known))
        assertNull(BackupValidation.assignment(assignment(trackedDeviceId = "b".repeat(65)), known))
    }

    @Test
    fun `trigger and device id are normalised, unknown trigger is dropped`() {
        val out = BackupValidation.assignment(
            assignment(triggerOn = " both ", trackedDeviceId = "B".repeat(64)),
            setOf("g1")
        )
        assertNotNull(out)
        assertEquals("BOTH", out!!.triggerOn)
        assertEquals("b".repeat(64), out.trackedDeviceId)
        assertNull(BackupValidation.assignment(assignment(triggerOn = "ALWAYS"), setOf("g1")))
    }

    @Test
    fun `malformed schedule json becomes always-active`() {
        assertEquals("[]", BackupValidation.scheduleRules("{not json"))
        assertEquals("[]", BackupValidation.scheduleRules(null))
        assertEquals("[]", BackupValidation.scheduleRules(""))
        // A readable rule list survives (re-encoded), so real schedules are not discarded.
        val encoded = BackupValidation.scheduleRules(
            """[{"id":"r1","label":"Work","days":30,"startMinute":60,"endMinute":120}]"""
        )
        val rules = Json.decodeFromString(
            kotlinx.serialization.builtins.ListSerializer(ScheduleRule.serializer()),
            encoded
        )
        assertEquals(1, rules.size)
        assertEquals(30, rules.single().days)
    }

    @Test
    fun `unknown precision falls back to the coarser suburb mode`() {
        assertEquals(PrecisionMode.EXACT.name, BackupValidation.precisionMode("exact"))
        assertEquals(PrecisionMode.SUBURB.name, BackupValidation.precisionMode("SUBURB"))
        assertEquals(PrecisionMode.SUBURB.name, BackupValidation.precisionMode("SOMETHING_NEW"))
        assertEquals(PrecisionMode.SUBURB.name, BackupValidation.precisionMode(""))
    }

    @Test
    fun `unknown location role grants no sharing`() {
        assertEquals(PeerEntity.ROLE_SEND_RECEIVE, BackupValidation.locationRole("send_receive"))
        assertEquals(PeerEntity.ROLE_NONE, BackupValidation.locationRole("ADMIN"))
        assertEquals(PeerEntity.ROLE_NONE, BackupValidation.locationRole(""))
    }

    @Test
    fun `restoring an older role preserves the receive capability of a supervised contact`() {
        assertEquals(PeerEntity.ROLE_RECEIVE, BackupValidation.locationRole("NONE", locallySupervised = true))
        assertEquals(PeerEntity.ROLE_SEND_RECEIVE, BackupValidation.locationRole("SEND", locallySupervised = true))
        assertEquals(PeerEntity.ROLE_SEND, BackupValidation.locationRole("SEND"))
    }

    private fun sharingConfig(
        isMySupervised: Boolean = true,
        retentionLocation: Int = 30,
        retentionMessages: Int = 0,
        tempEnd: Long? = null,
        notify: Boolean = true
    ) = SharingConfigBackup(
        sharingEnabled = true,
        precisionMode = "EXACT",
        scheduleRulesJson = "[]",
        isSosContact = false,
        retentionDaysLocation = retentionLocation,
        retentionDaysMessages = retentionMessages,
        isMySupervised = isMySupervised,
        notifyOnMissedHeartbeat = notify,
        temporaryShareEndsAtEpochSeconds = tempEnd
    )

    @Test
    fun `restore never applies the supervised claim from a file`() {
        val out = BackupValidation.sharingConfig(
            sharingConfig(isMySupervised = true), 1_700_000_000_000L
        )
        assertFalse(out.isMySupervised)
        // The rest of the contact's own choices still come back.
        assertTrue(out.notifyOnMissedHeartbeat)
    }

    @Test
    fun `a locally approved supervision survives a restore`() {
        val out = BackupValidation.sharingConfig(
            sharingConfig(isMySupervised = false, notify = false),
            1_700_000_000_000L,
            locallySupervised = true
        )
        assertTrue(out.isMySupervised)
        // The forced missed-update alert belongs to that relationship, so it stays on.
        assertTrue(out.notifyOnMissedHeartbeat)
    }

    @Test
    fun `a contact this device does not supervise stays unsupervised`() {
        assertFalse(
            BackupValidation.sharingConfig(
                sharingConfig(isMySupervised = true), 1_700_000_000_000L, locallySupervised = false
            ).isMySupervised
        )
    }

    @Test
    fun `retention days are clamped to a real choice`() {
        assertEquals(0, BackupValidation.retentionDays(-30))
        assertEquals(30, BackupValidation.retentionDays(30))
        assertEquals(BackupValidation.MAX_RETENTION_DAYS, BackupValidation.retentionDays(Int.MAX_VALUE))
    }

    @Test
    fun `temporary share end is kept only inside the window`() {
        val nowMs = 1_700_000_000_000L
        val nowSec = nowMs / 1000L
        assertNull(BackupValidation.temporaryShareEnd(null, nowMs))
        assertNull(BackupValidation.temporaryShareEnd(nowSec - 1, nowMs))
        assertEquals(
            nowSec + 3600L,
            BackupValidation.temporaryShareEnd(nowSec + 3600L, nowMs)!!
        )
        assertNull(
            BackupValidation.temporaryShareEnd(nowSec + BackupValidation.MAX_TEMP_SHARE_SECONDS + 1, nowMs)
        )
        assertNull(BackupValidation.temporaryShareEnd(Long.MAX_VALUE, nowMs))
    }

    @Test
    fun `restored contact keeps only settings the picker can produce`() {
        val out = BackupValidation.sharingConfig(
            sharingConfig(retentionLocation = 100_000, retentionMessages = -5, tempEnd = 1L),
            1_700_000_000_000L
        )
        assertEquals(BackupValidation.MAX_RETENTION_DAYS, out.retentionDaysLocation)
        assertEquals(0, out.retentionDaysMessages)
        assertNull(out.temporaryShareEndsAtEpochSeconds)
    }
}
