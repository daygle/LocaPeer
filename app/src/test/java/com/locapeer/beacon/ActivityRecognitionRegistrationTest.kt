package com.locapeer.beacon

import org.junit.Assert.assertEquals
import org.junit.Test

class ActivityRecognitionRegistrationTest {

    @Test
    fun `a grant after the service started registers the subscription`() {
        assertEquals(
            ArRegistrationAction.REGISTER,
            arRegistrationAction(granted = true, registered = false)
        )
    }

    @Test
    fun `an already registered subscription is left alone`() {
        assertEquals(
            ArRegistrationAction.NONE,
            arRegistrationAction(granted = true, registered = true)
        )
    }

    @Test
    fun `a revoked permission unregisters the subscription`() {
        assertEquals(
            ArRegistrationAction.UNREGISTER,
            arRegistrationAction(granted = false, registered = true)
        )
    }

    @Test
    fun `a missing permission with nothing registered does nothing`() {
        assertEquals(
            ArRegistrationAction.NONE,
            arRegistrationAction(granted = false, registered = false)
        )
    }

    @Test
    fun `a failed registration is retried on the next refresh`() {
        // The first refresh tries to register but the request fails, leaving `registered`
        // false; the next foreground refresh must try again rather than treat it as done.
        assertEquals(
            ArRegistrationAction.REGISTER,
            arRegistrationAction(granted = true, registered = false)
        )
    }
}
