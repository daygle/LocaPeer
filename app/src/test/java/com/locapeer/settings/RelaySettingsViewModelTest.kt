package com.locapeer.settings

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.settings.RelaySettingsViewModel.RelayAddResult
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35])
class RelaySettingsViewModelTest {
    private fun add(url: String, current: List<String> = emptyList()): RelayAddResult {
        val client = mock(NostrRelayClient::class.java)
        `when`(client.relayStatus).thenReturn(MutableStateFlow(emptyMap()))
        `when`(client.relayProblems).thenReturn(MutableStateFlow(emptyMap()))
        return RelaySettingsViewModel(mock(AppPreferences::class.java), client).addCustomRelay(url, current)
    }

    @Test
    fun `relays on one host that differ in the case of their path are two relays`() {
        assertEquals(RelayAddResult.OK, add("wss://relay.example/room", listOf("wss://relay.example/Room")))
    }

    @Test
    fun `another spelling of the same relay is a duplicate`() {
        val current = listOf("wss://Relay.Example/Room/")
        assertEquals(RelayAddResult.DUPLICATE, add("wss://relay.example:443/Room", current))
        assertEquals(RelayAddResult.DUPLICATE, add("WSS://RELAY.daygle.net/"))
    }
}
