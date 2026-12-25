package net.minipod.android.presentation.mp

import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Close
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.shape.RoundedCornerShape
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Share
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material.icons.outlined.Group
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MicNone
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.NotificationsNone
import androidx.compose.material.icons.outlined.PersonOutline
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Tag
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import net.minipod.android.core.auth.KeyManager
import net.minipod.android.core.nostr.ClipLink
import net.minipod.android.core.nostr.ContactListManager
import net.minipod.android.core.nostr.MiniPicksConfig
import net.minipod.android.core.nostr.NWCManager
import net.minipod.android.core.nostr.RelayPool
import net.minipod.android.core.services.BlockList
import net.minipod.android.domain.models.AudioPost
import net.minipod.android.presentation.components.LocalToastStore
import net.minipod.android.presentation.components.ToastType
import net.minipod.android.presentation.components.rememberHaptics
import net.minipod.android.presentation.feed.ClipSort
import net.minipod.android.presentation.feed.FeedFilter
import net.minipod.android.presentation.feed.FeedStatus
import net.minipod.android.presentation.feed.FeedUiState
import net.minipod.android.presentation.feed.FeedViewModel
import net.minipod.android.presentation.settings.SettingsViewModel
import net.minipod.android.ui.theme.ColorMode
import net.minipod.android.ui.theme.LocalAppColors
import net.minipod.android.ui.theme.LocalColorMode
import net.minipod.android.ui.theme.ThemeColors
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

// MiniPod: the whole app. Listen, Record and Profile with a floating bar, and everything that
// opens over them. Mirrors iOS ListenView.swift.

/** The old screens' colours, taken from the theme, for the few screens not rebuilt. */
private fun MPPalette.forOldScreens() = ThemeColors(
    accent = accent, accentBorder = rim, accentSurface = glassSelected, textPrimary = text, textSecondary = secondaryText,
    textMuted = secondaryText, borderBase = rim, cardBg = if (isLight) cardTop else androidx.compose.ui.graphics.Color(0xFF1A1A1C),
    appBg = background, dockBg = background, micButtonBg = accent, micButtonText = onAccent, progressFill = accent, isDark = !isLight
)

/** Who or what is being reported. */
data class MPReportTarget(val pubkey: String, val name: String, val eventId: String?)

/** Someone whose profile opens over the current screen. */
data class MPPerson(val pubkey: String, val name: String, val avatar: String?)

private val zapAmounts = listOf(21L, 100L, 500L, 1_000L, 5_000L, 21_000L)

@Composable
fun MPApp(settingsVM: SettingsViewModel) {
    val style = MPStore.style
    val palette = style.palette
    val activity = LocalContext.current as? Activity
    SideEffect {
        activity?.window?.let { window ->
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = style.isLight
                isAppearanceLightNavigationBars = style.isLight
            }
        }
    }
    CompositionLocalProvider(
        LocalMPPalette provides palette,
        LocalAppColors provides palette.forOldScreens(),
        LocalColorMode provides if (style.isLight) ColorMode.Light else ColorMode.Dark
    ) {
        MPRoot(settingsVM)
        net.minipod.android.presentation.components.ToastOverlay()
    }
}

@Composable
private fun MPRoot(settingsVM: SettingsViewModel) {
    val palette = LocalMPPalette.current
    val context = LocalContext.current
    val toasts = LocalToastStore.current
    val haptics = rememberHaptics()
    val feedVM: FeedViewModel = koinViewModel()
    val keyManager: KeyManager = koinInject()
    val contacts: ContactListManager = koinInject()
    val blockList: BlockList = koinInject()
    val nwc: NWCManager = koinInject()
    val relayPool: RelayPool = koinInject()

    val feed by feedVM.uiState.collectAsState()
    val signedIn by keyManager.isLoggedIn.collectAsState()
    val pubkey by keyManager.publicKeyHex.collectAsState()
    val follows by contacts.followedPubkeys.collectAsState()

    var tab by rememberSaveable { mutableStateOf("listen") }
    var openMenu by remember { mutableStateOf<String?>(null) }
    var menuPost by remember { mutableStateOf<AudioPost?>(null) }
    var zapPost by remember { mutableStateOf<AudioPost?>(null) }
    var person by remember { mutableStateOf<MPPerson?>(null) }
    var peopleList by remember { mutableStateOf<MPPeopleList?>(null) }
    var expandedId by remember { mutableStateOf<String?>(null) }
    /** A clip opened from search that isn't in the feed. */
    var loosePost by remember { mutableStateOf<AudioPost?>(null) }
    var expandDirection by remember { mutableIntStateOf(1) }
    var blockPost by remember { mutableStateOf<AudioPost?>(null) }
    var report by remember { mutableStateOf<MPReportTarget?>(null) }
    var showSearch by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showSignIn by remember { mutableStateOf(false) }
    // What the person tapped before signing in; it runs once they're in, so nothing is lost.
    var afterSignIn by remember { mutableStateOf<(() -> Unit)?>(null) }
    val signInScope = androidx.compose.runtime.rememberCoroutineScope()
    var showNotifications by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var filters by remember { mutableStateOf(MPClipFilters()) }
    var openThreadId by remember { mutableStateOf<String?>(null) }
    var allReplies by remember { mutableStateOf<AudioPost?>(null) }
    var replyTo by remember { mutableStateOf<AudioPost?>(null) }
    var barHidden by remember { mutableStateOf(false) }
    var lastUserScroll by remember { mutableLongStateOf(0L) }
    val threads = rememberThreadStore(pubkey)
    val replyPlayer = rememberAuxPlayer()
    val notifications = rememberMPNotifications()
    val profile = remember { MPProfileState() }
    // Speak → Chats: groups and private chats in one list ("chats"), or one of them open
    // ("private" / "groups"); null = no chat open. Drawn on the Listen layer, under the Speak switch.
    var listenMode by remember { mutableStateOf<String?>(null) }
    // "New clip", opened with the plus on Home. It covers the page the way search does.
    var showRecord by remember { mutableStateOf(false) }
    /** The maker of a clip whose link brought someone signed out: they follow them on joining. */
    var linkAuthor by remember { mutableStateOf<AudioPost?>(null) }
    /** An invite link that opened: its sheet. [actOnInvite]: they tapped Reply or Join before signing in. */
    var linkInvite by remember { mutableStateOf<net.minipod.android.core.InviteLink?>(null) }
    var actOnInvite by remember { mutableStateOf(false) }
    var showShareMe by remember { mutableStateOf(false) }
    val privateArea = rememberMPPrivateArea(pubkey, signedIn)
    LaunchedEffect(pubkey) { listenMode = null }
    // Notifications: who is signed in, alerts that arrive while open, and tapped alerts.
    var askPush by remember { mutableStateOf(false) }
    var resumeAfterTalk by remember { mutableStateOf(false) }
    LaunchedEffect(pubkey, signedIn) {
        val others = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { keyManager.localSigners() }
        net.minipod.android.core.push.PushNotifications.configure(
            if (signedIn) keyManager.makeSigner().getOrNull() else null, others, keyManager.accountPubkeys.value)
    }
    val pushNewNote by net.minipod.android.core.push.PushNotifications.newNote.collectAsState()
    LaunchedEffect(pushNewNote) { if (pushNewNote > 0) privateArea.refresh(force = true) }
    val pushOpenPrivate by net.minipod.android.core.push.PushNotifications.openPrivate.collectAsState()
    feedVM.mayStartByItself = {
        tab == "listen" && listenMode == null && !showRecord && !(signedIn && net.minipod.android.core.push.PushNotifications.openPrivate.value) &&
            net.minipod.android.core.nostr.AppLink.pending.value.let { it !is net.minipod.android.core.nostr.AppLink.Person && it !is net.minipod.android.core.nostr.AppLink.Invite && !(it is net.minipod.android.core.nostr.AppLink.Short && it.link.kind != net.minipod.android.core.ShortLink.Kind.Clip) }
    }
    LaunchedEffect(pushOpenPrivate, signedIn, pubkey) {
        if (pushOpenPrivate && signedIn) {
            // For another account on this phone: that one first. Once it's in use this runs again.
            val account = net.minipod.android.core.push.PushNotifications.openAccount
            net.minipod.android.core.push.PushNotifications.openAccount = null
            if (account != null && account != pubkey && account in keyManager.accountPubkeys.value && keyManager.switchTo(account)) {
                toasts.show("Switched to your other account", ToastType.Success)
                return@LaunchedEffect
            }
            net.minipod.android.core.push.PushNotifications.openPrivate.value = false
            privateArea.openPage(feedVM.audioPlayer)
            privateArea.store.markNewPeopleSeen(follows, privateArea.blocked)
            listenMode = "chats"; tab = "chats"
        }
    }
    privateArea.follows = follows
    privateArea.blocked = blockList.blocked.collectAsState().value
    // A group in Catch up: show the Groups tab while its notes play; all done: back to the feed.
    LaunchedEffect(privateArea.groupId, privateArea.peer, privateArea.catchingUp) {
        if (privateArea.catchingUp) { listenMode = if (privateArea.groupId != null) "groups" else "private"; tab = "chats" }
    }
    privateArea.onCaughtUp = { listenMode = "chats"; toasts.info("You're all caught up") }
    // "Sam sent you a note · Listen": shown on the feed instead of interrupting what's playing.
    var noteBanner by remember { mutableStateOf<net.minipod.android.core.nostr.nips.Nip17.Message?>(null) }
    val bannered = remember(pubkey) { mutableSetOf<String>() }
    val privateStore = privateArea.store
    LaunchedEffect(privateStore.messages) {
        val all = privateStore.messages
        if (bannered.isEmpty()) { bannered += all.map { it.id }; bannered += ""; return@LaunchedEffect }
        val now = System.currentTimeMillis() / 1000
        val chats = privateStore.chats(follows, privateArea.blocked).filter { it.peer !in privateStore.mutedPeers }
        val groups = privateStore.groups(follows, privateArea.blocked).filter { it.id !in privateStore.mutedGroups }
        val candidates = chats.flatMap { it.messages } + groups.flatMap { it.messages } +
            privateStore.friendsClips(privateArea.blocked).filter { it.sender !in privateStore.mutedPeers }
        val newest = candidates.filter { it.isVoiceNote && privateStore.isUnheard(it) && now - it.createdAt < 15 * 60 && it.id !in bannered }
            .maxByOrNull { it.createdAt }
        bannered += candidates.map { it.id }
        if (newest != null && listenMode == null) {
            noteBanner = newest
            kotlinx.coroutines.delay(9_000)
            if (noteBanner?.id == newest.id) noteBanner = null
        }
    }
    val privateBadge = privateArea.privateUnheard(follows, blockList)
    val groupBadge = privateArea.groupUnheard(follows, blockList)
        // The people who hear your Friends clips, and the clips friends shared: those play in Follow.
    val friendList: net.minipod.android.core.nostr.FriendList = koinInject()
    var showFriends by remember { mutableStateOf(false) }
    LaunchedEffect(pubkey, signedIn) { friendList.accountChanged() }
    LaunchedEffect(follows, friendList.friends, pubkey, privateArea.blocked) {
        privateStore.friendsAndFollows = follows + friendList.friends
        privateStore.blockedPeople = privateArea.blocked
        privateStore.loadProfiles(friendList.friends)
    }
    val friendPosts by remember(signedIn) {
        androidx.compose.runtime.derivedStateOf {
            if (!signedIn) emptyList() else privateStore.friendsClips(privateArea.blocked).map { m -> mpFriendPost(privateStore, m) }
        }
    }
    LaunchedEffect(friendPosts) {
        // Deleted while open: close it, as the clip is gone.
        val open = feedVM.uiState.value.posts.firstOrNull { it.id == expandedId }
        if (open?.isFriendsOnly == true && open.pubkey == privateStore.myPubkey && !open.staysIn(friendPosts)) { expandedId = null; loosePost = null }
        feedVM.showFriendClips(friendPosts)
    }
    feedVM.audioPlayer.friendAudio = { id ->
        val m = privateStore.messages.first { it.id == id }
        Uri.fromFile(privateStore.audioFile(m))
    }
    val newFriendsClips = if (signedIn) privateStore.friendsClips(privateArea.blocked).count(privateStore::isUnheard) else 0
    fun playFriendsClip(m: net.minipod.android.core.nostr.nips.Nip17.Message) {
        noteBanner = null
        feedVM.showFriendClips(friendPosts)
        if (listenMode != null) { privateArea.close(feedVM.audioPlayer); listenMode = null }
        tab = "listen"
        lastUserScroll = 0L
        feedVM.playFriendClip(m.id)
    }
    privateArea.onPlayFriendsClip = ::playFriendsClip
    val chatsUnheard = if (signedIn) privateBadge + groupBadge + newFriendsClips + privateStore.newPeopleCount(follows, privateArea.blocked) else 0
    val privatePage: @Composable (androidx.compose.ui.unit.Dp) -> Unit = { top ->
        MPPrivatePage(
            privateArea, listenMode ?: "private", top, feedVM.audioPlayer, follows,
            onPerson = { person = it }, onReport = { report = it }, onSignIn = { showSignIn = true }
        )
    }
    val heardIds = remember { MPStore.ids("heard").let { ids -> mutableStateMapOf<String, Boolean>().apply { ids.forEach { put(it, true) } } } }

    val signIn: (() -> Unit) -> Unit = { action -> afterSignIn = action; showSignIn = true }
    val requireLogin: (() -> Unit) -> Unit = { action -> if (keyManager.isLoggedIn.value) action() else signIn(action) }
    // The sign-in sheet closed: carry on with what was tapped, or forget it if they cancelled.
    fun closeSignIn() {
        showSignIn = false
        val action = afterSignIn
        afterSignIn = null
        // An invite link waits for sign-in; cancelling it forgets the link.
        if (!keyManager.isLoggedIn.value) { net.minipod.android.core.nostr.AppLink.pending.value = null; actOnInvite = false }
        if (keyManager.isLoggedIn.value && action != null) signInScope.launch { delay(300); action() }
    }
    fun withLink(post: AudioPost, action: (String) -> Unit) = mpWithLink(post, relayPool.activeRelayUrls, action)
    fun share(post: AudioPost) = withLink(post) { mpShare(context, it) }
    /** A public clip gets a public voice reply; a friend's clip is answered in your chat with them. */
    fun reply(post: AudioPost) {
        if (!post.isFriendsOnly) { requireLogin { replyTo = post }; return }
        val m = privateStore.messages.firstOrNull { it.id == post.id } ?: return
        if (m.sender == pubkey) return
        expandedId = null; loosePost = null
        privateArea.openChat(m.sender, feedVM.audioPlayer, autoplay = false)
        privateArea.replyTarget = m
        listenMode = "private"; tab = "chats"
    }
    fun openPerson(post: AudioPost) { person = MPPerson(post.pubkey, post.username, post.avatarUrl) }

    val feedService: net.minipod.android.core.services.FeedService = koinInject()
    /** Asks the link's maker to add you to their group; the group's row waits in Chats. */
    suspend fun askToJoin(invite: net.minipod.android.core.InviteLink) {
        val signer = privateArea.signer() ?: return
        runCatching { privateStore.askToJoin(invite, signer) }
            .onSuccess {
                toasts.show("Asked to join. You'll hear the group once ${privateStore.firstName(invite.from)} adds you.", ToastType.Success)
                privateArea.openPage(feedVM.audioPlayer); listenMode = "chats"; tab = "chats"
            }
            .onFailure { toasts.show("The request didn't reach them. Try again.", ToastType.Error) }
    }

    /**
     * A new account was just made from someone's link: they hear about it (asking to join a group says
     * it already), and their latest clip comes first on Home.
     */
    fun joined(link: net.minipod.android.core.nostr.AppLink?) {
        val me = keyManager.publicKeyHex.value
        privateStore.invites.newAccount = me
        val invite = (link as? net.minipod.android.core.nostr.AppLink.Invite)?.link
        val inviter = invite?.from ?: (link as? net.minipod.android.core.nostr.AppLink.Person)?.pubkey ?: return
        val signer = privateArea.signer()
        if (invite?.group == null && signer != null) signInScope.launch { privateStore.tellInviter(inviter, invite?.id, signer) }
        signInScope.launch {
            val post = runCatching { feedService.fetchUserPosts(inviter, 5).firstOrNull() }.getOrNull() ?: return@launch
            // Making the account loads the feed again: after that, or it would be replaced.
            var waited = 0
            do { delay(1_000); waited++ } while (waited < 20 && !(feedVM.firstLoadDone && feed.posts.isNotEmpty()))
            feedVM.placeOnTop(post)
        }
    }

    /** Once, after signing in or when Chats first opens: would they like to hear about new notes? */
    fun askAboutNotificationsOnce() {
        val push = net.minipod.android.core.push.PushNotifications
        if (!push.asked && !push.enabled && push.available) askPush = true
    }

    /** Chats: groups and private chats in one list. */
    fun openChats() {
        openMenu = null
        privateArea.openPage(feedVM.audioPlayer)
        privateStore.markNewPeopleSeen(follows, privateArea.blocked)
        listenMode = "chats"
        if (tab != "chats") tab = "chats"
        askAboutNotificationsOnce()
    }
    // After signing in here (not when MiniPod opens already signed in), unless they went on to
    // something else, like the recorder: Chats asks later then.
    var signInWasOpen by remember { mutableStateOf(false) }
    LaunchedEffect(showSignIn) {
        if (showSignIn) signInWasOpen = true
        else if (signInWasOpen) {
            signInWasOpen = false
            delay(1_500)
            if (keyManager.isLoggedIn.value && !showRecord && !showSearch && linkInvite == null) askAboutNotificationsOnce()
        }
    }
    val showsListenLayer = tab == "listen" || (tab == "chats" && listenMode != null)

    // A minipod.net link: /u/<npub> opens a private chat with that person (after sign-in);
    // /clip/<id> plays the clip. Handled after the account's chats have reset (LaunchedEffect(pubkey) above).
    val pendingLink by net.minipod.android.core.nostr.AppLink.pending.collectAsState()
    // An invite opened before there was an account, and MiniPod closed since: it opens again.
    LaunchedEffect(Unit) {
        privateStore.invites.pending?.let { net.minipod.android.core.nostr.AppLink.pending.compareAndSet(null, net.minipod.android.core.nostr.AppLink.Short(it)) }
    }
    LaunchedEffect(pendingLink, signedIn, pubkey) {
        val link = pendingLink ?: return@LaunchedEffect
        showSearch = false
        when (link) {
            is net.minipod.android.core.nostr.AppLink.Person -> {
                if (link.pubkey == pubkey && signedIn) { net.minipod.android.core.nostr.AppLink.pending.value = null; return@LaunchedEffect }
                if (!signedIn) {
                    if (feedVM.audioPlayer.isFeedPlayback) feedVM.audioPlayer.pause()
                    if (!showSignIn) signIn {}
                    return@LaunchedEffect
                }
                // Cleared last: clearing it restarts this effect, which would cancel the work below.
                delay(300)
                privateArea.openChat(link.pubkey, feedVM.audioPlayer)
                listenMode = "private"; tab = "chats"
                // Nothing has been said yet, so nothing else asks for their name.
                signInScope.launch { privateArea.store.loadProfiles(listOf(link.pubkey)) }
                net.minipod.android.core.nostr.AppLink.pending.value = null
            }
            is net.minipod.android.core.nostr.AppLink.Profile -> {
                if (feedVM.audioPlayer.isFeedPlayback) feedVM.audioPlayer.pause()
                // Their page finds the rest.
                person = MPPerson(link.pubkey, net.minipod.android.core.nostr.NostrName.shortNpub(link.pubkey), null)
                net.minipod.android.core.nostr.AppLink.pending.value = null
            }
            is net.minipod.android.core.nostr.AppLink.Short -> {
                val short = link.link
                // Kept until there's an account, in case MiniPod is closed before that.
                if (short.isPrivate) privateStore.invites.pending = short
                if (short.kind != net.minipod.android.core.ShortLink.Kind.Clip && feedVM.audioPlayer.isFeedPlayback) feedVM.audioPlayer.pause()
                val found = try {
                    when (short.kind) {
                        net.minipod.android.core.ShortLink.Kind.Clip -> net.minipod.android.core.nostr.AppLink.Clip(net.minipod.android.core.ShortLinks.openClip(short.code))
                        net.minipod.android.core.ShortLink.Kind.Person -> net.minipod.android.core.ShortLinks.openPerson(short.code).let { if (short.profile) net.minipod.android.core.nostr.AppLink.Profile(it) else net.minipod.android.core.nostr.AppLink.Person(it) }
                        else -> net.minipod.android.core.nostr.AppLink.Invite(net.minipod.android.core.ShortLinks.open(short))
                    }
                } catch (e: net.minipod.android.core.ShortLinks.Trouble) {
                    if (e !is net.minipod.android.core.ShortLinks.Trouble.Offline) privateStore.invites.pending = null
                    toasts.show(e.message ?: "Couldn't open the link", ToastType.Error)
                    null
                }
                // Another link may have been tapped meanwhile; that one wins.
                net.minipod.android.core.nostr.AppLink.pending.compareAndSet(link, found)
            }
            is net.minipod.android.core.nostr.AppLink.Invite -> {
                val invite = link.link
                if (signedIn) privateStore.invites.pending = null
                if (feedVM.audioPlayer.isFeedPlayback) feedVM.audioPlayer.pause()
                // Signed out: the invite first; its button makes a profile.
                if (!signedIn) { if (!showSignIn) linkInvite = invite; return@LaunchedEffect }
                delay(300)
                privateStore.openInvite(invite)
                val act = actOnInvite
                actOnInvite = false
                net.minipod.android.core.nostr.AppLink.pending.value = null
                if (act && invite.from != pubkey) {
                    // They already said what they wanted before making a profile.
                    linkInvite = null
                    if (invite.group != null) askToJoin(invite)
                    else { privateArea.openChat(invite.from, feedVM.audioPlayer, autoplay = false); listenMode = "private"; tab = "chats" }
                } else linkInvite = invite
            }
            is net.minipod.android.core.nostr.AppLink.Clip -> {
                // Plays in the cassette card on top of Home. Someone new who then joins follows its maker.
                expandedId = null; loosePost = null; showRecord = false
                if (listenMode != null) { privateArea.close(feedVM.audioPlayer); listenMode = null }
                tab = "listen"
                feed.posts.firstOrNull { it.id == link.id }?.let { post ->
                    net.minipod.android.core.nostr.AppLink.pending.value = null
                    if (!signedIn) linkAuthor = post
                    lastUserScroll = 0L; feedVM.play(link.id); return@LaunchedEffect
                }
                val post = runCatching { feedService.fetchPostsByIds(listOf(link.id)).firstOrNull() }.getOrNull()
                if (post == null) { net.minipod.android.core.nostr.AppLink.pending.value = null; toasts.show("Couldn't find this clip", ToastType.Error); return@LaunchedEffect }
                if (!signedIn) linkAuthor = post
                // On a first launch the feed's first load would replace it, so it waits for that.
                var waited = 0
                while (!feedVM.firstLoadDone && waited < 60) { delay(250); waited++ }
                lastUserScroll = 0L
                feedVM.insertPreviewPost(post)
                net.minipod.android.core.nostr.AppLink.pending.value = null
            }
        }
    }

    LaunchedEffect(filters) { feedVM.setFilters(filters) }
    LaunchedEffect(feedVM) { feedVM.bookmarkError.collect { toasts.show(it, ToastType.Error) } }
    LaunchedEffect(pubkey) { showNotifications = false; notifications.observe(pubkey) }
    LaunchedEffect(signedIn) { if (!signedIn && tab == "profile") tab = "listen" }
    // What came while Chats was open was seen there.
    androidx.compose.runtime.DisposableEffect(tab) {
        val was = tab
        onDispose { if (was == "chats") privateStore.markNewPeopleSeen(follows, privateArea.blocked) }
    }
    LaunchedEffect(tab) {
        openMenu = null; menuPost = null; barHidden = false
        if (tab == "listen" && listenMode != null) { privateArea.close(feedVM.audioPlayer); listenMode = null }
        if (tab == "chats" && listenMode == null) {
            if (keyManager.isLoggedIn.value) openChats() else { tab = "listen"; signIn { openChats() } }
        }
    }
    // One thing plays at a time: the feed, or a reply.
    LaunchedEffect(Unit) {
        snapshotFlow { 0 }.collect { feedVM.audioPlayer.state.collect { s -> if (s.isPlaying && replyPlayer.state.value.isPlaying) replyPlayer.pause() } }
    }
    LaunchedEffect(Unit) { replyPlayer.state.collect { s -> if (s.isPlaying && feedVM.audioPlayer.state.value.isPlaying) feedVM.audioPlayer.pause() } }
    // Heard once most of it has played.
    LaunchedEffect(Unit) {
        feedVM.audioPlayer.state.collect { s ->
            if (s.progress >= 0.9f && feedVM.audioPlayer.isFeedPlayback && s.currentPostId.isNotEmpty() && s.currentPostId !in heardIds) {
                heardIds[s.currentPostId] = true
                privateStore.messages.firstOrNull { it.id == s.currentPostId }?.let(privateStore::markHeard)
                MPStore.saveIds("heard", (MPStore.ids("heard") + s.currentPostId).takeLast(1000))
            }
        }
    }
    // The expanded view shows the playing clip; when it moves on, the view follows.
    var lastCurrentId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(feed.currentPost?.id) {
        val now = feed.currentPost?.id
        if (expandedId != null && expandedId == lastCurrentId && now != null && now != expandedId) { expandDirection = 1; expandedId = now }
        lastCurrentId = now
    }
    val suppress = replyTo != null
    LaunchedEffect(suppress) { feedVM.suppressAutoAdvance = suppress; if (suppress) { feedVM.audioPlayer.pause(); replyPlayer.pause() } }

    fun pageExpanded(step: Int) {
        val posts = feedVM.uiState.value.posts
        var i = posts.indexOfFirst { it.id == expandedId }
        if (i < 0) return
        do { i += step } while (i in posts.indices && !feedVM.isVisible(posts[i]))
        val target = posts.getOrNull(i)
        if (target == null) { if (step > 0) feedVM.loadMore(); return }
        haptics.light()
        expandDirection = step
        lastCurrentId = target.id
        expandedId = target.id
        feedVM.play(target.id)
    }

    fun actions(post: AudioPost, inExpanded: Boolean = false) = if (post.isFriendsOnly)
        privateStore.messages.firstOrNull { it.id == post.id }?.let { mpPrivateActions(privateArea, it, signInScope, toasts) }.orEmpty()
    else listOf(
        MPAction("like", MPIcons.like, MPIcons.liked, post.likes, post.isLiked, "Like, ${post.likes}") { requireLogin { feedVM.toggleLike(post.id) } },
        MPAction("replies", MPIcons.reply, MPIcons.replyOn, post.commentsCount, !inExpanded && openThreadId == post.id, "Voice replies, ${post.commentsCount}") {
            if (inExpanded) allReplies = post else openThreadId = if (openThreadId == post.id) null else post.id
        },
        MPAction("repost", MPIcons.repost, null, post.reposts, post.isReposted, "Repost, ${post.reposts}") { requireLogin { feedVM.toggleRepost(post.id) } },
        MPAction("zap", MPIcons.zap, MPIcons.zapped, post.zaps, post.isZapped, "Zap, ${post.zaps} sats") { requireLogin { zapPost = post } },
        MPAction("save", MPIcons.save, MPIcons.saved, post.saves, post.isBookmarked, (if (post.isBookmarked) "Saved" else "Save") + ", ${post.saves}") {
            requireLogin {
                toasts.show(if (post.isBookmarked) "Removed from saved" else "Saved", ToastType.Success)
                feedVM.toggleBookmark(post.id)
            }
        },
        MPAction("more", MPIcons.share, label = "Share and more") { openMenu = null; menuPost = if (menuPost?.id == post.id) null else post }
    )

    val shareItems: (AudioPost) -> List<MPMenuItem?> = { post ->
        buildList {
            add(MPMenuItem("Share", MPIcons.share) { menuPost = null; share(post) })
            add(MPMenuItem("Share as video", Icons.Outlined.Movie) {
                menuPost = null
                withLink(post) { ClipVideoShare.share(context, post, it) { toasts.show("Couldn't make the video. Try again.", ToastType.Error) } }
            })
            add(MPMenuItem("Copy link", Icons.Outlined.Link) { menuPost = null; withLink(post) { mpCopy(context, it); toasts.show("Link copied", ToastType.Success) } })
            add(MPMenuItem("Not interested", Icons.Outlined.VisibilityOff) {
                menuPost = null
                if (expandedId == post.id) { expandedId = null; loosePost = null }
                feedVM.hide(post.id)
                toasts.show("Hidden. You'll see less like this", ToastType.Info)
            })
            if (post.pubkey != pubkey) {
                add(MPMenuItem("Block ${post.username}", Icons.Outlined.Block, destructive = true) { menuPost = null; blockPost = post })
                add(MPMenuItem("Report", Icons.Outlined.Flag, destructive = true) { menuPost = null; report = MPReportTarget(post.pubkey, post.username, post.id) })
            }
        }
    }

    // Back goes to Home first, then leaves the app without stopping what's playing.
    val activity = context as? Activity
    BackHandler { if (tab != "listen") tab = "listen" else activity?.moveTaskToBack(true) }

    // Tablets and unfolded phones: one centred phone-width column, so cards and the player don't stretch.
    Box(Modifier.fillMaxSize().background(palette.background), contentAlignment = Alignment.TopCenter) {
    Box(Modifier.fillMaxHeight().widthIn(max = 600.dp).fillMaxWidth()) {
        // Listen stays alive under the other tabs, so coming back to it is instant and it's
        // still at the playing card.
        // Speak → Chats shares the Listen layer's list and player, so it shows for them too.
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = if (showsListenLayer) 1f else 0f }) {
            MPListenTab(
                    { showShareMe = true }, feedVM, feed, filters, barHidden, openMenu, heardIds.keys, follows, signedIn, pubkey,
                    lastUserScroll = { lastUserScroll }, onUserScroll = { lastUserScroll = System.currentTimeMillis() },
                    onBarHidden = { barHidden = it },
                    onMenu = { menuPost = null; barHidden = false; openMenu = if (openMenu == it) null else it },
                    onClearFilters = { filters = MPClipFilters(); feedVM.setClipSort(ClipSort.Newest) },
                    onSearch = { showSearch = true },
                    onNewClip = { openMenu = null; menuPost = null; showRecord = true },
                    onRefreshPrivate = { if (signedIn) privateArea.refresh(force = true) },
                    actions = { actions(it) },
                    onPlay = { lastUserScroll = 0L; feedVM.play(it.id) },
                    onSeek = { post, fraction ->
                        if (feed.currentPost?.id == post.id && feedVM.audioPlayer.state.value.currentPostId == post.id) feedVM.seekTo(fraction)
                        else { lastUserScroll = 0L; feedVM.play(post.id) }
                    },
                    onProfile = ::openPerson,
                    onFollow = { post -> requireLogin { contacts.toggle(post.pubkey) { toasts.show("Couldn't load your follows. Try again", ToastType.Error) } } },
                    onExpand = { expandedId = it.id },
                    thread = { post ->
                        if (openThreadId != post.id) null else ({
                            MPReplyThread(threads.loader(post), replyPlayer, requireLogin, onViewAll = { allReplies = post }, onReply = { requireLogin { replyTo = post } })
                        })
                    },
                    onReply = ::reply, onFriends = { showFriends = true },
                    replies = { post -> threads.loader(post) },
                    listenMode = listenMode,
                    catchUpCount = if (signedIn) privateArea.catchUpCount() else 0,
                    onCatchUp = {
                        noteBanner = null
                        privateArea.startCatchUp(feedVM.audioPlayer)
                        if (privateArea.inConversation) { listenMode = if (privateArea.groupId != null) "groups" else "private"; tab = "chats" }
                    },
                    privatePage = privatePage
                )
        }
        if (!showsListenLayer) Column(Modifier.fillMaxSize().background(palette.background)) {
            if (tab == "profile") MPTopBar(Modifier.statusBarsPadding(), title = "Profile", trailing = {
                if (tab == "profile") {
                    MPCircleButton(Icons.Outlined.NotificationsNone, "Notifications", size = MPTopBarButton, unread = notifications.hasUnread) { showNotifications = true }
                    MPCircleButton(Icons.Outlined.Settings, "Settings", size = MPTopBarButton) { showSettings = true }
                }
            })
            when (tab) {
                "talk" -> MPTalkScreen(onPlayClip = { post ->
                    // On Home, in the cassette card at the top of the feed.
                    resumeAfterTalk = false
                    tab = "listen"
                    lastUserScroll = 0L
                    if (feed.posts.any { it.id == post.id }) feedVM.play(post.id) else feedVM.insertPreviewPost(post)
                }, onStartTalking = {
                    resumeAfterTalk = feedVM.audioPlayer.state.value.isPlaying
                    feedVM.audioPlayer.pause(); replyPlayer.pause()
                }, onFinishedTalking = {
                    if (resumeAfterTalk) feedVM.audioPlayer.togglePlayPause()
                    resumeAfterTalk = false
                }, onBarHidden = { barHidden = it }, onSignIn = { showSignIn = true })
                "profile" -> MPProfileScreen(
                    pubkey, profile, onEdit = { editing = true }, onBarHidden = { barHidden = it },
                    onReplies = { allReplies = it }, onReply = { replyTo = it }, onZap = { requireLogin { zapPost = it } },
                    friendCount = friendList.friends.size, onFriends = { showFriends = true },
                    onPeople = { peopleList = MPPeopleList(pubkey, profile.profile?.displayNameOrName?.ifBlank { null } ?: "You", it) }
                )
            }
        }

        // The plus on Home: record or upload, then choose Everyone or Friends. Closing keeps the clip.
        AnimatedVisibility(showRecord, enter = slideInVertically { it } + fadeIn(), exit = slideOutVertically { it } + fadeOut()) {
            BackHandler { showRecord = false }
            Column(Modifier.fillMaxSize().background(palette.background)) {
                MPTopBar(Modifier.statusBarsPadding().padding(bottom = 4.dp), title = "New clip", leading = {
                    MPCircleButton(Icons.Outlined.Close, "Close", size = MPTopBarButton) { showRecord = false }
                })
                MPRecordScreen(
                    signedIn, privateArea, friendList, usesSignerApp = keyManager.loginMethod.collectAsState().value.let { it == net.minipod.android.core.auth.LoginMethod.BUNKER || it == net.minipod.android.core.auth.LoginMethod.AMBER },
                    onFriends = { showFriends = true }, onSignIn = { showSignIn = true }, onPosted = {
                        showRecord = false; tab = "listen"
                        // A new person's first clip: nobody follows them yet, so next is sending it to family.
                        if (privateStore.invites.newAccount == pubkey) {
                            privateStore.invites.newAccount = null
                            signInScope.launch { delay(900); showShareMe = true }
                        }
                    }, onBarHidden = { })
            }
        }

        // Tapping anywhere closes an open menu.
        if (openMenu != null || menuPost != null) {
            BackHandler { openMenu = null; menuPost = null }
            Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, null) { openMenu = null; menuPost = null })
        }
        val top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 116.dp
        MPMenuHost(openMenu == "feed", Modifier.align(Alignment.TopStart).padding(top = top, start = 16.dp)) {
            MPDropdownMenu(
                listOf(
                    feedItem(FeedFilter.MiniPicks, Icons.Outlined.AutoAwesome, feed, signedIn, toasts::info, feedVM, { openMenu = null }, signIn),
                    feedItem(FeedFilter.Following, Icons.Outlined.PersonOutline, feed, signedIn, toasts::info, feedVM, { openMenu = null }, signIn),
                    feedItem(FeedFilter.Global, Icons.Outlined.Public, feed, signedIn, toasts::info, feedVM, { openMenu = null }, signIn),
                    null,
                    // Topics and Time live here now (same menus as before, one tap further in).
                    MPMenuItem("Topics: ${if (filters.isTopicsDefault) "All" else filters.topicsLabel}", Icons.Outlined.Tag) { openMenu = "topics" },
                    MPMenuItem("Time: ${if (filters.range == MPClipFilters.Range.Any) feed.clipSort.title else filters.range.title.removePrefix("Last ")}", Icons.Outlined.Schedule) { openMenu = "time" },
                    null,
                    MPMenuItem("Include replies", accessory = MPAccessory.Toggle(feed.repliesEnabled.isNotEmpty())) { feedVM.setRepliesForAll(feed.repliesEnabled.isEmpty()) }
                ), width = 270.dp, note = "Tap a feed to switch to it. Tap ⊕ to mix it in."
            )
        }
        MPMenuHost(openMenu == "topics", Modifier.align(Alignment.TopCenter).padding(top = top, start = 16.dp, end = 16.dp)) {
            MPTopicsMenu(filters) { filters = it }
        }
        MPMenuHost(openMenu == "time", Modifier.align(Alignment.TopStart).padding(top = top, start = 16.dp)) {
            MPTimeMenu(feed.clipSort, filters.range, onSort = feedVM::setClipSort, onRange = { filters = filters.copy(range = it) })
        }

        val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        // The floating bar slides away while scrolling down, back on scrolling up.
        val barGone = barHidden || expandedId != null || showSearch || showRecord
        val barOffset by animateFloatAsState(if (barGone) 1f else 0f, spring(dampingRatio = 0.85f, stiffness = 320f), label = "bar")
        noteBanner?.takeIf { tab == "listen" && listenMode == null }?.let { m ->
            val group = privateStore.groups(follows, privateArea.blocked).firstOrNull { g -> g.messages.any { it.id == m.id } }
            Row(
                Modifier.align(Alignment.BottomCenter).padding(bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 92.dp)
                    .padding(horizontal = 12.dp).fillMaxWidth().mpGlass(RoundedCornerShape(22.dp), floating = true).padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MPAvatar(privateStore.name(m.sender), privateStore.avatar(m.sender), size = 34.dp)
                Column(Modifier.weight(1f)) {
                    Text(group?.let { "${privateStore.firstName(m.sender)} in ${it.name}" } ?: "${privateStore.firstName(m.sender)} ${if (privateStore.isFriendsClip(m)) "shared a clip" else "sent you a note"}",
                        fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(m.summary, fontSize = 12.5.sp, color = palette.secondaryText)
                }
                Box(
                    Modifier.heightIn(min = 40.dp).clip(CircleShape).background(palette.signal).mpTap(label = "Listen") {
                        noteBanner = null
                        if (privateStore.isFriendsClip(m)) { playFriendsClip(m); return@mpTap }
                        if (group != null) { privateArea.openGroup(group.id, feedVM.audioPlayer); listenMode = "groups" }
                        else { privateArea.openChat(m.sender, feedVM.audioPlayer); listenMode = "private" }
                        tab = "chats"
                    }.padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center
                ) { Text("Listen", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = palette.onSignal) }
                Box(Modifier.size(36.dp, 40.dp).mpTap(label = "Dismiss") { noteBanner = null }, contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.Close, null, tint = palette.secondaryText, modifier = Modifier.size(14.dp))
                }
            }
        }
        MPClipVideoProgress(Modifier.align(Alignment.BottomCenter).padding(bottom = bottomInset + 96.dp))
        MPBottomBar(
            listOf(
                MPTab("listen", "Home", Icons.Outlined.Home),
                MPTab("chats", "Chats", Icons.Outlined.Forum, chatsUnheard > 0),
                MPTab("talk", "Ask", Icons.Outlined.AutoAwesome),
                MPTab("profile", "Profile", Icons.Outlined.PersonOutline, notifications.hasUnread)
            ), tab,
            Modifier.align(Alignment.BottomCenter).padding(horizontal = 14.dp).padding(bottom = bottomInset + 6.dp)
                .graphicsLayer { translationY = barOffset * size.height * 1.8f; alpha = 1f - barOffset }
        ) { if (it == "profile" && !keyManager.isLoggedIn.value) signIn { tab = "profile" } else tab = it }

        if (expandedId == null) MPMenuHost(menuPost != null, Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = bottomInset + 92.dp), fromBottom = true) {
            remember { menuPost }?.let { MPDropdownMenu(shareItems(it), width = 250.dp) }
        }

        // The open clip fills the screen; swipe up for the next clip, down for the one before.
        val expandedPost = loosePost?.takeIf { it.id == expandedId } ?: feed.posts.firstOrNull { it.id == expandedId }
        MPSheet(expandedPost, { expandedId = null; loosePost = null; menuPost = null }) { shownPost ->
            var drag by remember { mutableFloatStateOf(0f) }
            val settled by animateFloatAsState(drag, spring(dampingRatio = 0.86f, stiffness = 400f), label = "drag")
            val page by rememberUpdatedState<(Int) -> Unit> { pageExpanded(it) }
            Box(
                Modifier.fillMaxSize().pointerInput(Unit) {
                    detectVerticalDragGestures(
                        onDragEnd = { val d = drag; drag = 0f; if (d < -60.dp.toPx()) page(1) else if (d > 60.dp.toPx()) page(-1) },
                        onDragCancel = { drag = 0f }
                    ) { change, dy -> change.consume(); drag += dy * 0.55f }
                }
            ) {
                AnimatedContent(
                    shownPost.id, modifier = Modifier.graphicsLayer { translationY = settled }, label = "page",
                    transitionSpec = { slideInVertically(tween(320)) { it * expandDirection } togetherWith slideOutVertically(tween(320)) { -it * expandDirection } }
                ) { id ->
                    val post = feed.posts.firstOrNull { it.id == id } ?: loosePost?.takeIf { it.id == id } ?: shownPost
                    val inFeed = feed.posts.any { it.id == id }
                    MPExpandedView(
                        post, isCurrent = !inFeed || feed.currentPost?.id == id, player = feedVM.audioPlayer, actions = actions(post, true),
                        onCollapse = { expandedId = null; loosePost = null; menuPost = null },
                        onPlay = { if (inFeed) feedVM.play(id) else feedVM.togglePostPlayback(post) },
                        onSeek = { if (feedVM.audioPlayer.state.value.currentPostId == id) feedVM.seekTo(it) else if (inFeed) feedVM.play(id) else feedVM.togglePostPlayback(post) },
                        onProfile = { openPerson(post) },
                        onReply = { reply(post) }, showReply = !(post.isFriendsOnly && post.pubkey == pubkey),
                        onTag = { tag -> expandedId = null; loosePost = null; toasts.info("#$tag") }
                    )
                }
                if (menuPost != null) Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, null) { menuPost = null })
                MPMenuHost(menuPost != null, Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = bottomInset + 110.dp), fromBottom = true) {
                    remember { menuPost }?.let { MPDropdownMenu(shareItems(it), width = 250.dp) }
                }
            }
        }

        AnimatedVisibility(showSearch, enter = fadeIn(tween(200)), exit = fadeOut(tween(200))) {
            MPSearchScreen(
                loadedPosts = feed.posts, onCancel = { showSearch = false },
                onTopic = { topic ->
                    showSearch = false
                    tab = "listen"
                    MPClipFilters.topicList.firstOrNull { it.first == topic || topic in it.second }?.let { (name, _) ->
                        filters = filters.copy(topics = listOf(name), subtopics = if (name == topic) emptyMap() else mapOf(name to listOf(topic)))
                    }
                    toasts.info("Showing $topic")
                },
                onPerson = { person = it },
                onClip = { post ->
                    // In the cassette card on Home, not a page of its own.
                    showSearch = false
                    tab = "listen"
                    lastUserScroll = 0L
                    if (feed.posts.any { it.id == post.id }) feedVM.play(post.id) else feedVM.insertPreviewPost(post)
                }
            )
        }

        MPProfileOverlays(profile, onReplies = { allReplies = it }, onReply = { replyTo = it }, onAddAccount = { showSignIn = true })
        MPPrivateSheets(privateArea, follows, feedVM.audioPlayer, listenMode, onReport = { report = it })
        MPSheet(true.takeIf { showFriends }, { showFriends = false }) {
            MPFriendsPage(friendList, privateStore, follows, privateArea.blocked, onShareMe = { showShareMe = true }) { showFriends = false }
        }
        if (askPush) MPPushQuestion(onDone = { askPush = false })

        MPSheet(person, { person = null }) { p ->
            MPWhoPage(
                p, onSignIn = {
                    person = null
                    // The only thing that asks to sign in there is Follow, so it's done once they're in.
                    signIn {
                        if (!contacts.isFollowing(p.pubkey)) contacts.toggle(p.pubkey) { toasts.show("Couldn't load your follows. Try again", ToastType.Error) }
                        toasts.show("Following ${p.name}", ToastType.Success)
                    }
                }, onReport = { report = it }, onClose = { person = null },
                onReplies = { allReplies = it }, onReply = { replyTo = it }, onZap = { zapPost = it },
                onPeople = { peopleList = MPPeopleList(p.pubkey, p.name, it) }
            )
        }
        MPSheet(peopleList, { peopleList = null }) { list ->
            MPPeopleListPage(list, onPerson = { peopleList = null; person = it }, onDone = { peopleList = null })
        }
        MPSheet(allReplies, { allReplies = null }) { post ->
            LaunchedEffect(Unit) { feedVM.audioPlayer.pause(); replyPlayer.pause() }
            MPRepliesPage(
                threads.loader(post), requireLogin, onReply = { allReplies = null; requireLogin { replyTo = post } },
                onDeleted = { feedVM.changeReplyCount(post.id, -1); profile.countsToken++ }, onDone = { allReplies = null }
            )
        }
        MPSheet(replyTo, { }) { post ->
            MPReplyRecordPage(post, onSent = { openThreadId = post.id; feedVM.changeReplyCount(post.id, 1); profile.countsToken++ }, onClose = { replyTo = null })
        }
        LaunchedEffect(replyTo == null) { openThreadId?.let { id -> feed.posts.firstOrNull { it.id == id } }?.let { threads.loader(it).load() } }
        MPSheet(true.takeIf { showNotifications }, { showNotifications = false }) {
            MPNotificationsPage(notifications, onPerson = { person = it }, onDone = { showNotifications = false })
        }
        MPSheet(true.takeIf { showSettings }, { showSettings = false }) {
            MPSettingsScreen(settingsVM, onDone = { showSettings = false })
        }
        MPSheet(true.takeIf { editing }, { editing = false }) { MPEditProfileHost(profile) { editing = false } }
        MPSheet(true.takeIf { showSignIn }, { closeSignIn() }) {
            // Who a new account follows from the start (the link's person and MiniPicks, already
            // ticked), then a few more from the feed.
            val invitedBy = (pendingLink as? net.minipod.android.core.nostr.AppLink.Person)?.pubkey
                ?: (pendingLink as? net.minipod.android.core.nostr.AppLink.Invite)?.link?.from
            val suggestions = remember(feed.posts, linkAuthor) {
                val first = listOfNotNull(
                    linkAuthor?.let { SignInPerson(it.pubkey, it.username, it.avatarUrl) },
                    SignInPerson(MiniPicksConfig.OWNER_PUBKEY, "MiniPicks", feed.posts.firstOrNull { it.pubkey == MiniPicksConfig.OWNER_PUBKEY }?.avatarUrl)
                )
                (first + feed.posts.filter { it.username.isNotBlank() }.map { SignInPerson(it.pubkey, it.username, it.avatarUrl) })
                    .distinctBy { it.pubkey }.take(5)
            }
            MPSignInScreen(
                onDone = { closeSignIn() }, suggestions = suggestions, invitedBy = invitedBy,
                followOnJoin = listOfNotNull(MiniPicksConfig.OWNER_PUBKEY, invitedBy, linkAuthor?.pubkey),
                onCreated = { joined(pendingLink) }
            )
        }
        MPSheet(true.takeIf { showShareMe }, { showShareMe = false }) { MPShareMePage(keyManager.publicKeyHex.value) { showShareMe = false } }
        MPSheet(linkInvite, {
            linkInvite = null
            if (!signedIn && !actOnInvite) net.minipod.android.core.nostr.AppLink.pending.value = null
        }) { invite ->
            MPLinkInvitePage(invite, privateStore, signedIn,
                onClose = { linkInvite = null; if (!signedIn) net.minipod.android.core.nostr.AppLink.pending.value = null },
                onGetStarted = { actOnInvite = true; linkInvite = null; signIn {} },
                onReply = {
                    linkInvite = null
                    privateArea.openChat(invite.from, feedVM.audioPlayer, autoplay = false)
                    listenMode = "private"; tab = "chats"
                },
                onJoin = { askToJoin(invite); linkInvite = null })
        }
        MPSheet(report, { report = null }) { target ->
            MPReportPage(target, onDone = { report = null }) {
                target.eventId?.let { id ->
                    if (expandedId == id) { expandedId = null; loosePost = null }
                    if (openThreadId == id) openThreadId = null
                    feedVM.clipWasHidden(id)
                } ?: run { person = null }
            }
        }

        MPChoiceSheet(
            zapPost, { zapPost = null }, { "Zap ${it.username}" },
            {
                if (nwc.client.value == null) "Opens your Lightning wallet app. Connect a wallet to zap without leaving MiniPod."
                else "Send a Lightning tip from your connected wallet."
            }
        ) { post ->
            zapAmounts.map { sats ->
                MPChoice("⚡ %,d sats".format(sats)) {
                    feedVM.toggleZap(post.id, sats, openWallet = { invoice ->
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("lightning:$invoice"))) }.isSuccess
                    }) { message, ok -> toasts.show(message, if (ok) ToastType.Success else ToastType.Error) }
                }
            } + if (nwc.client.value == null) listOf(MPChoice("Connect a wallet") { showSettings = true }) else emptyList()
        }
        MPChoiceSheet(
            privateArea.deleteTarget, { privateArea.deleteTarget = null }, { "Delete this clip?" },
            {
                if (privateStore.isOnlyMe(it)) "It's removed from all your devices. This can't be undone."
                else "It's removed from all your devices. Friends who already played it may still have it. This can't be undone."
            }
        ) { m ->
            listOf(MPChoice("Delete", destructive = true) {
                signInScope.launch {
                    runCatching { privateStore.deleteOwnClip(m, privateArea.signer() ?: return@launch) }
                        .onSuccess { clean ->
                            if (clean) toasts.show("Clip deleted", ToastType.Success)
                            else toasts.show("Clip deleted. A server may keep a scrambled copy", ToastType.Info)
                        }
                        .onFailure { toasts.show("Couldn't delete it. Check your connection and try again", ToastType.Error) }
                }
            })
        }
        // Zaps inside chats: paid from the connected wallet, told only to the chat.
        MPChoiceSheet(
            privateArea.zapTarget, { privateArea.zapTarget = null }, { "Zap ${privateStore.name(it.sender)}" },
            {
                if (nwc.client.value == null) "Zaps in chats are paid from a connected wallet. Connect one in Settings."
                else "Paid straight to them from your wallet. Only this chat sees the zap."
            }
        ) { m ->
            if (nwc.client.value == null) listOf(MPChoice("Connect a wallet") { showSettings = true })
            else zapAmounts.map { sats ->
                MPChoice("⚡ %,d sats".format(sats)) {
                    val name = privateStore.name(m.sender)
                    toasts.info("Zapping $name…")
                    signInScope.launch {
                        val signer = privateArea.signer() ?: return@launch
                        runCatching { privateStore.zap(m, sats, signer) { address, amount -> feedVM.payLightningAddress(address, amount) } }
                            .onSuccess { told ->
                                if (told) toasts.show("⚡ Zapped $name $sats sats", ToastType.Success)
                                else toasts.show("Paid, but the chat couldn't be told. Only you can see this zap.", ToastType.Info)
                            }
                            .onFailure { toasts.show(it.message ?: "Zap failed", ToastType.Error) }
                    }
                }
            }
        }
        MPChoiceSheet(blockPost, { blockPost = null }, { "Block ${it.username}?" }, { "You won't hear their clips anymore." }) { post ->
            listOf(MPChoice("Block", destructive = true) { expandedId = null; loosePost = null; blockList.block(post.pubkey); toasts.info("Blocked ${post.username}") })
        }
    }
    }
}

private fun net.minipod.android.presentation.components.ToastStore.info(message: String) = show(message, ToastType.Info)

private val linkScope = kotlinx.coroutines.MainScope()
/** Gets a clip's short link (a moment at most), then shares or copies it. */
fun mpWithLink(post: AudioPost, relays: List<String>, action: (String) -> Unit) {
    linkScope.launch { action(ClipLink.short(post, relays)) }
}

fun mpShare(context: Context, text: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
    runCatching { context.startActivity(Intent.createChooser(send, null)) }
}

fun mpCopy(context: Context, text: String, sensitive: Boolean = false) {
    val clip = ClipData.newPlainText("MiniPod", text)
    if (sensitive && android.os.Build.VERSION.SDK_INT >= 24) {
        // Hidden from the clipboard preview.
        clip.description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    }
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
}

@Composable
private fun MPMenuHost(visible: Boolean, modifier: Modifier, fromBottom: Boolean = false, content: @Composable () -> Unit) {
    val origin = TransformOrigin(if (fromBottom) 1f else 0.5f, if (fromBottom) 1f else 0f)
    AnimatedVisibility(visible, modifier, enter = fadeIn(tween(150)) + scaleIn(tween(150), 0.96f, origin), exit = fadeOut(tween(120)) + scaleOut(tween(120), 0.96f, origin)) { content() }
}

private fun feedItem(
    filter: FeedFilter, icon: androidx.compose.ui.graphics.vector.ImageVector, feed: FeedUiState, signedIn: Boolean,
    info: (String) -> Unit, vm: FeedViewModel, close: () -> Unit, signIn: (() -> Unit) -> Unit
) = MPMenuItem(
    mpFeedTitle(filter), icon,
    MPAccessory.Mix(feed.selection.isActive(filter)) {
        // The circle mixes feeds; the menu stays open so several can be ticked in one go.
        if (filter == FeedFilter.Following && !signedIn) { close(); signIn { vm.toggleMixed(filter) } }
        else if (feed.selection.active == setOf(filter)) info("Keep at least one feed on")
        else vm.toggleMixed(filter)
    }
) {
    // The name switches to just that feed.
    close()
    if (filter == FeedFilter.Following && !signedIn) signIn { vm.setFilter(filter) } else vm.setFilter(filter)
}

fun mpFeedTitle(filter: FeedFilter) = when (filter) {
    FeedFilter.MiniPicks -> "MiniPicks"
    FeedFilter.Following -> "Follow"
    FeedFilter.Global -> "Global"
    FeedFilter.Custom -> "Custom"
}

/** A friend's clip as a card in Follow. Its audio is opened on this phone, never streamed. */
private fun mpFriendPost(store: PrivateChatStore, m: net.minipod.android.core.nostr.nips.Nip17.Message) = AudioPost(
    id = m.id, pubkey = m.sender, username = store.name(m.sender), avatarUrl = store.avatar(m.sender), avatarPattern = m.sender.take(6),
    title = m.title.orEmpty(), audioUrl = Uri.fromFile(store.localFile(m.id)).toString(), duration = m.file?.durationSeconds ?: 0,
    timestamp = m.createdAt, friendsOnly = if (store.isOnlyMe(m)) AudioPost.ONLY_ME else m.friendCount ?: 0
)

/** Reports scrolling down (hide the bars) and up (show them), with a little slack. */
@Composable
fun rememberBarScroll(onHidden: (Boolean) -> Unit, atTop: () -> Boolean = { false }, onUserScroll: () -> Unit = {}): NestedScrollConnection {
    val hidden by rememberUpdatedState(onHidden)
    val top by rememberUpdatedState(atTop)
    val scrolled by rememberUpdatedState(onUserScroll)
    val slack = with(LocalDensity.current) { 24.dp.toPx() }
    return remember {
        object : NestedScrollConnection {
            var travelled = 0f
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput) scrolled()
                val dy = available.y
                if ((dy > 0) != (travelled > 0)) travelled = 0f
                travelled += dy
                if (travelled < -slack && !top()) hidden(true) else if (travelled > slack) hidden(false)
                return Offset.Zero
            }
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (top()) hidden(false)
                return Offset.Zero
            }
        }
    }
}

// region Listen

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MPListenTab(
    onShareMe: () -> Unit,
    feedVM: FeedViewModel, feed: FeedUiState, filters: MPClipFilters, barHidden: Boolean, openMenu: String?,
    heard: Set<String>, follows: Set<String>, signedIn: Boolean, pubkey: String,
    lastUserScroll: () -> Long, onUserScroll: () -> Unit, onBarHidden: (Boolean) -> Unit,
    onMenu: (String) -> Unit, onClearFilters: () -> Unit, onSearch: () -> Unit,
    onNewClip: () -> Unit, onRefreshPrivate: () -> Unit,
    actions: (AudioPost) -> List<MPAction>, onPlay: (AudioPost) -> Unit, onSeek: (AudioPost, Float) -> Unit,
    onProfile: (AudioPost) -> Unit, onFollow: (AudioPost) -> Unit, onExpand: (AudioPost) -> Unit,
    thread: (AudioPost) -> (@Composable () -> Unit)?,
    onReply: (AudioPost) -> Unit, onFriends: () -> Unit,
    replies: (AudioPost) -> MPRepliesLoader,
    /** Not null while Chats is open on this layer (the list, or one chat). */
    listenMode: String?,
    /** New private and group notes; with any, "Play new notes" on Chats plays them one after another. */
    catchUpCount: Int = 0, onCatchUp: () -> Unit = {},
    /** The Private or Groups page, drawn under the tabs with the given room at the top. */
    privatePage: @Composable (top: androidx.compose.ui.unit.Dp) -> Unit
) {
    val palette = LocalMPPalette.current
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    // One row at the top: search, the feed's name and the plus. Pills get a row of their own below it.
    val topRow = 58.dp
    val pillRow = 42.dp
    val showsPills = if (listenMode == null) feed.pendingCount > 0 else (listenMode == "chats" && catchUpCount > 0)
    val listState = rememberLazyListState()
    val visible = remember(feed.posts, feed.revision, filters) { feed.posts.filter(feedVM::isVisible) }
    val miniPicksOnly = feed.selection.active == setOf(FeedFilter.MiniPicks)
    val caughtUp = if (miniPicksOnly) feed.miniPicksCaughtUp else feed.feedCaughtUp
    val scroll = rememberBarScroll(
        { if (listenMode == null) onBarHidden(it) },
        atTop = { listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset < 40 }, onUserScroll = onUserScroll
    )

    // The playing clip settles at the top; clips played before it stay above, a scroll up away.
    // A list being scrolled right now is left alone. The list fades out for a moment while
    // it jumps, so the clips it passes on the way never flash on screen.
    val currentId = feed.currentPost?.id
    var listHidden by remember { mutableStateOf(false) }
    val listAlpha by animateFloatAsState(if (listHidden) 0f else 1f, if (listHidden) tween(0) else tween(280), label = "list")
    LaunchedEffect(currentId, visible.isEmpty()) {
        if (currentId == null || visible.isEmpty()) return@LaunchedEffect
        if (System.currentTimeMillis() - lastUserScroll() < 2_500) return@LaunchedEffect
        if (listState.isScrollInProgress) return@LaunchedEffect
        val index = feedVM.uiState.value.posts.filter(feedVM::isVisible).indexOfFirst { it.id == currentId }
        if (index < 0) return@LaunchedEffect
        onBarHidden(false)
        val far = kotlin.math.abs(listState.firstVisibleItemIndex - (index + 1)) > 1
        if (far) listHidden = true
        delay(20)
        listState.scrollToItem(index + 1)
        delay(220)
        if (!listState.isScrollInProgress) listState.scrollToItem(index + 1)
        listHidden = false
    }
    // More clips as the end comes near.
    LaunchedEffect(listState) {
        snapshotFlow { (listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= listState.layoutInfo.totalItemsCount - 5 }
            .distinctUntilChanged().collect { if (it && feedVM.uiState.value.posts.isNotEmpty()) feedVM.loadMore() }
    }

    var refreshing by remember { mutableStateOf(false) }
    LaunchedEffect(feed.status, refreshing) { if (refreshing && feed.status != FeedStatus.Loading && feed.status != FeedStatus.Idle) refreshing = false }
    val pull = rememberPullToRefreshState()
    // Chats: its name at the top. Home: search, the feed menu and the plus.
    val listTop = statusTop + topRow + (if (showsPills) pillRow else 0.dp)

    Box(Modifier.fillMaxSize()) {
        if (listenMode != null) {
            privatePage(listTop)
        } else PullToRefreshBox(
            refreshing, { refreshing = true; onRefreshPrivate(); feedVM.retryLoad() }, Modifier.fillMaxSize(), pull,
            indicator = {
                PullToRefreshDefaults.Indicator(
                    pull, refreshing, Modifier.align(Alignment.TopCenter).padding(top = listTop),
                    containerColor = if (palette.isLight) androidx.compose.ui.graphics.Color.White else androidx.compose.ui.graphics.Color(0xFF2A2A2C), color = palette.text
                )
            }
        ) {
            LazyColumn(
                Modifier.fillMaxSize().nestedScroll(scroll).graphicsLayer { alpha = listAlpha }, listState,
                // Room below, so even the last clips can play at the top.
                contentPadding = PaddingValues(top = listTop + 8.dp, bottom = if (visible.isEmpty()) 120.dp else 420.dp)
            ) {
                item("top") { Box(Modifier.fillMaxWidth().heightIn(min = 1.dp)) }
                when {
                    visible.isEmpty() && feed.looking -> item("looking") {
                        Column(Modifier.fillMaxWidth().padding(top = 80.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            androidx.compose.material3.CircularProgressIndicator(Modifier.size(24.dp), color = palette.secondaryText, strokeWidth = 2.dp)
                            Text("Looking for clips…", style = MPFont.meta, color = palette.secondaryText)
                        }
                    }
                    visible.isEmpty() && feed.posts.isNotEmpty() -> item("none") {
                        val noFilters = filters == MPClipFilters()
                        MPEmptyState(
                            if (noFilters) "Nothing new here." else "Nothing matches these filters.",
                            if (noFilters) "News older than ${MPClipFilters.NEWS_DAYS} days leaves the feeds. Pull down to check for new clips."
                            else "No clips like this in your feeds yet. Try another topic, or add Global from the feed menu.",
                            Modifier.padding(top = 80.dp)
                        ) { if (!noFilters) MPGlassButton("Clear filters", onClick = onClearFilters) }
                    }
                    visible.isEmpty() && (feed.status == FeedStatus.Idle || feed.status == FeedStatus.Loading) -> items(4, key = { "loading$it" }) {
                        MPLoadingCard(it, Modifier.padding(start = 20.dp, end = 16.dp, bottom = 9.dp))
                    }
                    visible.isEmpty() -> item("status") {
                        val failed = feed.status == FeedStatus.Failed
                        val needsFollows = feed.selection.active == setOf(FeedFilter.Following) && !failed
                        MPEmptyState(
                            if (failed) "Couldn't load the feed" else "Nothing here yet",
                            if (failed) feed.error else if (needsFollows) "Follow people from their cards or profiles, and their clips show here." else null,
                            Modifier.padding(top = 80.dp)
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                MPGlassButton("Try again") { feedVM.retryLoad() }
                                if (!failed && signedIn) MPGlassButton("Share with family", icon = androidx.compose.material.icons.Icons.Outlined.Share, onClick = onShareMe)
                            }
                        }
                    }
                    else -> {
                        // No "you've heard every MiniPick" banner; the cards speak for themselves.
                        val currentOrder = visible.indexOfFirst { it.id == currentId }
                        visible.forEachIndexed { order, post ->
                            if (order > 0 && order - 1 == currentOrder) item("upnext") { UpNext(visible.size - order, more = feed.hasMore) }
                            item(post.id) {
                                val isCurrent = post.id == currentId
                                MPListenCard(
                                    post, isCurrent, feedVM.audioPlayer,
                                    isFollowing = post.pubkey in follows,
                                    showFollow = !post.isFriendsOnly && signedIn && post.pubkey != pubkey && post.pubkey != MiniPicksConfig.OWNER_PUBKEY,
                                    isHeard = post.id in heard || ((caughtUp || !isCurrent) && feedVM.isHeard(post)),
                                    actions = actions(post), onPlay = { onPlay(post) }, onSeek = { onSeek(post, it) },
                                    onProfile = { onProfile(post) }, onFollow = { onFollow(post) }, onExpand = { onExpand(post) },
                                    footer = thread(post),
                                    isSilent = feedVM.isSilent(post),
                                    onReply = if (post.isFriendsOnly && post.pubkey == pubkey) null else ({ onReply(post) }),
                                    audience = post.audience, onAudience = if (post.isFriendsOnly && !post.isOnlyMe && post.pubkey == pubkey) onFriends else null,
                                    position = "%02d/%02d".format(order + 1, visible.size),
                                    replies = if (isCurrent && post.commentsCount > 0) replies(post) else null,
                                    onShelf = true,
                                    // As in the design: the playing card a little wider than the up-next cards.
                                    modifier = Modifier.padding(horizontal = if (isCurrent) 10.dp else 12.dp).padding(bottom = 14.dp)
                                )
                            }
                        }
                        item("footer") { FeedFooter(feed) }
                    }
                }
            }
        }
        if (listenMode == null) ScrollLine(listState, listTop + 6.dp)

        Column(Modifier.fillMaxWidth().background(palette.background).padding(top = statusTop)) {
            Box(Modifier.fillMaxWidth().height(topRow).padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
                if (listenMode != null) {
                    MPTopBarTitle("Chats")
                } else {
                    val names = listOf(FeedFilter.MiniPicks, FeedFilter.Following, FeedFilter.Global).filter { feed.selection.isActive(it) }.map(::mpFeedTitle)
                    val first = names.firstOrNull() ?: mpFeedTitle(feed.activeFilter)
                    val time = if (filters.range == MPClipFilters.Range.Any) feed.clipSort.title else filters.range.title.removePrefix("Last ")
                    Row(Modifier.width(200.dp).padding(top = 8.dp)) {
                        TopTab(
                            // "2 feeds" when feeds are mixed (the menu shows which).
                            if (names.size > 1) "${names.size} feeds" else first, isOn = true, isOpen = openMenu == "feed",
                            label = "Feeds: ${names.joinToString(", ")}. Topics: ${filters.topicsLabel}. Time: $time"
                        ) { onMenu("feed") }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        MPCircleButton(Icons.Outlined.Search, "Search", size = MPTopBarButton, onClick = onSearch)
                        androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
                        Box(
                            Modifier.size(MPTopBarButton).clip(CircleShape).background(palette.signal)
                                .mpTap(label = "New clip. Record or upload, then choose who hears it", onClick = onNewClip),
                            contentAlignment = Alignment.Center
                        ) { Icon(Icons.Outlined.Add, null, tint = palette.onSignal, modifier = Modifier.size(24.dp)) }
                    }
                }
            }
            if (showsPills && openMenu == null) Row(
                Modifier.fillMaxWidth().height(pillRow).padding(bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically
            ) {
                // Chats: plays your new private notes, then group notes, one after another.
                if (listenMode != null) Row(
                    Modifier.heightIn(min = 36.dp).clip(CircleShape).background(palette.signal)
                        .mpTap(label = "Play your $catchUpCount new private and group notes", onClick = onCatchUp).padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Icon(Icons.Filled.PlayArrow, null, tint = palette.onSignal, modifier = Modifier.size(16.dp))
                    Text("Play new notes · $catchUpCount", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = palette.onSignal)
                }
                else Row(
                    Modifier.heightIn(min = 36.dp).clip(CircleShape).background(palette.accent)
                        .mpTap(label = "${feed.pendingCount} new clips") { feedVM.applyPending() }.padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Icon(Icons.Outlined.ArrowUpward, null, tint = palette.onAccent, modifier = Modifier.size(16.dp))
                    Text("${feed.pendingCount} new", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = palette.onAccent)
                }
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.TopTab(
    title: String, isOn: Boolean, isOpen: Boolean, badge: Int = 0, chevron: Boolean = true, label: String? = null, onClick: () -> Unit
) {
    val palette = LocalMPPalette.current
    Column(
        Modifier.weight(1f).semantics { selected = isOn }.mpTap(label = label ?: title, role = androidx.compose.ui.semantics.Role.Tab, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        val tint = if (isOn || isOpen) palette.hiText else palette.secondaryText
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, fontSize = 17.sp, fontWeight = if (isOn) FontWeight.SemiBold else FontWeight.Normal, color = tint, maxLines = 1)
            if (badge > 0) Box(
                Modifier.heightIn(min = 18.dp).defaultMinSize(minWidth = 18.dp).clip(CircleShape).background(palette.signal).padding(horizontal = 5.dp)
                    .semantics { contentDescription = "$badge unheard" },
                contentAlignment = Alignment.Center
            ) { Text("${minOf(badge, 99)}", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = palette.onSignal) }
            if (chevron) Icon(
                Icons.Outlined.KeyboardArrowDown, null, tint = tint,
                modifier = Modifier.size(15.dp).graphicsLayer { rotationZ = if (isOpen) 180f else 0f }
            )
        }
        Box(
            Modifier.size(80.dp, 3.5.dp)
                .then(if (isOn) Modifier.shadow(4.dp, CircleShape, ambientColor = palette.signal.copy(alpha = 0.6f), spotColor = palette.signal.copy(alpha = 0.6f)) else Modifier)
                .clip(CircleShape).background(if (isOn) palette.signal else androidx.compose.ui.graphics.Color.Transparent)
        )
    }
}

/** "UP NEXT 12 ———": between the playing card and the clips after it. */
@Composable
internal fun UpNext(count: Int, more: Boolean = false) {
    val palette = LocalMPPalette.current
    Row(
        Modifier.fillMaxWidth().padding(start = 24.dp, end = 18.dp, top = 4.dp, bottom = 10.dp).semantics(mergeDescendants = true) { heading() },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text("UP NEXT", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.6.sp, color = palette.text)
        Text(
            "$count${if (more) "+" else ""}", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, color = palette.secondaryText,
            modifier = Modifier.clip(CircleShape).background(palette.idleButton.copy(alpha = palette.idleButton.alpha * 0.3f)).padding(horizontal = 7.dp, vertical = 2.dp)
        )
        Box(Modifier.weight(1f).height(1.dp).background(androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(palette.rim, androidx.compose.ui.graphics.Color.Transparent))))
    }
}

/** A thin line on the right that always shows there's more above or below, and where you are. */
@Composable
private fun BoxScope.ScrollLine(state: androidx.compose.foundation.lazy.LazyListState, top: androidx.compose.ui.unit.Dp) {
    val palette = LocalMPPalette.current
    val scrolling = state.isScrollInProgress
    val color by androidx.compose.animation.animateColorAsState(if (scrolling) palette.signal else palette.secondaryText.copy(alpha = 0.7f), tween(250), label = "line")
    androidx.compose.foundation.Canvas(Modifier.align(Alignment.TopEnd).padding(top = top, bottom = 110.dp, end = 3.5.dp).width(3.dp).fillMaxHeight().clearAndSetSemantics { }) {
        val info = state.layoutInfo
        val total = info.totalItemsCount.coerceAtLeast(1)
        val shown = info.visibleItemsInfo.size.coerceAtLeast(1)
        val visibleFraction = (shown.toFloat() / total).coerceIn(0.06f, 1f)
        val first = state.firstVisibleItemIndex + (info.visibleItemsInfo.firstOrNull()?.let { if (it.size > 0) state.firstVisibleItemScrollOffset.toFloat() / it.size else 0f } ?: 0f)
        val fraction = (first / (total - shown).coerceAtLeast(1)).coerceIn(0f, 1f)
        val track = size.height
        val thumb = maxOf(28.dp.toPx(), track * visibleFraction)
        val w = size.width
        drawRoundRect(palette.rim, size = androidx.compose.ui.geometry.Size(w, track), cornerRadius = androidx.compose.ui.geometry.CornerRadius(w / 2))
        drawRoundRect(color, topLeft = Offset(0f, (track - thumb) * fraction), size = androidx.compose.ui.geometry.Size(w, thumb), cornerRadius = androidx.compose.ui.geometry.CornerRadius(w / 2))
    }
}

@Composable
private fun FeedFooter(feed: FeedUiState) {
    // No "You're caught up" message at the end of the list.
    if (feed.status == FeedStatus.LoadingMore) Box(Modifier.fillMaxWidth().padding(vertical = 18.dp), contentAlignment = Alignment.Center) { MPSpinner() }
}

// endregion
