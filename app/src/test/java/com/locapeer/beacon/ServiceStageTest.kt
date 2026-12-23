package com.locapeer.beacon

import org.junit.Assert.assertEquals
import org.junit.Test

/** When the location service may use GPS and send heartbeats. */
class ServiceStageTest {
    private fun allowed(isSos: Boolean) = ServiceStage.entries.filter { it.mayCollect(isSos) }

    @Test fun `nothing is collected before the stored settings are in use`() =
        assertEquals(listOf(ServiceStage.RUNNING), allowed(isSos = false))

    @Test fun `an SOS does not wait for the settings, but needs a started service`() =
        assertEquals(listOf(ServiceStage.LOADING, ServiceStage.RUNNING), allowed(isSos = true))
}
