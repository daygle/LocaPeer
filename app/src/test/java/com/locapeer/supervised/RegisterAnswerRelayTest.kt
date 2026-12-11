package com.locapeer.supervised

import org.junit.Assert.assertEquals
import org.junit.Test

class RegisterAnswerRelayTest {

    @Test
    fun `a request with a usable relay answers on it`() {
        assertEquals(
            "wss://device.example",
            registerAnswerRelay("wss://device.example/", "wss://supervisor.example")
        )
        // A usable URL replaces the stored one, so a device that moved relay is still answered.
        assertEquals(
            "wss://new.example",
            registerAnswerRelay("wss://new.example", "wss://old.example")
        )
    }

    @Test
    fun `a request without a usable relay keeps the relay the contact is reached on`() {
        // An http:// or over-long URL would make the stored answer dial a relay that can never
        // open, and the device would never learn the answer. The working relay is kept instead.
        assertEquals("wss://old.example", registerAnswerRelay("http://relay.example", "wss://old.example"))
        assertEquals("wss://old.example", registerAnswerRelay("ws://relay.example", "wss://old.example"))
        assertEquals("wss://old.example", registerAnswerRelay("", "wss://old.example"))
        assertEquals(
            "wss://old.example",
            registerAnswerRelay("wss://relay.example/" + "a".repeat(3_000), "wss://old.example")
        )
    }

    @Test
    fun `a request with no usable relay on either side keeps none`() {
        // Empty means no direct relay: nothing is stored that can never connect.
        assertEquals("", registerAnswerRelay("", null))
        assertEquals("", registerAnswerRelay("http://relay.example", null))
        assertEquals("", registerAnswerRelay("", "ws://also-bad.example"))
    }
}
