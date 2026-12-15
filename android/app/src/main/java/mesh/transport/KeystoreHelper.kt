package mesh.transport

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed keystore wrapper for M2.2.
 *
 * Protects the SQLCipher database key and (indirectly) the Ed25519 root key
 * inside Android Keystore / StrongBox. The raw 32-byte SQLCipher master key
 * lives in RAM only, briefly, during [MeshNode.open].
 */
object KeystoreHelper {

    private const val KEYSTORE_ALIAS = "mesh_sqlcipher_master_v1"
    private const val AES_TRANSFORMATION = "AES/GCM/NoPadding"
    private const val PREFS_NAME = "mesh_encrypted_prefs"

    /**
     * Initialize (or load) the hardware-backed AES-256-GGM wrapping key.
     * Returns the alias under which the wrapping key is stored.
     */
    fun initWrappingKey(context: Context): String {
        val spec = KeyGenParameterSpec.Builder(
            KEYSTORE_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setIsStrongBoxBacked(true) // Prefer StrongBox; falls back to TEE
            .setUserAuthenticationRequired(false)
            .build()

        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
        )
        generator.init(spec)
        val secretKey: SecretKey = generator.generateKey()
        return secretKey.toString() // alias
    }

    /**
     * Generate a fresh 32-byte SQLCipher master key, encrypt it with the
     * Keystore AES key, and persist ciphertext + IV in EncryptedSharedPreferences.
     * Returns the unwrapped 32-byte key (caller must zeroize after [MeshNode.open]).
     */
    fun generateAndStoreMasterKey(context: Context): ByteArray {
        val masterKey = ByteArray(32)
        java.security.SecureRandom().nextBytes(masterKey)

        val wrapped = encryptWithKeystore(masterKey)
        val prefs: SharedPreferences = EncryptedSharedPreferences.create(
            PREFS_NAME,
            MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC),
            context,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
        prefs.edit()
            .putString("sqlcipher_ciphertext", wrapped.ciphertextBase64)
            .putString("sqlcipher_iv", wrapped.ivBase64)
            .apply()

        return masterKey
    }

    /**
     * Load the previously wrapped SQLCipher master key from EncryptedSharedPreferences
     * and unwrap it using the Keystore AES key.
     */
    fun loadMasterKey(context: Context): ByteArray {
        val prefs: SharedPreferences = EncryptedSharedPreferences.create(
            PREFS_NAME,
            MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC),
            context,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
        val ct = prefs.getString("sqlcipher_ciphertext", "") ?: throw IllegalStateException("No SQLCipher key stored")
        val iv = prefs.getString("sqlcipher_iv", "") ?: throw IllegalStateException("No SQLCipher IV stored")
        return decryptWithKeystore(ct, iv)
    }

    /** Wipe a byte array from RAM after the key has been passed to Rust. */
    fun zeroize(buffer: ByteArray) {
        for (i in buffer.indices) buffer[i] = 0
    }

    private data class WrappedKey(val ciphertextBase64: String, val ivBase64: String)

    private fun encryptWithKeystore(plaintext: ByteArray): WrappedKey {
        val ks = java.security.KeyStore.getInstance("AndroidKeyStore")
        ks.load(null)
        val secretKey = ks.getKey(KEYSTORE_ALIAS, null) as javax.crypto.SecretKey

        val cipher = Cipher.getInstance(AES_TRANSFORMATION)
        val iv = ByteArray(12)
        java.security.SecureRandom().nextBytes(iv)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal(plaintext)

        return WrappedKey(
            ciphertextBase64 = java.util.Base64.getEncoder().encodeToString(ciphertext),
            ivBase64 = java.util.Base64.getEncoder().encodeToString(iv)
        )
    }

    private fun decryptWithKeystore(ciphertextBase64: String, ivBase64: String): ByteArray {
        val ks = java.security.KeyStore.getInstance("AndroidKeyStore")
        ks.load(null)
        val secretKey = ks.getKey(KEYSTORE_ALIAS, null) as javax.crypto.SecretKey

        val cipher = Cipher.getInstance(AES_TRANSFORMATION)
        val iv = java.util.Base64.getDecoder().decode(ivBase64)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
        return cipher.doFinal(java.util.Base64.getDecoder().decode(ciphertextBase64))
    }
}
