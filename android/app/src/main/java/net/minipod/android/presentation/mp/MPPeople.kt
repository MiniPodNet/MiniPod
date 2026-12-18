package net.minipod.android.presentation.mp

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import net.minipod.android.core.nostr.ClipLink
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.outlined.MailOutline
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.NotificationsNone
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import net.minipod.android.core.auth.KeyManager
import net.minipod.android.core.nostr.ContactListManager
import net.minipod.android.core.nostr.MPDeletedClips
import net.minipod.android.core.nostr.MPReportedClips
import net.minipod.android.core.nostr.MiniPicksConfig
import net.minipod.android.core.nostr.NostrActions
import net.minipod.android.core.nostr.NostrEvent
import net.minipod.android.core.nostr.NostrFilter
import net.minipod.android.core.nostr.NostrKind
import net.minipod.android.core.nostr.NostrName
import net.minipod.android.core.nostr.RelayPool
import net.minipod.android.core.services.BlockList
import net.minipod.android.core.services.FeedService
import net.minipod.android.core.services.ProfileService
import net.minipod.android.core.services.ReactionsService
import net.minipod.android.domain.models.AudioPost
import net.minipod.android.domain.models.UserProfile
import net.minipod.android.presentation.components.LocalToastStore
import net.minipod.android.presentation.components.ToastType
import net.minipod.android.presentation.feed.FeedViewModel
import net.minipod.android.presentation.search.SearchViewModel
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import java.util.UUID

// Someone's profile, reporting, search and notifications. Mirrors iOS MPWhoView, MPReportSheet,
// MPSearchView and MPNotificationsView.

@Composable
fun Modifier.mpRow(radius: Int = 18): Modifier {
    val palette = LocalMPPalette.current
    val shape = RoundedCornerShape(radius.dp)
    return clip(shape).background(Brush.verticalGradient(listOf(palette.cardTop, palette.cardBottom))).border(1.dp, palette.rim, shape)
}

fun AudioPost.withStats(s: ReactionsService.EngagementStats?): AudioPost =
    if (s == null) this else copy(
        likes = s.likes, reposts = s.reposts, zaps = s.zapSats, saves = s.saves, commentsCount = s.comments,
        isLiked = s.viewerLiked, isReposted = s.viewerReposted, isZapped = s.viewerZapped
    )

// region Someone's profile

@Composable
fun MPWhoPage(
    person: MPPerson, onSignIn: () -> Unit, onReport: (MPReportTarget) -> Unit, onClose: () -> Unit,
    onReplies: (AudioPost) -> Unit = {}, onReply: (AudioPost) -> Unit = {}, onZap: (AudioPost) -> Unit = {},
    /** Opens their followers (true) or the people they follow (false). */
    onPeople: (Boolean) -> Unit = {}
) {
    val palette = LocalMPPalette.current
    val toasts = LocalToastStore.current
    val context = LocalContext.current
    val keyManager: KeyManager = koinInject()
    val contacts: ContactListManager = koinInject()
    val blockList: BlockList = koinInject()
    val profiles: ProfileService = koinInject()
    val feedService: FeedService = koinInject()
    val reactions: ReactionsService = koinInject()
    val relayPool: RelayPool = koinInject()
    val feedVM: FeedViewModel = koinViewModel()
    val player = rememberAuxPlayer()
    val playback by player.rememberPlaybackKeys()
    val follows by contacts.followedPubkeys.collectAsState()
    val privateFollows by contacts.privateFollows.collectAsState()
    val blocked by blockList.blocked.collectAsState()
    val me by keyManager.publicKeyHex.collectAsState()
    val pubkey = person.pubkey
    var profile by remember(pubkey) { mutableStateOf<UserProfile?>(null) }
    var followers by remember(pubkey) { mutableStateOf(0) }
    var followingCount by remember(pubkey) { mutableStateOf(0) }
    var showQr by remember { mutableStateOf(false) }
    var posts by remember(pubkey) { mutableStateOf<List<AudioPost>>(emptyList()) }
    var loading by remember(pubkey) { mutableStateOf(true) }
    var menu by remember { mutableStateOf(false) }
    var confirmBlock by remember { mutableStateOf<String?>(null) }
    val outside by feedVM.outsidePosts.collectAsState()
    val feedState by feedVM.uiState.collectAsState()
    val threads = rememberThreadStore(me ?: "")
    fun requireLogin(action: () -> Unit) { if (keyManager.isLoggedIn.value) action() else onSignIn() }

    LaunchedEffect(pubkey) {
        launch { profile = profiles.cachedProfiles(listOf(pubkey))[pubkey]; profile = runCatching { profiles.fetchProfile(pubkey) }.getOrNull() ?: profile }
        launch {
            runCatching { profiles.fetchUserStats(pubkey) }.getOrNull()?.let { followers = it.followersCount; followingCount = it.followingCount }
                ?: runCatching { profiles.fetchFollowList(pubkey) }.getOrNull()?.let { followingCount = it.size }
        }
        posts = runCatching { feedService.fetchUserPosts(pubkey, 40) }.getOrElse { emptyList() }
            .filterNot { MPDeletedClips.contains(it.id) || MPReportedClips.contains(it.id) }
        // If the relays give nothing back, show the clips of theirs the feed already has.
        if (posts.isEmpty()) posts = feedVM.uiState.value.posts.filter { it.pubkey == pubkey }
        loading = false
        val stats = runCatching { reactions.fetchEngagementStats(posts.map { it.id }, me) }.getOrElse { emptyMap() }
        posts = posts.map { it.withStats(stats[it.id]) }
        posts.forEach(feedVM::track)
    }

    val name = profile?.let { p -> p.displayName.ifBlank { p.name }.ifBlank { null } } ?: person.name
    val isMe = pubkey == me
    val isCurator = pubkey == MiniPicksConfig.OWNER_PUBKEY
    val isBlocked = pubkey in blocked
    val following = pubkey in follows
    val bio = profile?.about?.trim()?.takeIf { it.isNotEmpty() } ?: if (isCurator) "Short audio stories from online discussions" else null

    Box(Modifier.fillMaxSize()) {
        MPSheetPage("", trailing = "Done", onTrailing = onClose) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 60.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        MPAvatar(name, profile?.picture?.ifBlank { null } ?: person.avatar, size = 64.dp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(name, fontSize = 21.sp, fontWeight = FontWeight.Bold, color = palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() })
                            MPProfileHandle(pubkey, profile?.nip05)
                        }
                    }
                }
                if (bio != null) item { Text(bio, fontSize = 15.sp, color = palette.text, maxLines = 4, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 2.dp)) }
                // The same row of buttons as your own profile, with Follow where yours has Edit.
                item {
                    val privately = pubkey in privateFollows
                    val canFollow = !isMe && !isCurator
                    val couldNot = { toasts.show("Couldn't load your follows. Try again", ToastType.Error) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (canFollow && following) MPGlassButton("Following", Modifier.weight(1.25f), if (privately) Icons.Outlined.Lock else null, 38.dp, 14, FontWeight.SemiBold) { contacts.toggle(pubkey) { couldNot() } }
                        else if (canFollow) Box(
                            Modifier.weight(1.25f).height(38.dp).clip(CircleShape).background(palette.text)
                                .mpTap(label = "Follow $name") { requireLogin { contacts.toggle(pubkey) { couldNot() } } },
                            contentAlignment = Alignment.Center
                        ) { Text("Follow", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = palette.background) }
                        MPGlassButton("Share", Modifier.weight(1f), null, 38.dp, 14, FontWeight.SemiBold) { player.pause(); showQr = true }
                        // Private follows: in your Following feed, but not on your public list.
                        if (canFollow && !following && me.isNotEmpty()) MPGlassButton(
                            "Private", Modifier.weight(1.25f).semantics { contentDescription = "Follow $name privately. Only you can see it" }, Icons.Outlined.Lock, 38.dp, 14, FontWeight.SemiBold
                        ) {
                            contacts.followPrivately(pubkey) { couldNot() }
                            toasts.show("Following $name privately. Only you can see it", ToastType.Success)
                        }
                    }
                }
                item { MPProfileStats(posts.size, followers.takeIf { it > 0 }, followingCount.takeIf { it > 0 }, onPeople) }
                if (posts.isEmpty()) item {
                    Box(Modifier.fillMaxWidth().padding(top = 20.dp), contentAlignment = Alignment.Center) {
                        if (loading) MPSpinner() else Text("No clips yet.", fontSize = 15.sp, color = palette.secondaryText)
                    }
                }
                // The same cards as Listen, with the feed's six actions.
                val loadedId = playback.currentPostId
                val currentId = if (posts.any { it.id == loadedId }) loadedId else posts.firstOrNull()?.id
                posts.forEachIndexed { order, stored ->
                    val post = (outside[stored.id] ?: feedState.posts.firstOrNull { it.id == stored.id } ?: stored)
                        // Clips come back named by npub; this page knows the person's name and face.
                        .copy(username = name, avatarUrl = profile?.picture?.ifBlank { null } ?: person.avatar ?: stored.avatarUrl)
                    val isCurrent = post.id == currentId
                    if (order > 0 && posts[order - 1].id == currentId) item("upnext") { UpNext(posts.size - order) }
                    item(post.id) {
                        val loaded = post.id == loadedId
                        MPListenCard(
                            post, isCurrent, player, isFollowing = true, showFollow = false, isHeard = false,
                            actions = mpFeedActions(post, feedVM, toasts, ::requireLogin, onReplies, onZap) {
                                mpShare(context, ClipLink.url(post.id, relayPool.activeRelayUrls, post.pubkey, post.nostrEvent?.kind))
                            },
                            onPlay = { feedVM.audioPlayer.pause(); player.toggle(post.audioUrl, post.id) },
                            onSeek = { if (loaded) player.seekTo(it) else { feedVM.audioPlayer.pause(); player.toggle(post.audioUrl, post.id) } },
                            onProfile = {}, onFollow = {}, onExpand = { if (!loaded) { feedVM.audioPlayer.pause(); player.toggle(post.audioUrl, post.id) } },
                            onReply = { requireLogin { onReply(post) } },
                            position = "%02d/%02d".format(order + 1, posts.size),
                            replies = if (isCurrent && post.commentsCount > 0) threads.loader(post) else null
                        )
                    }
                }
            }
        }
        if (!isMe) Box(Modifier.statusBarsPadding().padding(start = 12.dp, top = 6.dp)) {
            Box(Modifier.size(44.dp).mpTap(label = "Block or report") { menu = !menu }, contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.MoreHoriz, null, tint = palette.text)
            }
        }
        if (menu) {
            BackHandler { menu = false }
            Box(Modifier.fillMaxSize().mpTap { menu = false })
            MPDropdownMenu(
                listOf(
                    if (isBlocked) MPMenuItem("Unblock") { menu = false; blockList.unblock(pubkey) }
                    else MPMenuItem("Block", destructive = true) { menu = false; confirmBlock = name },
                    MPMenuItem("Report", destructive = true) { menu = false; player.pause(); onReport(MPReportTarget(pubkey, name, null)) }
                ), Modifier.statusBarsPadding().padding(start = 16.dp, top = 52.dp), width = 200.dp
            )
        }
        MPSheet(true.takeIf { showQr }, { showQr = false }) {
            val npub = remember(pubkey) { runCatching { net.minipod.android.core.nostr.nips.Nip19.encodeNpub(pubkey) }.getOrDefault(pubkey) }
            net.minipod.android.presentation.profile.QRCodeSheet(npub, name, title = if (isMe) "My Nostr ID" else "Share profile") { showQr = false }
        }
        MPChoiceSheet(confirmBlock, { confirmBlock = null }, { "Block $it?" }, { "You won't hear their clips anymore." }) {
            listOf(MPChoice("Block", destructive = true) { player.stop(); blockList.block(pubkey); toasts.show("Blocked $name", ToastType.Info); onClose() })
        }
    }
}

// endregion

// region Report

private const val REPORT_EMAIL = "info@minipod.net"

@Composable
fun MPReportPage(target: MPReportTarget, onDone: () -> Unit, onReported: () -> Unit) {
    val palette = LocalMPPalette.current
    val context = LocalContext.current
    val toasts = LocalToastStore.current
    val keyManager: KeyManager = koinInject()
    val relayPool: RelayPool = koinInject()
    val blockList: BlockList = koinInject()
    val feedVM: FeedViewModel = koinViewModel()
    val signedIn by keyManager.isLoggedIn.collectAsState()
    var reason by remember(target) { mutableStateOf<NostrActions.ReportReason?>(null) }
    val isClip = target.eventId != null
    // Outlives this sheet: the report is sent after it closes.
    val scope = remember { kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main) }

    fun hide() {
        if (target.eventId != null) MPReportedClips.add(target.eventId) else blockList.block(target.pubkey)
        onReported()
        onDone()
    }
    fun submit() {
        val why = reason ?: return
        val signer = if (signedIn) keyManager.makeSigner().getOrNull() else null
        val done = if (isClip) "hidden" else "blocked"
        hide()
        if (!signedIn) { toasts.show(if (isClip) "Clip hidden" else "Blocked ${target.name}", ToastType.Info); return }
        scope.launch {
            val sent = signer != null && runCatching {
                relayPool.publishConfirmed(NostrActions.report(target.pubkey, target.eventId, why, signer))
            }.getOrDefault(false)
            toasts.show(if (sent) "Reported and $done" else "It's $done, but the report didn't reach any relay", if (sent) ToastType.Success else ToastType.Error)
        }
    }
    fun email() {
        hide()
        val subject = "Report: ${target.pubkey.take(16)}"
        val body = listOfNotNull(
            "I would like to report this ${if (isClip) "clip" else "user"}.", "", reason?.let { "Reason: ${it.title}" },
            "User pubkey: ${target.pubkey}", target.eventId?.let { "Clip id: $it" }
        ).joinToString("\n")
        val uri = Uri.parse("mailto:$REPORT_EMAIL?subject=${Uri.encode(subject)}&body=${Uri.encode(body)}")
        if (runCatching { context.startActivity(Intent(Intent.ACTION_SENDTO, uri)) }.isFailure) {
            mpCopy(context, "To: $REPORT_EMAIL\nSubject: $subject\n\n$body")
            toasts.show("No email app. Report copied; send it to $REPORT_EMAIL", ToastType.Info)
        }
    }

    MPSheetPage(if (isClip) "Report clip" else "Report ${target.name}", trailing = "Cancel", onTrailing = onDone) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Column(Modifier.fillMaxWidth().mpPanel(20.dp)) {
                NostrActions.ReportReason.entries.forEachIndexed { i, option ->
                    if (i > 0) MPDivider(Modifier.padding(start = 14.dp))
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 50.dp).semantics { selected = reason == option }.mpTap { reason = option }.padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(option.title, fontSize = 16.sp, color = palette.text, modifier = Modifier.weight(1f))
                        Icon(if (reason == option) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked, null, tint = if (reason == option) palette.accent else palette.secondaryText, modifier = Modifier.size(22.dp))
                    }
                }
            }
            val first = if (isClip) "The clip is hidden for you straight away." else "This person is blocked for you straight away."
            Text(
                first + if (signedIn) " The report is public on Nostr and shows your account. To keep it private, email MiniPod."
                else " You're signed out, so no report is published. You can email MiniPod instead.",
                fontSize = 14.sp, color = palette.secondaryText, modifier = Modifier.padding(horizontal = 4.dp)
            )
            val title = if (!signedIn) (if (isClip) "Hide clip" else "Block") else if (isClip) "Report and hide" else "Report and block"
            MPPrimaryButton(title, enabled = reason != null, height = 52.dp, onClick = ::submit)
            MPGlassButton("Email MiniPod privately", Modifier.fillMaxWidth(), Icons.Outlined.MailOutline, 46.dp, 15, FontWeight.SemiBold, onClick = ::email)
        }
    }
}

// endregion

// region Search

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MPSearchScreen(loadedPosts: List<AudioPost>, onCancel: () -> Unit, onTopic: (String) -> Unit, onPerson: (MPPerson) -> Unit, onClip: (AudioPost) -> Unit) {
    val palette = LocalMPPalette.current
    val vm: SearchViewModel = koinViewModel(key = "mp-search")
    val state by vm.uiState.collectAsState()
    val keyboard = LocalSoftwareKeyboardController.current
    val profiles: ProfileService = koinInject()
    val reactions: ReactionsService = koinInject()
    val focus = remember { FocusRequester() }
    // Opening something puts the keyboard away.
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val openPerson: (MPPerson) -> Unit = { focusManager.clearFocus(); onPerson(it) }
    var authors by remember { mutableStateOf<Map<String, UserProfile>>(emptyMap()) }
    var stats by remember { mutableStateOf<Map<String, ReactionsService.EngagementStats>>(emptyMap()) }
    BackHandler(onBack = onCancel)
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    LaunchedEffect(state.audioPosts.map { it.pubkey }) {
        val missing = state.audioPosts.map { it.pubkey }.distinct().filter { it !in authors }
        if (missing.isNotEmpty()) authors = authors + runCatching { profiles.fetchProfiles(missing) }.getOrElse { emptyMap() }
    }
    LaunchedEffect(state.audioPosts.map { it.id }) {
        val missing = state.audioPosts.take(10).map { it.id }.filter { it !in stats }
        if (missing.isNotEmpty()) stats = stats + runCatching { reactions.fetchEngagementStats(missing) }.getOrElse { emptyMap() }
    }

    val query = state.query.trim().lowercase().replace("#", "")
    val blockList: BlockList = koinInject()
    val blocked by blockList.blocked.collectAsState()
    fun shows(p: AudioPost) = p.pubkey !in blocked && !MPReportedClips.contains(p.id) && !MPDeletedClips.contains(p.id)
    val people = remember(loadedPosts, blocked) { loadedPosts.filter { it.pubkey !in blocked }.distinctBy { it.pubkey } }
    fun person(p: AudioPost) = MPPerson(p.pubkey, p.username, p.avatarUrl)

    Column(Modifier.fillMaxSize().background(palette.background).statusBarsPadding().imePadding().padding(horizontal = 16.dp)) {
        Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.weight(1f).mpGlass(CircleShape).padding(horizontal = 14.dp)) {
                MPTextField(
                    state.query, vm::updateQuery, "Names, npub, #hashtags, topics", Modifier.focusRequester(focus), minHeight = 46, panel = false,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { keyboard?.hide(); vm.submitSearch() }),
                    leading = { Icon(Icons.Outlined.Search, null, tint = palette.secondaryText, modifier = Modifier.size(20.dp)) },
                    trailing = {
                        if (state.query.isNotEmpty()) Box(Modifier.size(32.dp).mpTap(label = "Clear search") { vm.clear() }, contentAlignment = Alignment.Center) {
                            Icon(Icons.Filled.Cancel, null, tint = palette.secondaryText, modifier = Modifier.size(20.dp))
                        }
                    }
                )
            }
            MPTextButton("Cancel", onClick = onCancel)
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 14.dp, bottom = 60.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (query.isEmpty()) {
                item { SearchHeader("Topics") }
                item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        MPClipFilters.topicList.forEach { (name, _) -> MPChip(name, false) { onTopic(name) } }
                    }
                }
                if (people.isNotEmpty()) item { SearchHeader("People") }
                items(people.take(4), key = { "p" + it.pubkey }) { p -> SearchRow(p.username, p.avatarUrl, NostrName.shortNpub(p.pubkey)) { openPerson(person(p)) } }
                return@LazyColumn
            }
            val localPeople = people.filter { it.username.lowercase().contains(query) }
            val found = state.profiles.filter { u -> u.pubkeyHex !in blocked && localPeople.none { it.pubkey == u.pubkeyHex } }
            val topics = MPClipFilters.topicList.flatMap { listOf(it.first) + it.second }.filter { it.lowercase().contains(query) }
            val localClips = loadedPosts.filter(::shows).filter { (it.title + " " + it.username + " " + it.tags.joinToString(" ")).lowercase().contains(query) }
            val remoteClips = state.audioPosts.filter(::shows).filter { r -> localClips.none { it.id == r.id } }
            if (localPeople.isNotEmpty() || found.isNotEmpty()) {
                item { SearchHeader("People") }
                items(localPeople.take(4), key = { "p" + it.pubkey }) { p -> SearchRow(p.username, p.avatarUrl, NostrName.shortNpub(p.pubkey)) { openPerson(person(p)) } }
                items(found.take(6), key = { "u" + it.pubkeyHex }) { u ->
                    SearchRow(u.displayNameOrName, u.picture.ifBlank { null }, u.nip05.ifBlank { NostrName.shortNpub(u.pubkeyHex) }) {
                        openPerson(MPPerson(u.pubkeyHex, u.displayNameOrName, u.picture.ifBlank { null }))
                    }
                }
            }
            val canTag = !query.contains(' ') && !query.startsWith("npub") && !state.query.startsWith("#")
            if (topics.isNotEmpty() || canTag) {
                item { SearchHeader("Topics and hashtags") }
                item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (canTag) MPChip("#$query", true) { vm.updateQuery("#$query"); vm.submitSearch() }
                        topics.forEach { name -> MPChip(name, false) { onTopic(name) } }
                    }
                }
            }
            if (localClips.isNotEmpty() || remoteClips.isNotEmpty()) {
                item { SearchHeader("Clips") }
                items(localClips.take(8) + remoteClips.take(10), key = { "c" + it.id }) { post ->
                    val author = authors[post.pubkey]
                    val name = author?.displayNameOrName ?: post.username
                    // Clips look like up-next cards here too.
                    MPClipRow(post.withStats(stats[post.id]), Modifier.padding(vertical = 3.dp), name = name, avatar = author?.picture?.ifBlank { null } ?: post.avatarUrl) { focusManager.clearFocus(); onClip(post.copy(username = name, avatarUrl = author?.picture?.ifBlank { null } ?: post.avatarUrl, lightningAddress = author?.lud16?.ifBlank { null } ?: post.lightningAddress)) }
                }
            }
            if (state.isSearching) item {
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
                    MPSpinner(size = 18.dp)
                    Text("Searching relays…", style = MPFont.meta, color = palette.secondaryText)
                }
            } else if (state.hasSearched && localPeople.isEmpty() && found.isEmpty() && topics.isEmpty() && localClips.isEmpty() && remoteClips.isEmpty()) item {
                Text("No results. Try another word.", fontSize = 15.sp, color = palette.secondaryText, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp))
            }
        }
    }
}

@Composable
private fun SearchHeader(text: String) = MPSectionLabel(text, Modifier.padding(start = 2.dp, top = 10.dp, bottom = 4.dp))

@Composable
private fun SearchRow(name: String, avatar: String?, meta: String, initial: String? = null, counts: AudioPost? = null, onClick: () -> Unit) {
    val palette = LocalMPPalette.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).mpRow().mpTap(onClick = onClick).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        MPAvatar(initial ?: name, avatar)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(name, style = MPFont.listenTitle, color = palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(meta, style = MPFont.meta, color = palette.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (counts != null) MPCounts(counts, Modifier.padding(top = 2.dp))
        }
    }
}

// endregion

// region Notifications

/** Likes, reposts, zaps and voice replies on your clips, read live from the relays. */
class MPNotifications(private val relayPool: RelayPool) {
    data class Item(val id: String, val actor: String, val icon: ImageVector, val text: String, val timestamp: Long)

    var items by mutableStateOf<List<Item>>(emptyList())
        private set
    var hasUnread by mutableStateOf(false)
        private set
    private var recipient = ""
    private var readIds = listOf<String>()

    private val readKey get() = "notifications.$recipient"

    private fun filter(pubkey: String) = NostrFilter(
        kinds = listOf(NostrKind.REACTION, NostrKind.REPOST, NostrKind.GENERIC_REPOST, NostrKind.ZAP_RECEIPT, NostrKind.VOICE_COMMENT, 1244),
        limit = LIMIT, p = listOf(pubkey)
    )

    suspend fun observe(pubkey: String) {
        if (recipient != pubkey) {
            recipient = pubkey
            readIds = if (pubkey.isEmpty()) emptyList() else MPStore.ids(readKey)
            items = emptyList()
            hasUnread = false
        }
        if (pubkey.isEmpty()) return
        val id = "notifications-${UUID.randomUUID().toString().take(8)}"
        val events = Channel<NostrEvent>(LIMIT * 2, kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
        relayPool.subscribe(id, listOf(filter(pubkey))) { events.trySend(it) }
        try { for (event in events) merge(listOf(event)) } finally { relayPool.unsubscribe(id) }
    }

    suspend fun refresh() {
        val pubkey = recipient
        if (pubkey.isEmpty()) return
        val events = relayPool.query(listOf(filter(pubkey)), 4_000, 0.8f)
        if (recipient == pubkey) merge(events)
    }

    fun markRead() {
        if (!hasUnread) return
        readIds = (items.map { it.id } + readIds).distinct().take(LIMIT * 4)
        MPStore.saveIds(readKey, readIds)
        hasUnread = false
    }

    private fun merge(events: List<NostrEvent>) {
        val all = (items + events.mapNotNull { item(it) }).distinctBy { it.id }
            .sortedWith(compareByDescending<Item> { it.timestamp }.thenBy { it.id }).take(LIMIT)
        if (all == items) return
        items = all
        val seen = readIds.toSet()
        hasUnread = all.any { it.id !in seen }
    }

    private fun item(event: NostrEvent): Item? {
        fun tag(name: String) = event.tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)
        if (event.tags.none { it.size >= 2 && it[0] == "p" && it[1] == recipient }) return null
        // Zap receipts are published by wallets; the uppercase P tag names the sender.
        val actor = if (event.kind == NostrKind.ZAP_RECEIPT) tag("P") ?: event.pubkey else event.pubkey
        if (actor == recipient) return null
        val (icon, text) = when (event.kind) {
            NostrKind.REACTION -> if (event.content == "-") return null else Icons.Filled.Favorite to "liked your clip"
            NostrKind.REPOST, NostrKind.GENERIC_REPOST -> Icons.Filled.Repeat to "reposted your clip"
            NostrKind.ZAP_RECEIPT -> Icons.Filled.Bolt to "zapped you"
            NostrKind.VOICE_COMMENT, 1244 -> Icons.Filled.Mic to "replied with their voice"
            else -> return null
        }
        return Item(event.id, actor, icon, text, event.created_at)
    }

    private companion object { const val LIMIT = 80 }
}

@Composable
fun rememberMPNotifications(): MPNotifications {
    val pool: RelayPool = koinInject()
    return remember { MPNotifications(pool) }
}

fun mpAge(timestamp: Long): String {
    val diff = System.currentTimeMillis() / 1000 - timestamp
    return when {
        diff < 60 -> "now"
        diff < 3600 -> "${diff / 60}m"
        diff < 86400 -> "${diff / 3600}h"
        else -> "${diff / 86400}d"
    }
}

@Composable
fun MPNotificationsPage(notifications: MPNotifications, onPerson: (MPPerson) -> Unit, onDone: () -> Unit) {
    val palette = LocalMPPalette.current
    val profiles: ProfileService = koinInject()
    val blockList: BlockList = koinInject()
    val blocked by blockList.blocked.collectAsState()
    var names by remember { mutableStateOf<Map<String, UserProfile>>(emptyMap()) }
    var loading by remember { mutableStateOf(true) }
    val shown = notifications.items.filter { it.actor !in blocked }
    LaunchedEffect(Unit) { notifications.refresh(); loading = false }
    LaunchedEffect(notifications.items) { notifications.markRead() }
    val actors = shown.map { it.actor }.distinct().sorted()
    LaunchedEffect(actors) {
        val missing = actors.filter { it !in names }
        if (missing.isNotEmpty()) names = names + runCatching { profiles.fetchProfiles(missing) }.getOrElse { emptyMap() }
    }
    MPSheetPage("Notifications", trailing = "Done", onTrailing = onDone) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 60.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (shown.isEmpty()) item {
                if (loading) Box(Modifier.fillMaxWidth().padding(top = 60.dp), contentAlignment = Alignment.Center) { MPSpinner() }
                else Column(Modifier.fillMaxWidth().padding(top = 70.dp, start = 30.dp, end = 30.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Outlined.NotificationsNone, null, tint = palette.icon, modifier = Modifier.size(34.dp))
                    Text("Nothing yet", style = MPFont.cardTitle, color = palette.text)
                    Text("Likes, reposts, zaps and voice replies on your clips show up here.", style = MPFont.meta, color = palette.secondaryText, textAlign = TextAlign.Center)
                }
            }
            items(shown, key = { it.id }) { item ->
                val person = names[item.actor]
                val name = person?.displayNameOrName ?: NostrName.shortNpub(item.actor)
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 60.dp).mpRow().mpTap { onPerson(MPPerson(item.actor, name, person?.picture?.ifBlank { null })) }.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box {
                        MPAvatar(name, person?.picture)
                        Box(Modifier.align(Alignment.BottomEnd).offset(4.dp, 4.dp).size(20.dp).clip(CircleShape).background(palette.accent), contentAlignment = Alignment.Center) {
                            Icon(item.icon, null, tint = palette.onAccent, modifier = Modifier.size(12.dp))
                        }
                    }
                    Text(
                        buildAnnotatedString { withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(name) }; append(" " + item.text) },
                        fontSize = 15.sp, color = palette.text, maxLines = 2, modifier = Modifier.weight(1f)
                    )
                    Text(mpAge(item.timestamp), style = MPFont.meta, color = palette.secondaryText)
                }
            }
        }
    }
}

// endregion

// region Followers and following

/** Whose list is open, and which half (followers or following). */
data class MPPeopleList(val pubkey: String, val name: String, val followers: Boolean)

@Composable
fun MPPeopleListPage(list: MPPeopleList, onPerson: (MPPerson) -> Unit, onDone: () -> Unit) {
    val palette = LocalMPPalette.current
    val profiles: ProfileService = koinInject()
    var showFollowers by remember(list) { mutableStateOf(list.followers) }
    var followers by remember(list.pubkey) { mutableStateOf<List<String>?>(null) }
    var following by remember(list.pubkey) { mutableStateOf<List<String>?>(null) }
    var names by remember(list.pubkey) { mutableStateOf<Map<String, UserProfile>>(emptyMap()) }

    suspend fun loadNames(keys: List<String>) {
        names = names + profiles.cachedProfiles(keys)
        keys.filter { it !in names }.chunked(100).forEach { part ->
            names = names + runCatching { profiles.fetchProfiles(part) }.getOrElse { emptyMap() }
        }
    }
    LaunchedEffect(list.pubkey, showFollowers) {
        if (showFollowers && followers == null) {
            followers = runCatching { profiles.fetchFollowers(list.pubkey, 300) }.getOrElse { emptyList() }
            loadNames(followers.orEmpty())
        } else if (!showFollowers && following == null) {
            following = runCatching { profiles.fetchFollowList(list.pubkey) }.getOrElse { emptyList() }
            loadNames(following.orEmpty())
        }
    }

    val loaded = if (showFollowers) followers else following
    // People with a name and picture first; accounts with no profile (often spam) go to the end.
    val shown = remember(loaded, names) {
        loaded?.sortedBy { key -> names[key]?.let { it.displayName.isBlank() && it.name.isBlank() } ?: true }
    }
    MPSheetPage(list.name, trailing = "Done", onTrailing = onDone) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 60.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item("tabs") {
                Row(Modifier.fillMaxWidth().mpPanel(50.dp).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf(true to "Followers", false to "Following").forEach { (isFollowers, label) ->
                        val on = showFollowers == isFollowers
                        Box(
                            Modifier.weight(1f).heightIn(min = 36.dp).clip(CircleShape).background(if (on) palette.text else androidx.compose.ui.graphics.Color.Transparent)
                                .semantics { selected = on }.mpTap { showFollowers = isFollowers }, contentAlignment = Alignment.Center
                        ) { Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = if (on) palette.background else palette.text) }
                    }
                }
            }
            when {
                shown == null -> item("loading") { Box(Modifier.fillMaxWidth().padding(top = 40.dp), contentAlignment = Alignment.Center) { MPSpinner() } }
                shown.isEmpty() -> item("empty") {
                    Text(if (showFollowers) "No followers found." else "Not following anyone yet.", fontSize = 15.sp, color = palette.secondaryText,
                        textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 40.dp))
                }
                else -> items(shown, key = { it }) { key ->
                    val p = names[key]
                    val name = p?.displayNameOrName?.ifBlank { null } ?: NostrName.shortNpub(key)
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 60.dp).mpRow().mpTap(label = name) { onPerson(MPPerson(key, name, p?.picture?.ifBlank { null })) }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        MPAvatar(name, p?.picture?.ifBlank { null }, size = 40.dp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            p?.nip05?.takeIf { it.isNotBlank() }?.let {
                                Text("@" + it.replace("_@", ""), style = MPFont.meta, color = palette.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }
}

// endregion
