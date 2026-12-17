package com.locapeer.invite

import androidx.lifecycle.ViewModel
import com.locapeer.data.dao.PendingRequestDao
import com.locapeer.data.entity.PendingRequestEntity
import com.locapeer.supervised.ContactAddApprovalManager.AddResult
import android.util.Log
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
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

    /** Guards [awaitingAttempt] and supervisor result transitions (callbacks run off the main thread). */
    private val attemptLock = Any()

    /** Identifies the accept attempt waiting for the supervisor, or null once decided or withdrawn. */
    private var awaitingAttempt: Any? = null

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
            // Per-action approval: while supervised, the supervisor personally allows this NEW
            // sharing destination by name, so the screen stays up until their answer. Both paths
            // share one callback: an unsupervised outcome arrives immediately.
            val supervised = prefs.settings.first().supervisionActive
            val attempt = Any()
            synchronized(attemptLock) {
                awaitingAttempt = attempt
                _state.value = if (supervised) IncomingRequestState.WaitingApproval
                    else IncomingRequestState.Loading
            }
            try {
                actions.accept(request, locationRole, messagingEnabled) { result ->
                    onSupervisorResult(attempt, result)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("IncomingShareRequestVM", "Contact-add request failed", e)
                synchronized(attemptLock) {
                    if (awaitingAttempt === attempt) {
                        awaitingAttempt = null
                        // Back to the choices so the user can retry instead of showing "done".
                        _state.value = IncomingRequestState.Idle
                    }
                }
                return@launchToCompletion
            }
            // PendingRequestActions reports an immediate unsupervised outcome through the
            // callback. If this attempt is still pending after it returns, the request was
            // queued for the supervisor: show the waiting state even if supervision began
            // after the check above.
            synchronized(attemptLock) {
                if (awaitingAttempt === attempt) {
                    _state.value = IncomingRequestState.WaitingApproval
                }
            }
        }
    }

    /** Applies one supervisor outcome; ignores stale attempts and a withdrawn attempt's denial. */
    private fun onSupervisorResult(attempt: Any, result: AddResult) {
        synchronized(attemptLock) {
            val current = awaitingAttempt
            if (current !== attempt) {
                // Withdrawing reports DENIED for the dropped request; the user cancelled, so
                // don't show it as the supervisor's answer. A completed accept still counts
                // when no newer attempt is waiting: the supervisor approved it before cancel.
                if (result != AddResult.COMPLETED || current != null) return
            }
            awaitingAttempt = null
            _state.value = when {
                result == AddResult.COMPLETED -> IncomingRequestState.Done
                _state.value == IncomingRequestState.WaitingApproval -> IncomingRequestState.SupervisorDenied
                else -> IncomingRequestState.Done
            }
        }
    }

    /** Withdraws the accept sent to the supervisor and returns to the request's choices. */
    fun cancelWaiting(request: PendingRequestEntity) {
        // Detach the callback first: withdrawing reports DENIED for this request, which must not
        // surface as the supervisor's answer.
        synchronized(attemptLock) {
            if (_state.value != IncomingRequestState.WaitingApproval) return
            awaitingAttempt = null
        }
        // Run to completion so the withdrawal cannot be cut short by leaving the screen; keep
        // a final state the supervisor's answer set while cancelling, else return to Idle.
        launchToCompletion {
            try {
                actions.cancelAccept(request.senderPubkey)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("IncomingShareRequestVM", "Withdrawing the contact-add request failed", e)
            }
            synchronized(attemptLock) {
                if (_state.value == IncomingRequestState.WaitingApproval) {
                    _state.value = IncomingRequestState.Idle
                }
            }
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
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("IncomingShareRequestVM", "Incoming request action failed", e)
            } finally {
                _state.value = IncomingRequestState.Done
            }
        }
    }
}
