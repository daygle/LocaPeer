package com.locapeer.nostr

import com.locapeer.crypto.CryptoUtils
import java.security.SecureRandom
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Furthest back a seal or a stored gift wrap is dated. NIP-59 dates both in the past by a random
 * amount so a copy read off a relay later does not give away when it was sent. NIP-17 suggests
 * up to two days; LocaPeer keeps it to an hour, because every subscription must reach back this
 * far to find new events, and two days would mean replaying two days of location updates on
 * every reconnect. The relay itself sees when an event arrives whatever the date says.
 */
const val GIFT_WRAP_MAX_BACKDATE_S = 3600L

/**
 * NIP-40 expiry for a stored gift wrap whose event sets none of its own (messages, receipts,
 * control events): as far back as any catch-up asks (see HeartbeatReceiver), so a relay that
 * honours NIP-40 drops nothing a device would still fetch. NIP-44 has no forward secrecy, so
 * bounding what relays keep bounds what a key leaked later could expose.
 */
const val STORED_EVENT_RELAY_TTL_S = 30L * 24 * 3600

/**
 * An event sent this long after it was created was held back, by an outbox for example. Its wrap is
 * dated after the event itself, so the recipient can tell it from an old event that a relay replays
 * (see arrivedLate in HeartbeatReceiver).
 */
private const val HELD_BACK_S = 60L

/**
 * NIP-59 gift wrap: how every LocaPeer event goes over a relay.
 *
 * The app's event is the *rumor* (see [NostrEvent.rumor]). It is never signed, so a leaked copy
 * proves nothing about who wrote it. The rumor is encrypted to the recipient inside a *seal*
 * (kind 13) that the sender signs, and the seal is encrypted again inside the *gift wrap* (kind
 * 1059, or 21059 for ephemeral signals) signed by a key made for that one event. A relay sees only
 * the recipient's `p` tag, a one-time pubkey, a blurred time and the NIP-40 `expiration` tag (an
 * ephemeral wrap, which relays never store, has one only if its event does).
 */
internal object GiftWrap {

    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()

    /** The recipient [inner] is addressed to: its first `p` tag, or null if it has none. */
    fun recipientOf(inner: NostrEvent): String? =
        inner.tags.firstOrNull { it.size >= 2 && it[0] == "p" }?.get(1)?.lowercase()
            ?.takeIf { isHex64(it) }

    /**
     * Wraps [inner] for [recipient] in a seal signed by [senderPrivHex], the key of [inner]'s
     * author. A signature on [inner] (a queued row from an older version) is left out. [ephemeral]
     * picks kind 21059, dated now: relays keep none, so there is no later reader to hide the time from.
     */
    fun wrap(
        inner: NostrEvent,
        recipient: String,
        senderPrivHex: String,
        crypto: CryptoUtils,
        ephemeral: Boolean,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): NostrEvent {
        val senderPriv = crypto.hexToBytes(senderPrivHex)
        val seal = NostrEvent.buildSigned(
            privKeyHex = senderPrivHex,
            pubKeyHex = inner.pubkey,
            kind = NostrEventKind.SEAL,
            content = crypto.nip44Encrypt(senderPriv, recipient, rumorJson(inner)),
            tags = emptyList(),
            crypto = crypto,
            createdAt = backdated(nowSec),
        )
        val wrapPriv = crypto.generatePrivateKey()
        val wrapPrivHex = crypto.bytesToHex(wrapPriv)
        val wrapPubHex = crypto.bytesToHex(crypto.getXOnlyPublicKey(wrapPriv))
        // NIP-40 expiry has to be visible to the relay, so it is the one inner tag copied out.
        // An event that sets none (anything but heartbeats and live signals) gets the catch-up
        // window: [nowSec] is at or after the wrap's backdated time, so it never expires early.
        val expiration = inner.tags.firstOrNull { it.size >= 2 && it[0] == "expiration" }
            ?: listOf("expiration", (nowSec + STORED_EVENT_RELAY_TTL_S).toString()).takeUnless { ephemeral }
        return NostrEvent.buildSigned(
            privKeyHex = wrapPrivHex,
            pubKeyHex = wrapPubHex,
            kind = if (ephemeral) NostrEventKind.EPHEMERAL_GIFT_WRAP else NostrEventKind.GIFT_WRAP,
            content = crypto.nip44Encrypt(wrapPriv, recipient, eventJson(seal, withSig = true)),
            tags = listOfNotNull(listOf("p", recipient), expiration?.take(2)),
            crypto = crypto,
            createdAt = when {
                ephemeral -> nowSec
                nowSec - inner.createdAt >= HELD_BACK_S -> backdated(nowSec, nowSec - inner.createdAt - 1)
                else -> backdated(nowSec)
            },
        )
    }

    /**
     * Opens a gift wrap addressed to [myPubHex] and returns its rumor, with the id recomputed here
     * and no signature, or null if anything about it is wrong. [wrap]'s own signature must
     * already be verified. The seal's signature is checked, and the rumor must name the seal's
     * signer as its author: otherwise anyone could seal a rumor claiming to be from a contact.
     * Never throws.
     */
    fun unwrap(wrap: NostrEvent, myPrivHex: String, myPubHex: String, crypto: CryptoUtils): NostrEvent? = try {
        if (wrap.kind != NostrEventKind.GIFT_WRAP && wrap.kind != NostrEventKind.EPHEMERAL_GIFT_WRAP) {
            null
        } else if (wrap.tags.none { it.size >= 2 && it[0] == "p" && it[1].equals(myPubHex, ignoreCase = true) }) {
            null
        } else {
            val myPriv = crypto.hexToBytes(myPrivHex)
            val seal = json.decodeFromString(NostrEvent.serializer(), crypto.nip44Decrypt(myPriv, wrap.pubkey, wrap.content))
            if (seal.kind != NostrEventKind.SEAL || seal.tags.isNotEmpty() || !NostrEvent.verify(seal, crypto)) {
                null
            } else {
                parseRumor(crypto.nip44Decrypt(myPriv, seal.pubkey, seal.content), crypto)
                    ?.takeIf { it.pubkey == seal.pubkey }
            }
        }
    } catch (_: Exception) {
        null
    }

    /** A rumor's JSON: the event without its signature (NIP-59). */
    internal fun rumorJson(inner: NostrEvent): String = eventJson(inner, withSig = false)

    /** Parses and checks a rumor, recomputing its id. Returns null if it is malformed. */
    internal fun parseRumor(text: String, crypto: CryptoUtils): NostrEvent? {
        val obj = json.parseToJsonElement(text) as? JsonObject ?: return null
        val pubkey = (obj["pubkey"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val createdAt = (obj["created_at"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: return null
        val kind = (obj["kind"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: return null
        val content = (obj["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val tags = (obj["tags"] as? JsonArray ?: return null).map { tag ->
            (tag as? JsonArray ?: return null).map { value ->
                (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            }
        }
        if (!isHex64(pubkey) || kind !in 0..65535 || createdAt < 0 || createdAt > Long.MAX_VALUE / 1000L) return null
        val id = NostrEvent.computeId(pubkey, createdAt, kind, tags, content, crypto)
        // A rumor may carry its id; if it does it must be the right one.
        val claimed = (obj["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (claimed != null && claimed != id) return null
        return NostrEvent(id = id, pubkey = pubkey, createdAt = createdAt, kind = kind, tags = tags, content = content)
    }

    private fun eventJson(event: NostrEvent, withSig: Boolean): String = buildJsonObject {
        put("id", JsonPrimitive(event.id))
        put("pubkey", JsonPrimitive(event.pubkey))
        put("created_at", JsonPrimitive(event.createdAt))
        put("kind", JsonPrimitive(event.kind))
        put("tags", buildJsonArray {
            event.tags.forEach { tag -> add(buildJsonArray { tag.forEach { add(JsonPrimitive(it)) } }) }
        })
        put("content", JsonPrimitive(event.content))
        if (withSig) put("sig", JsonPrimitive(event.sig))
    }.toString()

    private fun backdated(nowSec: Long, atMostS: Long = GIFT_WRAP_MAX_BACKDATE_S): Long =
        (nowSec - random.nextInt(minOf(atMostS, GIFT_WRAP_MAX_BACKDATE_S).toInt() + 1)).coerceAtLeast(0L)

    private fun isHex64(value: String): Boolean =
        value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }
}
