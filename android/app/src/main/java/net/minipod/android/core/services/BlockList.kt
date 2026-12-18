package net.minipod.android.core.services

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Device-local list of blocked user pubkeys, persisted in SharedPreferences.
 * Mirrors iOS `BlockList`. Blocking is required for a UGC app (Play Store / App Store)
 * and immediately removes the blocked user's posts and comments from view.
 */
class BlockList(private val prefs: SharedPreferences) {

    private val storageKey = "blockedUsers"

    private val _blocked = MutableStateFlow(
        prefs.getStringSet(storageKey, emptySet())?.toSet() ?: emptySet()
    )
    val blocked: StateFlow<Set<String>> = _blocked

    fun isBlocked(pubkey: String): Boolean = _blocked.value.contains(pubkey)

    fun block(pubkey: String) {
        if (pubkey.isBlank() || isBlocked(pubkey)) return
        _blocked.value = _blocked.value + pubkey
        save()
    }

    fun unblock(pubkey: String) {
        if (!isBlocked(pubkey)) return
        _blocked.value = _blocked.value - pubkey
        save()
    }

    fun clearAll() {
        _blocked.value = emptySet()
        save()
    }

    private fun save() {
        prefs.edit().putStringSet(storageKey, _blocked.value).apply()
    }
}
