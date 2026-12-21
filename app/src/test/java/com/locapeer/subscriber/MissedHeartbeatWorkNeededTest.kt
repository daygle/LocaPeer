package com.locapeer.subscriber

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MissedHeartbeatWorkNeededTest {
    @Test
    fun `needed only while a missed-location alert is on`() {
        assertTrue(MissedHeartbeatWorker.isNeeded(anyMissedAlertEnabled = true))
        assertFalse(MissedHeartbeatWorker.isNeeded(anyMissedAlertEnabled = false))
    }
}
