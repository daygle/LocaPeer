package com.locapeer.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.locapeer.data.dao.PendingMessageDao
import com.locapeer.data.entity.QueuedMessage
import com.locapeer.nostr.NostrRelayClient
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/**
 * Backs both the Connection ("Network") settings screen and the Queued Messages
 * drill-in screen. [pendingCount] drives the summary row in Connection settings;
 * [messages] lists every event waiting in the relay outbox for the drill-in view.
 */
@HiltViewModel
class QueuedMessagesViewModel @Inject constructor(
    private val pendingMessageDao: PendingMessageDao,
    private val relayClient: NostrRelayClient,
) : ViewModel() {

    val pendingCount: StateFlow<Int> = pendingMessageDao.countAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), 0)

    val messages: StateFlow<List<QueuedMessage>> = pendingMessageDao.getAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    /** The full event of a queued message, or null once it has left the queue. */
    suspend fun contentOf(id: Long): String? = pendingMessageDao.getById(id)?.content

    /** Retry delivery of every queued message immediately; the list live-updates as sends succeed. */
    fun flushNow() {
        relayClient.flushAllPending()
    }
}
