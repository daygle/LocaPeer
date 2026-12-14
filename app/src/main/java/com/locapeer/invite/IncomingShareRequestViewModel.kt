package com.locapeer.invite

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.locapeer.data.dao.PendingRequestDao
import com.locapeer.data.entity.PendingRequestEntity
import android.util.Log
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import com.locapeer.util.launchToCompletion
import javax.inject.Inject

sealed class IncomingRequestState {
    object Idle : IncomingRequestState()
    object Loading : IncomingRequestState()
    object Done : IncomingRequestState()
    /** Supervised: the accept went out as a per-action request (kind 1067); the screen
     *  stays up showing a waiting indicator until the supervisor's decision completes
     *  the accept, or the user cancels it ([IncomingShareRequestViewModel.cancelWaiting]). */
    object WaitingApproval : IncomingRequestState()
    /** Supervised: the supervisor declined the accept, or didn't answer in time. The stored
     *  request stays, so it can be accepted again or declined. */
    object SupervisorDenied : IncomingRequestState()
}

@HiltViewModel
class IncomingShareRequestViewModel @Inject constructor(
    private val pendingRequestDao: PendingRequestDao,
    private val actions: PendingRequestActions,
    private val prefs: com.locapeer.settings.AppPreferences,
) : ViewModel() {

    private val _state = MutableStateFlow<IncomingRequestState>(IncomingRequestState.Idle)
    val state: StateFlow<IncomingRequestState> = _state

    // The activity is exported: only the stored request, never intent extras, may supply
    // the name and suggested role displayed in the consent screen.
    fun observeRequest(senderPubkey: String) = pendingRequestDao.observeByPubkey(senderPubkey)

    // Accept and decline run to the end even if the user leaves the screen: cancelled after the
    // request row is consumed but before the answer is recorded, the requester was never told.
    fun accept(request: PendingRequestEntity, locationRole: String, messagingEnabled: Boolean) {
        launchToCompletion {
            // Don't apply choices made for an older request if this peer replaced it while
            // the dialog was open.
            if (pendingRequestDao.getByPubkey(request.senderPubkey) != request) return@launchToCompletion
            val supervisionActive = prefs.settings.first().supervisionActive
            if (supervisionActive) {
                // Per-action approval: the supervisor personally allows this NEW sharing
                // destination by name. Keep the screen up in a waiting state instead of
                // treating the tap as "done" - actions.accept() only REQUESTS here; the
                // real accept runs when the supervisor answers.
                _state.value = IncomingRequestState.WaitingApproval
                try {
                    actions.accept(request, locationRole, messagingEnabled) { result ->
                        // Only a screen still waiting on this answer reacts to it (Cancel may
                        // already have returned it to the choices).
                        if (_state.value == IncomingRequestState.WaitingApproval) {
                            _state.value = when (result) {
                                com.locapeer.supervised.ContactAddApprovalManager.AddResult.COMPLETED ->
                                    IncomingRequestState.Done
                                else -> IncomingRequestState.SupervisorDenied
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e("IncomingShareRequestVM", "Contact-add request failed", e)
                    _state.value = IncomingRequestState.Done
                }
            } else {
                respond(request.senderPubkey) { current ->
                    if (current == request) actions.accept(current, locationRole, messagingEnabled)
                }
            }
        }
    }

    /** Withdraws the accept sent to the supervisor and returns to the request's choices. */
    fun cancelWaiting(request: PendingRequestEntity) {
        if (_state.value != IncomingRequestState.WaitingApproval) return
        viewModelScope.launch {
            try {
                actions.cancelAccept(request.senderPubkey)
            } catch (e: Exception) {
                Log.e("IncomingShareRequestVM", "Withdrawing the contact-add request failed", e)
            }
            _state.value = IncomingRequestState.Idle
        }
    }

    fun decline(request: PendingRequestEntity) {
        respond(request.senderPubkey) { current ->
            if (current == request) actions.decline(current)
        }
    }

    private fun respond(senderPubkey: String, action: suspend (PendingRequestEntity) -> Unit) {
        launchToCompletion {
            _state.value = IncomingRequestState.Loading
            try {
                pendingRequestDao.getByPubkey(senderPubkey)?.let { action(it) }
            } finally {
                _state.value = IncomingRequestState.Done
            }
        }
    }
}
