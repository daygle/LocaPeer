package com.locapeer.settings

import com.locapeer.data.entity.PeerEntity
import com.locapeer.data.entity.PeerSharingConfig
import com.locapeer.data.entity.effectivePrecision
import com.locapeer.data.entity.scheduleRules
import com.locapeer.supervised.SupervisionChangeReporter.Areas

/** How a contact is shared with: their role and settings, both null for someone who isn't a contact. */
internal data class ContactSharing(val role: String?, val config: PeerSharingConfig?) {
    val sends get() = role == PeerEntity.ROLE_SEND || role == PeerEntity.ROLE_SEND_RECEIVE
    val sharing get() = config?.sharingEnabled ?: true
    val rules get() = config?.scheduleRules().orEmpty()
    val sos get() = config?.isSosContact == true
    fun shareEndsAt(nowSec: Long) = config?.temporaryShareEndsAtEpochSeconds?.takeIf { it > nowSec }
}

/**
 * What a restore changed in how a contact is shared with, as the areas a supervisor is told about.
 * The same changes made by hand are reported one by one. Settings that have no effect are left out:
 * those of a contact who receives no location, and those the [toSupervisor] doesn't obey.
 */
internal fun changedSharingAreas(
    before: ContactSharing,
    after: ContactSharing,
    toSupervisor: Boolean,
    nowSec: Long,
): List<String> = buildList {
    if (before.sends != after.sends) add(Areas.ROLE)
    // An SOS goes to its contacts whatever their role.
    if (before.sos != after.sos) add(Areas.SOS_CONTACT)
    if (toSupervisor || !(before.sends || after.sends)) return@buildList
    if (before.sharing != after.sharing) add(if (after.sharing) Areas.RESUME else Areas.PAUSE)
    if (before.config.effectivePrecision() != after.config.effectivePrecision()) add(Areas.PRECISION)
    if (before.rules != after.rules) add(Areas.SCHEDULE_PEER)
    val shareEnd = after.shareEndsAt(nowSec)
    if (before.shareEndsAt(nowSec) != shareEnd) {
        add(if (shareEnd != null) Areas.TEMP_SHARE_START else Areas.TEMP_SHARE_END)
    }
}
