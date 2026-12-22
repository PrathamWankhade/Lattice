package mesh.transport

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore helper for wrapping the SQLCipher database key and
 * identity private seeds. All key material is encrypted with a non-exportable
 * AES-GCM key that is hardware-backed where available (StrongBox on Android 9+,
 * with a TEE-backed fallback when StrongBox is unavailable).
 *
 * The keystore key alias is fixed; the encrypted blobs are stored in
 * SharedPreferences (app-private) and can only be decrypted by this app on this
 * device. Factory reset or app uninstall destroys the Keystore key, making the
 * blobs useless.
 */
class KeystoreHelper private constructor(
    private val context: Context,
    private val keyStore: KeyStore
) {

    companion object {
        private const val TAG = "KeystoreHelper"
        private const val KEYSTORE_ALIAS = "mesh_db_key_v1"
        private const val PREFS_NAME = "mesh_keystore"
        const val PREF_DB_KEY_WRAPPED = "db_key_wrapped"
        const val PREF_IDENTITY_ED_WRAPPED = "identity_ed_wrapped"
        const val PREF_IDENTITY_X_WRAPPED = "identity_x_wrapped"
        private const val GCM_TAG_LENGTH = 128 // bits
        private const val GCM_IV_LENGTH = 12 // bytes

        @Volatile
        private var INSTANCE: KeystoreHelper? = null

        fun getInstance(context: Context): KeystoreHelper =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: KeystoreHelper(
                    context.applicationContext,
                    KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                ).also { INSTANCE = it }
            }
    }

    /** Generate a new random 256-bit database key, wrap it with the Keystore
     * key, and store the wrapped blob. Returns the raw key (caller must zeroize). */
    fun generateAndWrapDbKey(): ByteArray {
        val rawKey = ByteArray(32)
        SecureRandom().nextBytes(rawKey)
        wrapAndStore(PREF_DB_KEY_WRAPPED, rawKey)
        return rawKey
    }

    /** Retrieve the raw database key by unwrapping the stored blob. Returns null
     * if no key exists or unwrapping fails (wrong device, factory reset, etc.). */
    fun unwrapDbKey(): ByteArray? {
        return unwrap(PREF_DB_KEY_WRAPPED)
    }

    /** Generate new identity seeds, wrap them, and store the wrapped blobs.
     * Returns the raw seeds (caller must zeroize after passing to native). */
    fun generateAndWrapIdentitySeeds(): Pair<ByteArray, ByteArray> {
        val edSeed = ByteArray(32)
        val xSeed = ByteArray(32)
        SecureRandom().nextBytes(edSeed)
        SecureRandom().nextBytes(xSeed)
        wrapAndStore(PREF_IDENTITY_ED_WRAPPED, edSeed)
        wrapAndStore(PREF_IDENTITY_X_WRAPPED, xSeed)
        return edSeed to xSeed
    }

    /** Retrieve the raw identity seeds by unwrapping the stored blobs. Returns
     * null if either seed is missing or unwrapping fails. */
    fun unwrapIdentitySeeds(): Pair<ByteArray, ByteArray>? {
        val ed = unwrap(PREF_IDENTITY_ED_WRAPPED) ?: return null
        val x = unwrap(PREF_IDENTITY_X_WRAPPED) ?: return null
        return ed to x
    }

    /** Wrap and store identity seeds (e.g., after a recovery restore). */
    fun wrapAndStoreIdentitySeeds(edSeed: ByteArray, xSeed: ByteArray) {
        require(edSeed.size == 32 && xSeed.size == 32) { "identity seeds must be 32 bytes" }
        wrapAndStore(PREF_IDENTITY_ED_WRAPPED, edSeed)
        wrapAndStore(PREF_IDENTITY_X_WRAPPED, xSeed)
    }

    /** Clear all wrapped key material from SharedPreferences and delete the
     * wrapping key. Without either, the secrets are unrecoverable. Call this on
     * identity reset. Returns false if either step could not be confirmed. */
    fun clearAllWrappedKeys(): Boolean {
        val prefsCleared = try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(PREF_DB_KEY_WRAPPED)
                .remove(PREF_IDENTITY_ED_WRAPPED)
                .remove(PREF_IDENTITY_X_WRAPPED)
                .commit()
        } catch (e: Exception) {
            Log.w(TAG, "Could not clear wrapped key preferences", e)
            false
        }
        val keyDeleted = try {
            if (keyStore.containsAlias(KEYSTORE_ALIAS)) {
                keyStore.deleteEntry(KEYSTORE_ALIAS)
            }
            !keyStore.containsAlias(KEYSTORE_ALIAS)
        } catch (e: Exception) {
            Log.w(TAG, "Could not delete Keystore wrapping key", e)
            false
        }
        return prefsCleared && keyDeleted
    }

    /** Check whether a wrapped database key exists. */
    fun hasWrappedKeys(): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.contains(PREF_DB_KEY_WRAPPED)
    }

    private fun wrapAndStore(prefKey: String, plaintext: ByteArray) {
        val cipher = getCipher(Cipher.ENCRYPT_MODE)
        val ciphertext = cipher.doFinal(plaintext)
        val iv = cipher.iv // GCM IV is generated by the Cipher
        // Store as: iv (12 bytes) || ciphertext || tag (included in ciphertext by Android)
        val combined = ByteArray(iv.size + ciphertext.size)
        try {
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
            val b64 = Base64.encodeToString(combined, Base64.NO_WRAP)
            // commit() rather than apply(): key material must be durable before the
            // database is created or reopened with it.
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(prefKey, b64)
                .commit()
        } finally {
            ciphertext.fill(0)
            combined.fill(0)
            iv.fill(0)
        }
    }

    private fun unwrap(prefKey: String): ByteArray? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val b64 = prefs.getString(prefKey, null) ?: return null
        val combined = try {
            Base64.decode(b64, Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            return null
        }
        try {
            if (combined.size <= GCM_IV_LENGTH) return null
            val iv = combined.copyOfRange(0, GCM_IV_LENGTH)
            val ciphertext = combined.copyOfRange(GCM_IV_LENGTH, combined.size)
            return try {
                val cipher = getCipher(Cipher.DECRYPT_MODE, iv)
                cipher.doFinal(ciphertext)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to unwrap $prefKey", e)
                null
            } finally {
                iv.fill(0)
                ciphertext.fill(0)
            }
        } finally {
            combined.fill(0)
        }
    }

    private fun getCipher(opmode: Int, iv: ByteArray? = null): Cipher {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val key = getOrCreateKeyStoreKey()
        if (iv != null) {
            cipher.init(opmode, key, GCMParameterSpec(GCM_TAG_LENGTH, iv))
        } else {
            // Let the provider generate a fresh random IV in encrypt mode.
            cipher.init(opmode, key)
        }
        return cipher
    }

    private fun getOrCreateKeyStoreKey(): SecretKey {
        try {
            val existing = keyStore.getKey(KEYSTORE_ALIAS, null) as? SecretKey
            if (existing != null) return existing
        } catch (e: Exception) {
            // A key invalidated by lock-screen changes or a restored backup can
            // never decrypt the old blobs. Delete it so a fresh key can be made;
            // the wrapped blobs then simply fail closed.
            Log.w(TAG, "Keystore key unusable; replacing it", e)
            try {
                keyStore.deleteEntry(KEYSTORE_ALIAS)
            } catch (_: Exception) {
            }
        }
        return generateKeyStoreKey()
    }

    private fun generateKeyStoreKey(): SecretKey {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                return generateKeyStoreKey(strongBox = true)
            } catch (e: Exception) {
                // StrongBox is optional hardware; fall back to the TEE-backed key.
                Log.i(TAG, "StrongBox unavailable; using standard Keystore key")
            }
        }
        return generateKeyStoreKey(strongBox = false)
    }

    private fun generateKeyStoreKey(strongBox: Boolean): SecretKey {
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore"
        )
        val builder = KeyGenParameterSpec.Builder(
            KEYSTORE_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(false)
        if (strongBox) {
            builder.setIsStrongBoxBacked(true)
        }
        generator.init(builder.build())
        return generator.generateKey()
    }
}
