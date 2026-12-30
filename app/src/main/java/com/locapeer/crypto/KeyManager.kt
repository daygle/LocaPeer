package com.locapeer.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.locapeer.util.backgroundScope
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

private val Context.keyStore by preferencesDataStore(name = "locapeer_keys")
private const val TAG = "KeyManager"
private const val KEYSTORE_ALIAS = "locapeer_private_key"
// v2: per-use key that a device PIN/pattern/password can also authorise (API 30+). The v1
// key was biometric-only, so a credential unlock could never use it; it is deleted on sight.
private const val APPLOCK_KEYSTORE_ALIAS = "locapeer_applock_key_v2"
private const val APPLOCK_KEYSTORE_ALIAS_V1 = "locapeer_applock_key"
private const val ANDROID_KEYSTORE = "AndroidKeyStore"
private const val AES_GCM = "AES/GCM/NoPadding"
private val APPLOCK_CHALLENGE = "locapeer-app-lock".toByteArray()
private const val GCM_TAG_BITS = 128
private const val IV_LENGTH = 12
private const val KEY_DECRYPT_ATTEMPTS = 3
private const val KEY_DECRYPT_RETRY_MS = 250L

/**
 * True when the stored public key cannot be this identity's own: missing, not hex, the wrong
 * length, or simply a different key. Only the public key derived from the private key is used, so
 * the metadata is repaired rather than trusted.
 */
internal fun publicKeyNeedsRepair(storedPubHex: String?, derivedPubHex: String): Boolean =
    !derivedPubHex.equals(storedPubHex, ignoreCase = true)

/**
 * The wrapping Keystore key cannot be used right now (daemon not up yet, binder hiccup). The
 * stored identity itself is intact, so callers must not regenerate it.
 */
class KeyStoreUnavailableException(cause: Throwable) :
    IllegalStateException("Keystore unavailable; refusing to replace identity", cause)

/** The identity wrapping key is absent from the Keystore, unlike a transient provider failure. */
internal class IdentityWrapKeyMissingException :
    IllegalStateException("Identity wrap key is missing")

/**
 * Only failures that prove the wrapped identity can never be decrypted justify replacing it.
 * An [UnrecoverableKeyException] can be a temporary Keystore failure, so it must be retried.
 */
internal fun isPermanentIdentityKeyFailure(e: Exception): Boolean =
    e is AEADBadTagException ||
        e is KeyPermanentlyInvalidatedException ||
        e is IdentityWrapKeyMissingException ||
        e is IllegalArgumentException || // malformed Base64
        e is IndexOutOfBoundsException // blob shorter than the IV

@Singleton
class KeyManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val crypto: CryptoUtils
) {
    private val KEY_PRIVATE_ENCRYPTED = stringPreferencesKey("private_key_encrypted")
    private val KEY_PUBLIC_METADATA = stringPreferencesKey("public_key_hex")

    private val mutex = Mutex()
    private val scope = backgroundScope(TAG)

    private val _publicKeyFlow = MutableStateFlow<String?>(null)
    val publicKeyHexFlow: StateFlow<String?> = _publicKeyFlow.asStateFlow()

    /**
     * The unwrapped private key with its public key, kept after the first read. One value, so a
     * reader during an import can never pair the new key with the old one. Inbound events each
     * need it, and a DataStore read plus a hardware Keystore unwrap per event made catch-up bursts
     * slow.
     * Updated by [saveKeypair] and cleared by [eraseAll].
     */
    @Volatile private var cachedPair: Pair<String, String>? = null

    init {
        scope.launch { getPublicKeyHex() }
    }

    /**
     * The wrap key for reading the stored identity. Never creates, replaces or deletes the
     * Keystore entry: a read that hits a transient Keystore error must not destroy the key the
     * stored identity is wrapped with. A missing entry is reported as unrecoverable, which
     * [decryptStoredKey] already treats as permanent.
     */
    private fun getExistingKeystoreKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).also { it.load(null) }
        return try {
            ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey
                ?: throw IdentityWrapKeyMissingException()
        } catch (e: UnrecoverableKeyException) {
            // Only an absent entry proves the identity is gone. Keep the provider's exception
            // when the entry still exists, so decryptStoredKey retries a transient failure.
            if (!ks.containsAlias(KEYSTORE_ALIAS)) throw IdentityWrapKeyMissingException()
            throw e
        }
    }

    /** The wrap key for saving a new identity; replaces an unusable entry. Write path only. */
    private fun getOrCreateKeystoreKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).also { it.load(null) }
        val existing = try {
            ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey
        } catch (e: UnrecoverableKeyException) {
            // Permanently invalidated entry: replace it instead of failing every future write.
            Log.w(TAG, "Identity wrap key is unusable; replacing it", e)
            null
        }
        if (existing != null) return existing
        if (ks.containsAlias(KEYSTORE_ALIAS)) {
            try {
                ks.deleteEntry(KEYSTORE_ALIAS)
            } catch (e: Exception) {
                Log.w(TAG, "Could not delete unusable wrap key", e)
            }
        }
        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        keyGen.init(
            KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return keyGen.generateKey()
    }

    private fun encrypt(plaintext: String): String = try {
        encryptWithKey(plaintext, getOrCreateKeystoreKey())
    } catch (e: InvalidKeyException) {
        // The key was rejected between lookup and cipher init: drop it and retry once with a
        // freshly generated one so a new identity can actually be saved.
        Log.w(TAG, "Identity wrap key rejected; regenerating it", e)
        deleteKeystoreEntry(KEYSTORE_ALIAS)
        encryptWithKey(plaintext, getOrCreateKeystoreKey())
    }

    private fun encryptWithKey(plaintext: String, key: SecretKey): String {
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv + ciphertext, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        val iv = combined.copyOfRange(0, IV_LENGTH)
        val ciphertext = combined.copyOfRange(IV_LENGTH, combined.size)
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.DECRYPT_MODE, getExistingKeystoreKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
    }

    suspend fun ensureKeypair(): Pair<String, String> = mutex.withLock {
        withContext(Dispatchers.IO) {
            val prefs = context.keyStore.data.first()
            val encryptedPriv = prefs[KEY_PRIVATE_ENCRYPTED]
            val pubHex = prefs[KEY_PUBLIC_METADATA]

            if (encryptedPriv != null) {
                val privHex = decryptStoredKey(encryptedPriv)
                if (privHex != null && privHex.length == 64) {
                    // Only a value that is a real scalar can be an identity. Deriving is not
                    // guarded: a failure there must surface and leave the stored key alone, not
                    // fall through to generateAndSaveKeypair and replace the identity.
                    val scalar = runCatching { crypto.hexToBytes(privHex) }.getOrNull()
                    if (scalar != null && crypto.isValidPrivateKey(scalar)) {
                        // The public key always comes from the private key that was just read,
                        // never from the stored metadata: a stored value of the right length can
                        // still be another identity's key, and publishing it would send every
                        // contact the wrong key while the private key stays the right one.
                        val derived = crypto.bytesToHex(crypto.getXOnlyPublicKey(scalar))
                        _publicKeyFlow.value = derived
                        cachedPair = privHex to derived
                        if (publicKeyNeedsRepair(pubHex, derived)) {
                            Log.w(TAG, "Stored public key missing or not this identity's; repaired it")
                            context.keyStore.edit { prefs -> prefs[KEY_PUBLIC_METADATA] = derived }
                        }
                        return@withContext privHex to derived
                    }
                    // Not hex, or not a scalar inside (0, curve order): nothing to derive from.
                    Log.w(TAG, "Stored private key is unusable - generating a new one")
                    cachedPair = null
                }
            }

            Log.w(TAG, "No valid keypair found - generating new one")
            generateAndSaveKeypair()
        }
    }

    /**
     * Decrypts the stored identity blob. Returns null only when the blob is provably
     * unrecoverable (the wrapping Keystore key is gone or the ciphertext fails
     * authentication), in which case the caller regenerates. Any other failure - the
     * Keystore daemon being briefly unavailable after boot, a binder hiccup - is retried
     * and then rethrown: silently replacing the identity on a transient error would
     * permanently orphan every contact relationship built on the old key.
     */
    private suspend fun decryptStoredKey(encoded: String): String? {
        var lastError: Exception? = null
        repeat(KEY_DECRYPT_ATTEMPTS) { attempt ->
            try {
                return decrypt(encoded)
            } catch (e: Exception) {
                if (isPermanentIdentityKeyFailure(e)) {
                    Log.e(TAG, "Stored key is unrecoverable, will regenerate", e)
                    return null
                }
                lastError = e
                Log.w(TAG, "Transient failure decrypting stored key (attempt ${attempt + 1})", e)
                delay(KEY_DECRYPT_RETRY_MS * (attempt + 1))
            }
        }
        throw KeyStoreUnavailableException(lastError ?: IllegalStateException("unknown Keystore failure"))
    }

    private suspend fun saveKeypair(privHex: String, pubHex: String) {
        context.keyStore.edit { prefs ->
            prefs[KEY_PRIVATE_ENCRYPTED] = encrypt(privHex)
            prefs[KEY_PUBLIC_METADATA] = pubHex
        }
        cachedPair = privHex to pubHex
        _publicKeyFlow.value = pubHex
    }

    private suspend fun generateAndSaveKeypair(): Pair<String, String> = withContext(Dispatchers.IO) {
        val privBytes = crypto.generatePrivateKey()
        val privHex = crypto.bytesToHex(privBytes)
        val pubHex = crypto.bytesToHex(crypto.getXOnlyPublicKey(privBytes))
        saveKeypair(privHex, pubHex)
        privHex to pubHex
    }

    // A cache miss must serialize with import, repair and erase. Otherwise a slow
    // DataStore read can overwrite a newer identity after the change has completed.
    suspend fun getPublicKeyHex(): String? = _publicKeyFlow.value ?: mutex.withLock {
        _publicKeyFlow.value ?: readPrivateKey()?.second ?: try {
            // The private key can't be read right now, so its public key can't be derived.
            // Only a well-formed x-only hex key can be this device's identity. A corrupt or
            // empty value in the column must not be published: callers that need a guaranteed
            // key call ensureKeypair(), which derives and repairs it from the private key.
            context.keyStore.data.first()[KEY_PUBLIC_METADATA]
                ?.takeIf(::isWellFormedPublicKeyHex)
                ?.lowercase()
                ?.also { _publicKeyFlow.value = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get public key", e)
            null
        }
    }

    private fun isWellFormedPublicKeyHex(value: String): Boolean =
        value.length == 64 && value.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }

    /**
     * The identity as [ensureKeypair] already loaded it, as (private, public) hex, without
     * suspending; null until then. For relay socket threads, which open every incoming gift
     * wrap and cannot wait on the Keystore.
     */
    fun loadedKeypair(): Pair<String, String>? = cachedPair

    /**
     * The stored identity as (private, public) hex, or null when this device has none. The public
     * key is derived from the private one, so the two always belong together. A transient Keystore
     * failure also yields null (the identity is intact, the key is only unreadable right now) but
     * is logged as its own case, so a boot-time hiccup is not read as "no identity".
     *
     * Cancellation is rethrown: [decryptStoredKey] delays between attempts, and swallowing that
     * would report "no key" for a call whose caller has already stopped waiting.
     */
    suspend fun storedKeypair(): Pair<String, String>? = cachedPair ?: mutex.withLock {
        cachedPair ?: readPrivateKey()
    }

    private suspend fun readPrivateKey(): Pair<String, String>? = withContext(Dispatchers.IO) {
        try {
            val enc = context.keyStore.data.first()[KEY_PRIVATE_ENCRYPTED] ?: return@withContext null
            // Same rule as [ensureKeypair]: only a 64-char value can be a key. Anything else
            // is reported as no key rather than handed to signing and decryption to fail there.
            decryptStoredKey(enc)?.takeIf { it.length == 64 }?.let { privHex ->
                val pubHex = crypto.bytesToHex(crypto.getXOnlyPublicKey(crypto.hexToBytes(privHex)))
                (privHex to pubHex).also {
                    cachedPair = it
                    _publicKeyFlow.value = pubHex
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: KeyStoreUnavailableException) {
            Log.e(TAG, "Keystore unavailable; private key is not readable yet", e)
            null
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read private key", e)
            null
        }
    }

    suspend fun exportPrivateKeyHex(): String = ensureKeypair().first

    suspend fun importPrivateKey(privHex: String) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val normalizedPriv = crypto.normalizePrivateKey(crypto.hexToBytes(privHex))
            val normalizedHex = crypto.bytesToHex(normalizedPriv)
            val pubHex = crypto.bytesToHex(crypto.getXOnlyPublicKey(normalizedPriv))
            saveKeypair(normalizedHex, pubHex)
        }
    }

    /**
     * Returns a [androidx.biometric.BiometricPrompt.CryptoObject] for the app lock (API 30+).
     * Its cipher only works after the user authenticates for this one operation, so the
     * unlock is proven by using it ([verifyAppLockCryptoObject]), not by the prompt callback.
     */
    @androidx.annotation.RequiresApi(30)
    fun getAppLockCryptoObject(): androidx.biometric.BiometricPrompt.CryptoObject? {
        return try {
            val cipher = Cipher.getInstance(AES_GCM)
            try {
                cipher.init(Cipher.ENCRYPT_MODE, getOrCreateAppLockKey())
            } catch (e: KeyPermanentlyInvalidatedException) {
                // A biometric was added or the screen lock removed since the key was made.
                // Replace it: the new key still needs a fresh authentication before it works,
                // so this only recovers from an otherwise permanent lockout.
                Log.w(TAG, "App lock key invalidated; generating a new one", e)
                deleteKeystoreEntry(APPLOCK_KEYSTORE_ALIAS)
                cipher.init(Cipher.ENCRYPT_MODE, getOrCreateAppLockKey())
            }
            androidx.biometric.BiometricPrompt.CryptoObject(cipher)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create app lock CryptoObject", e)
            null
        }
    }

    /**
     * True only if [cryptoObject] (from a successful prompt's result) holds a cipher the
     * Keystore lets us use, i.e. the user really authenticated for it. A hooked or spoofed
     * success callback without that authentication fails here.
     */
    fun verifyAppLockCryptoObject(cryptoObject: androidx.biometric.BiometricPrompt.CryptoObject?): Boolean {
        val cipher = cryptoObject?.cipher ?: return false
        return try {
            cipher.doFinal(APPLOCK_CHALLENGE).isNotEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "App lock cipher rejected after authentication", e)
            false
        }
    }

    @androidx.annotation.RequiresApi(30)
    private fun getOrCreateAppLockKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).also { it.load(null) }
        if (ks.containsAlias(APPLOCK_KEYSTORE_ALIAS_V1)) ks.deleteEntry(APPLOCK_KEYSTORE_ALIAS_V1)
        (ks.getKey(APPLOCK_KEYSTORE_ALIAS, null) as? SecretKey)?.let { return it }
        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            APPLOCK_KEYSTORE_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            // Timeout 0 = authenticate for every use; accept the same authenticators the
            // prompt offers, so a PIN/pattern/password unlock can use the key too.
            .setUserAuthenticationParameters(
                0,
                KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL
            )
            .setInvalidatedByBiometricEnrollment(true)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    private fun deleteKeystoreEntry(alias: String) {
        try {
            deleteKeystoreEntryChecked(alias)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to delete Keystore entry $alias", e)
        }
    }

    private fun deleteKeystoreEntryChecked(alias: String) {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).also { it.load(null) }
        ks.deleteEntry(alias)
        check(!ks.containsAlias(alias)) { "Keystore entry $alias is still present after deletion" }
    }

    /**
     * Full identity erase for Settings -> "Delete identity & erase all data". Clears the stored
     * key DataStore (identity key blob and public metadata), every app Keystore entry (identity
     * wrap key, App Lock keys), and resets the public-key cache. Every target is attempted even
     * if another fails, then an exception reports an incomplete erase so the caller does not
     * restart as though it succeeded. The next [ensureKeypair] call generates a brand-new
     * identity only after every stored key and Keystore entry is gone. Used only together with
     * a full local data wipe, after writers stop, and an immediate process restart after success.
     */
    suspend fun eraseAll() = mutex.withLock {
        cachedPair = null
        withContext(Dispatchers.IO) {
            val failures = mutableListOf<Throwable>()
            try {
                context.keyStore.edit { it.clear() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to clear identity DataStore", e)
                failures += e
            }
            for (alias in listOf(KEYSTORE_ALIAS, APPLOCK_KEYSTORE_ALIAS, APPLOCK_KEYSTORE_ALIAS_V1)) {
                try {
                    deleteKeystoreEntryChecked(alias)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to delete Keystore entry $alias", e)
                    failures += e
                }
            }
            _publicKeyFlow.value = null
            if (failures.isNotEmpty()) {
                val error = IllegalStateException("Identity erase incomplete", failures.first())
                failures.drop(1).forEach(error::addSuppressed)
                throw error
            }
        }
    }
}
