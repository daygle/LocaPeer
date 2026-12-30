package com.locapeer.peer

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.locapeer.map.deleteMapTileCache
import com.locapeer.nostr.LOCAPEER_PROTOCOL
import com.locapeer.nostr.ProtocolInfo
import com.locapeer.subscriber.PeerQuietPeriods
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Records about contacts kept outside the database, which removal and the full erase must clear. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class OutdatedContactsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val removed = "AB".repeat(32)
    private val kept = "CD".repeat(32)
    private val newer = ProtocolInfo(LOCAPEER_PROTOCOL + 2, LOCAPEER_PROTOCOL + 1)
    private val now = System.currentTimeMillis() / 1000L

    @Test
    fun `a removed contact is forgotten, now and after a restart`() {
        val contacts = OutdatedContacts(context)
        for (key in listOf(removed, kept)) {
            contacts.sawLegacy(key, now - 10)
            contacts.sawProtocol(key, now, newer)
        }
        contacts.forget(removed)

        for (state in listOf(contacts, OutdatedContacts(context))) {
            assertNull(state.protocolOf(removed))
            assertEquals(newer, state.protocolOf(kept))
            assertEquals(setOf(kept.lowercase()), state.outdated.value)
            assertEquals(setOf(kept.lowercase()), state.mustUpdateFor.value)
        }
    }

    @Test
    fun `an old event that arrives late does not mark an updated contact, now or after a restart`() {
        val contacts = OutdatedContacts(context)
        contacts.sawModern(kept, now - 10)
        contacts.sawLegacy(kept, now - 3600)
        assertTrue(contacts.outdated.value.isEmpty())

        val restarted = OutdatedContacts(context)
        restarted.sawLegacy(kept, now - 3600)
        assertTrue(restarted.outdated.value.isEmpty())
        // But one newer than anything current they sent: they went back.
        restarted.sawLegacy(kept, now - 5)
        assertEquals(setOf(kept.lowercase()), restarted.outdated.value)
    }

    @Test
    fun `a malformed record is dropped rather than stopping the app from starting`() {
        val prefs = context.getSharedPreferences("outdated_contacts", Context.MODE_PRIVATE)
        prefs.edit().putLong("", now).putLong("l", now).putLong("x:$kept", now).commit()
        assertTrue(OutdatedContacts(context).outdated.value.isEmpty())
        assertTrue(prefs.all.isEmpty())
    }

    @Test
    fun `the full erase empties every store`() {
        OutdatedContacts(context).sawProtocol(kept, now, newer)
        PeerQuietPeriods.record(context, kept, quietUntilMs = 5L, announcedAtMs = 1L, explicit = true)
        val tiles = listOf("mbgl-offline.db", "mbgl-offline.db-journal").map { File(context.filesDir, it) }
        val other = File(context.filesDir, "other")
        (tiles + other).forEach { it.writeText("x") }

        OutdatedContacts.clearAll(context)
        PeerQuietPeriods.clearAll(context)
        deleteMapTileCache(context)

        assertNull(OutdatedContacts(context).protocolOf(kept))
        assertEquals(0L, PeerQuietPeriods.quietUntil(context, kept))
        assertTrue(tiles.none { it.exists() } && other.exists())
    }
}
