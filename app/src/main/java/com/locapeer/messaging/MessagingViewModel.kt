package com.locapeer.messaging

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.util.Log
import com.locapeer.data.entity.MessageType
import java.io.File
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.CircleDao
import com.locapeer.data.dao.MessageDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.entity.CircleEntity
import com.locapeer.data.entity.DeliveryState
import com.locapeer.data.entity.MessageEntity
import com.locapeer.data.entity.PeerEntity
import java.util.UUID
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrEventKind
import com.locapeer.nostr.NostrFilter
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.util.launchToCompletion
import androidx.core.content.FileProvider
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.util.Locale
import javax.inject.Inject

enum class SortOrder { DATE, NAME, UNREAD }

@HiltViewModel
class MessagingViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val messageDao: MessageDao,
    private val messageReactionDao: com.locapeer.data.dao.MessageReactionDao,
    private val peerDao: PeerDao,
    private val circleDao: CircleDao,
    private val keyManager: KeyManager,
    private val crypto: CryptoUtils,
    private val relayClient: NostrRelayClient,
    private val peerManager: com.locapeer.peer.PeerManager,
    private val heartbeatDao: com.locapeer.data.dao.HeartbeatDao,
    private val prefs: com.locapeer.settings.AppPreferences,
    private val circleDisbandSender: com.locapeer.circles.CircleDisbandSender
) : ViewModel() {

    private val json = Json { ignoreUnknownKeys = true }

    // Room flows shared by every derived list below. Each Room flow re-runs its query on every
    // invalidation of its tables, and the conversation-summary query is a correlated subquery per
    // thread; collecting the same DAO flow separately for each derived state ran it (and the
    // peers / unread queries) several times per incoming message.
    private val allPeers: Flow<List<PeerEntity>> = peerDao.getAllPeers().shareWhileSubscribed()
    private val conversationSummaries: Flow<List<MessageEntity>> =
        messageDao.getConversationSummaries().shareWhileSubscribed()
    private val unreadByPeer: Flow<Map<String, Int>> = messageDao.getUnreadCountsPerPeer()
        .map { rows -> rows.associate { it.peerId to it.cnt } }
        .shareWhileSubscribed()

    val peers: StateFlow<List<PeerEntity>> =
        allPeers.stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    /**
     * This device's own pubkey. Used by the circle screens to tell whether the local user owns a
     * circle (`circle.creatorPubkey == myPubkeyHex`); only the owner may rename it or change its
     * membership. Empty until the keypair loads.
     */
    val myPubkeyHex: StateFlow<String> =
        flow { emit(keyManager.ensureKeypair().second) }
            .stateIn(viewModelScope, SharingStarted.Lazily, "")

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery

    private val _sortOrder = MutableStateFlow(SortOrder.DATE)
    val sortOrder: StateFlow<SortOrder> = _sortOrder

    /** Conversation mute ids (prefixed peer:/circle: keys), shared by the list rows and both chat menus. */
    val mutedConversations: StateFlow<Set<String>> = prefs.mutedConversationIds
        .stateIn(viewModelScope, SharingStarted.Lazily, emptySet())

    fun setPeerMuted(deviceId: String, muted: Boolean) {
        viewModelScope.launch { prefs.setConversationMuted(com.locapeer.settings.AppPreferences.peerMuteKey(deviceId), muted) }
    }

    fun setCircleMuted(circleId: String, muted: Boolean) {
        viewModelScope.launch { prefs.setConversationMuted(com.locapeer.settings.AppPreferences.circleMuteKey(circleId), muted) }
    }

    val conversations: StateFlow<List<ConversationSummary>?> =
        conversationList(archived = false).stateIn(viewModelScope, SharingStarted.Lazily, null)

    /** Same search/sort pipeline as [conversations], restricted to archived peers, so the
     *  Archived tab offers the same search-and-sort affordances as Chats. */
    val archivedConversations: StateFlow<List<ConversationSummary>?> =
        conversationList(archived = true).stateIn(viewModelScope, SharingStarted.Lazily, null)

    private fun conversationList(archived: Boolean): Flow<List<ConversationSummary>> =
        combine(conversationSummaries, allPeers, _searchQuery, _sortOrder, unreadByPeer) { msgs, peers, query, sort, unreadCounts ->
            val peerMap = peers.associateBy { it.deviceId }
            val base = msgs.mapNotNull { msg ->
                val peer = peerMap[msg.peerId] ?: return@mapNotNull null
                if (peer.isArchived != archived) return@mapNotNull null
                ConversationSummary(peer = peer, lastMessage = msg)
            }
            val filtered = if (query.isBlank()) base
            else base.filter {
                it.peer.displayName.contains(query, ignoreCase = true) ||
                    it.lastMessage.content.contains(query, ignoreCase = true)
            }
            when (sort) {
                SortOrder.DATE -> filtered.sortedByDescending { it.lastMessage.timestamp }
                SortOrder.NAME -> filtered.sortedBy { it.peer.displayName.lowercase(Locale.ROOT) }
                SortOrder.UNREAD -> filtered.sortedWith(
                    compareByDescending<ConversationSummary> { (unreadCounts[it.peer.deviceId] ?: 0) > 0 }
                        .thenByDescending { it.lastMessage.timestamp }
                )
            }
        }

    fun observePeer(peerId: String): Flow<PeerEntity?> = peerDao.observePeer(peerId)

    /** Latest location fix from the chat's contact, shown as "last seen" under their name. */
    fun observeLastHeartbeat(peerId: String) = heartbeatDao.observeLatestHeartbeat(peerId)

    /** Appearance settings; the chat screen reads [com.locapeer.settings.AppSettings.bubbleColor]. */
    val appSettings: StateFlow<com.locapeer.settings.AppSettings?> = prefs.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val unreadCounts: StateFlow<Map<String, Int>> =
        unreadByPeer.stateIn(viewModelScope, SharingStarted.Lazily, emptyMap())

    /**
     * Total unread across all non-archived 1:1 chats, driving the badge on the Chats sub-tab so
     * unread on a tab the user isn't currently viewing is still visible. Computed from the raw DAO
     * flows (not the search-filtered [conversations]) so the badge reflects the true tab state
     * regardless of any active search.
     */
    val chatsUnreadTotal: StateFlow<Int> =
        combine(allPeers, unreadByPeer) { peers, unread ->
            val archived = peers.filter { it.isArchived }.map { it.deviceId }.toSet()
            unread.filterKeys { it !in archived }.values.sum()
        }.stateIn(viewModelScope, SharingStarted.Lazily, 0)

    private val _typingPeers = MutableStateFlow<Map<String, Long>>(emptyMap())
    /** Maps peerDeviceId (= pubkey) to the millisecond timestamp of the last typing event. */
    val typingPeers: StateFlow<Map<String, Long>> = _typingPeers

    private val typingClearJobs = mutableMapOf<String, Job>()
    private val lastTypingSentAt = mutableMapOf<String, Long>()
    private var myListeningPubkey: String? = null

    /** Subscription id for this ViewModel instance's TYPING REQ. It must be per instance, not
     *  per identity: two live chat destinations share one identity, and a single shared id let a
     *  newer instance's onCleared() close the older instance's still-needed subscription. */
    private val dmSubscriptionId = "lp-dm-" + java.util.UUID.randomUUID().toString().take(8)
    private var eventsJob: Job? = null

    fun sendLocation(peerId: String) {
        shareCurrentLocation { message -> sendMessage(peerId, message) }
    }

    /**
     * Gets a current position and hands [send] the "my location" message built from it. A recent
     * cached fix is used at once; otherwise a fresh one is requested, so the message never shows
     * where the phone was hours ago. With no position (location off, permission revoked, no fix
     * in time) the user is told, instead of the button silently doing nothing.
     */
    @SuppressLint("MissingPermission")
    private fun shareCurrentLocation(send: (String) -> Unit) {
        fun unavailable() {
            _mediaError.tryEmit(context.getString(com.locapeer.R.string.contacts_no_location_yet))
        }
        val request = CurrentLocationRequest.Builder()
            .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
            .setMaxUpdateAgeMillis(SHARE_LOCATION_MAX_AGE_MS)
            .setDurationMillis(SHARE_LOCATION_TIMEOUT_MS)
            .build()
        try {
            LocationServices.getFusedLocationProviderClient(context)
                .getCurrentLocation(request, null)
                .addOnSuccessListener { loc ->
                    if (loc == null) {
                        unavailable()
                        return@addOnSuccessListener
                    }
                    val lat = String.format(Locale.US, "%.5f", loc.latitude)
                    val lng = String.format(Locale.US, "%.5f", loc.longitude)
                    val url = "https://www.openstreetmap.org/?mlat=$lat&mlon=$lng#map=16/$lat/$lng"
                    send(context.getString(com.locapeer.R.string.chat_my_location_message, url))
                }
                .addOnFailureListener { e ->
                    Log.w("MessagingViewModel", "Location share failed", e)
                    unavailable()
                }
        } catch (e: Exception) {
            Log.w("MessagingViewModel", "Location share unavailable", e)
            unavailable()
        }
    }

    // ----- Circles (client-side groups) -----

    /**
     * Per-circle summary rows (unfiltered, unsorted), shared by the active and archived circle
     * lists and the Circles badge so their four Room queries run once per change.
     */
    private val circleSummaries: Flow<List<GroupConversationSummary>> =
        combine(
            circleDao.observeCircles(),
            messageDao.getGroupConversationSummaries(),
            circleDao.observeMemberCounts(),
            messageDao.getUnreadCountsPerGroup().map { rows -> rows.associate { it.peerId to it.cnt } }
        ) { circles, lastMsgs, counts, unread ->
            val lastByGid = lastMsgs.associateBy { it.groupId }
            val countByGid = counts.associate { it.circleId to it.cnt }
            circles.map { c ->
                GroupConversationSummary(
                    circle = c,
                    lastMessage = lastByGid[c.id],
                    memberCount = countByGid[c.id] ?: 0,
                    unread = unread[c.id] ?: 0
                )
            }
        }.shareWhileSubscribed()

    /**
     * Group conversation rows, one per non-archived circle, filtered by [_searchQuery]
     * and ordered by [_sortOrder]. Mirrors exactly how [conversations] threads query
     * and sort for 1:1 chats, so the Circles / Archived tabs can offer the same
     * search-and-sort affordances as the Chats tab.
     *
     * Nullable so callers can distinguish LOADING (Room has not emitted yet) from
     * EMPTY (no circles exist yet). See [com.locapeer.messaging.ConversationListScreen].
     */
    val groupConversations: StateFlow<List<GroupConversationSummary>?> =
        groupConversationList(archived = false).stateIn(viewModelScope, SharingStarted.Lazily, null)

    /** Archived circles, shown on the Archived tab alongside archived 1:1 conversations, with the
     *  same search/sort pipeline as [groupConversations]. */
    val archivedGroupConversations: StateFlow<List<GroupConversationSummary>?> =
        groupConversationList(archived = true).stateIn(viewModelScope, SharingStarted.Lazily, null)

    /** Total unread across all non-archived circles, driving the badge on the Circles sub-tab. */
    val circlesUnreadTotal: StateFlow<Int> =
        circleSummaries.map { rows -> rows.filterNot { it.circle.isArchived }.sumOf { it.unread } }
            .stateIn(viewModelScope, SharingStarted.Lazily, 0)

    private fun groupConversationList(archived: Boolean): Flow<List<GroupConversationSummary>> =
        combine(circleSummaries, _searchQuery, _sortOrder) { all, query, sort ->
            val list = all.filter { it.circle.isArchived == archived }
            // Search matches the circle name OR the last-message preview (mirrors how
            // 1:1 chat search matches `displayName` + `lastMessage.content`).
            val filtered = if (query.isBlank()) list
            else list.filter {
                it.circle.name.contains(query, ignoreCase = true) ||
                    (it.lastMessage?.content?.contains(query, ignoreCase = true) ?: false)
            }
            when (sort) {
                SortOrder.DATE -> filtered.sortedByDescending { it.lastMessage?.timestamp ?: it.circle.createdAt }
                SortOrder.NAME -> filtered.sortedBy { it.circle.name.lowercase(Locale.ROOT) }
                SortOrder.UNREAD -> filtered.sortedWith(
                    compareByDescending<GroupConversationSummary> { it.unread > 0 }
                        .thenByDescending { it.lastMessage?.timestamp ?: it.circle.createdAt }
                )
            }
        }

    private fun <T> Flow<T>.shareWhileSubscribed(): Flow<T> =
        shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), replay = 1)

    /** Archive/unarchive a circle - the group counterpart of [archiveConversation]. */
    fun archiveCircle(circleId: String, archived: Boolean) {
        viewModelScope.launch { circleDao.setArchived(circleId, archived, System.currentTimeMillis()) }
    }

    /**
     * Owner's "Delete for Everyone": notify every member that the circle is disbanded, then remove
     * our own copy. Each member gets their own NIP-44-encrypted [NostrEventKind.CIRCLE_DISBAND]
     * control message; a recipient acts on it only when the signed sender is the circle's recorded
     * creator, so a member can't disband a circle they don't own.
     *
     * A circle with no recorded creator (created before ownership existed) has nobody authoritative
     * to notify, so it falls back to the local teardown - as does a call from a non-owner, which the
     * UI never offers but which must not let a member fake a disband.
     */
    fun disbandCircle(circleId: String) {
        launchToCompletion {
            val circle = circleDao.getCircle(circleId)
            val creator = circle?.creatorPubkey.orEmpty()
            // Disbanding a circle that involves the supervisor is a supervision bypass while
            // supervised: refuse it, the same way leaving the circle is refused.
            val settingsSnapshot = prefs.settings.first()
            if (circle != null && settingsSnapshot.supervisionActive && settingsSnapshot.supervisorPubkey.isNotBlank()) {
                val supervisor = settingsSnapshot.supervisorPubkey
                val involvesSupervisor = creator.equals(supervisor, ignoreCase = true) ||
                    circleDao.getMemberPubkeys(circleId).any { it.equals(supervisor, ignoreCase = true) }
                if (involvesSupervisor) {
                    android.widget.Toast.makeText(
                        context,
                        context.getString(com.locapeer.R.string.circle_leave_supervised),
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                    return@launchToCompletion
                }
            }
            // Notify first: the recipients come from the membership rows the teardown below drops.
            if (circle != null && creator.isNotBlank()) {
                try {
                    val (_, pubHex) = keyManager.ensureKeypair()
                    if (creator.equals(pubHex, ignoreCase = true)) {
                        circleDisbandSender.send(circleId, circleDao.getMemberPubkeys(circleId), circle.controlVersion)
                    }
                } catch (e: Exception) {
                    Log.e("MessagingViewModel", "circle disband notify failed", e)
                }
            }
            // The local teardown always runs, so a relay/crypto failure can't leave a circle the
            // user has already chosen to delete sitting in their list.
            try {
                prefs.addLeftCircle(circleId, creator)
                messageDao.deleteAllForGroup(circleId)
                messageReactionDao.deleteOrphans()
                circleDao.clearMembers(circleId)
                circleDao.deleteCircle(circleId)
                MediaCache.forgetDeletedMedia(context)
            } catch (e: Exception) {
                Log.e("MessagingViewModel", "disbandCircle local delete failed", e)
            }
        }
    }

    /**
     * Leave a circle the local user does not own. Notifies the owner (who drops us from the circle's
     * membership so we stop receiving it), optionally deletes the messages we sent to the circle from
     * every member's device (NIP-09, sender-only), records that we left so a straggler message can't
     * silently re-create the circle, then removes our local copy.
     *
     * If we own the circle or it has no recorded owner there is nobody authoritative to notify, so
     * this falls back to a plain local delete (owners use "Delete Locally" in the circle chat, or
     * [disbandCircle] to remove it for every member).
     */
    fun leaveCircle(circleId: String, alsoDeleteRemote: Boolean) {
        launchToCompletion {
            try {
                val circle = circleDao.getCircle(circleId) ?: return@launchToCompletion
                // On a supervised device, leaving a circle is a supervision bypass when it
                // severs the family/adult circle: the owner IS the supervisor, or the
                // supervisor is a member. Everything else (school clubs and such) stays
                // free - only relationships involving the supervisor are protected.
                val settingsSnapshot = prefs.settings.first()
                if (settingsSnapshot.supervisionActive) {
                    val supervisor = settingsSnapshot.supervisorPubkey
                    val circleBlocksLeave = supervisor.isNotBlank() && (
                        circle.creatorPubkey.equals(supervisor, ignoreCase = true) ||
                            circleDao.getMemberPubkeys(circleId).any { it.equals(supervisor, ignoreCase = true) }
                        )
                    if (circleBlocksLeave) {
                        android.widget.Toast.makeText(
                            context,
                            context.getString(com.locapeer.R.string.circle_leave_supervised),
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                        return@launchToCompletion
                    }
                }
                val (privHex, pubHex) = keyManager.ensureKeypair()
                val owner = circle.creatorPubkey
                if (owner.isBlank() || owner.equals(pubHex, ignoreCase = true)) {
                    // Nobody to notify here - a blank creator predates ownership and our own
                    // circles are disbanded, not left - but still record the removal. Without it a
                    // member's straggler would silently re-create a circle the user removed.
                    prefs.addLeftCircle(circleId, owner)
                    messageDao.deleteAllForGroup(circleId)
                    messageReactionDao.deleteOrphans()
                    circleDao.clearMembers(circleId)
                    circleDao.deleteCircle(circleId)
                    MediaCache.forgetDeletedMedia(context)
                    return@launchToCompletion
                }
                // Tell the owner we left so they remove us from the circle's membership.
                try {
                    val privBytes = crypto.hexToBytes(privHex)
                    val payload = json.encodeToString(
                        com.locapeer.circles.CircleLeavePayload(circleId, circle.controlVersion.takeIf { it > 0 })
                    )
                    val encrypted = crypto.nip44Encrypt(privBytes, owner, payload)
                    val event = NostrEvent.build(
                        privKeyHex = privHex,
                        pubKeyHex = pubHex,
                        kind = NostrEventKind.CIRCLE_LEAVE,
                        content = encrypted,
                        tags = listOf(listOf("p", owner)),
                        crypto = crypto
                    )
                    relayClient.publishEvent(event)
                } catch (e: Exception) {
                    Log.e("MessagingViewModel", "circle leave notify failed", e)
                }
                // Optionally remove the messages we sent from the other members' devices too.
                if (alsoDeleteRemote) {
                    messageDao.getMineForGroup(circleId).forEach { deleteMessageFromRemoteNow(it) }
                }
                // Remember we left so an incoming straggler can't re-materialise the circle.
                prefs.addLeftCircle(circleId, circle.creatorPubkey)
                // Drop our local copy of the circle, its membership and its messages.
                messageDao.deleteAllForGroup(circleId)
                messageReactionDao.deleteOrphans()
                circleDao.clearMembers(circleId)
                circleDao.deleteCircle(circleId)
                MediaCache.forgetDeletedMedia(context)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("MessagingViewModel", "leaveCircle failed", e)
            }
        }
    }

    /** Group messages share the 1:1 thread query because peerId holds the circle id. */
    fun getGroupMessages(circleId: String, limit: Int) = messageDao.getRecentMessagesForPeer(circleId, limit)

    fun observeCircle(circleId: String): Flow<CircleEntity?> = circleDao.observeCircle(circleId)

    fun markReadGroup(circleId: String) {
        // Read on screen, so the system notification for it is done with too.
        com.locapeer.util.AppNotifications.cancelConversation(context, circleId)
        viewModelScope.launch { messageDao.markAllReadForGroup(circleId) }
    }

    /**
     * Fan a message out to every circle member as an individually NIP-44-encrypted DM, then store
     * one local row in the circle thread. There is no shared group key: each member gets their own
     * ciphertext, and the envelope carries the member list so a recipient can materialise the circle.
     */
    internal fun sendGroupMessage(
        circleId: String,
        content: String,
        replyTo: MessageEntity? = null,
        onResult: (TextSendResult) -> Unit = {}
    ) {
        launchToCompletion {
            var result = TextSendResult.Failed
            try {
                if (!fitsInlineTextMessage(content)) {
                    result = TextSendResult.TooLarge
                    return@launchToCompletion
                }
                val circle = circleDao.getCircle(circleId) ?: return@launchToCompletion
                val members = circleDao.getMemberPubkeys(circleId).map { it.lowercase() }.distinct()
                val (privHex, pubHex) = keyManager.ensureKeypair()
                val privBytes = crypto.hexToBytes(privHex)
                val fullMembers = (members + pubHex).distinct()
                // Generated before the envelope so every recipient stores the same logical id,
                // which is what a later reaction targets (see [setReaction]).
                val messageId = UUID.randomUUID().toString()
                // Only a message of this circle can be quoted.
                val quoted = replyTo?.takeIf { it.groupId == circleId }
                val envelope = GroupWire.encode(
                    GroupMessage(
                        gid = circleId,
                        gname = circle.name,
                        members = fullMembers,
                        text = content,
                        creator = circle.creatorPubkey.lowercase(),
                        mid = messageId,
                        // Members address the quoted message by its logical id; a message from an
                        // older client has none, so the reply then goes out without the link.
                        rto = quoted?.let { wireMessageId(it) }.orEmpty()
                    ).withControl(pubHex, privBytes)
                )
                if (!fitsInlineTextMessage(envelope)) {
                    result = TextSendResult.TooLarge
                    return@launchToCompletion
                }
                // Capture each successfully built event id keyed by recipient pubkey while the
                // fanout runs. Captured BEFORE publish so a partial network failure doesn't
                // strand an unsent event id in the map - we only record what NostrEvent.build
                // actually produced. Consumed later by [deleteMessageFromRemote] to fan out N
                // separate NIP-09 kind-5 events. CSV format because both halves are strict
                // 64-char lowercase hex so `:`/`,` can never collide with payload bytes.
                val idsByMember = mutableListOf<String>()
                var handedOff = false
                withContext(Dispatchers.Default) {
                    members.filter { !it.equals(pubHex, ignoreCase = true) }.forEach { memberPub ->
                        try {
                            val encrypted = crypto.nip44Encrypt(privBytes, memberPub, envelope)
                            val event = NostrEvent.build(
                                privKeyHex = privHex,
                                pubKeyHex = pubHex,
                                kind = NostrEventKind.ENCRYPTED_DM,
                                content = encrypted,
                                tags = listOf(listOf("p", memberPub)),
                                crypto = crypto
                            )
                            idsByMember.add("$memberPub:${event.id}")
                            relayClient.publishEvent(event)
                            handedOff = true
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            Log.e("MessagingViewModel", "group send to $memberPub failed", e)
                        }
                    }
                }
                // Keep the draft unless at least one recipient's event was handed to the relay
                // client. Recording an event id alone does not mean publish returned successfully.
                if (members.any { !it.equals(pubHex, ignoreCase = true) } && !handedOff) {
                    result = TextSendResult.Failed
                    return@launchToCompletion
                }
                messageDao.insert(
                    MessageEntity(
                        id = messageId,
                        peerId = circleId,
                        senderPublicKeyHex = pubHex,
                        content = content,
                        timestamp = System.currentTimeMillis(),
                        isMine = true,
                        deliveryState = DeliveryState.SENT.name,
                        nostrEventId = "",
                        groupId = circleId,
                        nostrEventIdsByMember = idsByMember.joinToString(","),
                        replyToId = quoted?.id,
                    )
                )
                result = TextSendResult.Sent
                // Posting into an archived circle brings it back, as sending does for a 1:1 chat.
                circleDao.unarchive(circleId)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.e("MessagingViewModel", "sendGroupMessage failed", e)
            } finally {
                onResult(result)
            }
        }
    }

    /**
     * Attach the creator-signed circle state ([GroupControl]) to an outgoing group message.
     * As creator, re-sign with a newer version whenever the name or membership changed since the
     * last signature. As a member, forward the creator's latest signature, but only while it still
     * matches what this device holds; otherwise send unsigned rather than a signature that fails.
     */
    private suspend fun GroupMessage.withControl(myPubHex: String, myPriv: ByteArray): GroupMessage {
        val circle = checkNotNull(circleDao.matchingSendState(gid, gname, creator, members, myPubHex)) {
            "Circle changed while preparing the message"
        }
        if (circle.creatorPubkey.isBlank()) return this
        val matches = circle.controlSig.isNotEmpty() && GroupControl.verify(
            crypto, circle.controlSig, gid, creator, circle.controlVersion, members, gname
        )
        if (matches) return copy(cver = circle.controlVersion, csig = circle.controlSig)
        if (creator != myPubHex) return this
        // Milliseconds keep versions increasing across reinstalls; +1 covers a clock set back.
        val version = maxOf(circle.controlVersion + 1, System.currentTimeMillis())
        val sig = GroupControl.sign(crypto, myPriv, gid, myPubHex, version, members, gname)
        if (circleDao.setLocalControl(gid, circle.controlVersion, version, sig) == 1) {
            return copy(cver = version, csig = sig)
        }
        // Only reuse a concurrent send's signature for exactly the same snapshot.
        // A leave, edit or deletion must stop both text and media before fan-out.
        val current = checkNotNull(circleDao.matchingSendState(gid, gname, creator, members, myPubHex)) {
            "Circle changed while signing the message"
        }
        check(GroupControl.verify(
            crypto, current.controlSig, gid, creator, current.controlVersion, members, gname
        )) { "No matching signed circle state" }
        return copy(cver = current.controlVersion, csig = current.controlSig)
    }

    /** Share the current location with a whole circle: a group message whose body is an OSM pin URL. */
    fun sendGroupLocation(circleId: String) {
        shareCurrentLocation { message -> sendGroupMessage(circleId, message) }
    }

    /**
     * Compresses a picked image down to the [MediaUtils.MAX_IMAGE_BYTES] cap and fans it out to
     * every non-self circle member as a media-in-group NIP-44 DM. The image is encrypted into
     * EACH recipient's individually-addressed copy on the relay (no shared group key); the
     * recipient side probes [MediaWire] inside [GroupWire.text] and reverses the nesting.
     */
    fun sendGroupImage(circleId: String, uri: Uri) {
        launchToCompletion {
            val base64 = withContext(Dispatchers.Default) { MediaUtils.compressImageToBase64(context, uri) }
            if (base64 == null) {
                Log.w("MessagingViewModel", "sendGroupImage: could not read/compress image")
                _mediaError.tryEmit(context.getString(com.locapeer.R.string.chat_file_unreadable))
                return@launchToCompletion
            }
            sendGroupMedia(
                circleId,
                MediaMessage(kind = MediaKind.IMAGE, data = base64),
                MessageType.IMAGE,
                context.getString(com.locapeer.R.string.chat_preview_photo),
            )
        }
    }

    /**
     * Fan out a media envelope (image or voice) to every non-self circle member as a nested
     * group + media NIP-44 DM:
     *
     *   outer plaintext = GroupWire.encode(GroupMessage(text = MediaWire.encode(media)))
     *
     * Recipients decode the outer wrapper first, then probe the inner [MediaWire] envelope so
     * the DB row is stored with contentType=IMAGE/AUDIO and a localised preview ("📷 Photo" /
     * "🎤 Voice message") - never the raw Base64 / magic-prefixed text. See
     * [HeartbeatReceiver.processDmInBackground] for the matching receive path.
     */
    private fun sendGroupMedia(
        circleId: String,
        media: MediaMessage,
        contentType: String,
        previewText: String,
    ) {
        launchToCompletion {
            try {
                val circle = circleDao.getCircle(circleId) ?: return@launchToCompletion
                val members = circleDao.getMemberPubkeys(circleId).map { it.lowercase() }.distinct()
                val (privHex, pubHex) = keyManager.ensureKeypair()
                val privBytes = crypto.hexToBytes(privHex)
                // Per-member list captured at send time so recipients can repair their local
                // circle after membership churn.
                val fullMembers = (members + pubHex).distinct()
                val innerMediaEnvelope = MediaWire.encode(media)
                // Same logical-id scheme as [sendGroupMessage], so media rows are reactable too.
                val messageId = UUID.randomUUID().toString()
                val outerGroupEnvelope = GroupWire.encode(
                    GroupMessage(
                        gid = circleId,
                        gname = circle.name,
                        members = fullMembers,
                        text = innerMediaEnvelope,
                        creator = circle.creatorPubkey.lowercase(),
                        mid = messageId
                    ).withControl(pubHex, privBytes)
                )
                // Same per-member event-id capture as [sendGroupMessage] - the map is what
                // [deleteMessageFromRemote] reads to fan out NIP-09 deletions for media rows.
                val idsByMember = mutableListOf<String>()
                var handedOff = false
                withContext(Dispatchers.Default) {
                    members.filter { !it.equals(pubHex, ignoreCase = true) }.forEach { memberPub ->
                        try {
                            val encrypted = crypto.nip44Encrypt(privBytes, memberPub, outerGroupEnvelope)
                            val event = NostrEvent.build(
                                privKeyHex = privHex,
                                pubKeyHex = pubHex,
                                kind = NostrEventKind.ENCRYPTED_DM,
                                content = encrypted,
                                tags = listOf(listOf("p", memberPub)),
                                crypto = crypto,
                            )
                            idsByMember.add("$memberPub:${event.id}")
                            relayClient.publishEvent(event)
                            handedOff = true
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            Log.e("MessagingViewModel", "group media send to $memberPub failed", e)
                        }
                    }
                }
                // Same rule as sendGroupMessage: a media message that reached no member is not
                // stored as sent. Tell the user instead - this path used to fail silently.
                if (members.any { !it.equals(pubHex, ignoreCase = true) } && !handedOff) {
                    _mediaError.tryEmit(context.getString(com.locapeer.R.string.chat_message_send_failed))
                    return@launchToCompletion
                }
                messageDao.insert(
                    MessageEntity(
                        id = messageId,
                        peerId = circleId,
                        senderPublicKeyHex = pubHex,
                        content = previewText,
                        timestamp = System.currentTimeMillis(),
                        isMine = true,
                        deliveryState = DeliveryState.SENT.name,
                        nostrEventId = "",
                        groupId = circleId,
                        contentType = contentType,
                        mediaBase64 = media.data,
                        mediaDurationMs = media.durationMs,
                        mediaFilename = media.filename,
                        mediaMimeType = media.mimeType,
                        nostrEventIdsByMember = idsByMember.joinToString(","),
                    )
                )
                circleDao.unarchive(circleId)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.e("MessagingViewModel", "sendGroupMedia failed", e)
                _mediaError.tryEmit(context.getString(com.locapeer.R.string.chat_message_send_failed))
            }
        }
    }

    /** The newest [limit] messages of a 1:1 thread, without media bytes (see [loadMedia]). */
    fun getMessages(peerId: String, limit: Int) = messageDao.getRecentMessagesForPeer(peerId, limit)

    /**
     * Media bytes of recently shown bubbles, keyed by message id and bounded by size (characters
     * of Base64), so scrolling back over a photo doesn't re-read it from the database each time.
     * Entries for deleted messages are dropped with them; the whole cache goes with the screen.
     */
    private val mediaReadMutex = kotlinx.coroutines.sync.Mutex()
    private val mediaCache = object : android.util.LruCache<String, String>(MEDIA_CACHE_CHARS) {
        override fun sizeOf(key: String, value: String): Int = value.length
    }

    /** Synchronous cache peek for a bubble's first frame. */
    fun cachedMedia(messageId: String): String? = mediaCache.get(messageId)

    /** A message's media bytes: from the cache, else read once from the database. */
    suspend fun loadMedia(messageId: String): String? =
        mediaCache.get(messageId) ?: mediaReadMutex.withLock {
            mediaCache.get(messageId) ?: messageDao.getMediaBase64(messageId)?.also { mediaCache.put(messageId, it) }
        }

    /**
     * Set (or clear, when [emoji] is null) this user's reaction on a message. The row updates
     * locally first, then the same reaction is published so the contact - or every circle
     * member - sees it on their copy of the message.
     */
    fun setReaction(msg: MessageEntity, emoji: String?) {
        viewModelScope.launch {
            messageDao.setReaction(msg.id, emoji)
            if (msg.groupId != null) {
                // Circles keep one row per member, so several people can react to the same message
                // and every bubble can name who reacted. The column above stays in sync purely so
                // the long-press sheet can show which emoji this device already picked.
                val (_, pubHex) = keyManager.ensureKeypair()
                if (emoji == null) {
                    messageReactionDao.delete(msg.id, pubHex)
                } else {
                    messageReactionDao.upsert(
                        com.locapeer.data.entity.MessageReactionEntity(
                            messageId = msg.id,
                            reactorPubkey = pubHex,
                            emoji = emoji,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                }
            }
            sendReaction(msg, emoji)
        }
    }

    /** Circle reactions for every message in [circleId], keyed by message id. */
    fun observeGroupReactions(
        circleId: String
    ): Flow<Map<String, List<com.locapeer.data.dao.MessageReactionWithName>>> =
        messageReactionDao.observeForThread(circleId)
            .map { rows -> rows.groupBy { it.messageId } }

    /**
     * Publish a reaction as an encrypted [NostrEventKind.MESSAGE_REACTION] event. 1:1 messages are
     * addressed by their Nostr event id; circle messages by the author's logical id, which every
     * member stores, and are fanned out to each member like the message itself.
     */
    private suspend fun sendReaction(msg: MessageEntity, emoji: String?) {
        try {
            val groupId = msg.groupId
            // Blank for a circle message from an older client, which has no logical id to match.
            val targetId = wireMessageId(msg)
            if (targetId.isNullOrBlank()) return
            val payload = json.encodeToString(ReactionPayload(targetId, emoji ?: "", groupId))
            val (privHex, pubHex) = keyManager.ensureKeypair()
            val privBytes = crypto.hexToBytes(privHex)
            val recipients = if (groupId != null) {
                circleDao.getMemberPubkeys(groupId).filter { !it.equals(pubHex, ignoreCase = true) }
            } else {
                listOf(msg.peerId)
            }
            withContext(Dispatchers.Default) {
                recipients.forEach { recipientPub ->
                    try {
                        val encrypted = crypto.nip44Encrypt(privBytes, recipientPub, payload)
                        val event = NostrEvent.build(
                            privKeyHex = privHex,
                            pubKeyHex = pubHex,
                            kind = NostrEventKind.MESSAGE_REACTION,
                            content = encrypted,
                            tags = listOf(listOf("p", recipientPub)),
                            crypto = crypto
                        )
                        relayClient.publishEvent(event)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Log.e("MessagingViewModel", "reaction send to $recipientPub failed", e)
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e("MessagingViewModel", "sendReaction failed", e)
        }
    }

    fun deleteMessage(msg: MessageEntity) {
        val imageData = (msg.mediaBase64 ?: mediaCache.get(msg.id))
            ?.takeIf { msg.contentType == MessageType.IMAGE }
        mediaCache.remove(msg.id)
        // Stop playback first: the player points at bytes of the row being removed.
        if (playingMessageId.value == msg.id) stopAudio()
        viewModelScope.launch {
            messageDao.delete(msg)
            // Reactions on the deleted row would otherwise linger as orphans.
            messageReactionDao.deleteOrphans()
            // Drop this message's decoded thumbnail and stale staged copies; a file open in
            // a viewer for another message is left alone. Only a deleted photo's own thumbnail is
            // dropped: a voice note or file has no thumbnail, and clearing the whole decoded-image
            // cache made every photo bubble in every chat decode again.
            MediaCache.forgetDeletedMedia(context, imageData, clearAllThumbnails = false)
        }
    }

    fun deleteMessageFromRemote(msg: MessageEntity) {
        // Runs to completion so leaving the screen (or a circle) mid-way still delivers every
        // NIP-09 deletion event.
        launchToCompletion { deleteMessageFromRemoteNow(msg) }
    }

    private suspend fun deleteMessageFromRemoteNow(msg: MessageEntity) {
        try {
            val (privHex, pubHex) = keyManager.ensureKeypair()
            // Collect every relay event id we need to invalidate - either the single 1:1
            // event id or all per-recipient fan-out ids from a circle message. Each id
            // becomes its own NIP-09 kind-5 event so every contact gets exactly the kind-5
            // carrying the SAME event id they observed on the relay - their
            // processDeletionEvent match (`msg.senderPublicKeyHex == event.pubkey` + tag
            // `e` matches the message's own nostrEventId) then succeeds. NIP-09 events
            // without a matching recipient side are a harmless no-op.
            // Each target pairs the event id with the recipient that holds it, or null when
            // the recipient isn't recorded. Recipients subscribe to deletions by `p` tag, so a
            // kind-5 without one never reaches them.
            val targets = mutableListOf<Pair<String, String?>>()
            if (msg.nostrEventId.isNotEmpty()) {
                targets.add(msg.nostrEventId to (if (msg.groupId == null) msg.peerId else null))
            }
            if (msg.nostrEventIdsByMember.isNotEmpty()) {
                // Format: `memberPubHex:eventIdHex` pairs separated by ','. Bounded split
                // because every entry is strict lowercase hex so substringAfter never finds
                // a stray `:` inside the value halves.
                msg.nostrEventIdsByMember.split(",").forEach { pair ->
                    val member = pair.substringBefore(":", "")
                    val eventId = pair.substringAfter(":", "")
                    if (eventId.isNotEmpty()) targets.add(eventId to member.ifEmpty { null })
                }
            }
            if (targets.isEmpty()) {
                // Defensive no-op reached from the long-press delete menu for rows that never
                // recorded a relay event id: pre-v9 circle messages, a self-only circle whose
                // fanout had zero non-self targets, or a 1:1 row whose nostrEventId never got
                // stamped. There is nothing on the relay to invalidate for these. Log at DEBUG
                // level so it never clutters logcat but is available during investigation.
                Log.d(
                    "MessagingViewModel",
                    "deleteMessageFromRemote: no relay event ids recorded for msg ${msg.id}"
                )
                return
            }
            targets.forEach { (targetEventId, recipient) ->
                val event = NostrEvent.build(
                    privKeyHex = privHex,
                    pubKeyHex = pubHex,
                    kind = NostrEventKind.EVENT_DELETION,
                    content = "Deleting message",
                    tags = listOfNotNull(listOf("e", targetEventId), recipient?.let { listOf("p", it) }),
                    crypto = crypto
                )
                relayClient.publishEvent(event)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("MessagingViewModel", "deleteMessageFromRemote failed", e)
        }
    }

    fun deleteConversation(peerId: String) {
        com.locapeer.util.AppNotifications.cancelConversation(context, peerId)
        launchToCompletion {
            // Keep other conversations warm without retaining deleted attachments or
            // allowing an older read to put the deleted bytes back into the cache.
            mediaReadMutex.withLock {
                messageDao.deleteAllForPeer(peerId)
                for (ids in mediaCache.snapshot().keys.chunked(500)) {
                    val retained = messageDao.existingMessageIds(ids).toHashSet()
                    ids.filterNot { it in retained }.forEach { mediaCache.remove(it) }
                }
            }
            // No reaction sweep here: `message_reactions` only ever holds circle rows, and a 1:1
            // thread's rows are not referenced by any of them.
            // Purge any decrypted attachments/voice notes staged in the cache.
            MediaCache.forgetDeletedMedia(context)
        }
    }

    fun deleteConversationFromRemote(peerId: String) {
        // PeerManager owns the DELETE_MY_MESSAGES event (typed payload, error handling);
        // this previously duplicated it with a hand-rolled map payload.
        launchToCompletion { peerManager.sendDeleteMyMessages(peerId) }
    }

    fun archiveConversation(peerId: String, archived: Boolean) {
        viewModelScope.launch { peerDao.setArchived(peerId, archived, System.currentTimeMillis()) }
    }

    private val markReadMutex = kotlinx.coroutines.sync.Mutex()

    fun markRead(peerId: String) {
        // Read on screen, so the system notification for it is done with too.
        com.locapeer.util.AppNotifications.cancelConversation(context, peerId)
        viewModelScope.launch {
            // Serialized: the chat screen marks read on open and on each arrival, and two
            // overlapping read-then-mark passes would send the same read receipts twice.
            val unread = markReadMutex.withLock {
                messageDao.getUnreadFromPeer(peerId).also { messageDao.markAllReadForPeer(peerId) }
            }
            if (unread.isNotEmpty()) sendReadReceipt(peerId, unread.map { it.nostrEventId }.filter { it.isNotEmpty() })
        }
    }

    /**
     * Bulk "mark read" from the conversation list clears the unread badge locally only and does
     * NOT emit read receipts. Selecting conversations from the list is a housekeeping gesture, not
     * an acknowledgement that the messages were actually opened, so it must not reveal to senders
     * that their messages were read - only opening the chat ([markRead]) sends receipts.
     */
    fun markReadMultiple(peerIds: List<String>) {
        peerIds.forEach { com.locapeer.util.AppNotifications.cancelConversation(context, it) }
        viewModelScope.launch {
            peerIds.forEach { messageDao.markAllReadForPeer(it) }
        }
    }

    /**
     * Re-flags the given conversations as unread from the conversation list. Like [markReadMultiple]
     * this is a local-only housekeeping gesture: it flips only the latest received message back to
     * unread and emits nothing to the sender.
     */
    fun markUnreadMultiple(peerIds: List<String>) {
        viewModelScope.launch {
            peerIds.forEach { messageDao.markLatestUnreadForPeer(it) }
        }
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setSortOrder(order: SortOrder) {
        _sortOrder.value = order
    }

    /** Call on every keystroke in the chat input; throttles and sends one typing event per 3 s per peer. */
    fun onTyping(peerId: String) {
        val now = System.currentTimeMillis()
        val last = lastTypingSentAt[peerId] ?: 0L
        if (now - last > 3000L) {
            lastTypingSentAt[peerId] = now
            viewModelScope.launch { sendTypingEvent(peerId) }
        }
    }

    internal fun sendMessage(
        peerId: String,
        content: String,
        replyTo: MessageEntity? = null,
        onResult: (TextSendResult) -> Unit = {}
    ) {
        launchToCompletion {
            var result = TextSendResult.Failed
            try {
                if (!fitsInlineTextMessage(content)) {
                    result = TextSendResult.TooLarge
                    return@launchToCompletion
                }
                val peer = peerDao.getPeer(peerId) ?: return@launchToCompletion
                val (privHex, pubHex) = keyManager.ensureKeypair()
                val privBytes = crypto.hexToBytes(privHex)
                // Only a message of this conversation that the contact also holds can be quoted.
                val quoted = replyTo?.takeIf {
                    it.groupId == null && it.peerId == peerId && it.nostrEventId.isNotBlank()
                }

                val event = withContext(Dispatchers.Default) {
                    val encrypted = crypto.nip44Encrypt(privBytes, peer.publicKeyHex, content)
                    val tags = listOf(listOf("p", peer.publicKeyHex))
                    NostrEvent.build(
                        privKeyHex = privHex,
                        pubKeyHex = pubHex,
                        kind = NostrEventKind.ENCRYPTED_DM,
                        content = encrypted,
                        tags = tags,
                        crypto = crypto
                    )
                }
                // Store the row BEFORE publishing: a relay's OK can arrive within milliseconds,
                // and if it lands before the insert the SENDING -> SENT update matches nothing
                // and the message shows "sending" forever.
                messageDao.insert(
                    MessageEntity(
                        id = event.id,
                        peerId = peerId,
                        senderPublicKeyHex = pubHex,
                        content = content,
                        timestamp = System.currentTimeMillis(),
                        isMine = true,
                        deliveryState = DeliveryState.SENDING.name,
                        nostrEventId = event.id,
                        replyToId = quoted?.id
                    )
                )
                // Auto-unarchive peer on send
                peerDao.unarchive(peerId)
                relayClient.publishEvent(event)
                result = TextSendResult.Sent
                // The reply went out as ordinary text, which older versions show as is; the link
                // to the quoted message follows as its own event for versions that understand it.
                if (quoted != null) {
                    sendReplyLink(peer.publicKeyHex, event.id, quoted.nostrEventId, privHex, pubHex)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.e("MessagingViewModel", "sendMessage failed", e)
            } finally {
                onResult(result)
            }
        }
    }

    /** Publish the [NostrEventKind.MESSAGE_REPLY] link for a 1:1 reply. Best effort: without it
     *  the contact still gets the reply, just without the quote. */
    private suspend fun sendReplyLink(
        recipientPub: String,
        replyEventId: String,
        targetEventId: String,
        privHex: String,
        pubHex: String
    ) {
        try {
            val payload = json.encodeToString(MessageReplyPayload(replyEventId, targetEventId))
            val event = withContext(Dispatchers.Default) {
                NostrEvent.build(
                    privKeyHex = privHex,
                    pubKeyHex = pubHex,
                    kind = NostrEventKind.MESSAGE_REPLY,
                    content = crypto.nip44Encrypt(crypto.hexToBytes(privHex), recipientPub, payload),
                    tags = listOf(listOf("p", recipientPub)),
                    crypto = crypto
                )
            }
            relayClient.publishEvent(event)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e("MessagingViewModel", "reply link send failed", e)
        }
    }

    /** The message [id] quotes, as a list that is empty once that message is gone. */
    fun observeQuoted(id: String): Flow<List<MessageEntity>> = messageDao.observeQuoted(id)

    /**
     * Replace the text of one of the user's own text messages, here and for the contact (or every
     * circle member) as a [NostrEventKind.MESSAGE_EDIT] event addressed like a reaction. Versions
     * that predate edits keep showing the original text.
     */
    internal fun editMessage(msg: MessageEntity, newText: String, onResult: (TextSendResult) -> Unit = {}) {
        launchToCompletion {
            var result = TextSendResult.Failed
            try {
                val text = newText.trim()
                val targetId = wireMessageId(msg)
                if (!msg.isMine || msg.contentType != MessageType.TEXT || targetId.isNullOrBlank() ||
                    text.isBlank()
                ) return@launchToCompletion
                if (text == msg.content) {
                    result = TextSendResult.Sent
                    return@launchToCompletion
                }
                if (!fitsInlineTextMessage(text) || !isAcceptableEdit(targetId, text, Int.MAX_VALUE)) {
                    result = TextSendResult.TooLarge
                    return@launchToCompletion
                }
                val groupId = msg.groupId
                // One time for the payload and the local row, so every device orders edits alike.
                val editedAt = System.currentTimeMillis()
                val payload = json.encodeToString(MessageEditPayload(targetId, text, groupId, editedAt))
                val (privHex, pubHex) = keyManager.ensureKeypair()
                val privBytes = crypto.hexToBytes(privHex)
                val recipients = if (groupId != null) {
                    circleDao.getMemberPubkeys(groupId).filter { !it.equals(pubHex, ignoreCase = true) }
                } else {
                    listOf(msg.peerId)
                }
                var handedOff = false
                withContext(Dispatchers.Default) {
                    recipients.forEach { recipientPub ->
                        try {
                            val event = NostrEvent.build(
                                privKeyHex = privHex,
                                pubKeyHex = pubHex,
                                kind = NostrEventKind.MESSAGE_EDIT,
                                content = crypto.nip44Encrypt(privBytes, recipientPub, payload),
                                tags = listOf(listOf("p", recipientPub)),
                                crypto = crypto
                            )
                            relayClient.publishEvent(event)
                            handedOff = true
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            Log.e("MessagingViewModel", "edit send to $recipientPub failed", e)
                        }
                    }
                }
                // Keep the old text here too unless the edit reached the relay client for at
                // least one recipient, so the two sides don't silently disagree.
                if (recipients.isNotEmpty() && !handedOff) return@launchToCompletion
                messageDao.applyEdit(msg.id, text, editedAt)
                result = TextSendResult.Sent
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e("MessagingViewModel", "editMessage failed", e)
            } finally {
                onResult(result)
            }
        }
    }


    // ----- Inline media messages (image / voice) -----

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording

    private val _playingMessageId = MutableStateFlow<String?>(null)
    /** Id of the audio message currently playing, or null. Drives the play/pause bubble state. */
    val playingMessageId: StateFlow<String?> = _playingMessageId

    /**
     * One-shot user-facing errors from attachment handling, carried as an already-resolved
     * localized string so the screen can Toast it directly. Resolved here off the application
     * [context] rather than via the composable's LocalContext, which lint flags for resource reads.
     * A [SharedFlow] (not StateFlow) so the same error fires every time - re-picking an oversize file
     * must re-toast, not be swallowed as "no change".
     */
    private val _mediaError = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val mediaError: SharedFlow<String> = _mediaError

    private var recorder: MediaRecorder? = null
    private var recordFile: File? = null
    private var recordStartMs: Long = 0L
    /**
     * Where an in-progress recording is destined to be sent. Sealed class so [stopRecordingAndSend]
     * dispatches cleanly between 1:1 and circle routing without flag-style booleans. Also lets a
     * future listener ('whoever just started recording') be added without touching call sites.
     */
    private var recordTarget: RecordTarget? = null
    private var recordTimeoutJob: Job? = null
    private var playbackJob: Job? = null
    private var player: MediaPlayer? = null

    /** Compresses and sends an image picked from the gallery as an inline IMAGE message. */
    fun sendImage(peerId: String, uri: Uri) {
        launchToCompletion {
            val base64 = withContext(Dispatchers.Default) { MediaUtils.compressImageToBase64(context, uri) }
            if (base64 == null) {
                Log.w("MessagingViewModel", "sendImage: could not read/compress image")
                _mediaError.tryEmit(context.getString(com.locapeer.R.string.chat_file_unreadable))
                return@launchToCompletion
            }
            sendMediaMessage(
                peerId,
                MediaMessage(kind = MediaKind.IMAGE, data = base64),
                MessageType.IMAGE,
                context.getString(com.locapeer.R.string.chat_preview_photo)
            )
        }
    }

    /**
     * Reads a picked file, enforces the [MediaUtils.MAX_FILE_BYTES] cap, and sends it inline as a
     * FILE message to a 1:1 peer. Oversize/unreadable files emit a [mediaError] instead of sending -
     * files can't be transcoded down like images, so there is no fallback but to reject them.
     */
    fun sendFile(peerId: String, uri: Uri) {
        launchToCompletion {
            val media = readFileOrEmitError(uri) ?: return@launchToCompletion
            sendMediaMessage(peerId, media, MessageType.FILE, filePreview(media.filename))
        }
    }

    /** Circle counterpart of [sendFile]: fans the capped file out to every non-self member. */
    fun sendGroupFile(circleId: String, uri: Uri) {
        launchToCompletion {
            val media = readFileOrEmitError(uri) ?: return@launchToCompletion
            sendGroupMedia(circleId, media, MessageType.FILE, filePreview(media.filename))
        }
    }

    /**
     * Reads [uri] off the main thread and builds a FILE [MediaMessage], or emits the matching
     * [mediaError] string and returns null when the file is too large or can't be read.
     */
    private suspend fun readFileOrEmitError(uri: Uri): MediaMessage? {
        return when (val result = withContext(Dispatchers.IO) { MediaUtils.readFileCapped(context, uri) }) {
            is MediaUtils.FileReadResult.Ok -> MediaMessage(
                kind = MediaKind.FILE,
                data = MediaUtils.encodeBase64(result.bytes),
                filename = result.name,
                mimeType = result.mimeType,
            )
            MediaUtils.FileReadResult.TooLarge -> {
                _mediaError.tryEmit(context.getString(com.locapeer.R.string.chat_file_too_large))
                null
            }
            MediaUtils.FileReadResult.Error -> {
                _mediaError.tryEmit(context.getString(com.locapeer.R.string.chat_file_unreadable))
                null
            }
        }
    }

    /** Conversation-list / bubble preview for a file row: "📎 filename" (or a generic label). */
    private fun filePreview(filename: String?): String =
        if (filename.isNullOrBlank()) context.getString(com.locapeer.R.string.chat_preview_file)
        else context.getString(com.locapeer.R.string.chat_preview_file_named, filename)

    /** Starts a voice-note recording for the given destination (1:1 or circle). The
     *  destination is stamped once at start so [stopRecordingAndSend] can route correctly
     *  to the right send pipeline without holding the call site's UI state for that. */
    fun startRecording(target: RecordTarget) {
        if (_isRecording.value) return
        val file = File(context.cacheDir, "voice_${System.currentTimeMillis()}.m4a")
        // Held outside the try: [recorder] is only assigned once start() succeeds, so a failure
        // in setup/prepare/start must release this instance itself or its native side leaks.
        var rec: MediaRecorder? = null
        try {
            rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context)
                else @Suppress("DEPRECATION") MediaRecorder()
            rec.setAudioSource(MediaRecorder.AudioSource.MIC)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            rec.setAudioEncodingBitRate(24000)
            rec.setAudioSamplingRate(22050)
            rec.setOutputFile(file.absolutePath)
            rec.prepare()
            rec.start()
            recorder = rec
            recordFile = file
            // Monotonic clock: a wall-clock correction while recording (NTP, a manual change)
            // would otherwise change the stored length, and a backwards jump past the note's
            // own length drops it through the 500 ms minimum in stopRecordingAndSend.
            recordStartMs = android.os.SystemClock.elapsedRealtime()
            recordTarget = target
            _isRecording.value = true
            // Auto-stop-and-send at the cap so a forgotten recording can't produce a giant payload.
            recordTimeoutJob = viewModelScope.launch {
                delay(MediaUtils.MAX_AUDIO_MS)
                if (_isRecording.value) stopRecordingAndSend()
            }
        } catch (e: Exception) {
            Log.e("MessagingViewModel", "startRecording failed", e)
            if (recorder !== rec) {
                try { rec?.release() } catch (_: Exception) {}
            }
            releaseRecorder()
            file.delete()
            _isRecording.value = false
        }
    }

    /** Stops recording and routes the encoded voice note to wherever [startRecording] said
     *  it was going - either the 1:1 peer pipeline or the circle fan-out pipeline. */
    fun stopRecordingAndSend() {
        if (!_isRecording.value) return
        val file = recordFile
        val target = recordTarget
        // Clear synchronously, before the send coroutine below runs: if the user starts a new
        // recording immediately, the async clear that used to live at the end of that coroutine
        // could null out the NEW recording's freshly-stamped target and silently drop its send.
        recordTarget = null
        val durationMs = android.os.SystemClock.elapsedRealtime() - recordStartMs
        recordTimeoutJob?.cancel()
        recordTimeoutJob = null
        var ok = true
        try { recorder?.stop() } catch (e: Exception) { ok = false }
        releaseRecorder()
        _isRecording.value = false
        if (!ok || file == null || target == null || !file.exists() || durationMs < 500) {
            file?.delete()
            return
        }
        launchToCompletion {
            val bytes = withContext(Dispatchers.IO) { runCatching { file.readBytes() }.getOrNull() }
            file.delete()
            if (bytes == null) return@launchToCompletion
            // Build the envelope once, dispatch by destination. The target snapshot prevents any
            // weirdness if stopRecordingAndSend is intercepted by a future cancel-and-restart flow.
            val media = MediaMessage(
                kind = MediaKind.AUDIO,
                data = MediaUtils.encodeBase64(bytes),
                durationMs = durationMs,
            )
            val preview = context.getString(com.locapeer.R.string.chat_preview_voice)
            when (target) {
                is RecordTarget.Peer -> sendMediaMessage(target.id, media, MessageType.AUDIO, preview)
                is RecordTarget.Circle -> sendGroupMedia(target.id, media, MessageType.AUDIO, preview)
            }
        }
    }

    fun cancelRecording() {
        if (!_isRecording.value) return
        recordTimeoutJob?.cancel()
        try { recorder?.stop() } catch (_: Exception) {}
        releaseRecorder()
        _isRecording.value = false
        recordFile?.delete()
        recordFile = null
        recordTarget = null
    }

    private fun releaseRecorder() {
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
    }

    /** Plays the decoded voice note directly from memory. */
    fun toggleAudioPlayback(messageId: String, base64: String) {
        val wasSelected = _playingMessageId.value == messageId
        stopAudio()
        if (wasSelected) return

        _playingMessageId.value = messageId
        playbackJob = viewModelScope.launch {
            try {
                val bytes = withContext(Dispatchers.Default) { MediaUtils.decodeBase64(base64) }
                if (bytes == null) {
                    stopAudio()
                    return@launch
                }

                val mp = MediaPlayer()
                player = mp
                mp.setDataSource(object : MediaDataSource() {
                    override fun getSize(): Long = bytes.size.toLong()

                    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                        if (size == 0) return 0
                        if (position < 0 || position >= bytes.size) return -1
                        val start = position.toInt()
                        val count = minOf(size, bytes.size - start)
                        bytes.copyInto(buffer, offset, start, start + count)
                        return count
                    }

                    override fun close() = Unit
                })
                mp.setOnPreparedListener {
                    if (player === it) {
                        try {
                            it.start()
                        } catch (e: IllegalStateException) {
                            Log.e("MessagingViewModel", "Could not start prepared voice note", e)
                            stopAudio()
                        }
                    }
                }
                mp.setOnCompletionListener { if (player === it) stopAudio() }
                mp.setOnErrorListener { failed, what, extra ->
                    if (player === failed) {
                        Log.w("MessagingViewModel", "Voice note playback error ($what, $extra)")
                        stopAudio()
                    }
                    true
                }
                mp.prepareAsync()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("MessagingViewModel", "audio playback failed", e)
                stopAudio()
            }
        }
    }

    fun stopAudio() {
        playbackJob?.cancel()
        playbackJob = null
        val previousPlayer = player
        player = null
        previousPlayer?.release()
        _playingMessageId.value = null
    }

    /**
     * Decodes a received FILE row to a private cache file and hands it to the system viewer via a
     * FileProvider content Uri + ACTION_VIEW. The stored [MessageEntity.mediaFilename] comes from a
     * remote sender, so it is sanitized to a bare, safe basename before it touches the filesystem -
     * a crafted "../" name must never escape the attachments cache dir. Emits [mediaError] when the
     * bytes are missing/corrupt or no installed app can open the type.
     */
    fun openFile(msg: MessageEntity) {
        viewModelScope.launch {
            var stagingDirectory: File? = null
            var opened = false
            try {
                // Earlier hand-offs leave their decrypted copy for the viewer; clear old ones.
                MediaCache.sweepOpenedAttachments(context)
                val base64 = msg.mediaBase64 ?: loadMedia(msg.id)
                val bytes = base64?.takeIf { it.isNotBlank() }?.let {
                    withContext(Dispatchers.Default) { MediaUtils.decodeBase64(it) }
                }
                if (bytes == null) {
                    _mediaError.tryEmit(context.getString(com.locapeer.R.string.chat_file_unreadable))
                    return@launch
                }
                val safeName = sanitizeFilename(msg.mediaFilename)
                val file = withContext(Dispatchers.IO) {
                    val root = File(context.cacheDir, "attachments").apply { mkdirs() }
                    val directory = Files.createTempDirectory(root.toPath(), "open-").toFile()
                    stagingDirectory = directory
                    File(directory, safeName).apply { writeBytes(bytes) }
                }
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                // The type comes from the sender: only hand viewer-safe types to ACTION_VIEW, so a
                // file labelled as an APK (or anything else with a risky handler) can't open one.
                val mime = viewerSafeMimeType(msg.mediaMimeType)
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                opened = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: ActivityNotFoundException) {
                _mediaError.tryEmit(context.getString(com.locapeer.R.string.chat_file_no_app))
            } catch (e: Exception) {
                Log.e("MessagingViewModel", "openFile failed", e)
                _mediaError.tryEmit(context.getString(com.locapeer.R.string.chat_file_unreadable))
            } finally {
                if (!opened) stagingDirectory?.deleteRecursively()
            }
        }
    }

    /** Reduces a possibly-hostile remote filename to a safe basename for the attachments cache. */
    private fun sanitizeFilename(name: String?): String {
        val base = name?.substringAfterLast('/')?.substringAfterLast('\\')?.trim().orEmpty()
        // Keep only characters that are safe in a filename; collapse everything else to '_'.
        val cleaned = base.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('.', '_')
        return cleaned.ifBlank { "attachment" }.take(120)
    }

    private fun sendMediaMessage(peerId: String, media: MediaMessage, contentType: String, previewText: String) {
        launchToCompletion {
            try {
                val peer = peerDao.getPeer(peerId) ?: return@launchToCompletion
                val (privHex, pubHex) = keyManager.ensureKeypair()
                val privBytes = crypto.hexToBytes(privHex)
                val plaintext = MediaWire.encode(media)
                val event = withContext(Dispatchers.Default) {
                    val encrypted = crypto.nip44Encrypt(privBytes, peer.publicKeyHex, plaintext)
                    NostrEvent.build(
                        privKeyHex = privHex,
                        pubKeyHex = pubHex,
                        kind = NostrEventKind.ENCRYPTED_DM,
                        content = encrypted,
                        tags = listOf(listOf("p", peer.publicKeyHex)),
                        crypto = crypto
                    )
                }
                // Insert before publishing so the relay OK always finds the row (see sendMessage).
                messageDao.insert(
                    MessageEntity(
                        id = event.id,
                        peerId = peerId,
                        senderPublicKeyHex = pubHex,
                        content = previewText,
                        timestamp = System.currentTimeMillis(),
                        isMine = true,
                        deliveryState = DeliveryState.SENDING.name,
                        nostrEventId = event.id,
                        contentType = contentType,
                        mediaBase64 = media.data,
                        mediaDurationMs = media.durationMs,
                        mediaFilename = media.filename,
                        mediaMimeType = media.mimeType
                    )
                )
                peerDao.unarchive(peerId)
                relayClient.publishEvent(event)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e("MessagingViewModel", "sendMediaMessage failed", e)
                // Same as the circle path: a photo, voice note or file that was never sent must
                // not vanish without a word.
                _mediaError.tryEmit(context.getString(com.locapeer.R.string.chat_message_send_failed))
            }
        }
    }

    /** Starts [startListening] once the identity key is available (it waits, never gives up). */
    fun startTypingListener() {
        viewModelScope.launch {
            val pubHex = try { keyManager.ensureKeypair().second } catch (e: Exception) {
                Log.w("MessagingViewModel", "No identity key; typing indicator unavailable", e)
                return@launch
            }
            startListening(pubHex)
        }
    }

    fun startListening(myPubHex: String) {
        if (myListeningPubkey == myPubHex && eventsJob?.isActive == true) return
        // An identity change (private-key import or restore) must close the old subscription:
        // leaving it open kept a second REQ alive on every relay for the life of the process.
        myListeningPubkey?.takeIf { it != myPubHex }?.let {
            relayClient.unsubscribe(dmSubscriptionId)
        }
        myListeningPubkey = myPubHex
        viewModelScope.launch {
            // Only TYPING (ephemeral, needs live UI handling) is subscribed here. Incoming DMs,
            // receipts, acks and NIP-09 deletions are handled by the always-on HeartbeatReceiver
            // (so they apply even while this screen is closed), and this screen reflects them
            // through Room flows.
            // From now on only: a typing indicator means nothing after the fact.
            val since = System.currentTimeMillis() / 1000L
            relayClient.subscribe(
                dmSubscriptionId,
                NostrFilter(
                    kinds = listOf(NostrEventKind.TYPING),
                    pTags = listOf(myPubHex),
                    since = since
                )
            )
        }

        eventsJob?.cancel()
        eventsJob = relayClient.events
            .onEach { event ->
              // Isolate each dispatch so a single malformed/hostile event can't cancel the
              // collector and stop all future message processing.
              try {
                when (event.kind) {
                    NostrEventKind.TYPING -> processTypingEvent(event)
                }
              } catch (e: Exception) {
                Log.w("MessagingViewModel", "Failed to handle event ${event.id} (kind ${event.kind})", e)
              }
            }
            .launchIn(viewModelScope)

        // Relay OKs (SENDING -> SENT) are applied by the always-on HeartbeatReceiver, so they
        // land even when this screen is gone by the time a queued message is flushed.
    }

    private fun processTypingEvent(event: NostrEvent) {
        // A relay replays stored typing events when the subscription is re-sent after a
        // reconnect; only a recent one means the contact is typing now.
        if (!isFreshTypingEvent(event.createdAt, System.currentTimeMillis() / 1000L)) return
        val fromPubkey = event.pubkey
        viewModelScope.launch {
            val sender = peerDao.getPeer(fromPubkey) ?: return@launch  // only known peers
            if (!sender.messagingEnabled) return@launch  // suppress typing from disabled contacts
            // No signature check needed here: NostrRelayClient verifies every event before it
            // reaches the events flow, so a forged "contact is typing" never gets this far.
            _typingPeers.update { it + (fromPubkey to System.currentTimeMillis()) }
            typingClearJobs[fromPubkey]?.cancel()
            typingClearJobs[fromPubkey] = viewModelScope.launch {
                delay(5_000)
                _typingPeers.update { it - fromPubkey }
            }
        }
    }

    private suspend fun sendReadReceipt(peerPubkey: String, eventIds: List<String>) {
        if (eventIds.isEmpty()) return
        try {
            val peer = peerDao.getPeer(peerPubkey) ?: return
            val (privHex, pubHex) = keyManager.ensureKeypair()
            val privBytes = crypto.hexToBytes(privHex)
            // Receivers bound how many ids one receipt may carry, so a large backlog is split.
            eventIds.chunked(ReadReceiptPayload.SEND_CHUNK).forEach { chunk ->
                val payload = json.encodeToString(ReadReceiptPayload(chunk))
                val event = withContext(Dispatchers.Default) {
                    val encrypted = crypto.nip44Encrypt(privBytes, peer.publicKeyHex, payload)
                    NostrEvent.build(
                        privKeyHex = privHex,
                        pubKeyHex = pubHex,
                        kind = NostrEventKind.READ_RECEIPT,
                        content = encrypted,
                        tags = listOf(listOf("p", peer.publicKeyHex)),
                        crypto = crypto
                    )
                }
                relayClient.publishEvent(event)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("MessagingViewModel", "sendReadReceipt failed", e)
        }
    }

    private suspend fun sendTypingEvent(peerPubkey: String) {
        try {
            val peer = peerDao.getPeer(peerPubkey) ?: return
            val (privHex, pubHex) = keyManager.ensureKeypair()
            val privBytes = crypto.hexToBytes(privHex)

            val event = withContext(Dispatchers.Default) {
                val encrypted = crypto.nip44Encrypt(privBytes, peer.publicKeyHex, "{\"typing\":true}")
                NostrEvent.build(
                    privKeyHex = privHex,
                    pubKeyHex = pubHex,
                    kind = NostrEventKind.TYPING,
                    content = encrypted,
                    tags = listOf(listOf("p", peer.publicKeyHex)),
                    crypto = crypto
                )
            }
            // Typing is ephemeral: a queued indicator delivered after reconnect would be wrong.
            relayClient.publishEvent(event, queueIfUndelivered = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("MessagingViewModel", "sendTypingEvent failed", e)
        }
    }

    override fun onCleared() {
        mediaCache.evictAll()
        // Discards (and deletes) an in-progress recording instead of leaking its temp file.
        cancelRecording()
        releaseRecorder()
        stopAudio()
        if (myListeningPubkey != null) {
            relayClient.unsubscribe(dmSubscriptionId)
        }
    }
}

/** Media cache bound for [MessagingViewModel], in Base64 characters (about 8 MB of memory). */
private const val MEDIA_CACHE_CHARS = 4_000_000

/** A cached fix up to this old is shared as "my location" without waiting for a new one. */
private const val SHARE_LOCATION_MAX_AGE_MS = 2 * 60_000L

/** How long a location share waits for a fresh fix before telling the user none is available. */
private const val SHARE_LOCATION_TIMEOUT_MS = 15_000L

/** How old (by the sender's clock) a typing event may be and still show the indicator. */
private const val TYPING_FRESHNESS_S = 30L

internal fun isFreshTypingEvent(createdAtEpoch: Long, nowEpoch: Long): Boolean =
    createdAtEpoch >= nowEpoch - TYPING_FRESHNESS_S

data class ConversationSummary(
    val peer: PeerEntity,
    val lastMessage: MessageEntity
)

data class GroupConversationSummary(
    val circle: CircleEntity,
    /** Null until the circle has at least one message. */
    val lastMessage: MessageEntity?,
    val memberCount: Int,
    val unread: Int
)

/**
 * Destination of an in-progress voice recording. Lets [MessagingViewModel.startRecording] take a
 * single argument and keep the existing [MessagingViewModel.stopRecordingAndSend] signature
 * (which has no destination parameter), while still routing to either the 1:1 peer send path
 * ([MessagingViewModel.sendMediaMessage]) or the circle fan-out path
 * ([MessagingViewModel.sendGroupMedia]).
 */
sealed class RecordTarget {
    data class Peer(val id: String) : RecordTarget()
    data class Circle(val id: String) : RecordTarget()
}

private const val FALLBACK_MIME = "application/octet-stream"
private val VIEWER_SAFE_PREFIXES = listOf("image/", "video/", "audio/")
private val VIEWER_SAFE_TYPES = setOf(
    "text/plain", "text/csv", "application/pdf",
    "application/msword", "application/vnd.ms-excel", "application/vnd.ms-powerpoint",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "application/vnd.oasis.opendocument.text", "application/vnd.oasis.opendocument.spreadsheet",
    "application/vnd.oasis.opendocument.presentation",
)

/**
 * The MIME type to open a received file with. It is sender-supplied, so anything outside a
 * viewer-safe allowlist (an installer, a vCard that imports contacts, ...) falls back to
 * [FALLBACK_MIME] rather than reaching that type's handler.
 */
internal fun viewerSafeMimeType(senderType: String?): String {
    val type = senderType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
    if (type.isNullOrEmpty()) return FALLBACK_MIME
    // image/svg+xml can carry script; viewers vary in how they treat it.
    if (type == "image/svg+xml") return FALLBACK_MIME
    val safe = type in VIEWER_SAFE_TYPES || VIEWER_SAFE_PREFIXES.any { type.startsWith(it) }
    return if (safe) type else FALLBACK_MIME
}
