package com.locapeer.subscriber

import com.locapeer.sharing.SharingSchedule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The announced-gap cap: a contact controls the value, so it must not suppress our alert forever. */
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

    @Test
    fun `a capped gap still holds the alert back until the cap`() {
        val until = clampAnnouncedGap(SharingSchedule.QUIET_INDEFINITELY, now)
        assertTrue(isInPlannedGap(until, now + day, graceMs = 0L))
        assertFalse(isInPlannedGap(until, now + MAX_ANNOUNCED_GAP_MS, graceMs = 0L))
    }
}
