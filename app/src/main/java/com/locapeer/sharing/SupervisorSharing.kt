package com.locapeer.sharing

import com.locapeer.settings.AppSettings

/**
 * True when [peerPubkey] is this device's active supervisor. While supervised, location must keep
 * reaching the supervisor: the per-contact pause and the per-contact schedule do not apply to them.
 *
 * The settings screens lock both controls for the supervisor, but that only stops new changes. A
 * pause or an empty schedule set before supervision began would otherwise keep every heartbeat
 * from the supervisor while supervision reports itself as active, so the sender checks this too.
 */
internal fun isActiveSupervisor(supervisionActive: Boolean, supervisorPubkey: String, peerPubkey: String): Boolean =
    supervisionActive && supervisorPubkey.isNotEmpty() && supervisorPubkey.equals(peerPubkey, ignoreCase = true)

/**
 * Whether one of [people] is the supervisor this device is under, so that cutting them off must be
 * refused. Everyone may be while the settings, and with them the supervisor's key, can't be read.
 */
internal fun AppSettings.mayBeSupervisedBy(people: Collection<String>): Boolean =
    unreadable || people.any { isActiveSupervisor(supervisionActive, supervisorPubkey, it) }

internal fun AppSettings.mayBeSupervisedBy(pubkey: String): Boolean = mayBeSupervisedBy(listOf(pubkey))
