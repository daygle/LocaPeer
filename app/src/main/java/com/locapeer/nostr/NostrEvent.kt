package com.locapeer.nostr

import com.locapeer.crypto.CryptoUtils
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray

object NostrEventKind {
    /** NIP-59 seal (kind 13): the sender's signed, encrypted envelope around an unsigned rumor. */
    const val SEAL = 13

    /** NIP-59 gift wrap (kind 1059): the only kind LocaPeer publishes for stored events. Every
     *  app event below travels as the unsigned rumor inside a seal inside one of these, signed by
     *  a one-time key, so relays see neither the sender, the inner kind nor the real time. */
    const val GIFT_WRAP = 1059

    /** Ephemeral gift wrap (kind 21059): the same envelope for signals that are worthless once
     *  missed (typing, live-view requests). Relays forward it to live subscribers and keep none. */
    const val EPHEMERAL_GIFT_WRAP = 21059

    // The app's own kinds below only ever appear inside a gift wrap. 1075 and 1076 replace 44
    // and 1059, numbers other NIPs already use.
    const val ENCRYPTED_DM = 1075
    const val EVENT_DELETION = 5
    const val HEARTBEAT = 1040
    const val SOS_ALERT = 1041
    const val TRACK_REQUEST = 1042
    const val TRACK_ACCEPT = 1043
    const val PEER_REMOVED = 1044
    const val PURGE_REQUEST = 1045
    const val MESSAGE_PURGE_REQUEST = 1046
    const val DELIVERY_ACK = 1047
    const val READ_RECEIPT = 1048
    const val SUPERVISED_UNLOCK_REQUEST = 1049
    const val SUPERVISED_UNLOCK_RESPONSE = 1050
    const val DELETE_MY_MESSAGES = 1051
    const val DELETE_MY_LOCATION = 1052
    const val TYPING = 1053
    const val TRACK_DECLINE = 1054
    const val SUPERVISED_REGISTER = 1055
    const val SUPERVISED_REGISTER_ACCEPT = 1056
    const val SUPERVISED_REGISTER_DECLINE = 1057
    const val TRACKING_ALERT = 1058
    const val CIRCLE_LEAVE = 1076
    // Sent by a viewer while they have the recipient's pin selected, asking it to broadcast
    // location at a fast "live" cadence for a short lease. Purely a rate hint - it never
    // grants access the recipient's role/pause settings don't already allow.
    const val LIVE_VIEW_REQUEST = 1060

    // ── Supervised-mode state changes (1061-1066) ───────────────────────────
    // Every supervision state change after establishment is now in-band and two-sided:
    // the handshake kinds (1055-1057) remain the primary path, these act on the edges.

    /** Supervisor -> device: "I would like to supervise you". Requires device consent (1062 or 1055). */
    const val SUPERVISED_INVITE = 1061

    /** Device -> supervisor: answer to a 1061 invite (accepted=false is the meaningful signal;
     *  accepted=true is immediately followed by a 1055 register request which activates it). */
    const val SUPERVISED_INVITE_RESPONSE = 1062

    /** Supervisor -> device: supervision ended from the supervisor side without removing the contact. */
    const val SUPERVISED_SUPERVISOR_END = 1063

    /** Device -> supervisor: request to disable supervised mode (mirrors the 1049/1050 unlock flow). */
    const val SUPERVISED_DISABLE_REQUEST = 1064

    /** Supervisor -> device: answer to a 1064 disable request. */
    const val SUPERVISED_DISABLE_RESPONSE = 1065

    /** Device -> supervisor: best-effort notice that this identity was erased (wipes keys). */
    const val SUPERVISED_WIPE_NOTICE = 1066

    /** Device -> supervisor (kind 1067): per-action request to add a NEW sharing destination
     *  (outbound scan/invite confirm, or accepting an inbound tracking request). This is the
     *  real consent point of supervised mode - the supervisor sees the contact's name and
     *  approves or denies the add itself. */
    const val CONTACT_ADD_REQUEST = 1067

    /** Supervisor -> device (kind 1068): answer to a 1067 contact-add request. */
    const val CONTACT_ADD_RESPONSE = 1068

    /** Device -> supervisor (kind 1069): batched summary of settings changes the supervised
     *  device made while under an approved unlock, so "what changed" is always visible. */
    const val SETTINGS_CHANGE_SUMMARY = 1069

    /** Contact -> contact (kind 1070): an emoji reaction to an existing message. The content is a
     *  JSON [com.locapeer.messaging.ReactionPayload]; circle reactions are fanned out
     *  per member like circle messages. */
    const val MESSAGE_REACTION = 1070

    /** Circle creator -> every member (kind 1071): the creator deleted the circle for everyone.
     *  The content is a JSON [com.locapeer.circles.CircleDisbandPayload]; recipients
     *  drop their local copy and record the removal so a straggler can't re-create the circle. */
    const val CIRCLE_DISBAND = 1071

    /** Contact -> contact (kind 1072): this device deliberately stopped (or resumed) sending its
     *  location to the recipient - a per-contact pause or location sharing switched off. The
     *  content is a JSON [com.locapeer.sharing.SharingPausePayload]; the recipient
     *  holds back "missed update" alerts for that contact meanwhile. Older versions don't
     *  subscribe to this kind and simply never see it. */
    const val SHARING_PAUSED = 1072

    /** Author -> contact or every circle member (kind 1073): the author edited one of their text
     *  messages. The content is a JSON [com.locapeer.messaging.MessageEditPayload],
     *  addressed like a reaction. Older versions don't subscribe to this kind and keep showing
     *  the original text. */
    const val MESSAGE_EDIT = 1073

    /** Contact -> contact (kind 1074): links a 1:1 message to the earlier message it quotes. The
     *  reply itself goes out as an ordinary text DM so older versions still show it; the content
     *  here is a JSON [com.locapeer.messaging.MessageReplyPayload]. Circle replies
     *  carry the link inside the envelope instead ([com.locapeer.messaging.GroupMessage.rto]). */
    const val MESSAGE_REPLY = 1074

    /** Contact -> contact (kind 1077): the sender arrived at or left one of their own geofence
     *  areas and chose to tell the recipient. The content is a JSON
     *  [com.locapeer.geofence.ArrivalPayload]: the area's name and the time, never its position.
     *  Older versions don't subscribe to this kind and simply never see it. */
    const val ARRIVAL = 1077

    /** Contact -> contact (kind 1078): the sender switched their SOS off. Sent to their SOS contacts.
     *  The content is a JSON [com.locapeer.sos.SosEndedPayload], with no position. Older versions
     *  don't subscribe to this kind and keep showing the SOS. */
    const val SOS_ENDED = 1078

    /** NIP-42 client authentication (kind 22242), sent only in an `["AUTH", ...]` frame in
     *  answer to a relay's challenge, never published as an event. */
    const val CLIENT_AUTH = 22242
}

@Serializable
data class NostrEvent(
    val id: String = "",
    val pubkey: String = "",
    @SerialName("created_at") val createdAt: Long = 0L,
    val kind: Int = 0,
    val tags: List<List<String>> = emptyList(),
    val content: String = "",
    val sig: String = ""
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * An unsigned application event (a NIP-59 *rumor*), to be sent through [GiftWrap]. It is
         * authenticated by the seal around it; NIP-59 leaves the rumor itself unsigned so a
         * leaked copy proves nothing about who wrote it.
         */
        fun rumor(
            pubKeyHex: String,
            kind: Int,
            content: String,
            tags: List<List<String>> = emptyList(),
            crypto: CryptoUtils,
            createdAt: Long = System.currentTimeMillis() / 1000L
        ): NostrEvent {
            // Every application event says which protocol this release speaks (see Protocol.kt).
            val tags = withProtocolTag(kind, tags)
            return NostrEvent(
                id = computeId(pubKeyHex, createdAt, kind, tags, content, crypto),
                pubkey = pubKeyHex,
                createdAt = createdAt,
                kind = kind,
                tags = tags,
                content = content
            )
        }

        /**
         * A chat message (kind [NostrEventKind.ENCRYPTED_DM]) to [recipient], whose id differs from
         * that of every other message. Event times are whole seconds, so without the random tag two
         * messages with the same text sent within one second would share an id, and the second
         * would be dropped as a copy of the first on both devices.
         */
        fun chatMessage(pubKeyHex: String, recipient: String, content: String, crypto: CryptoUtils): NostrEvent =
            rumor(
                pubKeyHex = pubKeyHex,
                kind = NostrEventKind.ENCRYPTED_DM,
                content = content,
                tags = listOf(listOf("p", recipient), listOf("nonce", UUID.randomUUID().toString())),
                crypto = crypto
            )

        /** A signed event, for what a relay or recipient verifies: seals, gift wraps and relay
         *  sign-in. Application events use [rumor]. */
        internal fun buildSigned(
            privKeyHex: String,
            pubKeyHex: String,
            kind: Int,
            content: String,
            tags: List<List<String>> = emptyList(),
            crypto: CryptoUtils,
            createdAt: Long = System.currentTimeMillis() / 1000L
        ): NostrEvent {
            val event = rumor(pubKeyHex, kind, content, tags, crypto, createdAt)
            val sig = crypto.schnorrSign(crypto.hexToBytes(event.id), crypto.hexToBytes(privKeyHex))
            return event.copy(sig = crypto.bytesToHex(sig))
        }

        /** NIP-01 event id of these fields, as lowercase hex. */
        internal fun computeId(
            pubkey: String,
            createdAt: Long,
            kind: Int,
            tags: List<List<String>>,
            content: String,
            crypto: CryptoUtils
        ): String = crypto.bytesToHex(
            crypto.sha256(serializeForId(pubkey, createdAt, kind, tags, content).toByteArray(StandardCharsets.UTF_8))
        )

        private fun serializeForId(
            pubkey: String,
            createdAt: Long,
            kind: Int,
            tags: List<List<String>>,
            content: String
        ): String {
            val tagsJson = buildJsonArray {
                tags.forEach { tag ->
                    add(buildJsonArray { tag.forEach { add(JsonPrimitive(it)) } })
                }
            }
            val arr: JsonArray = buildJsonArray {
                add(JsonPrimitive(0))
                add(JsonPrimitive(pubkey))
                add(JsonPrimitive(createdAt))
                add(JsonPrimitive(kind))
                add(tagsJson)
                add(JsonPrimitive(content))
            }
            return json.encodeToString(JsonElement.serializer(), arr)
        }

        /** Whether [event]'s id is the hash of its content. Without [verify] this says nothing about
         *  who wrote it, only that nothing it covers was changed. */
        internal fun idMatches(event: NostrEvent, crypto: CryptoUtils): Boolean =
            computeId(event.pubkey, event.createdAt, event.kind, event.tags, event.content, crypto) == event.id

        fun verify(event: NostrEvent, crypto: CryptoUtils): Boolean {
            // Never throw: this runs directly in the relay event-processing pipeline, so a
            // malformed field (non-hex sig/pubkey, odd-length hex) must be rejected as an
            // invalid event rather than propagating and cancelling the event collector.
            return try {
                if (event.id.length != 64 || event.pubkey.length != 64 || event.sig.length != 128 ||
                    event.kind !in 0..65535 || event.createdAt < 0 ||
                    event.createdAt > Long.MAX_VALUE / 1000L ||
                    !event.id.all { it in '0'..'9' || it in 'a'..'f' } ||
                    !event.pubkey.all { it in '0'..'9' || it in 'a'..'f' } ||
                    !event.sig.all { it in '0'..'9' || it in 'a'..'f' }
                ) return false
                val serialized = serializeForId(event.pubkey, event.createdAt, event.kind, event.tags, event.content)
                val idBytes = crypto.sha256(serialized.toByteArray(StandardCharsets.UTF_8))
                val idHex = crypto.bytesToHex(idBytes)
                if (idHex != event.id) return false
                val sigBytes = crypto.hexToBytes(event.sig)
                val pubBytes = crypto.hexToBytes(event.pubkey)
                crypto.schnorrVerify(sigBytes, idBytes, pubBytes)
            } catch (_: Exception) {
                false
            }
        }
    }
}

@Serializable
data class HistoryCursor(@SerialName("created_at") val createdAt: Long, val id: String) {
    fun hasValidId(): Boolean = id.length == 64 && id.all { it in '0'..'9' || it in 'a'..'f' }

    fun isBefore(other: HistoryCursor): Boolean =
        createdAt < other.createdAt || (createdAt == other.createdAt && id < other.id)
}

@Serializable
data class HistoryPage(val before: HistoryCursor? = null)

@Serializable
data class NostrFilter(
    val kinds: List<Int>? = null,
    val since: Long? = null,
    val until: Long? = null,
    val limit: Int? = null,
    @SerialName("#p") val pTags: List<String>? = null,
    @SerialName("locapeer_page") val historyPage: HistoryPage? = null
)
