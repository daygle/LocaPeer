package com.locapeer.subscriber

import com.locapeer.data.dao.HeartbeatDao
import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.settings.AppPreferences
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.stubbing.Answer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** The sync point says from when to ask the relays for positions again after a restart. */
class HeartbeatSyncPointTest {
    private val writes = AtomicInteger()
    private val saved = CopyOnWriteArrayList<Long>()
    @Volatile private var failing = true

    private val dao = mock(HeartbeatDao::class.java, Answer {
        if (it.method.name == "insertAllForExistingPeersReplacing") {
            writes.incrementAndGet()
            if (failing) throw IllegalStateException("disk full")
        }
        Unit
    })
    private val prefs = mock(AppPreferences::class.java, Answer {
        if (it.method.name == "setLastHeartbeatSubEpoch") saved += it.getArgument<Long>(0)
        Unit
    })

    @Test fun `it moves once the retry has written the last positions`() = runBlocking {
        val store = HeartbeatStore(dao, prefs)
        store.catchUpStarted(at = 10_000, savedEpoch = 1_000)
        store.enqueueHeartbeat(
            HeartbeatEntity(
                deviceId = "alice", displayName = "Alice", timestamp = 1, lat = 1.0, lng = 1.0, accuracy = 5f,
                battery = 80, motionState = "STILL", expectedIntervalSeconds = 60
            ),
            liveOnly = false
        )
        store.catchUpFinished()
        assertEquals(1, writes.get())
        assertEquals(emptyList<Long>(), saved)
        failing = false
        withTimeout(5_000) { while (saved.isEmpty()) delay(10) }
        assertEquals(listOf(10_000L), saved)
        assertEquals(2, writes.get())
    }
}
