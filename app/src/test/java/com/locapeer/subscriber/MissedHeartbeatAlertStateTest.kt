package com.locapeer.subscriber

import android.content.Context
import android.content.SharedPreferences
import org.junit.Test
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify

/**
 * A removed contact must not leave its "already alerted for this ping" marker behind: the
 * store is never pruned otherwise, so the key would stay on disk for good.
 */
class MissedHeartbeatAlertStateTest {

    @Test
    fun `removing a contact clears its alert marker`() {
        val peerId = "aa".repeat(32)
        val editor = mock(SharedPreferences.Editor::class.java)
        val store = mock(SharedPreferences::class.java)
        `when`(store.edit()).thenReturn(editor)
        val context = mock(Context::class.java)
        `when`(context.getSharedPreferences("missed_heartbeat_alerts", Context.MODE_PRIVATE))
            .thenReturn(store)

        clearMissedHeartbeatAlertState(context, peerId)

        verify(editor).remove("at:$peerId")
        verify(editor).apply()
    }

    @Test
    fun `the marker key names the contact`() {
        val peerId = "cc".repeat(32)
        org.junit.Assert.assertEquals("at:$peerId", missedHeartbeatAlertKey(peerId))
    }
}
