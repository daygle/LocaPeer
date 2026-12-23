package com.locapeer.settings

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.MutablePreferences
import kotlinx.serialization.Serializable

/** Must be called inside a DataStore edit so competing answers cannot both succeed. */
internal fun applySupervisionRegistrationResponse(
    prefs: MutablePreferences, supervisorPubkey: String, requestedAt: Long, accepted: Boolean
): Boolean {
    if (prefs[KEY_SUPERVISED_MODE] != true || prefs[KEY_SUPERVISION_PENDING] != true ||
        prefs[KEY_SUPERVISOR_PUBKEY] != supervisorPubkey ||
        (prefs[KEY_SUPERVISION_REQUESTED_AT] ?: 0L) != requestedAt
    ) return false
    prefs[KEY_SUPERVISION_PENDING] = false
    prefs[KEY_SUPERVISION_REQUEST_SENT] = false
    if (!accepted) {
        prefs[KEY_SUPERVISED_MODE] = false
        prefs[KEY_SUPERVISOR_PUBKEY] = ""
    }
    return true
}

/**
 * A supervision registration this device withdrew before the supervisor answered it. A late
 * accept is declined only when it matches one of these, so a contact cannot make this device
 * publish a decline by sending an accept nobody asked for.
 */
@Serializable
data class WithdrawnSupervisionRequest(
    val supervisorPubkey: String,
    val requestedAt: Long,
    val withdrawnAtMs: Long
)

/** How long a withdrawn registration can still be matched by a late accept. */
internal const val WITHDRAWN_REQUEST_MAX_AGE_MS = 24 * 60 * 60_000L

/** Bound on stored withdrawn registrations; far more than one device can withdraw in a day. */
internal const val MAX_WITHDRAWN_REQUESTS = 8

/** The entries of [requests] that do not name [supervisorPubkey]. */
internal fun forgottenWithdrawnRequests(
    requests: List<WithdrawnSupervisionRequest>,
    supervisorPubkey: String
): List<WithdrawnSupervisionRequest> =
    requests.filterNot { it.supervisorPubkey.equals(supervisorPubkey, ignoreCase = true) }

/**
 * The registration [supervisorPubkey]'s accept answers, or null when it answers none this device
 * withdrew. Both the supervisor and the request time must match. A legacy accept without the
 * request time cannot identify which withdrawal it answers.
 */
internal fun List<WithdrawnSupervisionRequest>.matchingWithdrawnRequest(
    supervisorPubkey: String, requestedAt: Long?, nowMs: Long
): WithdrawnSupervisionRequest? = lastOrNull { entry ->
    nowMs - entry.withdrawnAtMs <= WITHDRAWN_REQUEST_MAX_AGE_MS &&
        entry.supervisorPubkey.equals(supervisorPubkey, ignoreCase = true) &&
        entry.requestedAt == requestedAt
}
