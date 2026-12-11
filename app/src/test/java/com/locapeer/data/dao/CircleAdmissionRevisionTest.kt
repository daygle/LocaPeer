package com.locapeer.data.dao

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CircleAdmissionRevisionTest {
    @Test
    fun `unrelated edits do not invalidate a leave from the current admission`() {
        assertTrue(matchesAdmissionRevision(admittedAt = 10, currentVersion = 14, leaveVersion = 10))
    }

    @Test
    fun `a leave from before readmission is rejected`() {
        assertFalse(matchesAdmissionRevision(admittedAt = 12, currentVersion = 14, leaveVersion = 10))
        assertTrue(matchesAdmissionRevision(admittedAt = 12, currentVersion = 14, leaveVersion = 13))
        assertFalse(matchesAdmissionRevision(admittedAt = 12, currentVersion = 14, leaveVersion = 15))
    }

    @Test
    fun `legacy leaves require a membership without a recorded admission`() {
        assertTrue(matchesAdmissionRevision(admittedAt = 0, currentVersion = 14, leaveVersion = null))
        assertFalse(matchesAdmissionRevision(admittedAt = 12, currentVersion = 14, leaveVersion = null))
    }
}
