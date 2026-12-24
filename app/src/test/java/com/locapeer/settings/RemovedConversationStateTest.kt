package com.locapeer.settings

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the settings store must let go of when a circle is removed or supervision ends. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class RemovedConversationStateTest {
    // One test: the settings store is one per process, not one per test.
    @Test
    fun `a removed circle's mute and a finished supervision's state are cleared`() = runBlocking {
        val prefs = AppPreferences(ApplicationProvider.getApplicationContext())

        prefs.setConversationMuted(AppPreferences.circleMuteKey("gone"), true)
        prefs.setConversationMuted(AppPreferences.circleMuteKey("kept"), true)
        prefs.addLeftCircle("gone", "a".repeat(64))
        assertEquals(setOf(AppPreferences.circleMuteKey("kept")), prefs.mutedConversationIds.first())

        val supervisor = "b".repeat(64)
        prefs.setSupervisedMode(enabled = true, supervisorPubkey = supervisor)
        val requestedAt = prefs.settings.first { it.supervisorPubkey == supervisor }.supervisionRequestedAt
        assertTrue(prefs.markSupervisionRequestSent(supervisor, requestedAt))
        prefs.markSupervisionReleaseApproved()
        assertTrue(prefs.applyPendingSupervisionRelease())
        assertFalse(prefs.applyPendingSupervisionRelease())
        val released = prefs.settings.first { it.supervisorPubkey.isEmpty() }
        assertFalse(released.supervisedModeEnabled)
        assertFalse(released.supervisionRequestSent)

        // Accepting an invite never replaces a supervisor, whatever the caller last read.
        assertTrue(prefs.startSupervisionIfNone(supervisor))
        assertFalse(prefs.startSupervisionIfNone("c".repeat(64)))
        val asked = prefs.settings.first { it.supervisedModeEnabled }
        assertEquals(supervisor, asked.supervisorPubkey)
        assertTrue(asked.supervisionPending)
        prefs.clearSupervisedMode()

        // When this device began supervising each contact, forgotten one by one.
        assertEquals(0L, prefs.supervisionStartedAt("first"))
        prefs.setSupervisionStartedAt("first", 100L)
        prefs.setSupervisionStartedAt("second", 200L)
        prefs.setSupervisionStartedAt("first", null)
        assertEquals(0L, prefs.supervisionStartedAt("first"))
        assertEquals(200L, prefs.supervisionStartedAt("second"))
    }
}
