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

    /**
     * Seals [value] under [name] and drops the plain [legacy] one; false when the Keystore cannot. A
     * key that fails twice is replaced, or no sign-in would ever work again on that TV. Whatever else
     * it sealed goes with it ([read] says null), so a first failure, which may pass, only tries again.
     */
    @Synchronized
    fun save(name: String, value: String?, legacy: String = name): Boolean = save(name, value, legacy, replaceKey = true)

    private fun save(name: String, value: String?, legacy: String, replaceKey: Boolean): Boolean {
        val edit = prefs.edit().remove(legacy)
        if (value.isNullOrEmpty()) {
            cache.remove(name)
            edit.remove("sealed.$name").apply()
            return true
        }
        // The stores share one key, so the second try holds the key's lock: if another store has just
        // replaced it, this one uses the new key rather than throw away what was sealed with it.
        val sealed = seal(name, value) ?: synchronized(Companion) {
            seal(name, value) ?: if (replaceKey) {
                deleteKey()
                seal(name, value)
            } else null
        } ?: return false
        edit.putString("sealed.$name", sealed).apply()
        cache[name] = value
        return true
    }

    private fun seal(name: String, value: String): String? = runCatching {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(name.toByteArray())
        Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray()), Base64.NO_WRAP)
    }.getOrNull()

    /**
     * Seals a value an older build kept plain. This runs as the app starts, when the Keystore may only
     * be late, so it never replaces the key: a value it cannot seal stays plain until the next start.
     */
    @Synchronized
    fun migrate(legacy: String, name: String = legacy) {
        val previous = prefs.getString(legacy, null) ?: return
        save(name, previous, legacy, replaceKey = false)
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

        /** Makes room for the new key [key] then makes. A Keystore that fails here too fails the save that follows. */
        fun deleteKey() {
            runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(ALIAS) }
        }
    }
}
