package com.locapeer.nostr

import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RelayProblemTest {

    @Test
    fun `an HTTP error status decides the reason`() {
        val error = IOException("Expected HTTP 101 response")
        for (code in listOf(429, 500, 502, 503, 504, 522)) {
            assertEquals(RelayProblem(RelayDownReason.BUSY, code), relayFailure(error, code))
        }
        for (code in listOf(401, 403, 404)) {
            assertEquals(RelayProblem(RelayDownReason.REFUSED, code), relayFailure(error, code))
        }
        // A server that answers but is not a relay.
        assertEquals(RelayProblem(RelayDownReason.FAILED), relayFailure(error, 200))
    }

    @Test
    fun `without a status the exception decides`() {
        val expected = mapOf(
            UnknownHostException() to RelayDownReason.NOT_FOUND,
            SocketTimeoutException() to RelayDownReason.TIMED_OUT,
            SSLHandshakeException("bad certificate") to RelayDownReason.TLS,
            EOFException() to RelayDownReason.CLOSED,
            ConnectException() to RelayDownReason.FAILED,
            SSLException("Read error: Connection reset by peer") to RelayDownReason.FAILED,
        )
        expected.forEach { (error, reason) -> assertEquals(reason, relayFailure(error, null).reason) }
    }

    @Test
    fun `a wrapped cause is recognised`() {
        val error = IOException("failed", SocketTimeoutException())
        assertEquals(RelayDownReason.TIMED_OUT, relayFailure(error, null).reason)
    }

    @Test
    fun `the relay's close reason is cleaned and cut`() {
        assertEquals("too many connections", relayClosed(" too many\u0000 \u202Econnections\n").detail)
        assertEquals(80, relayClosed("x".repeat(123)).detail?.length)
        assertNull(relayClosed("").detail)
    }
}
