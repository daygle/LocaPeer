package com.locapeer.nostr

import com.locapeer.crypto.CryptoUtils
import java.security.MessageDigest
import java.security.SecureRandom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.stubbing.Answer

class GiftWrapTest {

    private val crypto = fakeCrypto()
    private val alice = Key()
    private val bob = Key()
    private val mallory = Key()

    private fun dm(
        from: Key = alice,
        to: Key = bob,
        kind: Int = NostrEventKind.ENCRYPTED_DM,
        extraTags: List<List<String>> = emptyList(),
    ) = NostrEvent.rumor(
        pubKeyHex = from.pub,
        kind = kind,
        content = "hello",
        tags = listOf(listOf("p", to.pub)) + extraTags,
        crypto = crypto,
        createdAt = 1_700_000_000L,
    )

    @Test fun `a wrapped event opens to the same event without its signature`() {
        val inner = dm()
        val wrap = GiftWrap.wrap(inner, bob.pub, alice.priv, crypto, ephemeral = false)
        assertTrue(NostrEvent.verify(wrap, crypto))

        val rumor = GiftWrap.unwrap(wrap, bob.priv, bob.pub, crypto)

        assertEquals("", inner.sig)
        assertEquals(inner, rumor)
    }

    @Test fun `a rumor has the NIP-01 id a signed event would have`() {
        val inner = NostrEvent.rumor(alice.pub, NostrEventKind.TYPING, "hi", listOf(listOf("p", bob.pub)), crypto, 1_700_000_000L)
        val canonical = """[0,"${alice.pub}",1700000000,${NostrEventKind.TYPING},[["p","${bob.pub}"],""" +
            """["$PROTOCOL_TAG","$LOCAPEER_PROTOCOL","$LOCAPEER_MIN_READ_PROTOCOL"]],"hi"]"""
        assertEquals(hex(sha256(canonical.toByteArray())), inner.id)

        val signed = NostrEvent.buildSigned(alice.priv, alice.pub, NostrEventKind.TYPING, "hi", listOf(listOf("p", bob.pub)), crypto, 1_700_000_000L)
        assertEquals(inner, signed.copy(sig = ""))
        assertTrue(NostrEvent.verify(signed, crypto))
    }

    @Test fun `sending an event signs only the seal and the wrap`() {
        val wrap = GiftWrap.wrap(dm(), bob.pub, alice.priv, crypto, ephemeral = false)
        assertEquals(2, mockingDetails(crypto).invocations.count { it.method.name == "schnorrSign" })

        assertTrue(NostrEvent.verify(wrap, crypto))
        val seal = NostrEventJson.decode(crypto.nip44Decrypt(crypto.hexToBytes(bob.priv), wrap.pubkey, wrap.content))
        assertEquals(NostrEventKind.SEAL, seal.kind)
        assertEquals(alice.pub, seal.pubkey)
        assertTrue(NostrEvent.verify(seal, crypto))
    }

    @Test fun `an event queued with a signature by an older version still sends without it`() {
        val inner = dm()
        val queued = NostrEventJson.decode(NostrEventJson.encode(inner.copy(sig = "c".repeat(128))))
        val wrap = GiftWrap.wrap(queued, bob.pub, alice.priv, crypto, ephemeral = false)
        assertEquals(inner, GiftWrap.unwrap(wrap, bob.priv, bob.pub, crypto))
        assertEquals(GiftWrap.rumorJson(inner), GiftWrap.rumorJson(queued))
    }

    @Test fun `an unsigned event survives the outbox`() {
        val inner = dm()
        assertEquals(inner, NostrEventJson.decode(NostrEventJson.encode(inner)))
    }

    @Test fun `the protocol tag travels inside the wrap, never on it`() {
        val wrap = GiftWrap.wrap(dm(), bob.pub, alice.priv, crypto, ephemeral = false)
        assertTrue(wrap.tags.none { it.first() == PROTOCOL_TAG })
        val rumor = GiftWrap.unwrap(wrap, bob.priv, bob.pub, crypto)
        assertNotNull(rumor)
        assertEquals(ProtocolInfo(LOCAPEER_PROTOCOL, LOCAPEER_MIN_READ_PROTOCOL), protocolOf(rumor!!))
    }

    @Test fun `relays see only the recipient, a one-time key and a blurred time`() {
        val now = 1_800_000_000L
        val inner = dm()
        val first = GiftWrap.wrap(inner, bob.pub, alice.priv, crypto, ephemeral = false, nowSec = now)
        val second = GiftWrap.wrap(inner, bob.pub, alice.priv, crypto, ephemeral = false, nowSec = now)

        assertEquals(NostrEventKind.GIFT_WRAP, first.kind)
        assertEquals(
            listOf(listOf("p", bob.pub), listOf("expiration", (now + STORED_EVENT_RELAY_TTL_S).toString())),
            first.tags,
        )
        assertNotEquals(alice.pub, first.pubkey)
        assertNotEquals(first.pubkey, second.pubkey)
        assertTrue(first.createdAt in (now - GIFT_WRAP_MAX_BACKDATE_S)..now)
        assertTrue("content must not show the inner event", "hello" !in first.content.substringAfterLast('|'))
    }

    @Test fun `an event that was held back is dated after it was written`() {
        val inner = dm()
        for (heldBackS in listOf(60L, 600L, 3_600L, 24 * 3_600L)) repeat(20) {
            val now = inner.createdAt + heldBackS
            val wrap = GiftWrap.wrap(inner, bob.pub, alice.priv, crypto, ephemeral = false, nowSec = now)
            assertTrue(wrap.createdAt in maxOf(inner.createdAt + 1, now - GIFT_WRAP_MAX_BACKDATE_S)..now)
        }
    }

    @Test fun `ephemeral signals use the ephemeral kind dated now`() {
        val wrap = GiftWrap.wrap(dm(kind = NostrEventKind.TYPING), bob.pub, alice.priv, crypto, ephemeral = true, nowSec = 1_800_000_000L)

        assertEquals(NostrEventKind.EPHEMERAL_GIFT_WRAP, wrap.kind)
        assertEquals(1_800_000_000L, wrap.createdAt)
        assertEquals(NostrEventKind.TYPING, GiftWrap.unwrap(wrap, bob.priv, bob.pub, crypto)?.kind)
    }

    @Test fun `backdating never dates an event before the epoch`() {
        val wrap = GiftWrap.wrap(dm(), bob.pub, alice.priv, crypto, ephemeral = false, nowSec = 10L)

        assertTrue(wrap.createdAt in 0L..10L)
        assertNotNull(GiftWrap.unwrap(wrap, bob.priv, bob.pub, crypto))
    }

    @Test fun `expiration is copied to the wrap so relays can drop it`() {
        val inner = dm(kind = NostrEventKind.HEARTBEAT, extraTags = listOf(listOf("expiration", "123"), listOf("t", "x")))

        val wrap = GiftWrap.wrap(inner, bob.pub, alice.priv, crypto, ephemeral = false)

        assertEquals(listOf(listOf("p", bob.pub), listOf("expiration", "123")), wrap.tags)
    }

    @Test fun `a stored event that sets no expiry expires with the catch-up window`() {
        val now = 1_800_000_000L
        val wrap = GiftWrap.wrap(dm(), bob.pub, alice.priv, crypto, ephemeral = false, nowSec = now)
        val expiresAt = wrap.tags.single { it[0] == "expiration" }[1].toLong()
        assertEquals(now + STORED_EVENT_RELAY_TTL_S, expiresAt)
        // Never before a catch-up from now could still ask for it, given the backdated time.
        assertTrue(expiresAt - wrap.createdAt >= STORED_EVENT_RELAY_TTL_S)
        assertEquals(30L * 24 * 3600, STORED_EVENT_RELAY_TTL_S)
    }

    @Test fun `ephemeral wraps carry no expiry`() {
        val wrap = GiftWrap.wrap(dm(kind = NostrEventKind.TYPING), bob.pub, alice.priv, crypto, ephemeral = true, nowSec = 1_800_000_000L)
        assertEquals(listOf(listOf("p", bob.pub)), wrap.tags)
    }

    @Test fun `only the recipient can open a wrap`() {
        val wrap = GiftWrap.wrap(dm(), bob.pub, alice.priv, crypto, ephemeral = false)

        assertNull(GiftWrap.unwrap(wrap, mallory.priv, mallory.pub, crypto))
        // Addressed to someone else even when the key could decrypt it.
        assertNull(GiftWrap.unwrap(wrap.copy(tags = listOf(listOf("p", mallory.pub))), bob.priv, bob.pub, crypto))
    }

    @Test fun `a seal not signed by the rumor's author is rejected`() {
        // Mallory seals with her own key a rumor that claims to come from Alice.
        val forgedRumor = dm(from = alice)
        val seal = NostrEvent.buildSigned(
            privKeyHex = mallory.priv,
            pubKeyHex = mallory.pub,
            kind = NostrEventKind.SEAL,
            content = crypto.nip44Encrypt(crypto.hexToBytes(mallory.priv), bob.pub, GiftWrap.rumorJson(forgedRumor)),
            crypto = crypto,
        )
        val wrap = wrapSeal(seal, bob)

        assertNull(GiftWrap.unwrap(wrap, bob.priv, bob.pub, crypto))
    }

    @Test fun `a seal claiming another signer fails its signature check`() {
        // Wrapping Alice's event with Mallory's key puts Alice's pubkey on a seal Mallory signed.
        val wrap = GiftWrap.wrap(dm(from = alice), bob.pub, mallory.priv, crypto, ephemeral = false)

        assertNull(GiftWrap.unwrap(wrap, bob.priv, bob.pub, crypto))
    }

    @Test fun `a seal with tags is rejected`() {
        val seal = NostrEvent.buildSigned(
            privKeyHex = alice.priv,
            pubKeyHex = alice.pub,
            kind = NostrEventKind.SEAL,
            content = crypto.nip44Encrypt(crypto.hexToBytes(alice.priv), bob.pub, GiftWrap.rumorJson(dm())),
            tags = listOf(listOf("p", bob.pub)),
            crypto = crypto,
        )

        assertNull(GiftWrap.unwrap(wrapSeal(seal, bob), bob.priv, bob.pub, crypto))
    }

    @Test fun `anything that is not a gift wrap is not opened`() {
        assertNull(GiftWrap.unwrap(dm(), bob.priv, bob.pub, crypto))
    }

    @Test fun `a rumor's id is recomputed and a wrong one is refused`() {
        val inner = dm()
        val json = GiftWrap.rumorJson(inner)

        assertEquals(inner.id, GiftWrap.parseRumor(json, crypto)?.id)
        assertEquals(inner.id, GiftWrap.parseRumor(json.replace("\"id\":\"${inner.id}\",", ""), crypto)?.id)
        assertNull(GiftWrap.parseRumor(json.replace(inner.id, "0".repeat(64)), crypto))
        assertNull(GiftWrap.parseRumor(json.replace("\"hello\"", "\"changed\""), crypto))
        assertNull(GiftWrap.parseRumor("[]", crypto))
    }

    @Test fun `the recipient is the first p tag`() {
        assertEquals(bob.pub, GiftWrap.recipientOf(dm()))
        assertNull(GiftWrap.recipientOf(dm().copy(tags = listOf(listOf("e", bob.pub)))))
        assertNull(GiftWrap.recipientOf(dm().copy(tags = listOf(listOf("p", "not-a-key")))))
    }

    @Test fun `app kinds stay clear of the gift wrap kinds and of each other`() {
        val kinds = NostrEventKind::class.java.declaredFields
            .filter { it.type == Int::class.javaPrimitiveType && java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .associate { it.name to it.getInt(null) }
        val wrapKinds = setOf("SEAL", "GIFT_WRAP", "EPHEMERAL_GIFT_WRAP", "CLIENT_AUTH")
        val appKinds = kinds.filterKeys { it !in wrapKinds }
        assertEquals("duplicate kind numbers: $appKinds", appKinds.size, appKinds.values.toSet().size)
        assertTrue(appKinds.values.none { it == 13 || it == 44 || it == 1059 || it == 21059 })
    }

    private fun wrapSeal(seal: NostrEvent, to: Key): NostrEvent {
        val one = Key()
        return NostrEvent.buildSigned(
            privKeyHex = one.priv,
            pubKeyHex = one.pub,
            kind = NostrEventKind.GIFT_WRAP,
            content = crypto.nip44Encrypt(crypto.hexToBytes(one.priv), to.pub, NostrEventJson.encode(seal)),
            tags = listOf(listOf("p", to.pub)),
            crypto = crypto,
        )
    }

    private inner class Key {
        val priv: String = crypto.bytesToHex(ByteArray(32).also { SecureRandom().nextBytes(it) })
        val pub: String = crypto.bytesToHex(crypto.getXOnlyPublicKey(crypto.hexToBytes(priv)))
    }

    private object NostrEventJson {
        private val json = kotlinx.serialization.json.Json
        fun encode(event: NostrEvent): String = json.encodeToString(NostrEvent.serializer(), event)
        fun decode(text: String): NostrEvent = json.decodeFromString(NostrEvent.serializer(), text)
    }

    companion object {
        private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
        private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

        /**
         * secp256k1 is native and not loaded in JVM unit tests, so keys, signatures and NIP-44 are
         * replaced by a self-consistent stand-in: a public key is the hash of the private key, a
         * signature is the message hash followed by the signer's public key, and a "ciphertext"
         * names its sender and recipient so only the right pair can open it. Hashing, hex and
         * every check in [GiftWrap] and [NostrEvent.verify] are the real code.
         */
        fun fakeCrypto(): CryptoUtils = mock(CryptoUtils::class.java, Answer { invocation ->
            val args = invocation.arguments
            when (invocation.method.name) {
                "getXOnlyPublicKey" -> sha256(args[0] as ByteArray)
                "generatePrivateKey" -> ByteArray(32).also { SecureRandom().nextBytes(it) }
                "schnorrSign" -> (args[0] as ByteArray) + sha256(args[1] as ByteArray)
                "schnorrVerify" -> {
                    val sig = args[0] as ByteArray
                    sig.size == 64 && sig.copyOfRange(0, 32).contentEquals(args[1] as ByteArray) &&
                        sig.copyOfRange(32, 64).contentEquals(args[2] as ByteArray)
                }
                "nip44Encrypt" -> {
                    val sender = hex(sha256(args[0] as ByteArray))
                    val text = java.util.Base64.getEncoder().encodeToString((args[2] as String).toByteArray())
                    "$sender|${args[1]}|$text"
                }
                "nip44Decrypt" -> {
                    val me = hex(sha256(args[0] as ByteArray))
                    val (sender, recipient, text) = (args[2] as String).split('|')
                    require(sender == args[1] && recipient == me) { "wrong key" }
                    String(java.util.Base64.getDecoder().decode(text))
                }
                else -> invocation.callRealMethod()
            }
        })
    }

    @Test fun `the same message sent twice at once is two messages, addressed as any other`() {
        val first = NostrEvent.chatMessage(alice.pub, bob.pub, "ok", crypto)
        val second = NostrEvent.chatMessage(alice.pub, bob.pub, "ok", crypto)
        assertNotEquals(first.id, second.id)
        assertEquals(NostrEventKind.ENCRYPTED_DM, first.kind)
        assertEquals(bob.pub, GiftWrap.recipientOf(first))
        val wrap = GiftWrap.wrap(first, bob.pub, alice.priv, crypto, ephemeral = false)
        assertEquals(first, GiftWrap.unwrap(wrap, bob.priv, bob.pub, crypto))
    }
}
