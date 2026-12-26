package com.locapeer.subscriber

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A deleted position that a relay delivers again, or for the first time, stays deleted. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class DeletedLocationsTest {
    private val app = RuntimeEnvironment.getApplication()

    private fun covers(deviceId: String, timestampMs: Long) = DeletedLocations.covers(app, deviceId, timestampMs)

    @Test fun `one contact's deletion leaves the others`() {
        DeletedLocations.record(app, "alice", 1_000)
        // An older deletion, delivered late, takes nothing back.
        DeletedLocations.record(app, "alice", 500)
        assertTrue(covers("alice", 999))
        assertFalse(covers("alice", 1_000))
        assertFalse(covers("bob", 999))
    }

    @Test fun `clearing all history covers everyone`() {
        DeletedLocations.record(app, deviceId = null, 1_000)
        DeletedLocations.clear(app, "alice")
        assertTrue(covers("alice", 999) && covers("bob", 999))
        DeletedLocations.clearAll(app)
        assertFalse(covers("alice", 999))
    }
}
