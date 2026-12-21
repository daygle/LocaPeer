package com.locapeer.subscriber

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MissedHeartbeatWorkNeededTest {
    @Test
    fun `needed while sharing or while any missed-location alert is on`() {
        assertTrue(MissedHeartbeatWorker.isNeeded(serviceWanted = true, anyMissedAlertEnabled = false))
        assertTrue(MissedHeartbeatWorker.isNeeded(serviceWanted = false, anyMissedAlertEnabled = true))
    }

    @Test
    fun `not needed with sharing off and no alerts`() {
        assertFalse(MissedHeartbeatWorker.isNeeded(serviceWanted = false, anyMissedAlertEnabled = false))
    }
}
