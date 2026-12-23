package com.locapeer.subscriber

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.locapeer.data.entity.PeerEntity
import com.locapeer.settings.applySupervisionRegistrationResponse
import org.junit.Assert.*
import org.junit.Test

class TrackRequestConsentTest {
    @Test fun `registration responses require a pending request`() {
        val now = 2_000_000L
        for (accepted in listOf(true, false)) {
            assertFalse(isCurrentSupervisionRegistrationResponse(false, now, now, now, accepted))
            assertTrue(isCurrentSupervisionRegistrationResponse(true, now, now, now, accepted))
        }
    }

    @Test fun `registration responses must match request timing allowing clock skew`() {
        val now = 2_000_000L
        for (accepted in listOf(true, false)) {
            assertFalse(isCurrentSupervisionRegistrationResponse(true, now, now - 3601, now, accepted))
            assertTrue(isCurrentSupervisionRegistrationResponse(true, now, now - 3600, now, accepted))
        }
    }

    @Test fun `registration answers retain their distinct catch up windows`() {
        val now = 4_000_000L
        val oldRequest = now - 31L * 24 * 3600
        assertTrue(isCurrentSupervisionRegistrationResponse(true, oldRequest, now - 30L * 24 * 3600, now, true))
        assertFalse(isCurrentSupervisionRegistrationResponse(true, oldRequest, now - 30L * 24 * 3600 - 1, now, true))
        assertTrue(isCurrentSupervisionRegistrationResponse(true, oldRequest, now - 86400, now, false))
        assertFalse(isCurrentSupervisionRegistrationResponse(true, oldRequest, now - 86401, now, false))
    }

    @Test fun `a stale registration answer cannot decide a newer request`() {
        // Answer tapped from a notification about an earlier request (its createdAt is the tap
        // time, so the timing checks alone would let it through).
        assertFalse(doesRegisterAnswerMatchRequest(1_000L, 2_000L))
        assertTrue(doesRegisterAnswerMatchRequest(2_000L, 2_000L))
        // Older supervisors don't echo the request time; timing + pending checks still apply.
        assertTrue(doesRegisterAnswerMatchRequest(null, 2_000L))
    }

    @Test fun `registration transition only applies once to the same pending request`() {
        val enabled = booleanPreferencesKey("supervised_mode")
        val pending = booleanPreferencesKey("supervision_pending")
        val supervisor = stringPreferencesKey("supervisor_pubkey")
        val requestedAt = longPreferencesKey("supervision_requested_at")
        val prefs = mutablePreferencesOf(enabled to true, pending to true, supervisor to "supervisor", requestedAt to 123L)
        assertFalse(applySupervisionRegistrationResponse(prefs, "other", 123L, false))
        assertFalse(applySupervisionRegistrationResponse(prefs, "supervisor", 122L, false))
        assertTrue(prefs[enabled] == true && prefs[pending] == true)
        assertTrue(applySupervisionRegistrationResponse(prefs, "supervisor", 123L, true))
        assertFalse(applySupervisionRegistrationResponse(prefs, "supervisor", 123L, false))
        assertTrue(prefs[enabled] == true && prefs[pending] == false)
        assertEquals("supervisor", prefs[supervisor])

        prefs[pending] = true
        assertTrue(applySupervisionRegistrationResponse(prefs, "supervisor", 123L, false))
        assertFalse(prefs[enabled]!!)
        assertFalse(prefs[pending]!!)
        assertEquals("", prefs[supervisor])
        assertFalse(applySupervisionRegistrationResponse(prefs, "supervisor", 123L, true))
    }

    @Test fun `receive only and new contacts always require review before sharing back`() {
        for (role in listOf(null, PeerEntity.ROLE_NONE, PeerEntity.ROLE_RECEIVE)) {
            assertTrue(shouldReviewTrackRequest(role, false))
        }
    }
    @Test fun `already granted sending does not need duplicate requests`() {
        assertFalse(shouldReviewTrackRequest(PeerEntity.ROLE_SEND, false))
        assertFalse(shouldReviewTrackRequest(PeerEntity.ROLE_SEND_RECEIVE, false))
    }
    @Test fun `role changes only accepted for existing contacts and always reviewed`() {
        assertFalse(shouldReviewTrackRequest(null, true))
        for (role in listOf(PeerEntity.ROLE_NONE, PeerEntity.ROLE_RECEIVE, PeerEntity.ROLE_SEND, PeerEntity.ROLE_SEND_RECEIVE)) {
            assertTrue(shouldReviewTrackRequest(role, true))
        }
    }

    @Test fun `track accept maps the acceptor's role onto ours after a scan`() {
        val scanned = PeerEntity.ROLE_SEND_RECEIVE
        assertEquals(PeerEntity.ROLE_SEND_RECEIVE, roleAfterTrackAccept(scanned, PeerEntity.ROLE_SEND_RECEIVE))
        assertEquals(PeerEntity.ROLE_SEND, roleAfterTrackAccept(scanned, PeerEntity.ROLE_RECEIVE))
        assertEquals(PeerEntity.ROLE_RECEIVE, roleAfterTrackAccept(scanned, PeerEntity.ROLE_SEND))
        assertEquals(PeerEntity.ROLE_NONE, roleAfterTrackAccept(scanned, PeerEntity.ROLE_NONE))
    }
    @Test fun `track accept never turns on sending our location`() {
        for (current in listOf(PeerEntity.ROLE_NONE, PeerEntity.ROLE_RECEIVE)) {
            for (accepted in listOf(PeerEntity.ROLE_SEND_RECEIVE, PeerEntity.ROLE_RECEIVE, "UNKNOWN", null)) {
                val result = roleAfterTrackAccept(current, accepted)
                assertTrue(result == PeerEntity.ROLE_NONE || result == PeerEntity.ROLE_RECEIVE)
            }
        }
    }
    @Test fun `track accept can grant us their location`() {
        assertEquals(PeerEntity.ROLE_RECEIVE, roleAfterTrackAccept(PeerEntity.ROLE_NONE, PeerEntity.ROLE_SEND))
        assertEquals(PeerEntity.ROLE_SEND_RECEIVE, roleAfterTrackAccept(PeerEntity.ROLE_SEND, PeerEntity.ROLE_SEND_RECEIVE))
    }

    @Test
    fun `a supervision accept matching nothing on this device is stray`() {
        val s = "a".repeat(64)
        val other = "b".repeat(64)
        // Withdrawn before the supervisor answered: nothing pending, no supervisor.
        assertTrue(isStraySupervisionAccept("", pending = false, active = false, senderPubkey = s))
        // From someone other than the supervisor this device requested or is under.
        assertTrue(isStraySupervisionAccept(other, pending = true, active = false, senderPubkey = s))
        assertTrue(isStraySupervisionAccept(other, pending = false, active = true, senderPubkey = s))
    }

    @Test
    fun `an accept from the requested or current supervisor is not stray`() {
        val s = "a".repeat(64)
        assertFalse(isStraySupervisionAccept(s, pending = true, active = false, senderPubkey = s))
        // A re-delivered accept after supervision began must not be declined.
        assertFalse(isStraySupervisionAccept(s, pending = false, active = true, senderPubkey = s.uppercase()))
    }

    @Test
    fun `a notice from before this supervision began does not end it`() {
        val started = 2_000_000L
        assertTrue(endsEarlierSupervision(started - 3601, started))
        // Within the allowance for a clock running behind, and anything later, still counts.
        assertFalse(endsEarlierSupervision(started - 3600, started))
        assertFalse(endsEarlierSupervision(started + 60, started))
        // Supervision from a version that did not record its start.
        assertFalse(endsEarlierSupervision(1L, 0L))
    }
}
