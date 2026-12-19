package net.minipod.android.presentation.profile

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import kotlinx.coroutines.launch
import net.minipod.android.core.auth.KeyManager
import net.minipod.android.core.blossom.BlossomUploader
import net.minipod.android.core.nostr.NostrFilter
import net.minipod.android.core.nostr.NostrKind
import net.minipod.android.core.nostr.RelayPool
import net.minipod.android.core.nostr.UnsignedEvent
import net.minipod.android.core.services.DraftStore
import net.minipod.android.core.services.FeedService
import net.minipod.android.core.services.ProfileService
import net.minipod.android.core.services.RecordingDraft
import net.minipod.android.domain.models.AudioPost
import net.minipod.android.domain.models.UserProfile
import net.minipod.android.domain.models.ZapRecord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

enum class ProfileSection { Audio, Drafts, Followers, Following, Zaps, Reposts, Saved }

data class ProfileUiState(
    val pubkey: String = "",
    val profile: UserProfile? = null,
    val activeSection: ProfileSection = ProfileSection.Audio,
    val isLoading: Boolean = false,
    val isSectionLoading: Boolean = false,
    val isOwnProfile: Boolean = false,
    val audioPosts: List<AudioPost> = emptyList(),
    val people: List<UserProfile> = emptyList(),
    val zaps: List<ZapRecord> = emptyList(),
    val reposts: List<AudioPost> = emptyList(),
    val saved: List<AudioPost> = emptyList(),
    val drafts: List<RecordingDraft> = emptyList(),
    val publishingDraftId: String? = null
)

class ProfileViewModel(
    private val profileService: ProfileService,
    private val keyManager: KeyManager,
    private val feedService: FeedService,
    private val relayPool: RelayPool,
    private val draftStore: DraftStore,
    private val blossomUploader: BlossomUploader,
    private val sessionCleaner: net.minipod.android.core.auth.SessionCleaner
) : ViewModel() {

    private val _uiState = MutableStateFlow(ProfileUiState())
    val uiState: StateFlow<ProfileUiState> = _uiState

    fun loadProfile(pubkey: String) {
        if (pubkey.isBlank()) return
        val ownPubkey = keyManager.publicKeyHex.value
        _uiState.value = ProfileUiState(
            pubkey = pubkey,
            isLoading = true,
            isOwnProfile = pubkey == ownPubkey
        )

        viewModelScope.launch {
            val profile = runCatching { profileService.fetchProfile(pubkey) }.getOrNull()
            val stats = runCatching { profileService.fetchUserStats(pubkey) }.getOrNull()
            val merged = if (profile != null && stats != null) {
                profile.copy(
                    followersCount = stats.followersCount,
                    followingCount = stats.followingCount,
                    postCount = stats.noteCount
                )
            } else {
                profile
            }
            _uiState.value = _uiState.value.copy(
                profile = merged,
                isLoading = false
            )
            loadSection(ProfileSection.Audio)
        }
    }

    fun setSection(section: ProfileSection) {
        if (_uiState.value.activeSection == section) return
        if (section == ProfileSection.Drafts && !_uiState.value.isOwnProfile) return
        _uiState.value = _uiState.value.copy(activeSection = section)
        loadSection(section)
    }

    fun logout() {
        sessionCleaner.signOut()
    }

    private fun loadSection(section: ProfileSection) {
        val pubkey = _uiState.value.pubkey
        if (pubkey.isBlank()) return

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isSectionLoading = true)
            when (section) {
                ProfileSection.Audio -> {
                    val posts = runCatching { feedService.fetchUserPosts(pubkey) }.getOrElse { emptyList() }
                    _uiState.value = _uiState.value.copy(audioPosts = posts, isSectionLoading = false)
                }
                ProfileSection.Drafts -> {
                    val drafts = if (_uiState.value.isOwnProfile) draftStore.loadDrafts() else emptyList()
                    _uiState.value = _uiState.value.copy(drafts = drafts, isSectionLoading = false)
                }
                ProfileSection.Followers -> {
                    val pubkeys = runCatching { profileService.fetchFollowers(pubkey) }.getOrElse { emptyList() }
                    val profiles = runCatching { profileService.fetchProfiles(pubkeys) }.getOrElse { emptyMap() }
                    _uiState.value = _uiState.value.copy(
                        people = pubkeys.mapNotNull { profiles[it] },
                        isSectionLoading = false
                    )
                }
                ProfileSection.Following -> {
                    val pubkeys = runCatching { profileService.fetchFollowList(pubkey) }.getOrElse { emptyList() }
                    val profiles = runCatching { profileService.fetchProfiles(pubkeys) }.getOrElse { emptyMap() }
                    _uiState.value = _uiState.value.copy(
                        people = pubkeys.mapNotNull { profiles[it] },
                        isSectionLoading = false
                    )
                }
                ProfileSection.Zaps -> {
                    val zaps = runCatching { profileService.fetchZapRecords(pubkey) }.getOrElse { emptyList() }
                    _uiState.value = _uiState.value.copy(zaps = zaps, isSectionLoading = false)
                }
                ProfileSection.Reposts -> {
                    val ids = runCatching { profileService.fetchRepostEventIds(pubkey) }.getOrElse { emptyList() }
                    val posts = runCatching { feedService.fetchPostsByIds(ids) }.getOrElse { emptyList() }
                    _uiState.value = _uiState.value.copy(reposts = posts, isSectionLoading = false)
                }
                ProfileSection.Saved -> {
                    val posts = runCatching { fetchSavedPosts(pubkey) }.getOrElse { emptyList() }
                    _uiState.value = _uiState.value.copy(saved = posts, isSectionLoading = false)
                }
            }
        }
    }

    /** True once the draft is really gone. */
    fun deleteDraft(draftId: String): Boolean {
        val gone = draftStore.deleteDraft(draftId)
        _uiState.value = _uiState.value.copy(drafts = draftStore.loadDrafts())
        return gone
    }

    fun publishDraft(draftId: String, onResult: (String, Boolean) -> Unit = { _, _ -> }) {
        val draft = _uiState.value.drafts.firstOrNull { it.id == draftId } ?: return
        if (!keyManager.isLoggedIn.value) {
            onResult("Please sign in to publish", false)
            return
        }

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(publishingDraftId = draftId)
            runCatching { publishDraftInternal(draft) }
                .onSuccess {
                    draftStore.deleteDraft(draft.id)
                    _uiState.value = _uiState.value.copy(
                        drafts = draftStore.loadDrafts(),
                        publishingDraftId = null
                    )
                    onResult("Published draft", true)
                }
                .onFailure { error ->
                    _uiState.value = _uiState.value.copy(publishingDraftId = null)
                    onResult(error.message ?: "Failed to publish draft", false)
                }
        }
    }

    /** Optimistic merge — show new fields instantly without waiting for relay roundtrip. */
    fun applyEdit(displayName: String, bio: String, avatarUrl: String, bannerUrl: String, lud16: String) {
        val current = _uiState.value.profile ?: UserProfile(pubkeyHex = _uiState.value.pubkey)
        val merged = current.copy(
            displayName = displayName.ifBlank { current.displayName },
            name = displayName.ifBlank { current.name },
            about = bio,
            picture = avatarUrl,
            banner = bannerUrl,
            lud16 = lud16
        )
        _uiState.value = _uiState.value.copy(profile = merged)
    }

    /** Builds and publishes a kind:0 metadata event. Returns null on success, error message on failure. */
    suspend fun saveMetadata(
        displayName: String,
        bio: String,
        avatarUrl: String,
        bannerUrl: String,
        lud16: String
    ): String? {
        val signer = keyManager.makeSigner().getOrElse { return it.message ?: "Sign in required" }

        // Start from the latest published profile so fields MiniPod doesn't edit (NIP-05,
        // website, other clients' fields) survive. If relays don't answer, don't save:
        // publishing from scratch would wipe them.
        val latest = relayPool.queryWithStatus(
            listOf(NostrFilter(authors = listOf(signer.publicKeyHex), kinds = listOf(NostrKind.METADATA), limit = 1)),
            6_000
        )
        val existing = latest.events.maxByOrNull { it.created_at }
        if (existing == null && !latest.isComplete) return "Couldn't load your current profile. Try again."
        val metadata = existing?.content
            ?.let { runCatching { com.google.gson.JsonParser.parseString(it).asJsonObject }.getOrNull() }
            ?: com.google.gson.JsonObject()
        fun put(key: String, value: String) {
            if (value.isEmpty()) metadata.remove(key) else metadata.addProperty(key, value)
        }
        put("display_name", displayName.trim())
        put("name", displayName.trim())
        put("about", bio.trim())
        put("picture", avatarUrl.trim())
        put("banner", bannerUrl.trim())
        put("lud16", lud16.trim())

        val content = metadata.toString()
        val unsigned = UnsignedEvent(
            pubkey = signer.publicKeyHex,
            created_at = System.currentTimeMillis() / 1000,
            kind = NostrKind.METADATA,
            tags = emptyList(),
            content = content
        )
        return runCatching {
            val signed = signer.sign(unsigned)
            if (!relayPool.publishConfirmed(signed)) return "No relay accepted your profile. Try again."
            applyEdit(displayName.trim(), bio.trim(), avatarUrl.trim(), bannerUrl.trim(), lud16.trim())
            null
        }.getOrElse { it.message ?: "Failed to publish profile" }
    }

    private suspend fun fetchSavedPosts(pubkey: String): List<AudioPost> {
        val filter = NostrFilter(authors = listOf(pubkey), kinds = listOf(NostrKind.BOOKMARK_LIST), limit = 1)
        val latest = relayPool.query(listOf(filter), 6_000).maxByOrNull { it.created_at } ?: return emptyList()
        val ids = latest.tags
            .filter { it.size >= 2 && it[0] == "e" }
            .map { it[1] }
        return feedService.fetchPostsByIds(ids)
    }

    private suspend fun publishDraftInternal(draft: RecordingDraft) {
        val file = File(draft.filePath)
        if (!file.exists()) throw IllegalStateException("Draft audio file is missing")

        val signer = keyManager.makeSigner().getOrElse { throw it }
        val audioUrl = blossomUploader.upload(file, signer)
        val title = draft.title.trim()
        val description = draft.description.trim()
        val tags = mutableListOf(
            listOf("url", audioUrl),
            listOf("duration", draft.durationSeconds.coerceAtLeast(1).toString())
        )
        if (title.isNotBlank()) tags += listOf("title", title)
        if (description.isNotBlank()) tags += listOf("summary", description)
        draft.tags.map { it.trim().lowercase() }.filter { it.isNotBlank() }.distinct().forEach {
            tags += listOf("t", it)
        }

        val unsigned = UnsignedEvent(
            pubkey = signer.publicKeyHex,
            created_at = System.currentTimeMillis() / 1000L,
            kind = NostrKind.AUDIO_POST,
            tags = tags,
            // NIP-A0: a voice clip's content is its audio link (the title is a tag).
            content = audioUrl
        )
        // The draft is deleted after this returns, so only succeed once a relay accepts it.
        if (!relayPool.publishConfirmed(signer.sign(unsigned))) {
            throw IllegalStateException("No relay accepted the post, so the draft was kept.")
        }
    }

}
