package com.locapeer.subscriber

import com.locapeer.data.dao.HeartbeatDao
import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.settings.AppPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.stubbing.Answer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

    private fun position(timestamp: Long) = HeartbeatEntity(
        deviceId = "alice", displayName = "Alice", timestamp = timestamp, lat = 1.0, lng = 1.0, accuracy = 5f,
        battery = 80, motionState = "STILL", expectedIntervalSeconds = 60
    )

    @Test fun `a burst while writes fail does not use up the retries`() = runBlocking {
        val store = HeartbeatStore(dao, prefs)
        store.catchUpStarted(at = 10_000, savedEpoch = 1_000)
        (1L..60L).forEach { store.enqueueHeartbeat(position(it), liveOnly = false) }
        // The full batch was tried once; the rest waits for the retry timer.
        assertEquals(1, writes.get())
        assertEquals(60L, store.latestPending("alice")?.timestamp)
    }

    @Test fun `clearing the history drops the positions still waiting to be written`() = runBlocking {
        val store = HeartbeatStore(dao, prefs)
        store.enqueueHeartbeat(position(1), liveOnly = true)
        store.discardAllPendingHeartbeats()
        assertEquals(null, store.latestPending("alice"))
        store.catchUpFinished()
        assertEquals(0, writes.get())
    }

    @Test fun `it stays when positions were given up on`() = runBlocking {
        val store = HeartbeatStore(dao, prefs)
        store.catchUpStarted(at = 10_000, savedEpoch = 1_000)
        store.enqueueHeartbeat(position(1), liveOnly = false)
        // Each call tries to write once more, until the batch is dropped.
        repeat(5) { store.catchUpFinished() }
        assertEquals(null, store.latestPending("alice"))
        failing = false
        store.catchUpFinished()
        store.advanceHeartbeatBaseline(20_000)
        assertEquals(emptyList<Long>(), saved)

        store.catchUpStarted(at = 30_000, savedEpoch = 1_000)
        store.catchUpFinished()
        assertEquals(listOf(30_000L), saved)
    }

    @Test fun `it moves once the retry has written the last positions`() = runBlocking {
        val store = HeartbeatStore(dao, prefs)
        store.catchUpStarted(at = 10_000, savedEpoch = 1_000)
        store.enqueueHeartbeat(position(1), liveOnly = false)
        store.catchUpFinished()
        assertTrue(writes.get() > 0)
        assertEquals(emptyList<Long>(), saved)
        failing = false
        withTimeout(5_000) { while (saved.isEmpty()) delay(10) }
        assertEquals(listOf(10_000L), saved)
    }

    @Test fun `live baseline waits for buffered positions to be written`() = runBlocking {
        val store = HeartbeatStore(dao, prefs)
        store.catchUpStarted(at = 10_000, savedEpoch = 1_000)
        store.catchUpFinished()
        store.enqueueHeartbeat(position(1), liveOnly = false)
        store.advanceHeartbeatBaseline(20_000)
        assertEquals(listOf(10_000L), saved)
        failing = false
        withTimeout(5_000) { while (saved.size < 2) delay(10) }
        assertEquals(listOf(10_000L, 20_000L), saved)
    }

    @Test fun `invalidating catch-up during its final write prevents checkpoint advance`() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocking = mock(HeartbeatDao::class.java, Answer {
            if (it.method.name == "insertAllForExistingPeersReplacing") {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            Unit
        })
        val store = HeartbeatStore(blocking, prefs)
        store.catchUpStarted(at = 10_000, savedEpoch = 1_000)
        store.enqueueHeartbeat(position(1), liveOnly = false)
        val finish = launch(Dispatchers.IO) { store.catchUpFinished() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val invalidate = launch(Dispatchers.IO) { store.catchUpNeeded() }
        delay(100)
        release.countDown()
        joinAll(finish, invalidate)
        assertEquals(emptyList<Long>(), saved)
    }

    @Test fun `two events at once never save the older one last`() = runBlocking {
        val slow = mock(AppPreferences::class.java, Answer {
            if (it.method.name == "setLastHeartbeatSubEpoch") {
                // The older event's write takes longest.
                if (it.getArgument<Long>(0) == 20_000L) Thread.sleep(200)
                saved += it.getArgument<Long>(0)
            }
            Unit
        })
        val store = HeartbeatStore(dao, slow)
        store.catchUpStarted(at = 10_000, savedEpoch = 1_000)
        store.catchUpFinished()
        val older = launch(Dispatchers.IO) { store.advanceHeartbeatBaseline(20_000) }
        delay(50)
        val newer = launch(Dispatchers.IO) { store.advanceHeartbeatBaseline(30_000) }
        joinAll(older, newer)
        assertEquals(listOf(10_000L, 20_000L, 30_000L), saved)
    }
}
