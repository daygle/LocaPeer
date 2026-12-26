package com.locapeer.subscriber

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.data.AppDatabase
import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.data.entity.PeerEntity
import com.locapeer.settings.AppPreferences
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.stubbing.Answer
import org.robolectric.annotation.Config

/** What is kept of a contact's positions: one per regular update, and only the newest live one. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class StoredPinsTest {
    private val db = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java
    ).build()
    private val store = HeartbeatStore(db.heartbeatDao(), mock(AppPreferences::class.java, Answer { Unit }))

    @After fun tearDown() = db.close()

    private suspend fun addContact(id: String) = db.peerDao().upsertPeer(
        PeerEntity(
            deviceId = id, displayName = id, publicKeyHex = id, relayUrl = "", locationRole = PeerEntity.ROLE_RECEIVE
        )
    )

    private suspend fun receive(id: String, second: Long, live: Boolean) = store.enqueueHeartbeat(
        HeartbeatEntity(
            deviceId = id, displayName = id, timestamp = second * 1000, lat = 1.0, lng = 1.0, accuracy = 5f,
            battery = 80, motionState = "DRIVING", expectedIntervalSeconds = 60
        ), liveOnly = live
    )

    private suspend fun stored(id: String): List<Long> {
        store.catchUpFinished() // Writes what is buffered.
        return db.heartbeatDao().getHeartbeatsForDay(id, 0, Long.MAX_VALUE).first().map { it.timestamp / 1000 }
    }

    @Test fun `watching a drive live leaves one pin per regular interval`() = runBlocking {
        addContact("alice")
        for (second in 0L..180L step 5) {
            receive("alice", second, live = second % 60 != 0L)
            // Some live pins are replaced in the buffer, others after they were written.
            if (second % 25 == 0L) stored("alice")
        }
        assertEquals(listOf(0L, 60L, 120L, 180L), stored("alice"))
    }

    @Test fun `each contact keeps their own pins and newest position`() = runBlocking {
        addContact("alice"); addContact("bob")
        receive("alice", 60, live = false)
        receive("bob", 70, live = false)
        receive("alice", 75, live = true)
        receive("bob", 10, live = false)
        assertEquals(listOf(60L, 75L), stored("alice"))
        assertEquals(listOf(10L, 70L), stored("bob"))
        assertEquals(
            mapOf("alice" to 75L, "bob" to 70L),
            db.heartbeatDao().getLatestHeartbeatPerDevice().first().associate { it.deviceId to it.timestamp / 1000 }
        )
    }
}
