package com.locapeer.supervised

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.locapeer.settings.AppPreferences
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SupervisionGateViewModel @Inject constructor(
    prefs: AppPreferences,
    private val manager: SupervisedModeManager
) : ViewModel() {

    /**
     * Whether supervised-mode gates apply: requested AND accepted by the supervisor. Null until
     * the settings have loaded: starting at false drew (and ran) the locked screen for a
     * supervised device until the stored flag arrived, so screens wait on null instead.
     */
    val supervisedModeEnabled: StateFlow<Boolean?> = prefs.settings
        .map<_, Boolean?> { it.supervisionActive }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val unlockState = manager.unlockState

    init {
        // Finish a release whose approval was persisted before the flags were cleared, i.e.
        // a process death in that window. Reaching the gate means supervision still reads as
        // active, so this is the reliable place to apply the marker.
        viewModelScope.launch { prefs.applyPendingSupervisionRelease() }
    }

    /** Returns the id of the request this gate must wait for. */
    fun requestAccess(): String = manager.requestAccess()
    fun reset() = manager.resetUnlock()
}
