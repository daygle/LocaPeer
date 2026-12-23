package com.locapeer.data

import android.app.Application
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.data.entity.PeerEntity
import com.locapeer.data.entity.PeerSharingConfig
import com.locapeer.data.entity.PrecisionMode
import com.locapeer.data.entity.effectivePrecision
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class ContactSettingsTest {
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `first edits preserve the pause precision and SOS selection together`() = runBlocking {
        val dao = db.peerSharingConfigDao()
        coroutineScope {
            launch(Dispatchers.IO) { dao.edit("peer") { it.copy(sharingEnabled = false) } }
            launch(Dispatchers.IO) { dao.edit("peer") { it.copy(precisionMode = "SUBURB") } }
            launch(Dispatchers.IO) { dao.edit("peer") { it.copy(isSosContact = true) } }
        }
        assertEquals(
            PeerSharingConfig("peer", sharingEnabled = false, precisionMode = "SUBURB", isSosContact = true),
            dao.getForPeer("peer")
        )
    }

    @Test
    fun `unknown precision is approximate while absent configuration retains the default`() {
        assertEquals(PrecisionMode.EXACT, null.effectivePrecision())
        assertEquals(PrecisionMode.EXACT, PeerSharingConfig("peer").effectivePrecision())
        assertEquals(PrecisionMode.SUBURB, PeerSharingConfig("peer", precisionMode = "unknown").effectivePrecision())
    }

    @Test
    fun `receive promotion preserves the current send grant and other contact fields`() = runBlocking {
        val dao = db.peerDao()
        for (role in listOf("NONE", "SEND", "RECEIVE", "SEND_RECEIVE")) {
            val peer = PeerEntity("peer", "New name", "key", "", role, messagingEnabled = false)
            dao.upsertPeer(peer)
            dao.enableReceive(peer.deviceId)
            assertEquals(peer.copy(locationRole = PeerEntity.roleWithReceive(role)), dao.getPeer(peer.deviceId))
        }
    }

    @Test
    fun `changing an alert schedule keeps the current radius and switch`() = runBlocking {
        val dao = db.proximityAlertDao()
        dao.edit("peer") { it.copy(scheduleRules = "first") }
        assertEquals(false, dao.getForPeer("peer")?.active)
        dao.edit("peer") { it.copy(radiusMetres = 250, active = true) }
        dao.edit("peer") { it.copy(scheduleRules = "second") }
        val alert = requireNotNull(dao.getForPeer("peer"))
        assertEquals(true, alert.active)
        assertEquals(250, alert.radiusMetres)
        assertEquals("second", alert.scheduleRules)
    }

    @Test
    fun `a pause wins in either order with a temporary share`() = runBlocking {
        val dao = db.peerSharingConfigDao()
        for (first in listOf(true, false)) {
            val id = first.toString()
            if (first) dao.edit(id) { it.copy(temporaryShareEndsAtEpochSeconds = 100L) }
            dao.edit(id) { it.copy(sharingEnabled = false) }
            if (!first) dao.edit(id) { it.copy(temporaryShareEndsAtEpochSeconds = 100L) }
            assertEquals(PeerSharingConfig(id, sharingEnabled = false), dao.getForPeer(id))
        }
    }

    @Test
    fun `revoking send and granting receive commute`() = runBlocking {
        val dao = db.peerDao()
        for (first in listOf(true, false)) {
            val peer = PeerEntity("peer", "Name", "key", "", "SEND")
            dao.upsertPeer(peer)
            if (first) dao.enableReceive("peer")
            dao.changeSendRole("peer", false)
            if (!first) dao.enableReceive("peer")
            assertEquals(peer.copy(locationRole = "RECEIVE"), dao.getPeer("peer"))
        }
    }

    @Test
    fun `an accepted request changes only the relay and role, and never adds a removed contact`() = runBlocking {
        val dao = db.peerDao()
        val peer = PeerEntity("peer", "Renamed meanwhile", "key", "wss://old.example", "SEND")
        dao.upsertPeer(peer)
        val change = dao.applyTrackAccept("peer", relayOf = { "wss://new.example" }, roleOf = { "SEND_RECEIVE" })
        val expected = peer.copy(relayUrl = "wss://new.example", locationRole = "SEND_RECEIVE")
        assertEquals(peer to expected, change)
        assertEquals(expected, dao.getPeer("peer"))

        dao.deletePeerById("peer")
        assertEquals(null, dao.applyTrackAccept("peer", { "wss://new.example" }, { "RECEIVE" }))
        assertEquals(null, dao.getPeer("peer"))
    }
}
