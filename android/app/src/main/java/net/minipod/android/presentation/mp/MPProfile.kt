package net.minipod.android.presentation.mp

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.AddCircleOutline
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Group
import androidx.compose.material.icons.outlined.MicNone
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.QrCode
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import net.minipod.android.core.auth.KeyManager
import net.minipod.android.core.nostr.MPDeletedClips
import net.minipod.android.core.nostr.MPReportedClips
import net.minipod.android.core.nostr.NostrActions
import net.minipod.android.core.nostr.NostrName
import net.minipod.android.core.nostr.RelayPool
import net.minipod.android.core.nostr.nips.Nip19
import net.minipod.android.core.services.FeedService
import net.minipod.android.core.services.ProfileService
import net.minipod.android.core.services.ReactionsService
import net.minipod.android.core.services.RecordingDraft
import net.minipod.android.domain.models.AudioPost
import net.minipod.android.domain.models.UserProfile
import net.minipod.android.presentation.components.LocalToastStore
import net.minipod.android.presentation.components.ToastType
import net.minipod.android.presentation.feed.FeedViewModel
import net.minipod.android.presentation.profile.ProfileSection
import net.minipod.android.presentation.profile.ProfileViewModel
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import java.text.DateFormat
import java.util.Date

// Your own profile: who you are, your clips, saved clips and drafts. Mirrors iOS MPProfileView.

/** What the profile shows and what's open over it. Kept above the tabs, so it survives switching. */
class MPProfileState {
    var pubkey = ""
    var profile by mutableStateOf<UserProfile?>(null)
    var followers by mutableIntStateOf(0)
    var following by mutableIntStateOf(0)
    var clips by mutableStateOf<List<AudioPost>>(emptyList())
    var saved by mutableStateOf<List<AudioPost>>(emptyList())
    var loading by mutableStateOf(true)
    var expanded by mutableStateOf<AudioPost?>(null)
    var more by mutableStateOf<AudioPost?>(null)
    var deleting by mutableStateOf<AudioPost?>(null)
    var showQr by mutableStateOf(false)
    var showAccounts by mutableStateOf(false)
    /** Bumped to read counts again after a reply or a refresh. */
    var countsToken by mutableIntStateOf(0)

    fun remove(id: String) {
        clips = clips.filterNot { it.id == id }
        saved = saved.filterNot { it.id == id }
    }

    fun find(id: String) = clips.firstOrNull { it.id == id } ?: saved.firstOrNull { it.id == id }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MPProfileScreen(
    pubkey: String, state: MPProfileState, onEdit: () -> Unit, onBarHidden: (Boolean) -> Unit,
    onReplies: (AudioPost) -> Unit, onReply: (AudioPost) -> Unit, onZap: (AudioPost) -> Unit = {},
    /** The people who hear your Friends clips. */
    friendCount: Int = 0, onFriends: () -> Unit = {},
    /** Opens your followers (true) or the people you follow (false). */
    onPeople: (Boolean) -> Unit = {}
) {
    val palette = LocalMPPalette.current
    val context = LocalContext.current
    val toasts = LocalToastStore.current
    val profiles: ProfileService = koinInject()
    val feedService: FeedService = koinInject()
    val reactions: ReactionsService = koinInject()
    val feedVM: FeedViewModel = koinViewModel()
    val vm: ProfileViewModel = koinViewModel(key = "mp-profile")
    val vmState by vm.uiState.collectAsState()
    val player = feedVM.audioPlayer
    val playback by player.rememberPlaybackKeys()
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf("Clips") }
    var refreshing by remember { mutableStateOf(false) }
    val outside by feedVM.outsidePosts.collectAsState()
    val threads = rememberThreadStore(pubkey)
    /** The clip as the feed knows it now (after a like here or there), else as Profile loaded it. */
    fun live(post: AudioPost) = outside[post.id]?.let { it.copy(username = post.username, avatarUrl = post.avatarUrl) } ?: feedVM.livePost(post.id) ?: post

    suspend fun load() {
        if (pubkey.isEmpty()) return
        state.loading = true
        fun List<AudioPost>.shown() = filterNot { MPDeletedClips.contains(it.id) || MPReportedClips.contains(it.id) }
        kotlinx.coroutines.coroutineScope {
            launch {
                if (state.profile == null) state.profile = profiles.cachedProfiles(listOf(pubkey))[pubkey]
                runCatching { profiles.fetchProfile(pubkey) }.getOrNull()?.let { state.profile = it }
            }
            launch {
                runCatching { profiles.fetchUserStats(pubkey) }.getOrNull()?.let { state.followers = it.followersCount; state.following = it.followingCount }
                    ?: runCatching { profiles.fetchFollowList(pubkey) }.getOrNull()?.let { state.following = it.size }
            }
            launch {
                val posts = runCatching { feedService.fetchUserPosts(pubkey, 60) }.getOrElse { emptyList() }.shown()
                if (posts.isNotEmpty() || state.clips.isEmpty()) state.clips = posts
            }
            launch {
                val ids = runCatching { profiles.fetchSavedIds(pubkey) }.getOrNull() ?: return@launch
                val posts = runCatching { feedService.fetchPostsByIds(ids.take(100)) }.getOrElse { emptyList() }.shown()
                val people = runCatching { profiles.fetchProfiles(posts.map { it.pubkey }) }.getOrElse { emptyMap() }
                state.saved = posts.map { p -> people[p.pubkey]?.let { p.copy(username = it.displayNameOrName, avatarUrl = it.picture.ifBlank { null }) } ?: p }
            }
        }
        state.loading = false
    }

    LaunchedEffect(pubkey) {
        if (state.pubkey != pubkey) {
            state.pubkey = pubkey
            state.profile = null; state.clips = emptyList(); state.saved = emptyList(); state.followers = 0; state.following = 0
        }
        vm.loadProfile(pubkey)
        load()
    }
    LaunchedEffect(tab) { if (tab == "Drafts") vm.setSection(ProfileSection.Drafts) }
    val ids = (state.clips + state.saved).map { it.id }.distinct()
    // Counts, which clips don't come with.
    LaunchedEffect(ids, state.countsToken) {
        if (ids.isEmpty()) return@LaunchedEffect
        val stats = runCatching { reactions.fetchEngagementStats(ids, pubkey) }.getOrElse { emptyMap() }
        state.clips = state.clips.map { it.withStats(stats[it.id]) }
        // Profile cards act like the feed's, so they need to know what this account saved.
        state.saved = state.saved.map { it.withStats(stats[it.id]).copy(isBookmarked = true) }
        (state.clips + state.saved).forEach(feedVM::track)
    }

    val shortNpub = NostrName.shortNpub(pubkey)
    val name = state.profile?.displayNameOrName ?: shortNpub
    val hasName = name != shortNpub
    val listState = rememberLazyListState()
    // Your own clips carry your name and picture.
    fun List<AudioPost>.mine() = map { if (it.pubkey == pubkey) it.copy(username = name, avatarUrl = state.profile?.picture?.ifBlank { null }) else it }

    PullToRefreshBox(refreshing, {
        refreshing = true
        scope.launch { profiles.invalidate(pubkey); load(); state.countsToken++; refreshing = false }
    }, Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize().nestedScroll(rememberBarScroll(onBarHidden, atTop = { listState.firstVisibleItemIndex == 0 })), listState,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 150.dp), verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item("identity") {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    MPAvatar(name, state.profile?.picture, size = 64.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        // No name yet: say so instead of showing the key as a name.
                        // Like other social apps: the name opens your accounts, to switch or add one.
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (hasName) Text(name, fontSize = 21.sp, fontWeight = FontWeight.Bold, color = palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false).mpTap(label = "$name. Switch or add account") { state.showAccounts = true })
                            else Text("Add your name", fontSize = 21.sp, fontWeight = FontWeight.Bold, color = palette.secondaryText, maxLines = 1,
                                modifier = Modifier.weight(1f, fill = false).mpTap(label = "Add your name", onClick = onEdit))
                            Box(Modifier.size(36.dp).mpTap(label = "Switch or add account") { state.showAccounts = true }, contentAlignment = Alignment.Center) {
                                Icon(Icons.Filled.KeyboardArrowDown, null, tint = palette.text, modifier = Modifier.size(24.dp))
                            }
                        }
                        MPProfileHandle(pubkey, state.profile?.nip05)
                    }
                }
            }
            state.profile?.about?.trim()?.takeIf { it.isNotEmpty() }?.let { bio ->
                item("bio") { Text(bio, fontSize = 15.sp, color = palette.text, maxLines = 4, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 2.dp)) }
            }
            item("buttons") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MPGlassButton("Edit profile", Modifier.weight(1.25f), null, 38.dp, 14, FontWeight.SemiBold, onClick = onEdit)
                    MPGlassButton("Share", Modifier.weight(1f), null, 38.dp, 14, FontWeight.SemiBold) { state.showQr = true }
                    MPGlassButton(if (friendCount > 0) "Friends · $friendCount" else "Friends", Modifier.weight(1.25f), null, 38.dp, 14, FontWeight.SemiBold, onClick = onFriends)
                }
            }
            item("stats") {
                MPProfileStats(state.clips.size, state.followers, state.following, onPeople)
            }
            item("tabs") {
                Row(Modifier.fillMaxWidth().mpPanel(50.dp).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf("Clips", "Saved", "Drafts").forEach { option ->
                        val on = tab == option
                        // The chosen tab is solid white, like the chosen feed pill.
                        Box(
                            Modifier.weight(1f).heightIn(min = 36.dp).clip(CircleShape).background(if (on) palette.text else Color.Transparent)
                                .semantics { selected = on }.mpTap { tab = option }, contentAlignment = Alignment.Center
                        ) { Text(option, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = if (on) palette.background else palette.text) }
                    }
                }
            }
            when (tab) {
                "Clips", "Saved" -> {
                    val posts = (if (tab == "Clips") state.clips else state.saved).mine()
                    if (posts.isEmpty()) item("empty") {
                        Box(Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
                            if (state.loading) MPSpinner()
                            else Empty(if (tab == "Clips") "No clips yet. Tap + on Home to record your first one." else "Nothing saved yet. Tap the bookmark on any clip.")
                        }
                    }
                    // The same two cards as Listen. The clip playing here (else the first) is the
                    // big card; the rest are up-next cards with the feed's actions.
                    val loadedId = playback.currentPostId.takeIf { !player.isFeedPlayback }
                    val currentId = if (posts.any { it.id == loadedId }) loadedId else posts.firstOrNull()?.id
                    posts.forEachIndexed { order, stored ->
                        val post = live(stored)
                        val isCurrent = post.id == currentId
                        if (order > 0 && posts[order - 1].id == currentId) item(tab + "upnext") {
                            UpNext(posts.size - order)
                        }
                        item(tab + post.id) {
                            val loaded = post.id == loadedId
                            MPListenCard(
                                post, isCurrent, player, isFollowing = true, showFollow = false, isHeard = false,
                                actions = mpFeedActions(post, feedVM, toasts, { it() }, onReplies, onZap) { state.more = post },
                                onPlay = { player.toggle(post.audioUrl, post.id) },
                                onSeek = { if (loaded) player.seekTo(it) else player.toggle(post.audioUrl, post.id) },
                                onProfile = {}, onFollow = {}, onExpand = { state.expanded = post; if (!loaded) player.toggle(post.audioUrl, post.id) },
                                onReply = { onReply(post) },
                                position = "%02d/%02d".format(order + 1, posts.size),
                                replies = if (isCurrent && post.commentsCount > 0) threads.loader(post) else null
                            )
                        }
                    }
                }
                "Drafts" -> {
                    if (vmState.drafts.isEmpty()) item("empty") { Empty("No drafts. If a clip can't be posted, you can save it here.", Modifier.padding(vertical = 24.dp)) }
                    items(vmState.drafts, key = { it.id }) { draft ->
                        val uri = Uri.fromFile(java.io.File(draft.filePath)).toString()
                        DraftRow(
                            draft, playing = playback.currentPostId == draft.id && playback.isPlaying, current = playback.currentPostId == draft.id,
                            posting = vmState.publishingDraftId == draft.id, onPlay = { player.toggle(uri, draft.id) },
                            onPost = { vm.publishDraft(draft.id) { message, ok -> toasts.show(message, if (ok) ToastType.Success else ToastType.Error); if (ok) scope.launch { load() } } },
                            onDelete = { if (vm.deleteDraft(draft.id)) toasts.show("Draft deleted", ToastType.Info) else toasts.show("The draft couldn't be deleted. Try again", ToastType.Error) }
                        )
                    }
                }
            }
        }
    }
}

/**
 * The feed's six actions (like, replies, repost, zap, save, share) for a clip shown outside
 * the feed, so it looks and works the same on Profile and a person's page as on Listen.
 */
fun mpFeedActions(
    post: AudioPost, feedVM: FeedViewModel, toasts: net.minipod.android.presentation.components.ToastStore,
    requireLogin: (() -> Unit) -> Unit, onReplies: (AudioPost) -> Unit, onZap: (AudioPost) -> Unit, onShare: () -> Unit
) = listOf(
    MPAction("like", MPIcons.like, MPIcons.liked, post.likes, post.isLiked, "Like, ${post.likes}") { requireLogin { feedVM.track(post); feedVM.toggleLike(post.id) } },
    MPAction("replies", MPIcons.reply, MPIcons.replyOn, post.commentsCount, false, "Voice replies, ${post.commentsCount}") { onReplies(post) },
    MPAction("repost", MPIcons.repost, null, post.reposts, post.isReposted, "Repost, ${post.reposts}") { requireLogin { feedVM.track(post); feedVM.toggleRepost(post.id) } },
    MPAction("zap", MPIcons.zap, MPIcons.zapped, post.zaps, post.isZapped, "Zap, ${post.zaps} sats") { requireLogin { feedVM.track(post); onZap(post) } },
    MPAction("save", MPIcons.save, MPIcons.saved, post.saves, post.isBookmarked, (if (post.isBookmarked) "Saved" else "Save") + ", ${post.saves}") {
        requireLogin {
            toasts.show(if (post.isBookmarked) "Removed from saved" else "Saved", ToastType.Success)
            feedVM.track(post); feedVM.toggleBookmark(post.id)
        }
    },
    MPAction("more", MPIcons.share, label = "Share and more", onClick = onShare)
)

private fun profileActions(post: AudioPost, inExpanded: Boolean, onReplies: (AudioPost) -> Unit, onReply: (AudioPost) -> Unit, onMore: () -> Unit) = buildList {
    add(MPAction("replies", MPIcons.reply, null, post.commentsCount, false, "Voice replies, ${post.commentsCount}") { onReplies(post) })
    // The full view has its own big reply button.
    if (!inExpanded) add(MPAction("reply", Icons.Outlined.MicNone, label = "Reply with your voice") { onReply(post) })
    add(MPAction("more", Icons.Outlined.MoreHoriz, label = "Share and more", onClick = onMore))
}

/** Everything that opens over the profile: a clip full screen, More, delete and the QR code. */
@Composable
fun MPProfileOverlays(state: MPProfileState, onReplies: (AudioPost) -> Unit, onReply: (AudioPost) -> Unit, onAddAccount: () -> Unit = {}) {
    val context = LocalContext.current
    val toasts = LocalToastStore.current
    val keyManager: KeyManager = koinInject()
    val relayPool: RelayPool = koinInject()
    val feedVM: FeedViewModel = koinViewModel()
    val player = feedVM.audioPlayer
    val playback by player.rememberPlaybackKeys()
    val scope = rememberCoroutineScope()
    val me by keyManager.publicKeyHex.collectAsState()
    fun withLink(post: AudioPost, action: (String) -> Unit) = mpWithLink(post, relayPool.activeRelayUrls, action)

    MPSheet(state.expanded, { state.expanded = null }) { shown ->
        val found = state.find(shown.id) ?: shown
        val post = found.copy(username = shown.username, avatarUrl = shown.avatarUrl)
        MPExpandedView(
            post, isCurrent = playback.currentPostId == post.id && !player.isFeedPlayback, player = player,
            actions = profileActions(post, true, onReplies, onReply) { state.more = post },
            onCollapse = { state.expanded = null }, onPlay = { player.toggle(post.audioUrl, post.id) },
            onSeek = { if (playback.currentPostId == post.id) player.seekTo(it) else player.toggle(post.audioUrl, post.id) },
            onProfile = { state.expanded = null }, onReply = { onReply(post) }, onTag = {}
        )
    }
    MPChoiceSheet(state.more, { state.more = null }, { it.title.ifBlank { "Voice note" } }, { null }) { post ->
        buildList {
            add(MPChoice("Share") { withLink(post) { mpShare(context, it) } })
            add(MPChoice("Copy link") { withLink(post) { mpCopy(context, it); toasts.show("Link copied", ToastType.Success) } })
            if (post.pubkey == me) add(MPChoice("Delete clip", destructive = true) { state.deleting = post })
        }
    }
    MPChoiceSheet(
        state.deleting, { state.deleting = null }, { "Delete this clip?" },
        { "MiniPod asks every relay to remove it. Most do, but some may keep a copy." }
    ) { post ->
        listOf(MPChoice("Delete", destructive = true) {
            val signer = keyManager.makeSigner().getOrNull()
            if (signer == null) { toasts.show("Sign in again to delete this clip", ToastType.Error); return@MPChoice }
            scope.launch {
                val event = runCatching { NostrActions.deletion(listOf(post.id to (post.nostrEvent?.kind ?: 1222)), signer) }.getOrNull()
                if (event == null) { toasts.show("Couldn't delete this clip. Try again", ToastType.Error); return@launch }
                val confirmed = relayPool.publishConfirmed(event)
                MPDeletedClips.add(post.id)
                if (playback.currentPostId == post.id) player.stop()
                state.expanded = null
                state.remove(post.id)
                feedVM.clipWasHidden(post.id)
                toasts.show(if (confirmed) "Clip deleted" else "Deleted here. Some relays may keep a copy", if (confirmed) ToastType.Success else ToastType.Info)
            }
        })
    }
    MPSheet(true.takeIf { state.showQr }, { state.showQr = false }) {
        MPShareMePage(me) { state.showQr = false }
    }
    MPSheet(true.takeIf { state.showAccounts }, { state.showAccounts = false }) {
        MPAccountsSheet(onDone = { state.showAccounts = false }, onAdd = {
            state.showAccounts = false
            scope.launch { kotlinx.coroutines.delay(300); onAddAccount() }
        })
    }
}

/** Every account on this phone, a tick on the one in use, and "Add account". Mirrors iOS MPAccountsSheet. */
@Composable
fun MPAccountsSheet(onDone: () -> Unit, onAdd: () -> Unit) {
    val palette = LocalMPPalette.current
    val toasts = LocalToastStore.current
    val keyManager: KeyManager = koinInject()
    val profiles: ProfileService = koinInject()
    val cleaner: net.minipod.android.core.auth.SessionCleaner = koinInject()
    val accounts by keyManager.accountPubkeys.collectAsState()
    val me by keyManager.publicKeyHex.collectAsState()
    val scope = rememberCoroutineScope()
    var names by remember { mutableStateOf<Map<String, Pair<String, String?>>>(emptyMap()) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(accounts) {
        names = accounts.associateWith { pk ->
            val p = runCatching { profiles.fetchProfile(pk) }.getOrNull()
            (p?.displayNameOrName?.takeIf { it.isNotBlank() } ?: NostrName.shortNpub(pk)) to p?.picture?.ifBlank { null }
        }
    }
    fun nameOf(pk: String) = names[pk]?.first ?: NostrName.shortNpub(pk)

    Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Accounts", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = palette.text, modifier = Modifier.weight(1f))
            Text("Done", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.text,
                modifier = Modifier.heightIn(min = 44.dp).mpTap(label = "Done", onClick = onDone).padding(horizontal = 8.dp, vertical = 12.dp))
        }
        accounts.forEach { pk ->
            val current = pk == me
            Row(
                Modifier.fillMaxWidth().heightIn(min = 64.dp).mpTap(label = if (current) "${nameOf(pk)}, in use" else "Switch to ${nameOf(pk)}") {
                    if (current) { onDone(); return@mpTap }
                    if (busy) return@mpTap
                    busy = true
                    val who = nameOf(pk)
                    scope.launch {
                        cleaner.beforeSwitch()
                        val ok = keyManager.switchTo(pk)
                        busy = false
                        if (ok) { toasts.show("Switched to $who", ToastType.Success); onDone() }
                        else toasts.show("Couldn't open that account. Sign in to it again with Add account", ToastType.Error)
                    }
                }.padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                MPAvatar(nameOf(pk), names[pk]?.second, size = 44.dp)
                Column(Modifier.weight(1f)) {
                    Text(nameOf(pk), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(NostrName.shortNpub(pk), style = MPFont.meta, color = palette.secondaryText, maxLines = 1)
                }
                if (current) Icon(Icons.Filled.CheckCircle, null, tint = palette.accent, modifier = Modifier.size(24.dp))
            }
        }
        Row(
            Modifier.fillMaxWidth().heightIn(min = 64.dp).mpTap(label = "Add account", onClick = onAdd).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(Modifier.size(44.dp).clip(CircleShape).background(palette.glassFill), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.Add, null, tint = palette.text, modifier = Modifier.size(22.dp))
            }
            Text("Add account", fontSize = 16.sp, fontWeight = FontWeight.Medium, color = palette.text)
        }
        Text("Accounts stay signed in on this phone until you sign out of them in Settings.", fontSize = 12.5.sp, color = palette.secondaryText,
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp))
    }
}

// Shared with other people's profiles (MPWhoPage), so the two pages always look the same.

/** The @name or short key under the name. A tap copies the public key, or on your own page the link that
 *  invites people to talk with you (your key is in Settings). */
@Composable
internal fun MPProfileHandle(pubkey: String, nip05: String?) {
    val palette = LocalMPPalette.current
    val context = LocalContext.current
    val toasts = LocalToastStore.current
    val npub = remember(pubkey) { runCatching { Nip19.encodeNpub(pubkey) }.getOrDefault(pubkey) }
    val keyManager: net.minipod.android.core.auth.KeyManager = koinInject()
    val mine = keyManager.publicKeyHex.collectAsState().value == pubkey
    val scope = rememberCoroutineScope()
    val address = nip05?.takeIf { it.isNotBlank() }
    val handle = address?.let { "@" + it.replace("_@", "") } ?: NostrName.shortNpub(pubkey)
    // Shown once the domain in the address confirms it; anyone can type any address in their profile.
    val client: okhttp3.OkHttpClient = koinInject()
    val verified by produceState(false, address, pubkey) {
        value = false
        if (address != null) value = net.minipod.android.core.nostr.nips.Nip05.belongs(address, pubkey, client)
    }
    Row(
        Modifier.heightIn(min = 30.dp).mpTap(label = "$handle. Copy ${if (mine) "your invite link" else "public key"}") {
            if (mine) scope.launch { mpCopy(context, net.minipod.android.core.ShortLinks.person(pubkey)); toasts.show("Invite link copied", ToastType.Success) }
            else { mpCopy(context, npub); toasts.show("Public key copied", ToastType.Success) }
        },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        if (verified) Icon(Icons.Filled.Verified, null, tint = palette.secondaryText, modifier = Modifier.size(15.dp))
        Text(handle, style = MPFont.meta, color = palette.secondaryText, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, modifier = Modifier.weight(1f, fill = false))
        Icon(Icons.Outlined.ContentCopy, null, tint = palette.secondaryText, modifier = Modifier.size(14.dp))
    }
}

/** Clips, followers and following. A tap on the last two opens the list (true: followers).
 *  A count that couldn't be found (null) shows as a dash, never as a wrong 0. */
@Composable
internal fun MPProfileStats(clips: Int, followers: Int?, following: Int?, onPeople: (Boolean) -> Unit) {
    val palette = LocalMPPalette.current
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Stat(clips, "Clips", Modifier.weight(1f))
        Box(Modifier.width(1.dp).height(30.dp).background(palette.rim))
        Stat(followers, "Followers", Modifier.weight(1f)) { onPeople(true) }
        Box(Modifier.width(1.dp).height(30.dp).background(palette.rim))
        Stat(following, "Following", Modifier.weight(1f)) { onPeople(false) }
    }
}

@Composable
private fun Stat(value: Int?, label: String, modifier: Modifier, onClick: (() -> Unit)? = null) {
    val palette = LocalMPPalette.current
    Column((if (onClick != null) modifier.mpTap(label = label, onClick = onClick) else modifier).semantics(mergeDescendants = true) { }, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(value?.let { mpShortCount(it) } ?: "–", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = palette.text)
        // Labels in mono, like a readout.
        Text(label.uppercase(), fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            letterSpacing = 1.sp, color = palette.secondaryText)
    }
}

@Composable
private fun Empty(text: String, modifier: Modifier = Modifier) {
    Text(text, fontSize = 15.sp, color = LocalMPPalette.current.secondaryText, textAlign = TextAlign.Center, modifier = modifier.fillMaxWidth())
}

@Composable
private fun DraftRow(draft: RecordingDraft, playing: Boolean, current: Boolean, posting: Boolean, onPlay: () -> Unit, onPost: () -> Unit, onDelete: () -> Unit) {
    val palette = LocalMPPalette.current
    Row(Modifier.fillMaxWidth().padding(start = 4.dp).mpCard(current).padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        MPPlayButton(playing, current, onClick = onPlay)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(draft.title.ifBlank { "Untitled draft" }, style = MPFont.cardTitle, color = palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                mpClock(draft.durationSeconds) + " · " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(draft.createdAtMillis)),
                style = MPFont.meta, color = palette.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
        if (posting) MPSpinner(size = 20.dp)
        else Box(Modifier.heightIn(min = 36.dp).clip(CircleShape).background(palette.accent).mpTap(onClick = onPost).padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
            Text("Post", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = palette.onAccent)
        }
        Box(Modifier.size(40.dp).mpTap(enabled = !posting, label = "Delete draft", onClick = onDelete), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.DeleteOutline, null, tint = palette.secondaryText, modifier = Modifier.size(19.dp))
        }
    }
}
