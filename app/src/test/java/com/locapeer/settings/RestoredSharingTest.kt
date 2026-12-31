package com.locapeer.settings

import com.locapeer.data.entity.PeerEntity
import com.locapeer.data.entity.PeerSharingConfig
import com.locapeer.data.entity.PrecisionMode
import com.locapeer.supervised.SupervisionChangeReporter.Areas
import org.junit.Assert.assertEquals
import org.junit.Test

class RestoredSharingTest {
    private val none = PeerSharingConfig("peer")
    private val changed = PeerSharingConfig(
        "peer", sharingEnabled = false, precisionMode = PrecisionMode.SUBURB.name, isSosContact = true,
        scheduleRulesJson = """[{"id":"r","days":1}]""", temporaryShareEndsAtEpochSeconds = 200
    )

    private fun areas(
        before: PeerSharingConfig?, after: PeerSharingConfig?,
        roleBefore: String? = PeerEntity.ROLE_SEND, roleAfter: String? = PeerEntity.ROLE_SEND,
        toSupervisor: Boolean = false,
    ) = changedSharingAreas(
        ContactSharing(roleBefore, before), ContactSharing(roleAfter, after), toSupervisor, nowSec = 100
    ).toSet()

    @Test fun `each change a restore makes is reported like one made by hand`() {
        assertEquals(
            setOf(Areas.PAUSE, Areas.PRECISION, Areas.SOS_CONTACT, Areas.SCHEDULE_PEER, Areas.TEMP_SHARE_START),
            areas(none, changed)
        )
        assertEquals(
            setOf(Areas.RESUME, Areas.PRECISION, Areas.SOS_CONTACT, Areas.SCHEDULE_PEER, Areas.TEMP_SHARE_END),
            areas(changed, none)
        )
        assertEquals(setOf(Areas.ROLE), areas(none, none, roleAfter = PeerEntity.ROLE_RECEIVE))
    }

    @Test fun `what stays the same is not reported`() {
        assertEquals(emptySet<String>(), areas(null, none))
        assertEquals(emptySet<String>(), areas(changed, changed))
        // A share that was over before the restore.
        assertEquals(emptySet<String>(), areas(none.copy(temporaryShareEndsAtEpochSeconds = 50), none))
    }

    @Test fun `settings without effect are not reported, an SOS contact is`() {
        val receives = PeerEntity.ROLE_RECEIVE
        assertEquals(setOf(Areas.SOS_CONTACT), areas(none, changed, roleBefore = null, roleAfter = receives))
        assertEquals(setOf(Areas.SOS_CONTACT), areas(none, changed, toSupervisor = true))
    }
}
