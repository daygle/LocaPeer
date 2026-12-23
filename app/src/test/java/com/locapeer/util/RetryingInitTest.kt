package com.locapeer.util

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RetryingInitTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @Test
    fun `a failed start is reported once and then tried again`() = runBlocking {
        val runs = AtomicInteger()
        val init = RetryingInit(scope) { if (runs.incrementAndGet() < 3) throw IOException("read failed") }
        // The first run already failed at construction; the next one fails for whoever waits on it.
        assertTrue(runCatching { init.await() }.exceptionOrNull() is IOException)
        init.await()
        init.await()
        assertEquals(3, runs.get())
    }
}
