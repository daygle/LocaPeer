package com.locapeer.sos

import android.os.SystemClock
import androidx.annotation.StringRes
import com.locapeer.R
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.nostr.NostrRelayClient
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import javax.inject.Inject
import javax.inject.Singleton

/** Why an SOS that was asked for alerts nobody. [reason] is null if there is nothing more to say. */
internal enum class SosTrouble(@param:StringRes val title: Int, @param:StringRes val reason: Int?, @param:StringRes val advice: Int?) {
    NOT_STARTED(R.string.sos_not_started_title, null, R.string.sos_not_started_message),
    NO_CONTACTS(R.string.sos_not_sent_title, R.string.sos_no_contacts, null),
    NO_LOCATION(R.string.sos_not_sent_title, R.string.contacts_no_location_yet, R.string.sos_not_sent_message),
    OFFLINE(R.string.sos_not_sent_title, R.string.relays_down_offline, R.string.sos_not_sent_message),
    NOT_ACCEPTED(R.string.sos_not_sent_title, R.string.relays_down_failed, R.string.sos_not_sent_message),
}

/** Watches this device's own SOS, so that nobody counts on help that was never asked for. */
@Singleton
class SosTroubles @Inject constructor(
    sosManager: SosManager,
    delivery: SosDelivery,
    sharingConfigDao: PeerSharingConfigDao,
    relayClient: NostrRelayClient,
) {
    /** Time passes only while an SOS is on. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val activeSince: Flow<Long?> = sosManager.activeSinceMs.transformLatest { since ->
        emit(since)
        while (since != null) {
            delay(CHECK_MS)
            emit(since)
        }
    }

    internal val current: Flow<SosTrouble?> = combine(
        activeSince,
        sosManager.startFailed,
        delivery.state,
        sharingConfigDao.observeAll().map { configs -> configs.any { it.isSosContact } },
    ) { since, startFailed, sent, hasContacts ->
        sosTrouble(since, startFailed, sent, hasContacts, relayClient.isOnline, SystemClock.elapsedRealtime())
    }.distinctUntilChanged()

    private companion object {
        const val CHECK_MS = 3_000L
    }
}

/** Time for the first alert to get out: a relay connection can have to be made first. */
private const val FIRST_ALERT_MS = 15_000L
/** After that, several alerts in a row (they go every 15 seconds) got no answer. */
private const val NO_ANSWER_MS = 60_000L

/** [sinceMs] is when the SOS went on, or null if it is off. */
internal fun sosTrouble(
    sinceMs: Long?, startFailed: Boolean, sent: SosDeliveryState, hasContacts: Boolean, isOnline: Boolean, nowMs: Long
): SosTrouble? {
    if (sinceMs == null) return if (startFailed) SosTrouble.NOT_STARTED else null
    if (!hasContacts) return SosTrouble.NO_CONTACTS
    // One sent earlier belongs to another SOS, even if it waited for a connection until now.
    val acceptedAt = sent.accepted?.takeIf { it.sentAtMs >= sinceMs }?.acceptedAtMs
    if (if (acceptedAt == null) nowMs - sinceMs < FIRST_ALERT_MS else nowMs - acceptedAt < NO_ANSWER_MS) return null
    return when {
        !sent.hasPosition -> SosTrouble.NO_LOCATION
        !isOnline -> SosTrouble.OFFLINE
        else -> SosTrouble.NOT_ACCEPTED
    }
}
