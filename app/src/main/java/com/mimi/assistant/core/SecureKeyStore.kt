package com.mimi.assistant.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores user-supplied cloud AI API keys in private preferences, encrypted with an
 * Android Keystore AES-GCM key. Keys never leave the device and are never logged.
 */
class SecureKeyStore(context: Context) {

    companion object {
        private const val TAG = "SecureKeyStore"
        private const val PREFS = "mimi_secure_keys"
        private const val KEY_ALIAS = "mimi_ai_keys_aes"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun getOrCreateSecretKey(): SecretKey? = runCatching {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey?.let { return@runCatching it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        generator.generateKey()
    }.onFailure { Log.e(TAG, "Keystore key error: ${it.message}") }.getOrNull()

    fun saveKey(name: String, value: String) {
        val clean = value.trim()
        if (clean.isEmpty()) {
            clearKey(name)
            return
        }
        runCatching {
            val key = getOrCreateSecretKey() ?: return
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val encrypted = cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
            val blob = Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
                Base64.encodeToString(encrypted, Base64.NO_WRAP)
            prefs.edit().putString(name, blob).apply()
        }.onFailure { Log.e(TAG, "saveKey failed: ${it.message}") }
    }

    fun getKey(name: String): String {
        val blob = prefs.getString(name, null) ?: return ""
        return runCatching {
            val parts = blob.split(":", limit = 2)
            if (parts.size != 2) return ""
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val data = Base64.decode(parts[1], Base64.NO_WRAP)
            val key = getOrCreateSecretKey() ?: return ""
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            String(cipher.doFinal(data), Charsets.UTF_8)
        }.getOrElse {
            Log.w(TAG, "getKey failed: ${it.message}")
            ""
        }
    }

    fun hasKey(name: String): Boolean = getKey(name).isNotBlank()

    fun clearKey(name: String) {
        prefs.edit().remove(name).apply()
    }
}
