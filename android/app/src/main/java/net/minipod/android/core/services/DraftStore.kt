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
    /** Written whole or not at all, so an interrupted write never leaves a half list behind. */
    private val listFile: android.util.AtomicFile by lazy { android.util.AtomicFile(metadataFile) }
    private val listType = object : TypeToken<List<RecordingDraft>>() {}.type
    /** Deletions the phone refused, tried again at each start until done. Erasing everything leaves it. */
    private val pending by lazy { context.getSharedPreferences("minipod_draft_deletions", Context.MODE_PRIVATE) }

    @Synchronized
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
        try { persist(listOf(draft) + (readAll() ?: error("Your drafts couldn't be read, so this one wasn't saved."))) }
        catch (e: Exception) { draftFile.delete(); throw e }
        return draft
    }

    /** The drafts of the account in use. */
    @Synchronized
    fun loadDrafts(): List<RecordingDraft> {
        val owner = me
        return if (owner.isEmpty()) emptyList() else everyone().filter { it.owner == owner }
    }

    /** For showing: a list that can't be read shows as none. Changes use [readAll], which tells the two apart. */
    @Synchronized
    private fun everyone(): List<RecordingDraft> = readAll().orEmpty()

    /** Null when the list is there but can't be read: writing over it then would lose the drafts in it. */
    @Synchronized
    private fun readAll(): List<RecordingDraft>? {
        if (!metadataFile.exists() && !File(metadataFile.path + ".bak").exists()) return emptyList()
        val all = runCatching {
            gson.fromJson<List<RecordingDraft>>(listFile.readFully().toString(Charsets.UTF_8), listType)
                .orEmpty().filter { File(it.filePath).exists() }
        }.getOrNull() ?: return null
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

    /** Deletes one of your own drafts; anyone else's is left alone. True once it's really gone. */
    @Synchronized
    fun deleteDraft(draftId: String): Boolean {
        val owner = me
        if (owner.isEmpty() || everyone().none { it.id == draftId && it.owner == owner }) return false
        return remove { it.id == draftId && it.owner == owner }
    }

    /**
     * One account's drafts, when it signs out and deletes its things. True once all are gone (also when
     * it had none); if not, the rest is deleted at the next start.
     */
    @Synchronized
    fun forget(account: String): Boolean {
        val done = remove { it.owner == account }
        val left = pending.getStringSet(PENDING_FORGET, emptySet()).orEmpty()
        pending.edit().putStringSet(PENDING_FORGET, if (done) left - account else left + account).commit()
        return done
    }

    /**
     * Every draft on this phone, whoever's, including any recording the list lost track of. True once
     * all are gone; if not, the list keeps what's left and the rest is deleted at the next start.
     */
    @Synchronized
    fun deleteAll(): Boolean {
        val listed = remove { true }
        val folderGone = draftDir.listFiles().orEmpty().all { it.deleteRecursively() || !it.exists() }
        val done = listed && folderGone && readAll()?.isEmpty() == true
        if (done) pending.edit().clear().commit()
        else pending.edit().putStringSet(PENDING_ERASE, everyone().map { it.id }.toSet()).commit()
        return done
    }

    /** Only what was due to go: drafts recorded since then are left alone. */
    @Synchronized
    private fun finishLeftoverDeletions() {
        runCatching {
            pending.getStringSet(PENDING_ERASE, null)?.let { ids ->
                val listedDone = remove { it.id in ids }
                val names = everyone().map { File(it.filePath).name }.toSet()
                val straysGone = draftDir.listFiles().orEmpty()
                    .filter { it.name.startsWith("draft_") && it.name !in names }
                    .all { it.delete() || !it.exists() }
                if (listedDone && straysGone) pending.edit().remove(PENDING_ERASE).commit()
                else pending.edit().putStringSet(PENDING_ERASE, everyone().map { it.id }.filter { it in ids }.toSet()).commit()
            }
            pending.getStringSet(PENDING_FORGET, null)?.forEach { forget(it) }
        }
    }

    /**
     * A draft whose recording couldn't be deleted stays in the list: that's how it's found to delete
     * again, by hand or at sign-out. True once every one is gone, list included (also when none matched).
     */
    @Synchronized
    private fun remove(which: (RecordingDraft) -> Boolean): Boolean {
        val all = readAll() ?: return false
        val (gone, kept) = all.partition(which)
        if (gone.isEmpty()) return true
        val stuck = gone.filter { File(it.filePath).let { f -> !f.delete() && f.exists() } }
        val saved = runCatching { persist(kept + stuck) }.isSuccess
        return saved && stuck.isEmpty()
    }

    private fun persist(drafts: List<RecordingDraft>) {
        draftDir.mkdirs()
        val out = listFile.startWrite()
        try {
            out.write(gson.toJson(drafts).toByteArray(Charsets.UTF_8))
            listFile.finishWrite(out)
        } catch (e: Exception) { listFile.failWrite(out); throw e }
    }

    // Last in the class: everything it reads above must exist before it runs.
    init { finishLeftoverDeletions() }

    private companion object {
        const val PENDING_FORGET = "forget"
        const val PENDING_ERASE = "erase"
    }
}
