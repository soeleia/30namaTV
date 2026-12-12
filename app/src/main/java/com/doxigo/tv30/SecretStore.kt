package com.doxigo.tv30

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The preference name binds a ciphertext to its purpose and account. */
internal class SecretStore(private val prefs: SharedPreferences) {
    private val cache = mutableMapOf<String, String>()

    @Synchronized
    fun read(name: String): String? {
        cache[name]?.let { return it }
        val value = prefs.getString("sealed.$name", null) ?: return null
        return runCatching {
            val bytes = Base64.decode(value, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
            cipher.updateAAD(name.toByteArray())
            cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString().also { cache[name] = it }
        }.getOrNull()
    }

    @Synchronized
    fun save(name: String, value: String?, legacy: String = name): Boolean {
        val edit = prefs.edit().remove(legacy)
        if (value.isNullOrEmpty()) {
            cache.remove(name)
            edit.remove("sealed.$name").apply()
            return true
        }
        val sealed = runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            cipher.updateAAD(name.toByteArray())
            Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray()), Base64.NO_WRAP)
        }.getOrNull() ?: return false
        edit.putString("sealed.$name", sealed).apply()
        cache[name] = value
        return true
    }

    @Synchronized
    fun migrate(legacy: String, name: String = legacy) {
        val previous = prefs.getString(legacy, null) ?: return
        save(name, previous, legacy)
    }

    @Synchronized
    fun forgetDecrypted() = cache.clear()

    private companion object {
        const val ALIAS = "tv30.credentials.v1"

        @Synchronized
        fun key(): SecretKey {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
            val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(spec)
                generateKey()
            }
        }
    }
}
