package com.locapeer.util

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class RetryOnFailureTest {
    @Test
    fun `a failed read is started again`() = runBlocking {
        var starts = 0
        val reads = flow {
            starts++
            emit(starts)
            if (starts == 1) throw IOException("disk")
        }
        assertEquals(listOf(1, 2), withTimeout(5_000) { reads.retryOnFailure("test", delayMs = 1).take(2).toList() })
    }
}
