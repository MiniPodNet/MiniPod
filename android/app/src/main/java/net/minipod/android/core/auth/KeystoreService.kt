package net.minipod.android.core.auth

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

class KeystoreService(context: Context) {
    private val appContext = context.applicationContext

    private val masterKey by lazy {
        MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
    }

    private val prefs by lazy {
        EncryptedSharedPreferences.create(
            appContext,
            "minipod_secure_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    init {
        // Opening encrypted storage can take seconds on a slow phone: start it now, off the main
        // thread. Anything that asks before it's open waits for it (the lazy is synchronized).
        Thread({ runCatching { prefs } }, "keystore-open").start()
    }

    /** False when the phone wouldn't write it. */
    fun save(key: String, value: String): Boolean = prefs.edit().putString(key, value).commit()
    fun load(key: String): String? = prefs.getString(key, null)
    /** False when the phone wouldn't write it. */
    fun delete(key: String): Boolean = prefs.edit().remove(key).commit()

    /**
     * Writes and removes several entries in one step, so a crash can't leave the login half
     * changed (for example, a new key with the old login method).
     */
    fun update(save: Map<String, String>, remove: List<String> = emptyList()): Boolean {
        val editor = prefs.edit()
        remove.forEach { editor.remove(it) }
        save.forEach { (k, v) -> editor.putString(k, v) }
        return editor.commit()
    }
}
