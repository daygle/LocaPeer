package com.locapeer.circles

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.locapeer.crypto.KeyManager
import com.locapeer.messaging.GroupWire
import com.locapeer.messaging.MediaCache
import dagger.hilt.android.qualifiers.ApplicationContext
import com.locapeer.data.dao.CircleDao
import com.locapeer.data.dao.MessageDao
import com.locapeer.data.dao.PeerDao
import com.locapeer.data.entity.CircleEntity
import com.locapeer.data.entity.PeerEntity
import com.locapeer.settings.AppPreferences
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class CirclesViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val circleDao: CircleDao,
    private val peerDao: PeerDao,
    private val messageDao: MessageDao,
    private val messageReactionDao: com.locapeer.data.dao.MessageReactionDao,
    private val keyManager: KeyManager,
    private val prefs: AppPreferences,
    private val circleDisbandSender: CircleDisbandSender
) : ViewModel() {

    /** All contacts, used as the pool to pick circle members from. */
    val contacts: StateFlow<List<PeerEntity>> =
        peerDao.getAllPeers().stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    /**
     * This device's own pubkey, used to decide whether the local user owns a circle
     * (`circle.creatorPubkey == myPubkeyHex`). Only the owner may rename a circle or change its
     * membership; the edit UI is gated on this so a non-owner member can't reshape the group.
     * Empty until the keypair loads.
     */
    val myPubkeyHex: StateFlow<String> =
        flow { emit(keyManager.ensureKeypair().second) }
            .stateIn(viewModelScope, SharingStarted.Lazily, "")

    /**
     * True when the local user may edit [circle] (rename / change members). The owner is whoever
     * created the circle ([CircleEntity.creatorPubkey]); circles created before ownership existed
     * carry a blank creator and stay editable by anyone (there is no recorded owner to enforce).
     */
    fun canEditCircle(circle: CircleEntity?, myPubkey: String): Boolean {
        // A circle that hasn't loaded (or no longer exists) is not editable, so owner-only
        // controls never flash up for a member while the row loads.
        val creator = circle?.creatorPubkey ?: return false
        return creator.isBlank() || creator.equals(myPubkey, ignoreCase = true)
    }

    /** The same rule as [canEditCircle], read from the database for the write paths below. */
    private suspend fun mayEdit(circleId: String): Boolean {
        val (_, myPub) = keyManager.ensureKeypair()
        return canEditCircle(circleDao.getCircle(circleId), myPub)
    }

    fun observeCircle(circleId: String): Flow<CircleEntity?> = circleDao.observeCircle(circleId)

    fun observeMembers(circleId: String): Flow<List<String>> = circleDao.observeMemberPubkeys(circleId)

    fun createCircle(name: String, memberPubkeys: List<String>) {
        viewModelScope.launch {
            val id = UUID.randomUUID().toString()
            val (_, myPubHex) = keyManager.ensureKeypair()
            circleDao.createCircle(
                CircleEntity(id = id, name = name.trim().ifBlank { "Circle" }, creatorPubkey = myPubHex),
                capMembers(memberPubkeys, myPubHex)
            )
        }
    }

    fun renameCircle(circleId: String, name: String) {
        viewModelScope.launch {
            if (!mayEdit(circleId)) return@launch
            circleDao.renameCircle(circleId, name.trim().ifBlank { "Circle" })
        }
    }

    /**
     * Replaces the circle's membership. When the owner removes someone, the removed member is
     * sent the creator's [com.locapeer.nostr.NostrEventKind.CIRCLE_DISBAND] notice, so their copy
     * of the circle goes away instead of lingering as a live-looking circle that no longer
     * reaches anyone. Re-adding them later works: the owner's next message is a newer creator
     * message, which counts as a re-invite.
     */
    fun setMembers(circleId: String, memberPubkeys: List<String>) {
        viewModelScope.launch {
            if (!mayEdit(circleId)) return@launch
            val (_, myPub) = keyManager.ensureKeypair()
            val members = capMembers(memberPubkeys, myPub)
            val removed = circleDao.getMemberPubkeys(circleId) - members.toSet()
            circleDao.replaceMembers(circleId, members)
            if (removed.isEmpty()) return@launch
            val creator = circleDao.getCircle(circleId)?.creatorPubkey.orEmpty()
            // Only the recorded owner's notice is honoured; a legacy circle with no owner has
            // nobody whose notice a member could verify.
            if (creator.isBlank() || !creator.equals(myPub, ignoreCase = true)) return@launch
            try {
                circleDisbandSender.send(circleId, removed)
            } catch (e: Exception) {
                android.util.Log.e("CirclesViewModel", "removed-member notice failed", e)
            }
        }
    }

    /**
     * Every message lists the members plus the sender, and receivers drop a list longer than
     * [GroupWire.MAX_MEMBERS], so a larger circle would stop delivering. The editor stops
     * selection at the cap; this is the backstop.
     */
    private fun capMembers(memberPubkeys: List<String>, myPub: String): List<String> {
        val distinct = memberPubkeys.distinct()
        val others = distinct.filterNot { it.equals(myPub, ignoreCase = true) }
        if (others.size <= GroupWire.MAX_OTHER_MEMBERS) return distinct
        return distinct.filter { it.equals(myPub, ignoreCase = true) } + others.take(GroupWire.MAX_OTHER_MEMBERS)
    }

    /**
     * The single local "delete circle" path: removes the circle, its membership and its message
     * thread on this device only. Used by the circle chat's "Delete Locally" option (and by the
     * owner as the fallback for a circle with no recorded creator). Owners who want it gone for
     * every member use [com.locapeer.messaging.MessagingViewModel.disbandCircle], which notifies
     * the members first.
     */
    fun deleteCircle(circleId: String) {
        viewModelScope.launch {
            // Members leave through MessagingViewModel.leaveCircle, which tells the owner; this
            // silent local path is only for the owner (or a circle with no recorded owner).
            if (!mayEdit(circleId)) return@launch
            // Record the removal before dropping the row. Circles with no recorded owner (created
            // before ownership existed) are deleted through this path too, and without the record a
            // member's straggler would re-create a circle the user deliberately removed.
            val creator = circleDao.getCircle(circleId)?.creatorPubkey.orEmpty()
            prefs.addLeftCircle(circleId, creator)
            circleDao.clearMembers(circleId)
            circleDao.deleteCircle(circleId)
            // The thread must go with the circle: orphaned rows would be invisible in the UI
            // (group lists join on the circles table) yet keep message content on disk.
            messageDao.deleteAllForGroup(circleId)
            // Reactions on the circle's rows would otherwise linger as orphans.
            messageReactionDao.deleteOrphans()
            // Drop any decrypted attachments/voice notes staged in the cache.
            MediaCache.forgetDeletedMedia(context)
        }
    }
}
