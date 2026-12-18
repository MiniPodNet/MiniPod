package net.minipod.android.core.services

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File
import java.util.UUID

data class RecordingDraft(
    val id: String,
    val filePath: String,
    val durationSeconds: Int,
    val title: String,
    val description: String,
    val tags: List<String>,
    val createdAtMillis: Long,
    /** The account that recorded it. Drafts saved before this was kept have none. */
    val owner: String? = null
)

/**
 * Each draft belongs to the account that recorded it: another account on this phone never sees,
 * plays or posts it. Older drafts don't say whose they are: with one account on this phone they're
 * its own; with several they stay hidden from everyone (and go with "Delete everything").
 */
class DraftStore(
    private val context: Context,
    private val gson: Gson,
    private val keyManager: net.minipod.android.core.auth.KeyManager
) {
    private val me get() = keyManager.publicKeyHex.value
    private val draftDir: File by lazy {
        File(context.filesDir, "minipod_drafts").also { it.mkdirs() }
    }
    private val metadataFile: File by lazy { File(draftDir, "drafts.json") }
    private val listType = object : TypeToken<List<RecordingDraft>>() {}.type

    fun saveRecording(
        recordingFile: File,
        durationSeconds: Int,
        title: String,
        description: String,
        tags: List<String>
    ): RecordingDraft {
        require(recordingFile.exists()) { "No recording found to save." }
        val owner = me
        require(owner.isNotEmpty()) { "Sign in to save drafts." }

        val draftFile = File(draftDir, "draft_${UUID.randomUUID()}.m4a")
        recordingFile.copyTo(draftFile, overwrite = false)

        val draft = RecordingDraft(
            id = UUID.randomUUID().toString(),
            filePath = draftFile.absolutePath,
            durationSeconds = durationSeconds.coerceAtLeast(0),
            title = title.trim(),
            description = description.trim(),
            tags = tags.map { it.trim().lowercase() }.filter { it.isNotBlank() }.distinct(),
            createdAtMillis = System.currentTimeMillis(),
            owner = owner
        )
        // Saved only if the list of drafts was really written too: otherwise the recording would be
        // left on the phone with nothing pointing to it.
        try { persist(listOf(draft) + everyone()) } catch (e: Exception) { draftFile.delete(); throw e }
        return draft
    }

    /** The drafts of the account in use. */
    @Synchronized
    fun loadDrafts(): List<RecordingDraft> {
        val owner = me
        return if (owner.isEmpty()) emptyList() else everyone().filter { it.owner == owner }
    }

    @Synchronized
    private fun everyone(): List<RecordingDraft> {
        if (!metadataFile.exists()) return emptyList()
        val all = runCatching {
            gson.fromJson<List<RecordingDraft>>(metadataFile.readText(), listType)
                .filter { File(it.filePath).exists() }
        }.getOrDefault(emptyList())
        // Older drafts don't say whose they are. Only once, the first time this version runs with an
        // account signed in, do they go to that account if it's the only one: it could already see and
        // post every draft. After that, or with several accounts, they stay hidden from everyone (and
        // go with "Delete everything"). Who's still signed in later never decides whose they are.
        val accounts = keyManager.accountPubkeys.value
        if (accounts.isEmpty() || adopted.exists()) return all
        runCatching { adopted.createNewFile() }
        if (accounts.size != 1 || all.none { it.owner == null }) return all
        return all.map { if (it.owner == null) it.copy(owner = accounts[0]) else it }.also { runCatching { persist(it) } }
    }
    private val adopted: File by lazy { File(draftDir, ".owners-set") }

    /** Deletes one of your own drafts; anyone else's is left alone. */
    fun deleteDraft(draftId: String) {
        val owner = me
        remove { it.id == draftId && owner.isNotEmpty() && it.owner == owner }
    }

    /** One account's drafts, when it signs out and deletes its things. */
    fun forget(account: String) = remove { it.owner == account }

    /** Every draft on this phone, whoever's. */
    fun deleteAll() { remove { true }; draftDir.deleteRecursively() }

    @Synchronized
    private fun remove(which: (RecordingDraft) -> Boolean) {
        val (gone, kept) = everyone().partition(which)
        gone.forEach { File(it.filePath).delete() }
        runCatching { persist(kept) }
    }

    private fun persist(drafts: List<RecordingDraft>) {
        draftDir.mkdirs()
        metadataFile.writeText(gson.toJson(drafts))
    }
}
