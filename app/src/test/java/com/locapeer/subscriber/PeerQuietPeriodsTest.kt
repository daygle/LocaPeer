package com.locapeer.subscriber

import com.locapeer.sharing.SharingSchedule
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Whether an announced pause holds back the missed-update alert: decided by the contact's
 * "Respect planned pauses" switch, never applied to a device this user supervises.
 */
class PeerQuietPeriodsTest {

    @Test
    fun `a resume survives late pause delivery without rewriting every normal ping`() {
        assertTrue(shouldRecordPause(null, 0L, 200L, explicit = true))
        assertTrue(shouldRecordPause(indefinite to 100L, 0L, 200L, explicit = false))
        val resumed = 0L to 200L
        assertFalse(shouldRecordPause(resumed, indefinite, 100L, explicit = true))
        assertFalse(shouldRecordPause(resumed, 0L, 300L, explicit = false))
        assertTrue(shouldRecordPause(resumed, indefinite, 400L, explicit = true))
    }

    private val now = 1_700_000_000_000L
    private val day = 86_400_000L

    /** An entry stored as an indefinite pause, as an older build wrote it. */
    private val indefinite = SharingSchedule.QUIET_INDEFINITELY

    @Test
    fun `an existing indefinite pause holds the alert while the switch is on`() {
        assertTrue(holdsAlertForAnnouncedPause(false, true, indefinite, now, graceMs = 0L))
    }

    @Test
    fun `the same indefinite pause does not hold it while the switch is off`() {
        assertFalse(holdsAlertForAnnouncedPause(false, false, indefinite, now, graceMs = 0L))
    }

    @Test
    fun `a supervised device is never held back, whatever the switch says`() {
        assertFalse(holdsAlertForAnnouncedPause(true, true, indefinite, now, graceMs = 0L))
        assertFalse(holdsAlertForAnnouncedPause(true, false, indefinite, now, graceMs = 0L))
    }

    @Test
    fun `an announced gap in the future holds the alert while the switch is on`() {
        assertTrue(holdsAlertForAnnouncedPause(false, true, now + day, now, graceMs = 0L))
    }

    @Test
    fun `an announced gap in the future is ignored while the switch is off`() {
        assertFalse(holdsAlertForAnnouncedPause(false, false, now + day, now, graceMs = 0L))
    }

    @Test
    fun `no announcement never holds the alert`() {
        assertFalse(holdsAlertForAnnouncedPause(false, true, 0L, now, graceMs = 0L))
    }

    @Test
    fun `a gap that ended beyond the grace does not hold the alert`() {
        assertFalse(holdsAlertForAnnouncedPause(false, true, now - 2 * day, now, graceMs = 60_000L))
    }

    @Test
    fun `a gap that ended within the grace still holds the alert`() {
        assertTrue(holdsAlertForAnnouncedPause(false, true, now - 30_000L, now, graceMs = 60_000L))
    }
}
