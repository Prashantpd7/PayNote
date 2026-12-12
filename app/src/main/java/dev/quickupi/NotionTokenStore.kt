package dev.quickupi

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class NotionTokenStore(context: Context, preferencesName: String = "notion") {
    private val preferences = context.applicationContext.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
    private val alias = "${context.packageName}.$preferencesName-token"

    @Synchronized
    fun read(): String {
        preferences.getString(ENCRYPTED_KEY, null)?.let { return decrypt(it) }
        val legacy = preferences.getString(LEGACY_KEY, "").orEmpty()
        if (legacy.isEmpty()) return ""
        val protected = encrypt(legacy)
        check(preferences.edit().putString(ENCRYPTED_KEY, protected).remove(LEGACY_KEY).commit()) {
            "Could not protect the saved Notion key. Reconnect Notion."
        }
        return legacy
    }

    @Synchronized
    fun write(token: String) {
        val protected = encrypt(token)
        check(preferences.edit().putString(ENCRYPTED_KEY, protected).remove(LEGACY_KEY).commit()) {
            "Could not save your Notion key securely."
        }
    }

    @Synchronized
    fun clear() {
        check(preferences.edit().remove(ENCRYPTED_KEY).remove(LEGACY_KEY).commit()) {
            "Could not remove the saved Notion key."
        }
        try {
            val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
            if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
        } catch (e: GeneralSecurityException) {
            throw IllegalStateException("Could not remove the saved Notion encryption key.", e)
        }
    }

    private fun encrypt(value: String): String {
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            val iv = cipher.iv
            return Base64.encodeToString(byteArrayOf(iv.size.toByte()) + iv + encrypted, Base64.NO_WRAP)
        } catch (e: GeneralSecurityException) {
            throw IllegalStateException("Could not encrypt the Notion key.", e)
        }
    }

    private fun decrypt(value: String): String {
        try {
            val data = Base64.decode(value, Base64.NO_WRAP)
            val ivLength = data.firstOrNull()?.toInt()?.and(0xff)
                ?: throw IllegalArgumentException("Missing encrypted key data.")
            require(ivLength == GCM_IV_BYTES && data.size > 1 + ivLength + GCM_TAG_BYTES / 8) {
                "Invalid encrypted key data."
            }
            val iv = data.copyOfRange(1, 1 + ivLength)
            val encrypted = data.copyOfRange(1 + ivLength, data.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(GCM_TAG_BYTES, iv))
            return String(cipher.doFinal(encrypted), Charsets.UTF_8)
        } catch (e: GeneralSecurityException) {
            throw IllegalStateException("Could not decrypt the saved Notion key. Disconnect and reconnect Notion.", e)
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException("Could not decrypt the saved Notion key. Disconnect and reconnect Notion.", e)
        }
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEY_STORE = "AndroidKeyStore"
        const val ENCRYPTED_KEY = "key_encrypted"
        const val LEGACY_KEY = "key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_BYTES = 12
        const val GCM_TAG_BYTES = 128
    }
}
