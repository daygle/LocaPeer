package com.locapeer.settings

import com.locapeer.sharing.ScheduleRule
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Guards the backup export/import (import/export) round-trip: every field that is written must be
 * read back unchanged, and older backups that predate newly-added fields must still decode.
 */
class BackupSerializationTest {

    // Mirrors SettingsViewModel.jsonExport / jsonImport.
    private val jsonExport = Json { encodeDefaults = true }
    private val jsonImport = Json { ignoreUnknownKeys = true }

    private fun fullBackup() = LocaPeerBackup(
        privateKeyHex = "a".repeat(64),
        contacts = listOf(
            ContactBackup(
                deviceId = "dev1",
                displayName = "Alice",
                publicKeyHex = "b".repeat(64),
                relayUrl = "wss://relay.example",
                locationRole = "RECEIVE",
                messagingEnabled = false,
                addedAt = 1234L,
                isArchived = true,
                archivedAt = 5678L,
                sharingConfig = SharingConfigBackup(
                    sharingEnabled = false,
                    precisionMode = "SUBURB",
                    scheduleRulesJson = "[]",
                    isSosContact = true,
                    retentionDaysLocation = 7,
                    retentionDaysMessages = 14,
                    isMySupervised = true,
                    notifyOnMissedHeartbeat = true,
                    // Non-null so the round-trip proves an active temp share survives.
                    temporaryShareEndsAtEpochSeconds = 9999L
                ),
                proximityAlert = ProximityAlertBackup(
                    radiusMetres = 2000,
                    active = false,
                    scheduleRules = """[{"id":"r1","days":3,"startMinute":60,"endMinute":120}]""",
                    reportAtStart = true
                )
            )
        ),
        geofences = listOf(
            // A polygon fence, so the ring survives export/import unchanged.
            GeofenceBackup("g1", "Home", 51.5, -0.1, 150, polygon = "51.5,-0.1;51.51,-0.1;51.51,-0.09", color = "GREEN")
        ),
        geofenceAssignments = listOf(
            GeofenceAssignmentBackup(
                "a1", "g1", "dev1", "BOTH", false,
                scheduleRules = """[{"id":"r1","days":3,"startMinute":60,"endMinute":120}]""",
                reportAtStart = true
            )
        ),
        settings = SettingsBackup(
            displayName = "Me",
            stationaryIntervalMinutes = 20,
            walkingIntervalMinutes = 6,
            runningIntervalMinutes = 3,
            cyclingIntervalMinutes = 4,
            drivingIntervalMinutes = 2,
            lowBatteryIntervalMinutes = 45,
            navTabIds = listOf("map", "settings"),
            startRoute = "settings",
            pinColor = "#1565C0",
            localLocationRetentionDays = 30,
            localMessageRetentionDays = 60,
            historyMinDistanceMeters = 25,
            historyMaxAccuracyMeters = 150,
            sendMaxAccuracyMeters = 75,
            heartbeatEnabled = false,
            onboardingComplete = true,
            globalScheduleRules = listOf(ScheduleRule(id = "r1", label = "Work", days = 0b0011111)),
            // Non-default unit/format preferences so the round-trip actually exercises them.
            useImperialSpeed = true,
            use24HourTime = false,
            useImperialElevation = true,
            useImperialDistance = true,
            notifyOnTrackingAlerts = true,
            reverseGeocodingEnabled = true,
            appLanguageTag = "fr",
            // Newly covered settings: every one of these previously got silently reset to
            // defaults by a restore, which is exactly what the round-trip must prevent.
            themeMode = "DARK",
            useDynamicColor = false,
            bubbleColor = "GREEN",
            appLockEnabled = true,
            appLockTimeoutSeconds = 60,
            mapStartingPoint = "FIXED_LOCATION",
            mapStartZoom = 13.5,
            mapFixedLat = 51.5,
            mapFixedLng = -1.0,
            pinEmoji = "🐶",
            mapRotationEnabled = false,
            mapStyle = "SYSTEM",
            mapTilted = true,
            showGeofencesOnMap = true,
            allowLiveBoost = false,
            disabledRelayUrls = listOf("wss://relay.example", "wss://other.relay"),
            customRelays = listOf("wss://other.relay"),
            messageNotificationsEnabled = false,
            alertNotificationsEnabled = false,
            quietHoursEnabled = true,
            quietStartMinute = 1320,
            quietEndMinute = 420
        )
    )

    @Test
    fun `full backup round-trips unchanged`() {
        val original = fullBackup()
        val json = jsonExport.encodeToString(original)
        val restored = jsonImport.decodeFromString<LocaPeerBackup>(json)
        assertEquals(original, restored)
    }

    @Test
    fun `archive state and per-contact prefs survive round-trip`() {
        val restored = jsonImport.decodeFromString<LocaPeerBackup>(
            jsonExport.encodeToString(fullBackup())
        )
        val contact = restored.contacts!!.single()
        assertEquals(true, contact.isArchived)
        assertEquals(5678L, contact.archivedAt)
        val cfg = contact.sharingConfig!!
        assertEquals(true, cfg.isMySupervised)
        assertEquals(true, cfg.notifyOnMissedHeartbeat)
        assertEquals(9999L, cfg.temporaryShareEndsAtEpochSeconds)
        // Geofence assignment schedule rules must survive, not default away.
        val assignment = restored.geofenceAssignments!!.single()
        assertEquals("""[{"id":"r1","days":3,"startMinute":60,"endMinute":120}]""", assignment.scheduleRules)
    }

    @Test
    fun `geofence assignment without scheduleRules decodes as always-on`() {
        val legacyJson = """
            {
              "version": 2,
              "geofences": [
                { "id": "g1", "name": "Home", "lat": 51.5, "lng": -0.1, "radiusMetres": 150 }
              ],
              "geofenceAssignments": [
                { "id": "a1", "geofenceId": "g1", "trackedDeviceId": "dev1", "triggerOn": "BOTH", "active": true }
              ]
            }
        """.trimIndent()

        val restored = jsonImport.decodeFromString<LocaPeerBackup>(legacyJson)
        // "[]" is the always-active default, matching the entity's own default.
        assertEquals("[]", restored.geofenceAssignments!!.single().scheduleRules)
    }

    @Test
    fun `unselected sections stay null so they are not restored`() {
        val json = jsonExport.encodeToString(
            LocaPeerBackup(privateKeyHex = "c".repeat(64))
        )
        val restored = jsonImport.decodeFromString<LocaPeerBackup>(json)
        assertNull(restored.contacts)
        assertNull(restored.geofences)
        assertNull(restored.settings)
    }

    @Test
    fun `encrypted backup fields are present in serialized form`() {
        val encrypted = LocaPeerBackup(
            version = 3,
            ciphertext = "encrypted-data",
            iv = "iv-data",
            salt = "salt-data"
        )
        val json = jsonExport.encodeToString(encrypted)
        val restored = jsonImport.decodeFromString<LocaPeerBackup>(json)
        assertEquals("encrypted-data", restored.ciphertext)
        assertEquals("iv-data", restored.iv)
        assertEquals("salt-data", restored.salt)
        assertEquals(3, restored.version)
        assertNull(restored.privateKeyHex)
    }

    @Test
    fun `older backup without newly-added fields still decodes with defaults`() {
        // A v2 backup produced before isArchived / isMySupervised / notifyOnMissedHeartbeat existed.
        val legacyJson = """
            {
              "version": 2,
              "contacts": [
                {
                  "deviceId": "dev1",
                  "displayName": "Alice",
                  "publicKeyHex": "${"b".repeat(64)}",
                  "relayUrl": "wss://relay.example",
                  "sharingConfig": {
                    "sharingEnabled": true,
                    "precisionMode": "EXACT",
                    "scheduleRulesJson": "[]",
                    "isSosContact": false,
                    "retentionDaysLocation": 30,
                    "retentionDaysMessages": 0
                  }
                }
              ]
            }
        """.trimIndent()

        val restored = jsonImport.decodeFromString<LocaPeerBackup>(legacyJson)
        val contact = restored.contacts!!.single()
        assertEquals(false, contact.isArchived)
        assertEquals(0L, contact.archivedAt)
        // Null leaves the alert this device already has alone.
        assertNull(contact.proximityAlert)
        val cfg = contact.sharingConfig!!
        assertEquals(false, cfg.isMySupervised)
        assertEquals(false, cfg.notifyOnMissedHeartbeat)
    }

    @Test
    fun `older settings backup without accuracy fields decodes with defaults`() {
        // A settings block produced before historyMaxAccuracyMeters / sendMaxAccuracyMeters existed.
        val legacyJson = """
            {
              "version": 2,
              "settings": {
                "displayName": "Me",
                "stationaryIntervalMinutes": 15,
                "walkingIntervalMinutes": 5,
                "runningIntervalMinutes": 2,
                "cyclingIntervalMinutes": 3,
                "drivingIntervalMinutes": 2,
                "lowBatteryIntervalMinutes": 30,
                "navTabIds": ["map", "settings"],
                "startRoute": "map",
                "historyMinDistanceMeters": 25
              }
            }
        """.trimIndent()

        val restored = jsonImport.decodeFromString<LocaPeerBackup>(legacyJson)
        val settings = restored.settings!!
        assertEquals(25, settings.historyMinDistanceMeters)
        // The new accuracy thresholds must default to 0 (off) so old backups don't
        // silently enable filtering after a restore.
        assertEquals(0, settings.historyMaxAccuracyMeters)
        assertEquals(0, settings.sendMaxAccuracyMeters)
        // Language predates this field: must stay null so a restore leaves the current
        // app language untouched rather than resetting it to system default.
        assertNull(settings.appLanguageTag)
        // Every later feature field must stay null on a pre-feature backup so a restore
        // leaves the device's current values instead of resetting them to defaults.
        assertNull(settings.themeMode)
        assertNull(settings.useDynamicColor)
        assertNull(settings.bubbleColor)
        assertNull(settings.appLockEnabled)
        assertNull(settings.appLockTimeoutSeconds)
        assertNull(settings.mapStartingPoint)
        assertNull(settings.mapStartZoom)
        assertNull(settings.mapFixedLat)
        assertNull(settings.mapFixedLng)
        assertNull(settings.pinEmoji)
        assertNull(settings.mapRotationEnabled)
        assertNull(settings.mapStyle)
        assertNull(settings.mapTilted)
        assertNull(settings.showGeofencesOnMap)
        assertNull(settings.allowLiveBoost)
        assertNull(settings.disabledRelayUrls)
        assertNull(settings.customRelays)
        assertNull(settings.messageNotificationsEnabled)
        assertNull(settings.alertNotificationsEnabled)
        assertNull(settings.quietHoursEnabled)
        assertNull(settings.quietStartMinute)
        assertNull(settings.quietEndMinute)
    }
}
