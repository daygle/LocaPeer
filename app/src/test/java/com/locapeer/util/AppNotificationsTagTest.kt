package com.locapeer.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which tray entries a contact removal clears.
 *
 * The wire-arriving alerts (SOS, live watch, tracking alert, track request, supervised
 * register) are tagged with the signer's public key, not the device id, so removal must match
 * both. Matching only the device id left those alerts in the tray, opening a contact that no
 * longer existed.
 */
class AppNotificationsTagTest {

    private val deviceId = "device-1234"
    private val publicKeyHex = "ab".repeat(32)

    @Test
    fun `device id tag names the contact`() {
        assertTrue(AppNotifications.isTagFor(deviceId, deviceId))
    }

    @Test
    fun `public key tag names the contact`() {
        assertTrue(AppNotifications.isTagFor(publicKeyHex, publicKeyHex))
    }

    @Test
    fun `geofence tag matches through its fence id prefix`() {
        assertTrue(AppNotifications.isTagFor("fence-9:$deviceId", deviceId))
    }

    @Test
    fun `other tags are left alone`() {
        assertFalse(AppNotifications.isTagFor("someone-else", deviceId))
        assertFalse(AppNotifications.isTagFor("fence-9:someone-else", deviceId))
        assertFalse(AppNotifications.isTagFor(null, deviceId))
        assertFalse(AppNotifications.isTagFor("", deviceId))
    }

    @Test
    fun `an empty id never matches, so a missing pubkey clears nothing extra`() {
        assertFalse(AppNotifications.isTagFor("anything", ""))
        assertFalse(AppNotifications.isTagFor("", ""))
        assertFalse(AppNotifications.isTagFor(null, ""))
    }
}
