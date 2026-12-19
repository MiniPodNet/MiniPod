package net.minipod.android.core.auth

import androidx.media3.datasource.cache.Cache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.minipod.android.core.blossom.BlobCache
import net.minipod.android.core.nostr.NWCManager
import net.minipod.android.core.services.FeedDiskCache
import net.minipod.android.core.services.MiniPicksListenHistory
import timber.log.Timber

/**
 * One place for what signing out and deleting the account remove from the phone, so the
 * Settings and Profile buttons can't drift apart. Mirrors iOS.
 */
// Media3's cache classes are marked unstable (they may change between versions); used knowingly.
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class SessionCleaner(
    private val keyManager: KeyManager,
    private val nwcManager: NWCManager,
    private val feedCache: FeedDiskCache,
    private val listenHistory: MiniPicksListenHistory,
    private val blobCache: BlobCache,
    private val mediaCache: Cache,
    private val archive: net.minipod.android.core.feed.GlobalArchive,
    private val blockList: net.minipod.android.core.services.BlockList,
    private val draftStore: net.minipod.android.core.services.DraftStore,
    private val ecash: net.minipod.android.core.wallet.LegacyEcashRecovery,
    private val appContext: android.content.Context,
    private val privateChats: net.minipod.android.presentation.mp.PrivateChatStore
) {
    /** Removes the key, the wallet connection and cached feeds. */
    /** Returns true when another account on the phone took over. */
    fun signOut(): Boolean {
        // The wallet goes first, so the next account's own wallet can come back after.
        nwcManager.setUri("")
        feedCache.clear()
        archive.clear()
        return keyManager.logout()
    }

    /**
     * Deletes what this phone keeps for one account that has signed out: chats, the notes decrypted to
     * play, lists and what Ask remembers. False when some chats or drafts couldn't be deleted.
     */
    suspend fun forget(pubkey: String): Boolean = withContext(kotlinx.coroutines.NonCancellable) {
        if (pubkey.length != 64) return@withContext true
        val draftsGone = draftStore.forget(pubkey)
        val gone = privateChats.forget(pubkey) && draftsGone
        net.minipod.android.core.audio.VoiceNoteText.clear()
        listOf("minipod_contacts", "minipod_profiles", "mp2").forEach { name ->
            val prefs = appContext.getSharedPreferences(name, android.content.Context.MODE_PRIVATE)
            val keys = prefs.all.keys.filter { it.endsWith(pubkey) }
            if (keys.isNotEmpty()) prefs.edit().apply { keys.forEach { remove(it) } }.apply()
        }
        gone
    }

    /** Clears what belonged to the account in use before switching to another. */
    fun beforeSwitch() {
        feedCache.clear()
        archive.clear()
    }

    /** Sign-out of every account, and everything MiniPod keeps on this phone. */
    /** True when everything is gone; false when some group chats couldn't be removed. */
    suspend fun deleteAllLocalData(): Boolean {
        nwcManager.setUri("")
        feedCache.clear()
        archive.clear()
        keyManager.removeAllAccounts()
        listenHistory.clear()
        blockList.clearAll()
        val draftsGone = draftStore.deleteAll()
        ecash.deleteAll()
        net.minipod.android.core.nostr.MPDeletedClips.clear()
        net.minipod.android.core.nostr.MPReportedClips.clear()
        net.minipod.android.presentation.mp.MPStore.clearActivity()
        // The private side: chats, their words as text, what Ask remembers, and who was followed.
        net.minipod.android.core.audio.VoiceNoteText.clear()
        net.minipod.android.core.audio.TalkMemory.forget()
        listOf("minipod_contacts", "minipod_profiles").forEach {
            appContext.getSharedPreferences(it, android.content.Context.MODE_PRIVATE).edit().clear().apply()
        }
        blobCache.clear()
        withContext(Dispatchers.IO) {
            // Decrypted notes, recordings and other leftovers. The audio caches are emptied in their own way.
            val ownCaches = setOf("media3_audio_cache", "audio_blobs", "feed_cache")
            appContext.cacheDir.listFiles()?.filter { it.name !in ownCaches }?.forEach { it.deleteRecursively() }
            runCatching { mediaCache.keys.toList().forEach { mediaCache.removeResource(it) } }
                .onFailure { Timber.w(it, "Could not clear the audio cache") }
        }
        // Last: closing the group chats can take a while, and nothing else should wait for it.
        val chatsGone = privateChats.forgetAll()
        // A key the phone wouldn't delete counts as not done (it's deleted at the next start).
        return chatsGone && draftsGone && !keyManager.keysLeftBehind
    }
}
