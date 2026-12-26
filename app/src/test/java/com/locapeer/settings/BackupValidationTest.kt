package com.locapeer.settings

import com.locapeer.data.entity.PeerEntity
import com.locapeer.data.entity.PrecisionMode
import com.locapeer.sharing.ScheduleRule
import com.locapeer.sharing.toSharingRules
import com.locapeer.util.GeofencePolygon
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupValidationTest {

    @Test
    fun `an older backup preserves the active supervisor's existing send grant only`() {
        fun role(file: String, existing: String?) =
            BackupValidation.restoredRole(file, existing, supervisionActive = true, activeSupervisor = true)
        assertEquals("SEND", role("NONE", "SEND"))
        assertEquals("SEND_RECEIVE", role("RECEIVE", "SEND_RECEIVE"))
        assertEquals("NONE", role("NONE", null))
        assertEquals("NONE", role("NONE", "RECEIVE"))
        assertEquals("SEND", role("SEND", null))
    }

    @Test
    fun `a backup cannot share a supervised device's location with anyone new`() {
        fun role(file: String, existing: String?) =
            BackupValidation.restoredRole(file, existing, supervisionActive = true, activeSupervisor = false)
        assertEquals("NONE", role("SEND", null))
        assertEquals("RECEIVE", role("SEND_RECEIVE", null))
        assertEquals("RECEIVE", role("SEND_RECEIVE", "RECEIVE"))
        // Someone who already receives it keeps what the backup says.
        assertEquals("SEND_RECEIVE", role("SEND_RECEIVE", "SEND"))
        assertEquals("RECEIVE", role("RECEIVE", "SEND"))
    }

    @Test
    fun `without supervision a contact gets the role in the backup`() {
        listOf("NONE", "SEND", "RECEIVE", "SEND_RECEIVE").forEach { file ->
            listOf(null, "NONE", "SEND_RECEIVE").forEach { existing ->
                assertEquals(
                    file,
                    BackupValidation.restoredRole(file, existing, supervisionActive = false, activeSupervisor = false)
                )
            }
        }
    }

    @Test
    fun `a fixed map location needs both coordinates`() {
        assertEquals(-38.1 to 144.4, BackupValidation.mapFixedLocation(-38.1, 144.4))
        assertNull(BackupValidation.mapFixedLocation(-38.1, null))
        assertNull(BackupValidation.mapFixedLocation(null, 144.4))
        assertNull(BackupValidation.mapFixedLocation(91.0, 0.0))
        assertNull(BackupValidation.mapFixedLocation(Double.NaN, 0.0))
    }

    @Test
    fun `a language this version does not have is not read as the system language`() {
        assertNull(AppLanguage.fromTagOrNull("tlh"))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromTagOrNull(""))
        assertEquals("zh-TW", AppLanguage.fromTagOrNull("zh-rTW")?.tag)
    }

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
    fun `an arrival announcement is only restored for a known area and contact`() {
        val peer = "b".repeat(64)
        val backup = GeofenceAnnouncementBackup("g1", peer.uppercase(), "enter")
        val restored = BackupValidation.announcement(backup, setOf("g1"), setOf(peer))!!
        assertEquals(peer, restored.recipientDeviceId)
        assertEquals("ENTER", restored.triggerOn)
        assertEquals("[]", restored.scheduleRules)
        assertNull(BackupValidation.announcement(backup, setOf("g2"), setOf(peer)))
        assertNull(BackupValidation.announcement(backup, setOf("g1"), emptySet()))
        assertNull(BackupValidation.announcement(backup.copy(triggerOn = "NEVER"), setOf("g1"), setOf(peer)))
        // An unreadable schedule stays closed instead of becoming "at all times".
        val corrupt = BackupValidation.announcement(backup.copy(scheduleRules = "nonsense"), setOf("g1"), setOf(peer))!!
        assertFalse(com.locapeer.sharing.SharingSchedule.isActive(corrupt.scheduleRules.toSharingRules(), 0, 600))
    }

    @Test
    fun `a restored contact name is trimmed and bounded like an edited one`() {
        assertEquals("Alice", BackupValidation.contactName("  Alice  "))
        assertEquals("", BackupValidation.contactName("   "))
        // The editor's limit is 100 characters; a file cannot store a name past it.
        assertEquals(100, BackupValidation.contactName("n".repeat(5_000)).length)
    }

    @Test
    fun `a restored contact keeps only a relay URL the client can open`() {
        assertEquals("wss://relay.example", BackupValidation.contactRelayUrl("wss://relay.example/", null))
        assertEquals("wss://relay.example/nostr", BackupValidation.contactRelayUrl("wss://relay.example/nostr", null))
        // The same refusals the relay client applies: an http://, cleartext, hostless,
        // out-of-range port or over-long URL would leave the contact unreachable.
        assertEquals("", BackupValidation.contactRelayUrl("http://relay.example", null))
        assertEquals("", BackupValidation.contactRelayUrl("ws://relay.example", null))
        assertEquals("", BackupValidation.contactRelayUrl("relay.example", null))
        assertEquals("", BackupValidation.contactRelayUrl("wss://relay.example:65536", null))
        assertEquals("", BackupValidation.contactRelayUrl("wss://relay.example/" + "a".repeat(3_000), null))
        assertEquals("", BackupValidation.contactRelayUrl("", null))
    }

    @Test
    fun `restoring over a contact keeps the relay it is already reached on`() {
        // A file with no usable URL must not erase a working relay, or the contact stops
        // connecting though nothing about them changed.
        assertEquals("wss://old.example", BackupValidation.contactRelayUrl("", "wss://old.example"))
        assertEquals("wss://old.example", BackupValidation.contactRelayUrl("http://relay.example", "wss://old.example"))
        // A usable URL in the file replaces the one stored.
        assertEquals("wss://new.example", BackupValidation.contactRelayUrl("wss://new.example", "wss://old.example"))
        // No direct relay only when neither side is usable; never a dead URL.
        assertEquals("", BackupValidation.contactRelayUrl("", "http://old.example"))
        assertEquals("", BackupValidation.contactRelayUrl("http://relay.example", ""))
    }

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
    fun `contact retention is kept exactly, and a negative value means forever`() {
        assertEquals(0, BackupValidation.retentionDays(-30))
        assertEquals(30, BackupValidation.retentionDays(30))
        // Not a picker choice, but the cleanup must not delete earlier than the file asked.
        assertEquals(60, BackupValidation.retentionDays(60))
        assertEquals(Int.MAX_VALUE, BackupValidation.retentionDays(Int.MAX_VALUE))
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
        assertEquals(100_000, out.retentionDaysLocation)
        assertEquals(0, out.retentionDaysMessages)
        assertNull(out.temporaryShareEndsAtEpochSeconds)
    }

    private fun settingsBackup(stationary: Int = 20, sendMaxAccuracy: Int = 50) = SettingsBackup(
        displayName = "Me",
        stationaryIntervalMinutes = stationary,
        walkingIntervalMinutes = 5,
        runningIntervalMinutes = 3,
        cyclingIntervalMinutes = 3,
        drivingIntervalMinutes = 2,
        lowBatteryIntervalMinutes = 30,
        navTabIds = listOf("map", "contacts"),
        startRoute = "map",
        sendMaxAccuracyMeters = sendMaxAccuracy
    )

    @Test
    fun `restored settings stay inside the ranges the manual editors offer`() {
        val out = BackupValidation.settings(
            settingsBackup(stationary = 500, sendMaxAccuracy = 5_000).copy(
                historyMinDistanceMeters = -20,
                historyMaxAccuracyMeters = 90_000,
                localLocationRetentionDays = 100_000,
                localMessageRetentionDays = -1,
                appLockTimeoutSeconds = 2,
                quietStartMinute = 5_000,
                quietEndMinute = -7
            )
        )
        // The cadence dialog's stationary range is 5-60 minutes.
        assertEquals(60, out.stationaryIntervalMinutes)
        // The filter sliders stop at 500 m, so 5000 is not a value the row can set.
        assertEquals(500, out.sendMaxAccuracyMeters)
        assertEquals(0, out.historyMinDistanceMeters)
        assertEquals(500, out.historyMaxAccuracyMeters)
        // Positive retention is kept exactly; a negative one means "keep forever", which is 0.
        assertEquals(100_000, out.localLocationRetentionDays)
        assertEquals(0, out.localMessageRetentionDays)
        // Below every grace period, so it snaps to "immediately".
        assertEquals(0, out.appLockTimeoutSeconds!!)
        assertEquals(1439, out.quietStartMinute)
        assertEquals(0, out.quietEndMinute)
    }

    @Test
    fun `retention is restored exactly so no history is deleted early`() {
        val out = BackupValidation.settings(
            settingsBackup().copy(localLocationRetentionDays = 60, localMessageRetentionDays = 3_650)
        )
        // 60 days is not a picker choice, but it is what the backup asked for: changing it to 90
        // or 30 would either keep too long or delete early, so the value is kept as it is.
        assertEquals(60, out.localLocationRetentionDays)
        // Well above the longest choice: still kept, and the selector shows the real duration.
        assertEquals(3_650, out.localMessageRetentionDays)
    }

    @Test
    fun `settings the editors can produce are passed through unchanged`() {
        val backup = settingsBackup(stationary = 20, sendMaxAccuracy = 120).copy(
            localLocationRetentionDays = 7,
            appLockTimeoutSeconds = 60,
            quietStartMinute = 1320,
            quietEndMinute = 420
        )
        assertEquals(backup, BackupValidation.settings(backup))
    }

    @Test
    fun `unreadable sharing rules never restore as unrestricted hours`() {
        for (raw in listOf("", "not json", "[{}]")) {
            val restored = BackupValidation.sharingConfig(sharingConfig().copy(scheduleRulesJson = raw), 0L)
            assertEquals(0, Json.decodeFromString<List<ScheduleRule>>(restored.scheduleRulesJson).single().days)
        }
        assertEquals("[]", BackupValidation.sharingConfig(sharingConfig(), 0L).scheduleRulesJson)
    }

    @Test
    fun `large valid contact schedules survive restore`() {
        val rules = List(200) { ScheduleRule(id = "rule-$it", label = "Morning hours", days = 1, endMinute = 540) }
        val raw = Json.encodeToString(rules)
        assertTrue(raw.length > 8192)
        val restored = BackupValidation.sharingConfig(sharingConfig().copy(scheduleRulesJson = raw), 0L)
        assertEquals(rules, Json.decodeFromString<List<ScheduleRule>>(restored.scheduleRulesJson))
    }

    @Test
    fun `a contact is never restored with a date in the future`() {
        assertEquals(1_000L, BackupValidation.pastTime(5_000L, nowMs = 1_000L))
        assertEquals(400L, BackupValidation.pastTime(400L, nowMs = 1_000L))
    }

    @Test
    fun `a proximity alert is restored with a radius the settings offer`() {
        fun radius(metres: Int) =
            BackupValidation.proximityAlert(ProximityAlertBackup(metres, active = true), "peer").radiusMetres
        assertEquals(2000, radius(2000))
        assertEquals(500, radius(999))
        assertEquals(100, radius(-5))
        assertEquals(10_000, radius(Int.MAX_VALUE))
    }

    @Test
    fun `a proximity alert keeps its switch and a readable schedule`() {
        val rules = Json.encodeToString(listOf(ScheduleRule(id = "r1", days = 3)))
        val restored = BackupValidation.proximityAlert(ProximityAlertBackup(500, active = false, scheduleRules = rules, reportAtStart = true), "peer")
        assertEquals("peer", restored.peerDeviceId)
        assertFalse(restored.active)
        assertTrue(restored.reportAtStart)
        assertEquals("r1", Json.decodeFromString<List<ScheduleRule>>(restored.scheduleRules).single().id)
        assertEquals("[]", BackupValidation.proximityAlert(ProximityAlertBackup(500, true, "junk"), "peer").scheduleRules)
    }

    @Test
    fun `an area keeps its colour, and one from an older backup gets the default`() {
        assertEquals("GREEN", BackupValidation.geofence(area().copy(color = "GREEN"))!!.color)
        assertEquals("PURPLE", BackupValidation.geofence(area())!!.color)
        assertEquals("PURPLE", BackupValidation.geofence(area().copy(color = "beige"))!!.color)
    }
}
