package com.locapeer.crypto

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.UnrecoverableKeyException

/**
 * The public key is always derived from the private key, and the stored metadata is repaired when
 * it cannot be that identity's own. A stored value of the right length used to be trusted, which
 * sent every contact a key that did not match the private key.
 *
 * This covers the decision only: deriving the key needs the secp256k1 library, which the JVM unit
 * tests here do not load, and the Keystore needs a device.
 */
class KeyManagerPublicKeyTest {

    private val key = "ab".repeat(32)
    private val otherKey = "cd".repeat(32)

    @Test
    fun `missing metadata is repaired`() {
        assertTrue(publicKeyNeedsRepair(null, key))
    }

    @Test
    fun `malformed metadata is repaired whatever its length`() {
        assertTrue(publicKeyNeedsRepair("", key))
        assertTrue(publicKeyNeedsRepair("zz".repeat(32), key))
        assertTrue(publicKeyNeedsRepair(key.dropLast(1), key))
        assertTrue(publicKeyNeedsRepair(key + "ab", key))
    }

    @Test
    fun `a well formed key from another identity is repaired`() {
        assertTrue(publicKeyNeedsRepair(otherKey, key))
    }

    @Test
    fun `the identity's own key is kept`() {
        assertFalse(publicKeyNeedsRepair(key, key))
    }

    @Test
    fun `the same key in another case is kept`() {
        assertFalse(publicKeyNeedsRepair(key.uppercase(), key))
    }

    @Test
    fun `a transient unrecoverable-key error does not justify replacing the identity`() {
        assertFalse(isPermanentIdentityKeyFailure(UnrecoverableKeyException("Keystore is busy")))
    }

    @Test
    fun `a missing identity wrap key is permanent`() {
        assertTrue(isPermanentIdentityKeyFailure(IdentityWrapKeyMissingException()))
    }
}
