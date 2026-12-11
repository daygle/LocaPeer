package com.locapeer.subscriber

import com.locapeer.sharing.SharingSchedule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The announced-gap cap: a contact controls the value, so it must not suppress our alert
 * forever. The cap is applied when the alert is evaluated, not when the entry is written, so
 * an entry stored before the cap existed is bounded too.
 */
class PeerQuietPeriodsTest {

    private val now = 1_700_000_000_000L
    private val day = 86_400_000L

    @Test
    fun `no announcement stays none`() {
        assertEquals(0L, clampAnnouncedGap(0L, now))
    }

    @Test
    fun `a gap within the cap is kept as sent`() {
        val until = now + day
        assertEquals(until, clampAnnouncedGap(until, now))
    }

    @Test
    fun `a time already past is kept as sent`() {
        val until = now - day
        assertEquals(until, clampAnnouncedGap(until, now))
    }

    @Test
    fun `an indefinite pause is capped at seven days`() {
        assertEquals(
            now + MAX_ANNOUNCED_GAP_MS,
            clampAnnouncedGap(SharingSchedule.QUIET_INDEFINITELY, now)
        )
    }

    @Test
    fun `a far future announcement is capped at seven days`() {
        assertEquals(now + MAX_ANNOUNCED_GAP_MS, clampAnnouncedGap(now + 365 * day, now))
    }

    /** Upgrade path: an entry written before the cap holds the indefinite marker and may never
     *  be replaced, so the alert must still resume seven days after it was announced. */
    @Test
    fun `an entry stored before the cap stops holding the alert after seven days`() {
        val announcedTenDaysAgo = now - 10 * day
        val until = clampAnnouncedGap(SharingSchedule.QUIET_INDEFINITELY, announcedTenDaysAgo)
        assertEquals(announcedTenDaysAgo + MAX_ANNOUNCED_GAP_MS, until)
        assertFalse(isInPlannedGap(until, now, graceMs = 0L))
    }

    @Test
    fun `a capped gap still holds the alert back until the cap`() {
        val until = clampAnnouncedGap(SharingSchedule.QUIET_INDEFINITELY, now)
        assertTrue(isInPlannedGap(until, now + day, graceMs = 0L))
        assertFalse(isInPlannedGap(until, now + MAX_ANNOUNCED_GAP_MS, graceMs = 0L))
    }
}
