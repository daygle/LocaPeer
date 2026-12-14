package com.locapeer.sharing

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.data.entity.PeerSharingConfig
import com.locapeer.data.entity.scheduleRules
import com.locapeer.settings.AppPreferences
import com.locapeer.supervised.SupervisionChangeReporter
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import com.locapeer.util.launchToCompletion
import kotlinx.serialization.json.Json
import javax.inject.Inject

@HiltViewModel
class ScheduleViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val prefs: AppPreferences,
    private val configDao: PeerSharingConfigDao,
    private val changeReporter: SupervisionChangeReporter,
) : ViewModel() {

    val scope: String = savedStateHandle.get<String>("scope") ?: "global"
    val peerId: String = savedStateHandle.get<String>("peerId") ?: ""
    val peerName: String = savedStateHandle.get<String>("peerName") ?: ""

    private val _rules = MutableStateFlow<List<ScheduleRule>>(emptyList())
    val rules: StateFlow<List<ScheduleRule>> = _rules

    /** False until the stored rules have been read. Until then the empty list above is a
     *  placeholder, and saving "rules + new rule" from it would erase the stored schedule. */
    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded

    init {
        viewModelScope.launch {
            _rules.value = if (scope == "global") {
                prefs.settings.first().globalScheduleRules
            } else {
                configDao.getForPeer(peerId)?.scheduleRules() ?: emptyList()
            }
            _loaded.value = true
        }
    }

    fun saveRules(rules: List<ScheduleRule>) {
        if (!_loaded.value) return
        // Runs to completion: deleting a rule and leaving at once must not lose the save.
        launchToCompletion {
            // While supervised, the supervisor's schedule is locked like their pause switch: a
            // schedule with no active hours would cut their location off just the same.
            if (scope != "global") {
                val settings = prefs.settings.first()
                if (isActiveSupervisor(settings.supervisionActive, settings.supervisorPubkey, peerId)) return@launchToCompletion
            }
            _rules.value = rules
            if (scope == "global") {
                prefs.setGlobalScheduleRules(rules)
            } else {
                val rulesJson = Json.encodeToString(rules)
                val existing = configDao.getForPeer(peerId)
                if (existing != null) {
                    configDao.setScheduleRules(peerId, rulesJson)
                } else {
                    configDao.upsert(PeerSharingConfig(peerDeviceId = peerId, scheduleRulesJson = rulesJson))
                }
            }
            // Visibility: schedule changes control when location flows, so summarize them.
            if (scope == "global") {
                changeReporter.report(SupervisionChangeReporter.Areas.GLOBAL_SCHEDULE)
            } else {
                changeReporter.report(SupervisionChangeReporter.Areas.SCHEDULE_PEER, peerName.take(32))
            }
        }
    }
}
