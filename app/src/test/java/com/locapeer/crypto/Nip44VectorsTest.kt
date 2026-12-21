package com.locapeer.crypto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * The official NIP-44 v2 test vectors, from https://github.com/paulmillr/nip44 as the spec
 * (https://github.com/nostr-protocol/nips/blob/master/44.md) links them. A round trip through
 * our own code would pass even if a step departed from the spec; these pin every step to
 * the published values. The file must stay byte for byte as published: its SHA-256 is the
 * checksum printed in the spec.
 */
class Nip44VectorsTest {
    private val crypto = CryptoUtils()

    private val raw: ByteArray =
        requireNotNull(javaClass.classLoader?.getResourceAsStream("nip44.vectors.json")) {
            "nip44.vectors.json missing from the test resources"
        }.use { it.readBytes() }

    private val v2: JsonObject = Json.parseToJsonElement(raw.decodeToString()).jsonObject.obj("v2")
    private val valid = v2.obj("valid")
    private val invalid = v2.obj("invalid")

    @Test fun `vector file is the one the spec publishes`() {
        assertEquals(
            "269ed0f69e4c192512cc779e78c555090cebc7c785b609e338a62afc3ce25040",
            crypto.bytesToHex(crypto.sha256(raw)),
        )
    }

    @Test fun `conversation keys match`() {
        for (v in valid.arr("get_conversation_key")) {
            val o = v.jsonObject
            val key = crypto.getConversationKey(crypto.hexToBytes(o.str("sec1")), o.str("pub2"))
            assertEquals(o.str("pub2"), o.str("conversation_key"), crypto.bytesToHex(key))
        }
    }

    @Test fun `message keys match`() {
        val vectors = valid.obj("get_message_keys")
        val conversationKey = crypto.hexToBytes(vectors.str("conversation_key"))
        for (k in vectors.arr("keys")) {
            val o = k.jsonObject
            val (chachaKey, chachaNonce, hmacKey) =
                crypto.deriveNip44Keys(conversationKey, crypto.hexToBytes(o.str("nonce")))
            assertEquals(o.str("chacha_key"), crypto.bytesToHex(chachaKey))
            assertEquals(o.str("chacha_nonce"), crypto.bytesToHex(chachaNonce))
            assertEquals(o.str("hmac_key"), crypto.bytesToHex(hmacKey))
        }
    }

    @Test fun `padded lengths match`() {
        for (v in valid.arr("calc_padded_len")) {
            val (length, padded) = v.jsonArray.map { it.jsonPrimitive.int }
            assertEquals("length $length", padded, crypto.calcNip44Padding(length))
        }
    }

    @Test fun `encrypt and decrypt match`() {
        for (v in valid.arr("encrypt_decrypt")) {
            val o = v.jsonObject
            val sec1 = crypto.hexToBytes(o.str("sec1"))
            val sec2 = crypto.hexToBytes(o.str("sec2"))
            val pub1 = crypto.bytesToHex(crypto.getXOnlyPublicKey(sec1))
            val pub2 = crypto.bytesToHex(crypto.getXOnlyPublicKey(sec2))
            val conversationKey = crypto.getConversationKey(sec1, pub2)
            assertEquals(o.str("conversation_key"), crypto.bytesToHex(conversationKey))
            // Both sides derive the same key.
            assertEquals(o.str("conversation_key"), crypto.bytesToHex(crypto.getConversationKey(sec2, pub1)))

            val payload = crypto.nip44EncryptWithKey(conversationKey, crypto.hexToBytes(o.str("nonce")), o.str("plaintext"))
            assertEquals(o.str("payload"), payload)
            assertEquals(o.str("plaintext"), crypto.nip44Decrypt(sec2, pub1, payload))
        }
    }

    @Test fun `long messages match`() {
        for (v in valid.arr("encrypt_decrypt_long_msg")) {
            val o = v.jsonObject
            val plaintext = o.str("pattern").repeat(o.int("repeat"))
            assertEquals(o.str("plaintext_sha256"), crypto.bytesToHex(crypto.sha256(plaintext.encodeToByteArray())))
            val conversationKey = crypto.hexToBytes(o.str("conversation_key"))
            val payload = crypto.nip44EncryptWithKey(conversationKey, crypto.hexToBytes(o.str("nonce")), plaintext)
            assertEquals(o.str("payload_sha256"), crypto.bytesToHex(crypto.sha256(payload.encodeToByteArray())))
            assertEquals(plaintext, crypto.nip44DecryptWithKey(conversationKey, payload))
        }
    }

    @Test fun `invalid message lengths are refused`() {
        // The spec caps plaintext at 65535 bytes. LocaPeer deliberately extends that with a
        // 6-byte length header (up to MAX_NIP44_PLAINTEXT_BYTES) so a gift-wrapped image fits
        // in one event, and only LocaPeer reads those. So 65536 and 100000 are accepted here
        // on purpose; 0 and anything past our own ceiling must still be refused.
        val lengths = invalid.arr("encrypt_msg_lengths").map { it.jsonPrimitive.int }
        assertEquals(listOf(0, 65536, 100000, 10000000), lengths)
        val key = ByteArray(32) { 1 }
        val nonce = ByteArray(32) { 2 }
        for (length in lengths) {
            if (length in 1..CryptoUtils.MAX_NIP44_PLAINTEXT_BYTES) {
                val text = "a".repeat(length)
                assertEquals(text, crypto.nip44DecryptWithKey(key, crypto.nip44EncryptWithKey(key, nonce, text)))
            } else {
                assertThrows("length $length", IllegalArgumentException::class.java) {
                    crypto.nip44EncryptWithKey(key, nonce, "a".repeat(length))
                }
            }
        }
    }

    @Test fun `invalid keys are refused`() {
        for (v in invalid.arr("get_conversation_key")) {
            val o = v.jsonObject
            assertThrows(o.str("note"), Exception::class.java) {
                crypto.getConversationKey(crypto.hexToBytes(o.str("sec1")), o.str("pub2"))
            }
        }
    }

    @Test fun `invalid payloads are refused`() {
        for (v in invalid.arr("decrypt")) {
            val o = v.jsonObject
            assertThrows(o.str("note"), Exception::class.java) {
                crypto.nip44DecryptWithKey(crypto.hexToBytes(o.str("conversation_key")), o.str("payload"))
            }
        }
    }

    private fun JsonObject.obj(name: String): JsonObject = getValue(name).jsonObject
    private fun JsonObject.arr(name: String): JsonArray = getValue(name).jsonArray
    private fun JsonObject.str(name: String): String = getValue(name).jsonPrimitive.content
    private fun JsonObject.int(name: String): Int = getValue(name).jsonPrimitive.int
}
