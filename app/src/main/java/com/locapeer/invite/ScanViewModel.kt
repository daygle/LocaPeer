package com.locapeer.invite

import android.util.Log
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import com.locapeer.crypto.KeyManager
import com.locapeer.settings.AppPreferences
import com.locapeer.supervised.ContactAddApprovalManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import com.locapeer.util.launchToCompletion
import kotlinx.serialization.json.Json
import javax.inject.Inject

private const val MAX_INVITE_NAME_LENGTH = 64

data class ScanState(
    val success: Boolean = false,
    val addedName: String = "",
    val error: String? = null,
    /** Name of a parsed-but-not-yet-confirmed invite awaiting explicit user approval. */
    val pendingName: String? = null,
    /** True while the supervisor is deciding a supervised contact-add request (kind 1067). */
    val awaitingSupervisor: Boolean = false,
)

@HiltViewModel
class ScanViewModel @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
    private val keyManager: KeyManager,
    private val prefs: AppPreferences,
    private val contactAddApprovalManager: ContactAddApprovalManager,
) : ViewModel() {

    private val _scanState = MutableStateFlow(ScanState())
    val scanState: StateFlow<ScanState> = _scanState

    /** One request to add a contact; identity tells a repeated request for the same invite apart. */
    private class Attempt(val invite: InviteData)

    /** Where the scan is. The camera and links are ignored in every step but [Ready] and [Failed]. */
    private sealed interface Step {
        /** Waiting for a scan. */
        data object Ready : Step
        /** An invite waits for the user's explicit confirmation. */
        class Staged(val invite: InviteData) : Step
        /** Confirmed: the add is running, or the supervisor is deciding it. */
        class Adding(val attempt: Attempt) : Step
        /** The user took the request back; it may still complete before that takes effect. */
        class Withdrawing(val attempt: Attempt) : Step
        /** The add was refused or went wrong. Another invite can be scanned. */
        class Failed(val invite: InviteData) : Step
        data object Added : Step
    }

    /** Guards [step] together with the state shown: results arrive off the main thread. */
    private val lock = Any()
    private var step: Step = Step.Ready
    private val json = Json { ignoreUnknownKeys = true }
    private var openedLink: String? = null

    /** Moves to [next] and shows [shown], if the current step passes [from]. */
    private inline fun move(next: Step, shown: ScanState, from: (Step) -> Boolean = { true }): Boolean =
        synchronized(lock) {
            if (!from(step)) return false
            step = next
            _scanState.value = shown
            true
        }

    private fun Step.acceptsScan(): Boolean = this is Step.Ready || this is Step.Failed

    private fun acceptsScan(): Boolean = synchronized(lock) { step.acceptsScan() }

    /** Shows why a scan was refused, unless something else has happened since it was read. */
    private fun showError(message: Int) {
        val shown = ScanState(error = context.getString(message))
        synchronized(lock) { if (step.acceptsScan()) _scanState.value = shown }
    }

    private fun confirmationOf(invite: InviteData) = ScanState(
        pendingName = invite.displayName.ifBlank { null }
            ?: context.getString(com.locapeer.R.string.scan_fallback_contact)
    )

    /**
     * Parse and validate an invite, then stage it for explicit confirmation instead of
     * adding the contact immediately. Establishing two-way location sharing must be a
     * deliberate user action - a scanned QR or, more importantly, a `locapeer://` deep
     * link that a webpage or message could trigger, must not silently add a contact.
     */
    fun processQrCode(raw: String) {
        if (!acceptsScan()) return
        // A QR made from a shared invite link holds the link, not the JSON the app's own QR
        // holds; it used to be refused as an invalid invite.
        if (raw.startsWith("locapeer://")) {
            processInviteLink(raw)
            return
        }
        // A deep link can carry any amount of text. Refuse an oversized one before the parser
        // allocates a tree for it: a real invite is a few hundred bytes.
        if (!isAcceptableInviteLength(raw)) {
            Log.w("ScanViewModel", "Refusing an invite of ${raw.length} characters")
            showError(com.locapeer.R.string.scan_error_invalid_link)
            return
        }
        try {
            val invite = json.decodeFromString<InviteData>(raw)
            if (!isValidPubKeyHex(invite.publicKeyHex) || !isValidPubKeyHex(invite.deviceId)) {
                showError(com.locapeer.R.string.scan_error_bad_pubkey)
                return
            }
            // A device is identified by its Nostr key: deviceId and publicKeyHex must be the
            // same key. Rejecting a mismatch prevents a crafted invite from upserting an
            // existing peer row (keyed by deviceId) while pointing publicKeyHex at an
            // attacker-controlled key - which would hijack whose key we encrypt to/verify from.
            if (!invite.publicKeyHex.equals(invite.deviceId, ignoreCase = true)) {
                showError(com.locapeer.R.string.scan_error_key_mismatch)
                return
            }
            // The relay URL decides where the new contact is reachable and it is
            // peer-controlled. A refused URL would still be stored in the peer row, leaving a
            // contact that can never connect, so refuse the invite and say the link is unusable.
            val relayUrl = inviteRelayUrlOrNull(invite.relayUrl)
            if (relayUrl == null) {
                Log.w("ScanViewModel", "Refusing an invite with an unusable relay URL")
                showError(com.locapeer.R.string.scan_error_invalid_link)
                return
            }
            // Nostr serializes pubkeys as lowercase hex; normalize so the stored peer row
            // matches later events (and dedupes against an existing lowercase row).
            val canonicalKey = invite.publicKeyHex.lowercase()
            // The display name is attacker-controlled (a deep link can carry anything); bound it
            // before it reaches the confirmation dialog, the contact row and notifications.
            val staged = invite.copy(
                publicKeyHex = canonicalKey,
                deviceId = canonicalKey,
                relayUrl = relayUrl,
                displayName = invite.displayName.trim().take(MAX_INVITE_NAME_LENGTH),
            )
            val _ = move(Step.Staged(staged), confirmationOf(staged)) { it.acceptsScan() }
        } catch (e: Exception) {
            // The input is untrusted (a deep link can carry anything) and parser messages echo
            // it back verbatim, so log the detail and show the localised message instead.
            Log.w("ScanViewModel", "Invite could not be parsed", e)
            showError(com.locapeer.R.string.scan_error_invalid_link)
        }
    }

    /** Commit the staged invite: add the contact and send the track request.
     *  While supervised this is a per-action decision: the supervisor is asked (kind
     *  1067) to approve adding THIS contact by name, and the add only happens after
     *  their answer - scanning a QR can no longer create a new sharing destination
     *  behind their back. */
    fun confirmAdd() {
        val attempt = synchronized(lock) {
            // Null for a second tap: adding again would send a second request.
            val staged = step as? Step.Staged ?: return
            Attempt(staged.invite).also { step = Step.Adding(it) }
        }
        val invite = attempt.invite
        // Runs to the end even if the user leaves the screen: cancelled between the contact row
        // and the track request, the add left a SEND_RECEIVE contact who was never asked, and
        // the roll-back below (which only runs on a failed send) never ran.
        launchToCompletion {
            val isCurrent = { step: Step -> step is Step.Adding && step.attempt === attempt }
            val awaitingSupervisor = ScanState(awaitingSupervisor = true)
            try {
                // Adding yourself would make every heartbeat and message loop back to this device.
                if (invite.publicKeyHex == keyManager.ensureKeypair().second) {
                    val ownInvite = context.getString(com.locapeer.R.string.scan_error_own_invite)
                    val _ = move(Step.Ready, ScanState(error = ownInvite), isCurrent)
                    return@launchToCompletion
                }
                // The manager runs an unsupervised add immediately and asks the supervisor while
                // supervised; both report their outcome through the same callback.
                if (prefs.settings.first().supervisionActive) {
                    val _ = move(Step.Adding(attempt), awaitingSupervisor, isCurrent)
                }
                contactAddApprovalManager.requestAdd(
                    contactPubkeyHex = invite.publicKeyHex,
                    contactName = invite.displayName,
                    action = ContactAddApprovalManager.AddAction.OutboundScan(invite),
                ) { result ->
                    onSupervisorResult(attempt, result)
                }
                // No outcome yet means the request was queued for the supervisor (which can
                // happen even when supervision began after the check above).
                val _ = move(Step.Adding(attempt), awaitingSupervisor, isCurrent)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("ScanViewModel", "Adding the contact failed", e)
                val failed = context.getString(com.locapeer.R.string.scan_error_unknown)
                val _ = move(Step.Failed(invite), ScanState(error = failed), isCurrent)
            }
        }
    }

    /** Applies the outcome of [attempt], unless the screen has moved on to something else. */
    private fun onSupervisorResult(attempt: Attempt, result: ContactAddApprovalManager.AddResult) {
        val invite = attempt.invite
        // The manager reports completion only after the physical add finishes.
        if (result == ContactAddApprovalManager.AddResult.COMPLETED) {
            // Counts even when it was withdrawn too late or first seemed to fail, but only while the
            // same invite is still here: a late result must not overwrite a newly scanned one.
            val _ = move(Step.Added, ScanState(success = true, addedName = invite.displayName)) { step ->
                when (step) {
                    is Step.Adding -> step.attempt === attempt
                    is Step.Withdrawing -> step.attempt === attempt
                    is Step.Staged -> step.invite == invite
                    is Step.Failed -> step.invite == invite
                    Step.Ready, Step.Added -> false
                }
            }
            return
        }
        // Withdrawing reports DENIED for the dropped request; the user cancelled, so only a request
        // that is still running shows it as the supervisor's answer.
        val message = context.getString(
            if (result == ContactAddApprovalManager.AddResult.DENIED) com.locapeer.R.string.scan_add_denied
            else com.locapeer.R.string.scan_error_unknown
        )
        val _ = move(Step.Failed(invite), ScanState(error = message)) { it is Step.Adding && it.attempt === attempt }
    }

    private fun isValidPubKeyHex(hex: String): Boolean =
        hex.length == 64 && hex.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }

    /** The link this screen was opened with. Read once: turning the phone builds the screen again,
     *  and must not bring back an invite the user has cancelled. */
    fun processOpenedLink(link: String) {
        if (link == openedLink) return
        openedLink = link
        processInviteLink(link)
    }

    fun processInviteLink(input: String) {
        // Also while an invite is staged, being added or added: a bad link must not replace that.
        if (!acceptsScan()) return
        try {
            val data = if (input.startsWith("locapeer://")) {
                val uri = input.toUri()
                uri.getQueryParameter("data") ?: throw Exception("Missing data parameter")
            } else {
                input
            }
            // URL_SAFE + NO_WRAP covers the Base64.getUrlEncoder().withoutPadding() output.
            // Refuse an oversized parameter before the decoder allocates: Base64 decoding a
            // link from any app or web page must stay cheap.
            if (data.length > MAX_INVITE_LINK_DATA_CHARS) {
                Log.w("ScanViewModel", "Refusing invite data of ${data.length} characters")
                showError(com.locapeer.R.string.scan_error_invalid_link)
                return
            }
            val decodedBytes = android.util.Base64.decode(data, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP)
            val raw = String(decodedBytes, Charsets.UTF_8)
            processQrCode(raw)
        } catch (e: Exception) {
            Log.e("ScanViewModel", "Invite link processing failed", e)
            showError(com.locapeer.R.string.scan_error_invalid_link)
        }
    }

    /** Withdraws the add sent to the supervisor and returns to the confirmation step. */
    fun cancelSupervisorRequest() {
        val attempt = synchronized(lock) {
            val adding = step as? Step.Adding ?: return
            adding.attempt.also { step = Step.Withdrawing(it) }
        }
        val invite = attempt.invite
        // Withdrawing runs to the end even if the screen closes: otherwise a still-pending
        // request could complete the add behind the user's back after they cancelled it.
        launchToCompletion {
            try {
                contactAddApprovalManager.cancelPending(invite.publicKeyHex)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("ScanViewModel", "Withdrawing the contact-add request failed", e)
            }
            // Not when the add completed while cancelling: that result stays.
            val _ = move(Step.Staged(invite), confirmationOf(invite)) {
                it is Step.Withdrawing && it.attempt === attempt
            }
        }
    }

    fun reset() {
        val _ = move(Step.Ready, ScanState())
    }
}
