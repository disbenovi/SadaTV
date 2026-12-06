package app.navi.sadatv.core.rust

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Manages a 32-byte AES-256-GCM database vault key wrapped by an Android Keystore master key
 * (`AES/GCM/NoPadding`) and persisted in [Context.MODE_PRIVATE] [SharedPreferences].
 */
class KeystoreVaultManager(
    context: Context,
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
    private val prefsName: String = DEFAULT_PREFS_NAME,
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    private val lock = Any()

    fun hasVaultKey(): Boolean = synchronized(lock) {
        prefs.contains(PREF_WRAPPED_KEY)
    }

    fun getOrCreateVaultKey(): ByteArray = synchronized(lock) {
        val existingEncoded = prefs.getString(PREF_WRAPPED_KEY, null)
        if (existingEncoded != null) {
            val existing = unwrapKey(existingEncoded)
            if (existing != null) {
                return existing
            }
        }

        val freshKey = ByteArray(VAULT_KEY_BYTES)
        SecureRandom().nextBytes(freshKey)
        val wrapped = wrapKey(freshKey)
        prefs.edit().putString(PREF_WRAPPED_KEY, wrapped).apply()
        return freshKey
    }

    fun clearVaultKey() {
        synchronized(lock) {
            prefs.edit().remove(PREF_WRAPPED_KEY).apply()
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(keyAlias)) {
                keyStore.deleteEntry(keyAlias)
            }
        }
    }

    private fun getOrCreateMasterKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(keyAlias, null) as? SecretKey
        if (existing != null) {
            return existing
        }

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun wrapKey(plainVaultKey: ByteArray): String {
        require(plainVaultKey.size == VAULT_KEY_BYTES) {
            "Vault key must be $VAULT_KEY_BYTES bytes"
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateMasterKey())
        val iv = cipher.iv
        require(iv.size == GCM_IV_LENGTH) { "Unexpected GCM IV length: ${iv.size}" }
        val ciphertext = cipher.doFinal(plainVaultKey)
        val payload = ByteArray(1 + iv.size + ciphertext.size)
        payload[0] = iv.size.toByte()
        System.arraycopy(iv, 0, payload, 1, iv.size)
        System.arraycopy(ciphertext, 0, payload, 1 + iv.size, ciphertext.size)
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    private fun unwrapKey(encoded: String): ByteArray? {
        return try {
            val payload = Base64.decode(encoded, Base64.NO_WRAP)
            if (payload.size < 2 + GCM_IV_LENGTH) return null
            val ivLen = payload[0].toInt() and 0xFF
            if (ivLen != GCM_IV_LENGTH || payload.size <= 1 + ivLen) return null
            val iv = payload.copyOfRange(1, 1 + ivLen)
            val ciphertext = payload.copyOfRange(1 + ivLen, payload.size)

            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val masterKey = keyStore.getKey(keyAlias, null) as? SecretKey ?: return null

            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, masterKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            val plain = cipher.doFinal(ciphertext)
            if (plain.size == VAULT_KEY_BYTES) {
                plain
            } else {
                plain.fill(0)
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val DEFAULT_KEY_ALIAS = "sadatv_vault_master"
        const val DEFAULT_PREFS_NAME = "sadatv_vault_prefs"
        private const val PREF_WRAPPED_KEY = "wrapped_vault_key_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LENGTH = 12
        private const val GCM_TAG_BITS = 128
        const val VAULT_KEY_BYTES = 32
    }
}
