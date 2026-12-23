package com.locapeer.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.nostr.RelayProblem
import com.locapeer.nostr.canonicalRelayUrl
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Backs the relay-management screen: exposes the effective connection status per relay,
 * the user's custom relays and public-relay toggle, and validated mutations. Relay-list
 * changes are picked up live by [NostrRelayClient] (it observes the same preferences), so
 * saving here reconfigures connections without an app restart.
 */
@HiltViewModel
class RelaySettingsViewModel @Inject constructor(
    val prefs: AppPreferences,
    relayClient: NostrRelayClient,
) : ViewModel() {

    val relayStatus: StateFlow<Map<String, Boolean>> = relayClient.relayStatus
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** Why each relay that is not connected is down; see [NostrRelayClient.relayProblems]. */
    val relayProblems: StateFlow<Map<String, RelayProblem>> = relayClient.relayProblems

    val allBuiltInRelays: List<String> = HARDCODED_RELAYS

    /**
     * Validate and add a custom relay. The result tells the caller which message to show. Only
     * `wss://` endpoints are accepted (mirroring [NostrRelayClient]'s own guard - a `ws://` relay
     * would carry traffic in cleartext), and duplicates of an existing custom or built-in relay are rejected.
     */
    fun addCustomRelay(raw: String, current: List<String>): RelayAddResult {
        val url = raw.trim()
        if (!isStorableRelay(url)) return RelayAddResult.INVALID
        val normalized = canonicalRelayUrl(url)
        val existing = (current + PRIMARY_RELAY + PUBLIC_RELAYS).map { canonicalRelayUrl(it).lowercase() }
        if (normalized.lowercase() in existing) return RelayAddResult.DUPLICATE
        viewModelScope.launch { prefs.updateCustomRelay(normalized, add = true) }
        return RelayAddResult.OK
    }

    fun removeCustomRelay(url: String) {
        viewModelScope.launch { prefs.updateCustomRelay(url, add = false) }
    }

    fun setRelayEnabled(url: String, enabled: Boolean) {
        viewModelScope.launch { prefs.setRelayEnabled(url, enabled) }
    }

    enum class RelayAddResult { OK, INVALID, DUPLICATE }
}
