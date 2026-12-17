package com.locapeer.supervised

import com.locapeer.crypto.CryptoUtils
import com.locapeer.util.backgroundScope
import com.locapeer.crypto.KeyManager
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.settings.AppPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SupervisedModeManager @Inject constructor(
    private val keyManager: KeyManager,
    private val crypto: CryptoUtils,
    private val relayClient: NostrRelayClient,
    private val prefs: AppPreferences
) {
    /**
     * Unlock progress. Every state except [Idle] carries the id of the request it belongs to:
     * the state is shared by all gates, so a gate may accept only an answer to its own request
     * (see [SupervisionGate]).
     */
    sealed class UnlockState {
        object Idle : UnlockState()
        data class Requesting(val requestId: String) : UnlockState()
        data class Approved(val requestId: String) : UnlockState()
        data class Denied(val requestId: String) : UnlockState()
        data class TimedOut(val requestId: String) : UnlockState()
    }

    private val _unlockState = MutableStateFlow<UnlockState>(UnlockState.Idle)
    val unlockState: StateFlow<UnlockState> = _unlockState.asStateFlow()

    /** Disable flow: supervised mode is released only after the supervisor answers a
     *  {@link NostrEventKind#SUPERVISED_DISABLE_REQUEST kind-1064} request. Until that
     *  answer the device stays gated - a local tap can no longer end supervision (it
     *  used to, silently, which is exactly what the supervisor model must prevent). */
    sealed class DisableState {
        object Idle : DisableState()
        data class Requesting(val requestId: String) : DisableState()
        object Denied : DisableState()
        object TimedOut : DisableState()
    }

    private val _disableState = MutableStateFlow<DisableState>(DisableState.Idle)
    val disableState: StateFlow<DisableState> = _disableState.asStateFlow()

    private val scope = backgroundScope("SupervisedModeManager")
    private val json = Json { ignoreUnknownKeys = true }

    companion object {
        /**
         * How long the device waits for the supervisor's answer. The receiver drops an answer
         * only once it is 300 s old (see HeartbeatReceiver's freshness window on both answer
         * paths), so a shorter wait here would report a timeout for an answer still on its way.
         */
        private const val ANSWER_TIMEOUT_MS = 300_000L
    }
    private var timeoutJob: Job? = null
    private var disableTimeoutJob: Job? = null

    /** Guards reserving a request id and its Requesting state as one step (see [requestAccess]). */
    private val requestLock = Any()

    init {
        // Finish a release the supervisor approved but a process death interrupted before the
        // flags were cleared. Doing it here (the singleton is built at app start, before any
        // background sharing work) rather than only when the gate screen opens stops the
        // device acting as supervised in the background until the UI is next shown.
        scope.launch {
            try {
                if (prefs.applyPendingSupervisionRelease()) {
                    android.util.Log.i("SupervisedModeManager", "Finished an interrupted supervision release")
                }
            } catch (e: Exception) {
                android.util.Log.w("SupervisedModeManager", "Failed to finish supervision release", e)
            }
        }
        // A registration publish interrupted by a process death, or lost to an outage, leaves
        // supervisionPending set with no answer on the way. Retry whenever a relay becomes
        // reachable - at start and on every reconnect - rather than only when the app opens.
        scope.launch {
            try {
                relayClient.relayStatus
                    .map { status -> status.values.any { connected -> connected } }
                    .distinctUntilChanged()
                    .filter { connected -> connected }
                    .collect {
                        try {
                            retryPendingSupervisionRegistration()
                            // A request published while every relay was down is still waiting for an
                            // answer: send it again now that delivery is possible.
                            retryPendingRequests()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            android.util.Log.w("SupervisedModeManager", "Register retry pass failed", e)
                        }
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("SupervisedModeManager", "Relay status observer failed", e)
            }
        }
    }

    /**
     * Asks the supervisor for access and returns the id of the request the caller must wait for.
     * A request that is already in flight is joined rather than duplicated, so the returned id is
     * also the id of that request.
     */
    fun requestAccess(): String {
        val requestId = UUID.randomUUID().toString()
        // Reserve the id and state before publishing. Two taps can no longer start two requests,
        // and an approval that arrives while the event is still being sent is matched by id
        // instead of landing while the state is still Idle and being dropped.
        val reservedId = reserveUnlockRequest(requestId)
        if (reservedId == requestId) scope.launch { sendUnlockRequest(requestId) }
        return reservedId
    }

    /** Reserves [requestId] and starts its timeout; returns the id the caller must wait for. */
    private fun reserveUnlockRequest(requestId: String): String {
        synchronized(requestLock) {
            val pending = _unlockState.value as? UnlockState.Requesting
            if (pending != null) return pending.requestId
            _unlockState.value = UnlockState.Requesting(requestId)
            timeoutJob?.cancel()
            timeoutJob = scope.launch {
                delay(ANSWER_TIMEOUT_MS)
                synchronized(requestLock) {
                    if (unlockRequestId() == requestId) {
                        _unlockState.value = UnlockState.TimedOut(requestId)
                    }
                }
            }
            return requestId
        }
    }

    private suspend fun sendUnlockRequest(requestId: String) {
        val settings = prefs.settings.first()
        val supervisorPubkey = settings.supervisorPubkey
        // Not supervised any more: drop the reservation instead of leaving the UI waiting on an
        // answer that was never requested.
        if (supervisorPubkey.isEmpty()) return abandonUnlockRequest(requestId)
        // The supervisor may already have answered while this request was being prepared.
        if (unlockRequestId() != requestId) return
        try {
            val (privHex, pubHex) = keyManager.ensureKeypair()
            val payload = json.encodeToString(
                UnlockRequestPayload(
                    requestId = requestId,
                    deviceName = settings.displayName.ifBlank { pubHex.take(8) }
                )
            )
            val encrypted = crypto.nip44Encrypt(crypto.hexToBytes(privHex), supervisorPubkey, payload)
            val event = NostrEvent.build(
                privKeyHex = privHex,
                pubKeyHex = pubHex,
                kind = NostrEventKind.SUPERVISED_UNLOCK_REQUEST,
                content = encrypted,
                tags = listOf(listOf("p", supervisorPubkey)),
                crypto = crypto
            )
            relayClient.publishEvent(event)
        } catch (e: Exception) {
            android.util.Log.w("SupervisedModeManager", "Failed to send unlock request", e)
            abandonUnlockRequest(requestId)
        }
    }

    private fun unlockRequestId(): String? =
        (_unlockState.value as? UnlockState.Requesting)?.requestId

    /** Clears a reservation that never reached the relay (or was answered before it did). */
    private fun abandonUnlockRequest(requestId: String) {
        synchronized(requestLock) {
            if (unlockRequestId() != requestId) return
            timeoutJob?.cancel()
            _unlockState.value = UnlockState.Idle
        }
    }

    fun handleResponse(requestId: String, approved: Boolean) {
        synchronized(requestLock) {
            if (unlockRequestId() != requestId) return
            timeoutJob?.cancel()
            _unlockState.value = if (approved) UnlockState.Approved(requestId) else UnlockState.Denied(requestId)
        }
    }

    /** Ask the supervisor to release supervised mode. Approval arrives as kind 1065
     *  (see [handleDisableResponse]); the local state is never cleared optimistically.
     *  A pending (not accepted) request can still be cancelled freely by the UI -
     *  supervision isn't in force yet. */
    fun requestDisable() {
        val requestId = UUID.randomUUID().toString()
        // Same reservation as unlock: the supervisor's 1065 answer can otherwise race the publish
        // and be ignored, leaving supervision gated until the timeout.
        if (!beginDisableRequest(requestId)) return
        scope.launch { sendDisableRequest(requestId) }
    }

    private fun beginDisableRequest(requestId: String): Boolean {
        synchronized(requestLock) {
            if (_disableState.value is DisableState.Requesting) return false
            _disableState.value = DisableState.Requesting(requestId)
            disableTimeoutJob?.cancel()
            disableTimeoutJob = scope.launch {
                delay(ANSWER_TIMEOUT_MS)
                synchronized(requestLock) {
                    if (disableRequestId() == requestId) {
                        _disableState.value = DisableState.TimedOut
                    }
                }
            }
        }
        return true
    }

    private suspend fun sendDisableRequest(requestId: String) {
        val settings = prefs.settings.first()
        val supervisorPubkey = settings.supervisorPubkey
        // Only an active (accepted) supervision needs the supervisor's release; the UI cancels
        // pending requests locally.
        if (supervisorPubkey.isEmpty() || !settings.supervisionActive) return abandonDisableRequest(requestId)
        if (disableRequestId() != requestId) return
        try {
            val (privHex, pubHex) = keyManager.ensureKeypair()
            val payload = json.encodeToString(
                SupervisedDisableRequestPayload(
                    requestId = requestId,
                    deviceName = settings.displayName.ifBlank { pubHex.take(8) }
                )
            )
            val encrypted = crypto.nip44Encrypt(crypto.hexToBytes(privHex), supervisorPubkey, payload)
            val event = NostrEvent.build(
                privKeyHex = privHex,
                pubKeyHex = pubHex,
                kind = NostrEventKind.SUPERVISED_DISABLE_REQUEST,
                content = encrypted,
                tags = listOf(listOf("p", supervisorPubkey)),
                crypto = crypto
            )
            relayClient.publishEvent(event)
        } catch (e: Exception) {
            android.util.Log.w("SupervisedModeManager", "Failed to send disable request", e)
            abandonDisableRequest(requestId)
        }
    }

    private fun disableRequestId(): String? =
        (_disableState.value as? DisableState.Requesting)?.requestId

    private fun abandonDisableRequest(requestId: String) {
        synchronized(requestLock) {
            if (disableRequestId() != requestId) return
            disableTimeoutJob?.cancel()
            _disableState.value = DisableState.Idle
        }
    }

    fun cancelDisableRequest() {
        synchronized(requestLock) {
            disableTimeoutJob?.cancel()
            _disableState.value = DisableState.Idle
        }
    }

    /** The supervisor's answer to our disable request. Approving ends supervised mode
     *  locally (and symmetrically: the supervisor clears its own isMySupervised flag on
     *  the same action); a denial keeps supervision in force, so a retry clock cannot
     *  brute-force its way out of the gate. */
    fun handleDisableResponse(requestId: String, approved: Boolean) {
        var releaseApproved = false
        synchronized(requestLock) {
            val current = _disableState.value
            if (current is DisableState.Requesting && current.requestId == requestId) {
                disableTimeoutJob?.cancel()
                if (approved) {
                    _disableState.value = DisableState.Idle
                    releaseApproved = true
                } else {
                    _disableState.value = DisableState.Denied
                }
            }
        }
        if (releaseApproved) {
            scope.launch {
                try {
                    // Persist the decision first: if the process dies before the flags are
                    // cleared, the marker lets the next start finish the release rather than
                    // leaving this device gated after the supervisor already released it.
                    prefs.markSupervisionReleaseApproved()
                    prefs.clearSupervisedMode()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w("SupervisedModeManager", "Failed to persist supervision release", e)
                }
            }
        }
    }

    /**
     * Ends the settings-unlock session only. Called by every [SupervisionGate] as it leaves the
     * screen, so it must not touch a pending disable request: losing that reservation made the
     * device ignore the supervisor's approval, while the supervisor - having released it -
     * then ignored every further request from the still-gated device.
     */
    fun resetUnlock() {
        synchronized(requestLock) {
            timeoutJob?.cancel()
            _unlockState.value = UnlockState.Idle
        }
    }

    /** Clears every request state: supervision ended, or a pending registration was withdrawn. */
    fun reset() {
        synchronized(requestLock) {
            timeoutJob?.cancel()
            _unlockState.value = UnlockState.Idle
            disableTimeoutJob?.cancel()
            _disableState.value = DisableState.Idle
        }
    }

    fun sendRegisterRequest(supervisorPubkey: String) {
        scope.launch { publishRegisterRequest(supervisorPubkey) }
    }

    /**
     * Resend an unlock or disable request that is still waiting for an answer. The same request
     * id is reused, so the supervisor's answer matches the reservation already made here (and
     * its own duplicate suppression keeps one dialog), while the original timeout keeps
     * running: a retry cannot extend the wait.
     */
    private suspend fun retryPendingRequests() {
        unlockRequestId()?.let { sendUnlockRequest(it) }
        disableRequestId()?.let { sendDisableRequest(it) }
    }

    /** Send the registration request only while it is still pending and never published. */
    private suspend fun retryPendingSupervisionRegistration() {
        val settings = prefs.settings.first()
        if (!settings.supervisionPending || settings.supervisionRequestSent ||
            settings.supervisorPubkey.isEmpty()
        ) return
        publishRegisterRequest(settings.supervisorPubkey)
    }

    /**
     * Publish the kind-1055 register request and mark it sent. Failures are logged, not thrown:
     * this runs in a bare background scope, where an escaping exception would crash the process.
     * Leaving the request unmarked means the next start (or an explicit retry) sends it again.
     */
    private suspend fun publishRegisterRequest(supervisorPubkey: String) {
        try {
            val settings = prefs.settings.first()
            if (supervisorPubkey.isEmpty() || !settings.supervisionPending ||
                settings.supervisionRequestSent || settings.supervisorPubkey != supervisorPubkey
            ) return
            val (privHex, pubHex) = keyManager.ensureKeypair()
            // One of our own enabled relays (a connected one if any): a peer's relay we happen
            // to be connected to is not somewhere the supervisor can reach us later.
            val myRelay = relayClient.advertisedRelay()
            val payload = json.encodeToString(
                SupervisedRegisterPayload(
                    devicePubkeyHex = pubHex,
                    deviceName = settings.displayName.ifBlank { pubHex.take(8) },
                    deviceRelayUrl = myRelay,
                    // The stored request time, so the answer can be matched to THIS request
                    // rather than to whatever is pending when it arrives.
                    requestedAt = settings.supervisionRequestedAt.takeIf { it > 0 },
                )
            )
            val encrypted = crypto.nip44Encrypt(crypto.hexToBytes(privHex), supervisorPubkey, payload)
            val event = NostrEvent.build(
                privKeyHex = privHex,
                pubKeyHex = pubHex,
                kind = NostrEventKind.SUPERVISED_REGISTER,
                content = encrypted,
                tags = listOf(listOf("p", supervisorPubkey)),
                crypto = crypto
            )
            // Re-check right before the (non-suspending) publish: the request may have been
            // withdrawn or replaced while the event was being built.
            val current = prefs.settings.first()
            if (!current.supervisionPending || current.supervisionRequestSent ||
                current.supervisorPubkey != supervisorPubkey ||
                current.supervisionRequestedAt != settings.supervisionRequestedAt
            ) return
            relayClient.publishEvent(event)
            prefs.markSupervisionRequestSent(supervisorPubkey, settings.supervisionRequestedAt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("SupervisedModeManager", "Failed to send register request", e)
        }
    }

    /** Best-effort kind-1066 notice to the supervisor that this device is erasing its
     *  identity, sent while the signing key still exists. Suspends so the erase flow can give
     *  it a bounded window before it closes the database the event is queued in; the erase
     *  still proceeds whether or not delivery succeeds (which is also why the wipe alert is not
     *  an approval - it only makes the escape visible). */
    suspend fun sendWipeNotice() {
        val settings = prefs.settings.first()
        if (!settings.supervisionActive) return
        val supervisorPubkey = settings.supervisorPubkey
        if (supervisorPubkey.isEmpty()) return
        val (privHex, pubHex) = keyManager.ensureKeypair()
        val payload = json.encodeToString(SupervisedWipePayload(devicePubkeyHex = pubHex))
        val encrypted = crypto.nip44Encrypt(crypto.hexToBytes(privHex), supervisorPubkey, payload)
        val event = NostrEvent.build(
            privKeyHex = privHex,
            pubKeyHex = pubHex,
            kind = com.locapeer.nostr.NostrEventKind.SUPERVISED_WIPE_NOTICE,
            content = encrypted,
            tags = listOf(listOf("p", supervisorPubkey)),
            crypto = crypto
        )
        // Subscribe before publishing so even an immediate OK is observed. The erase
        // caller bounds the entire operation, including the wait for a relay.
        relayClient.okEvents.onSubscription { relayClient.publishEvent(event) }.first { it == event.id }
    }
}
