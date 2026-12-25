import SwiftUI
import UIKit
import AVFoundation

// MARK: - Listen
// The home screen: a list of speech-bubble cards that play one after another. It uses
// the same FeedViewModel, player and actions as the current feed, so only the look changes.

struct ListenView: View {
    @ObservedObject var feedVM: FeedViewModel
    /// Not observed: it changes many times a second while playing, and the whole screen would
    /// redraw each time. The views that show playback watch it themselves.
    let audioPlayer: AudioPlayer
    /// Not observed either: nothing here shows relay status, and every relay connecting or
    /// dropping would redraw the whole screen, even mid-scroll.
    let relayPool: RelayPool

    @EnvironmentObject private var settings: SettingsViewModel
    @EnvironmentObject private var toastStore: ToastStore
    @EnvironmentObject private var keyManager: KeyManager
    @EnvironmentObject private var draftStore: DraftStore
    @EnvironmentObject private var contactList: ContactListManager
    @EnvironmentObject private var blockList: BlockList
    @EnvironmentObject private var friendList: FriendList

    @Environment(\.mpPalette) private var palette

    @State private var tab = "listen"
    /// The open header menu: "feed", "topics" or "time".
    @State private var openMenu: String?
    @State private var menuPost: AudioPost?
    @State private var zapPost: AudioPost?
    /// The private note being zapped (paid from the connected wallet, told only to the chat).
    @State private var chatZapMessage: NIP17.Message?
    @State private var deleteTarget: NIP17.Message?
    @State private var profilePost: AudioPost?
    @State private var expandedPost: AudioPost?
    @State private var blockPost: AudioPost?
    @State private var reportTarget: MPReportTarget?
    @State private var showSearch = false
    @State private var showSettings = false
    @State private var showLogin = false
    /// What the person tapped before signing in; it runs once they're in, so nothing is lost.
    @State private var afterSignIn: (() -> Void)?
    @State private var filters = MPClipFilters()
    @State private var recordVM: RecordingViewModel?
    @State private var editRequest: EditRequest?
    @State private var showNotifications = false
    @StateObject private var notifications = MPNotificationsStore()
    /// The card whose reply thread is open (one at a time, as in the design).
    @State private var openThreadId: String?
    // A link that arrived before the account finished loading waits here.
    @State private var pendingLink: AppLink?
    /// An invite link on screen, and whether to act on it straight after signing up.
    @State private var linkInvite: MPLinkInviteView.Item?
    @State private var actOnInvite = false
    /// Someone just added from a link to a group that has notes: share earlier ones with them?
    struct JoinedFromLink: Equatable { let groupId: String; let person: String }
    @State private var joinedFromLink: JoinedFromLink?
    /// Who made the clip a shared link opened, while signed out: followed if they join.
    @State private var linkAuthor: AudioPost?
    /// A link opened the app: they already know who sent them, so "Did someone invite you?" isn't asked.
    @State private var cameFromLink = false
    @State private var linksReady = false
    @State private var showShareMe = false
    /// First open after installing: "Did someone invite you?"
    @State private var askInvite = false
    @State private var pastedLink: AppLink?
    @State private var allRepliesPost: AudioPost?
    @State private var replyRecordPost: AudioPost?
    @StateObject private var threads = MPThreadStore()
    /// Replies play on their own player so the feed keeps its place.
    @StateObject private var replyPlayer = AudioPlayer()
    @State private var playingReplyId: String?
    @State private var barHidden = false
    @StateObject private var heard = MPHeardStore()
    /// Scroll position, kept out of this view's own state: it changes on every frame of a
    /// scroll, and as state it rebuilt the whole page each frame. Only the scroll line watches it.
    @State private var scrollTrack = MPScrollLineModel()
    // Private notes (NIP-17): the chat picked from the Private tab plays here on Listen.
    @State private var askPush = false
    @ObservedObject private var push = PushNotifications.shared
    @AppStorage("minipod.push.rowHidden") private var hidePushRow = false
    /// "Catch up": plays new private notes, then new group notes, one chat after another.
    @State private var catchingUp = false
    /// "Sam sent you a note · Listen": shown instead of interrupting what's playing.
    @State private var noteBanner: NIP17.Message?
    @State private var banneredIds: Set<String> = []
    @State private var resumeAfterTalk = false
    @ObservedObject private var noteText = VoiceNoteText.shared
    @State private var failedNote: FailedNote?
    @StateObject private var privateChats = PrivateChatStore()
    @State private var privatePeer: String?
    @State private var privateCurrentId: String?
    @State private var privateLoadingId: String?
    @State private var showRequests = false
    @State private var showPicks = false
    @State private var showNewPrivate = false
    @State private var showFriends = false
    /// The note a new voice note answers (Reply on a note in a conversation).
    @State private var replyTarget: NIP17.Message?
    @State private var sendingNote = false
    @State private var scrollToBottomTick = 0
    @State private var conversationBarHeight: CGFloat = 0
    // Groups: the group picked from the Groups tab plays here on Listen too.
    @State private var selectedGroup: String?
    /// "private" or "groups" while that page is open on Listen; nil for the feed.
    @State private var listenMode: String?
    /// "New clip", opened with the plus on Home. It covers the page the way search does.
    @State private var showRecord = false
    /// The draft New clip was opened with, deleted once it's posted.
    @State private var postingDraft: DraftPost?
    /// Recorded on the list of chats: waits in "Send to".
    @State private var sendToNote: PendingNote?
    @State private var sentFromSheet: URL?
    /// Waits while someone new or a new group is picked.
    @State private var noteForNewChat: PendingNote?
    @State private var showNewGroup = false
    @State private var groupInfo: MPPeer?
    /// The clip that was playing before the latest change, so an open expanded view can follow
    /// playback to the next clip.
    @State private var lastCurrentId: String?
    /// Full view paging (TikTok-style): finger offset and the direction of the last move.
    @State private var expandDrag: CGFloat = 0
    @State private var expandDirection = 1
    /// The one row at the top of Home and Chats.
    private static let topRowHeight: CGFloat = 58
    /// A conversation has its own title bar instead.
    private var topRow: CGFloat { inConversation ? 0 : Self.topRowHeight + (showsPills ? Self.pillRowHeight : 0) }
    /// Approve, Catch up and "new" buttons, in their own row so they never cover a card.
    private static let pillRowHeight: CGFloat = 42
    private var showsPills: Bool {
        // Home: new clips and clips to approve. Chats: Catch up, which plays new private notes.
        listenMode == nil ? (feedVM.pendingNewPostsCount > 0 || !waitingPicks.isEmpty)
            : (showsChatsList && keyManager.isLoggedIn && catchUpCount > 0)
    }
    /// When the listener last scrolled the feed. While they're browsing, the next clip starting
    /// doesn't drag the list back to it.
    /// The scroll line: how far down the feed is (0...1), how much of it fits on screen, and
    /// whether it's being scrolled right now (the line turns orange then).
    /// The list fades out for a moment while it jumps to the next clip, so the clips it
    /// passes on the way (often a run of heard ones) never flash on screen.
    @State private var listHidden = false

    /// Edit profile, opened from the Profile tab.
    private struct EditRequest: Identifiable {
        let id = UUID()
        let profile: UserProfile?
        let onSaved: (MPProfileView.EditValues) -> Void
    }

    private static let zapAmounts = [21, 100, 500, 1_000, 5_000, 21_000]
    private static let columnWidth: CGFloat = 600

    // Split in three, so the compiler can check each part in reasonable time. The `.erased()` between
    // the parts must stay: as one type this page is so deep that opening it ran out of a real iPhone's
    // 1 MB main-thread stack and crashed at launch (2.1.0 build 21). Simulators have more and don't show it.
    private var page: some View {
        ZStack(alignment: .bottom) {
            palette.background.ignoresSafeArea()

            // Listen stays alive under the other tabs, so coming back to it is instant and
            // it's still at the playing card (rebuilding it started the list from the top).
            ZStack {
                // Chats (the Chats tab) share the Listen page's list and player, so it shows for them too.
                listenTab.erased()
                    .opacity(showsListenLayer ? 1 : 0)
                    .allowsHitTesting(showsListenLayer)
                    .accessibilityHidden(!showsListenLayer)
                if !showsListenLayer {
                    otherTab.erased()
                        .background(palette.background.ignoresSafeArea())
                        .transition(.opacity)
                }
            }
            .animation(.easeOut(duration: 0.18), value: tab)
            .overlay { if openMenu != nil || menuPost != nil { dismissLayer } }
            .overlay(alignment: .top) { if tab == "listen", let openMenu { headerMenu(openMenu) } }
            .overlay(alignment: .bottomTrailing) { if let post = menuPost, expandedPost == nil { shareMenu(for: post) } }

            if let expanded = expandedPost {
                // The open clip fills the screen. Swipe up for the next clip, down for the one
                // before; when a clip ends the view moves on by itself (TikTok-style).
                let live = feedVM.livePost(expanded.id) ?? expanded
                ZStack {
                    MPExpandedView(
                        post: live,
                        isCurrent: feedVM.currentPost?.id == live.id || isPlayingOutside(live),
                        audioPlayer: audioPlayer,
                        actions: actions(for: live, inExpanded: true),
                        onCollapse: { expandedPost = nil; menuPost = nil },
                        onPlay: { play(live) },
                        onSeek: { fraction in
                            if feedVM.currentPost?.id == live.id { audioPlayer.seek(to: fraction) } else { play(live) }
                        },
                        onProfile: { profilePost = live },
                        onReply: { reply(to: live) },
                        onNext: nil,
                        onTag: { tag in
                            expandedPost = nil
                            toastStore.show("#\(tag)", type: .info)
                        }
                    )
                    .id(live.id)
                    .erased()
                    .transition(.asymmetric(
                        insertion: .move(edge: expandDirection > 0 ? .bottom : .top),
                        removal: .move(edge: expandDirection > 0 ? .top : .bottom)
                    ))
                }
                .offset(y: expandDrag)
                .simultaneousGesture(
                    DragGesture(minimumDistance: 20)
                        .onChanged { value in
                            guard abs(value.translation.height) > abs(value.translation.width) else { return }
                            expandDrag = value.translation.height * 0.45
                        }
                        .onEnded { value in
                            let dy = value.translation.height
                            if dy < -80 || value.predictedEndTranslation.height < -220 { pageExpanded(1, from: live) }
                            else if dy > 80 || value.predictedEndTranslation.height > 220 { pageExpanded(-1, from: live) }
                            withAnimation(.spring(response: 0.35, dampingFraction: 0.86)) { expandDrag = 0 }
                        }
                )
                .overlay(alignment: .bottomTrailing) { if let post = menuPost { shareMenu(for: post) } }
                .clipped()
                // After clipping, so the cover reaches the screen's bottom edge and the feed never peeks through.
                .background(palette.background.ignoresSafeArea())
                .transition(.move(edge: .bottom).combined(with: .opacity))
                .zIndex(5)
            }

            if showSearch {
                MPSearchView(
                    relayPool: relayPool,
                    loadedPosts: feedVM.posts,
                    onCancel: { showSearch = false },
                    onTopic: { topic in
                        showSearch = false
                        tab = "listen"
                        if let parent = MPClipFilters.topicList.first(where: { $0.name == topic || $0.subs.contains(topic) }) {
                            filters.topics = [parent.name]
                            filters.subtopics = parent.name == topic ? [:] : [parent.name: [topic]]
                        }
                        toastStore.show("Showing \(topic)", type: .info)
                    },
                    onPerson: { post in profilePost = post },
                    onClip: { post in
                        showSearch = false
                        if let index = feedVM.posts.firstIndex(where: { $0.id == post.id }) {
                            tab = "listen"
                            feedVM.play(at: index)
                        } else {
                            // Not in the feed: it goes to the top of Home and plays in the cassette.
                            tab = "listen"
                            feedVM.insertPreviewPost(post)
                        }
                    }
                )
                .transition(.opacity)
                .zIndex(6)
            }

            if showRecord { recordPage.erased().transition(.move(edge: .bottom).combined(with: .opacity)).zIndex(5) }

            // The cards fade out just above the bottom bar, so they never show half cut
            // behind the glass.
            if !coversPage {
                Color.clear
                    .overlay(alignment: .bottom) {
                        LinearGradient(stops: [.init(color: palette.background.opacity(0), location: 0),
                                               .init(color: palette.background.opacity(0.88), location: 0.5),
                                               .init(color: palette.background, location: 1)],
                                       startPoint: .top, endPoint: .bottom)
                            .frame(height: 180)
                    }
                    .ignoresSafeArea()
                    .allowsHitTesting(false)
                    .accessibilityHidden(true)
                    .zIndex(3)
            }

            VStack(spacing: 6) {
                if !coversPage { MPHandsFreeSign() }
                if tab == "listen", listenMode == nil { noteBannerView.erased() }
                if tab == "chats", listenMode != nil, keyManager.isLoggedIn {
                    bottomAction.erased().padding(.horizontal, 6).padding(.bottom, 4)
                        .transition(.move(edge: .bottom).combined(with: .opacity))
                }
                MPBottomBar(
                    tabs: [
                        MPTab(id: "listen", title: "Home", systemImage: "house", hasUnread: !waitingPicks.isEmpty),
                        MPTab(id: "chats", title: "Chats", systemImage: "bubble.left.and.bubble.right", hasUnread: chatsUnheard > 0),
                        MPTab(id: "talk", title: "Ask", systemImage: "sparkles"),
                        MPTab(id: "profile", title: "Profile", systemImage: "person", hasUnread: hasUnreadNotifications)
                    ],
                    selection: $tab
                )
                // Slides away while scrolling down, back on scrolling up (as in Safari and Photos).
                .opacity(barHidden ? 0 : 1)
                .frame(height: barHidden ? 0 : nil, alignment: .top)
                .accessibilityHidden(barHidden)
            }
            .padding(.horizontal, 14)
            .padding(.bottom, 6)
            .offset(y: coversPage ? 220 : 0)
            .opacity(coversPage ? 0 : 1)
            .animation(.spring(response: 0.35, dampingFraction: 0.85), value: barHidden)
            .zIndex(4)
        }
        // On iPad and other wide windows the app keeps a phone-width column in the middle, so the
        // cassette and buttons don't stretch across the screen. Phones are narrower than this.
        .erased()
        .frame(maxWidth: Self.columnWidth)
        .frame(maxWidth: .infinity)
        .background(palette.background.ignoresSafeArea())
        .overlay(alignment: .bottom) { ClipVideoProgressBanner() }
        .overlay(alignment: .bottom) { if coversPage { MPHandsFreeSign().padding(.bottom, 8) } }
        .animation(.spring(response: 0.38, dampingFraction: 0.88), value: expandedPost?.id)
        .animation(.easeOut(duration: 0.2), value: showSearch)
        .animation(.spring(response: 0.38, dampingFraction: 0.9), value: showRecord)

        .animation(.easeOut(duration: 0.15), value: openMenu)
        .animation(.easeOut(duration: 0.15), value: menuPost?.id)
        .task {
            #if DEBUG
            // Development only: `-mpShowSignIn` opens the sign-in screen for checking its design.
            if ProcessInfo.processInfo.arguments.contains("-mpShowSignIn") { showLogin = true }
            if ProcessInfo.processInfo.arguments.contains("-mpRenderLinkPicture") { ClipVideoMaker.renderLinkPicture() }
            // `-mpOpenLink <url>` opens a minipod.net link as if it had been tapped.
            if let i = ProcessInfo.processInfo.arguments.firstIndex(of: "-mpOpenLink"),
               i + 1 < ProcessInfo.processInfo.arguments.count,
               let url = URL(string: ProcessInfo.processInfo.arguments[i + 1]), let link = AppLink(url: url) {
                cameFromLink = true
                if linksReady { openLink(link) } else { pendingLink = link }
            }
            #endif
            connectHandsFree()
            feedVM.setFilters(filters)
            feedVM.friendAudio = { id in
                guard let message = privateChats.messages.first(where: { $0.id == id }) else { throw URLError(.fileDoesNotExist) }
                return try await privateChats.audioFile(for: message)
            }
            feedVM.mayStartByItself = { tab == "listen" && listenMode == nil && !showRecord && !askInvite && !opensPerson && !(PushNotifications.shared.openPrivateWaiting && keyManager.isLoggedIn) }
            if !keyManager.isLoggedIn, await MPInvitePasteView.shouldAsk(), pendingLink == nil, !cameFromLink, !showLogin { askInvite = true }
            await feedVM.openLastFeeds(signedIn: keyManager.isLoggedIn)
            await feedVM.loadInitialFeed()
        }
        .task(id: keyManager.publicKeyHex) { [pubkey = keyManager.publicKeyHex] in
            threads.myPubkey = pubkey
            feedVM.showFriendClips([])
            Task { await friendList.accountChanged() }
            privateChats.friendsAndFollows = contactList.followedPubkeys.union(friendList.friends)
            privateChats.configure(relayPool: relayPool, pubkey: pubkey)
            PushNotifications.shared.configure(signer: keyManager.isLoggedIn ? try? keyManager.makeSigner() : nil,
                                               others: keyManager.otherSigners(), accounts: keyManager.accountPubkeys)
            privatePeer = nil
            selectedGroup = nil
            listenMode = nil
            linksReady = true
            if let link = pendingLink { pendingLink = nil; openLink(link) } else if let kept = InviteBook.pending.flatMap({ AppLink(url: $0) }) { openLink(kept) }
            Task { await InviteBook.tidy(pubkey) }
            openChatsFromAlert()
            async let privateLoop: Void = keepPrivateNotesFresh()
            await notifications.observe(pubkey: pubkey, relayPool: relayPool)
            await privateLoop
        }
    }

    private var watched: some View {
        page.erased()
        .onChange(of: keyManager.publicKeyHex) { _, _ in showNotifications = false; banneredIds = []; noteBanner = nil }
        .onChange(of: friendsKey) { _, _ in
            privateChats.friendsAndFollows = contactList.followedPubkeys.union(friendList.friends)
            let friends = friendList.friends
            Task { await privateChats.loadProfiles(friends) }
        }
        .onChange(of: friendPosts) { _, posts in
            if let open = expandedPost, open.isFriendsOnly, open.isMine(keyManager.publicKeyHex), !open.stays(in: posts) { expandedPost = nil }
            feedVM.showFriendClips(posts)
        }
        .onReceive(privateChats.$messages.receive(on: DispatchQueue.main)) { messages in
            // (One step later, as the store itself still holds the old list while it tells.)
            // The first load only remembers what's there; later arrivals get the banner.
            if banneredIds.isEmpty { banneredIds = Set(messages.map(\.id)); if !messages.isEmpty { banneredIds.insert("") } }
            else { announceNewNote() }
        }
        .erased()
        // An alert arrived while MiniPod is open: check now instead of waiting for the next round.
        .onReceive(draftStore.$posting) { (draft: DraftPost?) in startPosting(draft) }
        .onReceive(NotificationCenter.default.publisher(for: PushNotifications.newNote)) { _ in
            Task { if let signer = try? keyManager.makePrivateSigner() { await privateChats.refresh(signer: signer, force: true) } }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.willEnterForegroundNotification)) { _ in
            Task { if let signer = try? keyManager.makePrivateSigner() { await privateChats.refresh(signer: signer) } }
        }
        .erased()
        // A minipod.net clip or invite link was opened (a tapped link, or the Safari banner).
        .onOpenURL { url in
            guard let link = AppLink(url: url) else { return }
            cameFromLink = true
            if linksReady { openLink(link) } else { pendingLink = link }
        }
        // An alert was tapped: open Private.
        .onReceive(NotificationCenter.default.publisher(for: PushNotifications.openPrivate)) { _ in
            openChatsFromAlert()
        }
        .alert(MPPushText.question, isPresented: $askPush) {
            Button("Turn on") {
                Task {
                    if !(await PushNotifications.shared.turnOn()) { toastStore.show("Allow notifications for MiniPod in iPhone Settings", type: .info) }
                }
            }
            Button("Not now", role: .cancel) { PushNotifications.shared.markAsked() }
        } message: {
            Text(MPPushText.footnote + " You can change this in Settings.")
        }
        .erased()
        // After signing out there's no profile to show, so go back to listening.
        .onChange(of: keyManager.isLoggedIn) { _, loggedIn in if !loggedIn, tab == "profile" { tab = "listen" } }
        .onChange(of: feedVM.currentPost?.id) { _, newId in
            // The expanded view shows the playing clip; when it moves on, the view follows.
            if let expanded = expandedPost, expanded.id == lastCurrentId,
               let next = feedVM.currentPost, next.id != expanded.id {
                expandDirection = 1
                withAnimation(.spring(response: 0.42, dampingFraction: 0.9)) { expandedPost = next }
            }
            lastCurrentId = newId
        }
        .erased()
        .background(MPPlayerWatcher(audioPlayer: audioPlayer, onHeard: {
            // Heard once most of it has played.
            if audioPlayer.isFeedPlayback, let post = feedVM.currentPost {
                heard.insert(post.id)
                if post.isFriendsOnly, let message = privateChats.messages.first(where: { $0.id == post.id }) { privateChats.markHeard(message) }
            }
        }, onPlaying: {
            if replyPlayer.state == .playing { replyPlayer.pause() }
        }))
        .background(MPEndWatcher(audioPlayer: audioPlayer) { playNextUnheard() })
        .background(MPPlayerWatcher(audioPlayer: replyPlayer, onHeard: {}, onPlaying: {
            if audioPlayer.state == .playing { audioPlayer.pause() }
        }))
        .erased()
        .onChange(of: feedVM.actionError) { _, message in
            guard let message else { return }
            toastStore.show(message, type: .error)
            feedVM.actionError = nil
        }
        .onChange(of: filters) { _, newFilters in
            feedVM.setFilters(newFilters)
            jumpToFirstVisibleIfNeeded()
        }
        .onChange(of: tab) { oldTab, newTab in
            // What came while Chats was open was seen there.
            if oldTab == "chats" { privateChats.markNewPeopleSeen(follows: contactList.followedPubkeys, blocked: blockList.blockedPubkeys) }
            openMenu = nil
            menuPost = nil
            barHidden = false
            if newTab == "listen", listenMode != nil { closePrivateChat() }
            if newTab == "chats", listenMode == nil {
                if keyManager.isLoggedIn { openChats() } else {
                    tab = "listen"
                    signIn { openChats() }
                }
            }
            if newTab == "profile", !keyManager.isLoggedIn {
                tab = "listen"
                signIn { tab = "profile" }
            }
        }
    }

    var body: some View {
        watched.erased()
        .confirmationDialog(
            "Zap \(zapPost?.username ?? "")",
            isPresented: Binding(get: { zapPost != nil }, set: { if !$0 { zapPost = nil } }),
            titleVisibility: .visible,
            // Handed to the buttons: closing the dialog clears `zapPost` before they run.
            presenting: zapPost
        ) { post in
            ForEach(Self.zapAmounts, id: \.self) { sats in
                Button("⚡ \(sats.formatted()) sats") {
                    feedVM.toggleZap(postId: post.id, amountSats: sats, nwcClient: settings.nwcClient, toastStore: toastStore)
                }
            }
            if settings.nwcClient == nil {
                Button("Connect a wallet") { showSettings = true }
            }
            Button("Cancel", role: .cancel) {}
        } message: { _ in
            Text(settings.nwcClient == nil
                 ? "Opens your Lightning wallet app. Connect a wallet to zap without leaving MiniPod."
                 : "Send a Lightning tip from your connected wallet.")
        }
        .confirmationDialog(
            "Zap \(chatZapMessage.map { privateChats.name(for: $0.sender) } ?? "")",
            isPresented: Binding(get: { chatZapMessage != nil }, set: { if !$0 { chatZapMessage = nil } }),
            titleVisibility: .visible,
            presenting: chatZapMessage
        ) { message in
            if settings.nwcClient != nil {
                ForEach(Self.zapAmounts, id: \.self) { sats in
                    Button("⚡ \(sats.formatted()) sats") { zapPrivate(message, sats: sats) }
                }
            } else {
                Button("Connect a wallet") { showSettings = true }
            }
            Button("Cancel", role: .cancel) {}
        } message: { _ in
            Text(settings.nwcClient == nil
                 ? "Zaps in chats are paid from a connected wallet. Connect one in Settings."
                 : "Paid straight to them from your wallet. Only this chat sees the zap.")
        }
        .erased()
        .alert("Delete this clip?", isPresented: Binding(get: { deleteTarget != nil }, set: { if !$0 { deleteTarget = nil } }), presenting: deleteTarget) { message in
            Button("Delete", role: .destructive) { deleteOwnClip(message) }
            Button("Cancel", role: .cancel) {}
        } message: { message in
            Text(privateChats.isOnlyMe(message) ? "It's removed from all your devices. This can't be undone."
                 : "It's removed from all your devices. Friends who already played it may still have it. This can't be undone.")
        }
        .confirmationDialog(
            "Block \(blockPost?.username ?? "")?",
            isPresented: Binding(get: { blockPost != nil }, set: { if !$0 { blockPost = nil } }),
            titleVisibility: .visible,
            presenting: blockPost
        ) { post in
            Button("Block", role: .destructive) {
                blockList.block(post.pubkey)
                toastStore.show("Blocked \(post.username)", type: .info)
            }
            Button("Cancel", role: .cancel) {}
        } message: { _ in
            Text("You won't hear their clips anymore.")
        }
        .erased()
        .sheet(item: $reportTarget) { target in
            MPReportSheet(target: target, relayPool: relayPool) {
                guard let id = target.eventId else { return }
                if expandedPost?.id == id { expandedPost = nil }
                if openThreadId == id { openThreadId = nil }
                feedVM.clipWasHidden(id: id)
            }
            .environment(\.mpPalette, palette)
        }
        .sheet(isPresented: $showRequests) {
            MPRequestsView(store: privateChats, follows: contactList.followedPubkeys, blockList: blockList, relayPool: relayPool)
                .environment(\.mpPalette, palette)
                .environmentObject(toastStore)
                .onAppear { audioPlayer.pause() }
        }
        .sheet(isPresented: $showPicks) {
            MPPicksView(store: privateChats, blockList: blockList, relayPool: relayPool, makeSigner: { try keyManager.makePrivateSigner() })
                .environment(\.mpPalette, palette)
                .environmentObject(toastStore)
                .onAppear { audioPlayer.pause() }
        }
        .erased()
        .sheet(isPresented: $showNewPrivate, onDismiss: dropNoteForNewChat) {
            MPNewPrivateNoteView(store: privateChats, follows: contactList.followedPubkeys, blocked: blockList.blockedPubkeys) { peer in
                if let note = noteForNewChat { noteForNewChat = nil; send(note, to: .peer(peer)) } else { openPrivateChat(peer) }
            }
            .environment(\.mpPalette, palette)
        }
        .sheet(item: $sendToNote, onDismiss: {}) { note in
            MPSendToView(note: note.url, seconds: note.seconds, choices: sendToChoices, people: sendToPeople,
                         onSend: { target in
                             sentFromSheet = note.id
                             sendToNote = nil
                             send(note, to: target)
                         },
                         onFindSomeone: { pickNewChat(note, group: false) },
                         onNewGroup: { pickNewChat(note, group: true) },
                         onSendLink: { await sendAsLink(note) })
                .environment(\.mpPalette, palette)
                .task { await privateChats.loadProfiles(Array(privateChats.friendsAndFollows.prefix(300))) }
                .onDisappear {
                    // Closed without sending: the recording is thrown away.
                    if sentFromSheet != note.id && noteForNewChat?.id != note.id { try? FileManager.default.removeItem(at: note.url) }
                }
        }
        .erased()
        .sheet(isPresented: $showFriends) {
            MPFriendsView(list: friendList, store: privateChats, follows: contactList.followedPubkeys,
                          blocked: blockList.blockedPubkeys)
                .environment(\.mpPalette, palette)
                .environmentObject(toastStore)
        }
        .sheet(isPresented: $showNewGroup, onDismiss: dropNoteForNewChat) {
            MPNewGroupView(store: privateChats, follows: contactList.followedPubkeys, blocked: blockList.blockedPubkeys) { id in
                if let note = noteForNewChat { noteForNewChat = nil; send(note, to: .group(id)) } else { openGroup(id) }
            }
            .environment(\.mpPalette, palette)
        }
        .erased()
        .sheet(item: $groupInfo) { ref in
            MPGroupInfoView(store: privateChats, groupId: ref.id, follows: contactList.followedPubkeys,
                            blocked: blockList.blockedPubkeys, makeSigner: { try keyManager.makePrivateSigner() }, onShare: shareEarlierNotes) {
                // After leaving, back to the list of groups.
                backToList()
            }
                .environment(\.mpPalette, palette)
        }
        .sheet(item: $allRepliesPost) { post in
            MPRepliesSheet(post: post, relayPool: relayPool, myPubkey: keyManager.publicKeyHex,
                           onLike: { loader, reply in requireLogin { loader.toggleLike(reply, keyManager: keyManager) } }) {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { requireLogin { replyRecordPost = post } }
            }
            .environment(\.mpPalette, palette)
            .onAppear { audioPlayer.pause(); replyPlayer.pause() }
        }
        .erased()
        .sheet(item: $replyRecordPost) { post in
            MPReplyRecordView(post: post, relayPool: relayPool, keyManager: keyManager) {
                Task { await threads.loader(for: post, relayPool: relayPool).load() }
                openThreadId = post.id
            }
            .environment(\.mpPalette, palette)
            .onAppear {
                feedVM.suppressAutoAdvance = true
                audioPlayer.pause()
                replyPlayer.pause()
            }
            .onDisappear { feedVM.suppressAutoAdvance = false }
        }
        .sheet(item: $profilePost) { post in
            MPWhoView(pubkey: post.pubkey, name: post.username, avatar: post.avatarUrl, relayPool: relayPool, feedVM: feedVM) {
                // The only thing that asks to sign in there is Follow, so it's done once they're in.
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) {
                    signIn {
                        if !contactList.isFollowing(post.pubkey) { contactList.toggle(pubkey: post.pubkey) { toastStore.show("Couldn't load your follows. Try again", type: .error) } }
                        toastStore.show("Following \(post.username)", type: .success)
                    }
                }
            }
            .environmentObject(contactList)
            .environmentObject(settings)
            .environmentObject(keyManager)
            .environmentObject(toastStore)
            .environment(\.mpPalette, palette)
        }
        .erased()
        .sheet(isPresented: $showSettings) {
            MPSettingsView()
                .environmentObject(keyManager)
                .environmentObject(settings)
                .environmentObject(relayPool)
                .environmentObject(toastStore)
                .environmentObject(blockList)
                .environmentObject(draftStore)
                .environment(\.mpPalette, palette)
        }
        .sheet(isPresented: $showNotifications) {
            MPNotificationsView(pubkey: keyManager.publicKeyHex, relayPool: relayPool, notifications: notifications)
                .environment(\.mpPalette, palette)
        }
        .erased()
        .sheet(item: $editRequest) { request in
            MPEditProfileView(currentProfile: request.profile, onSaved: { values in request.onSaved(values) })
                .environmentObject(keyManager)
                .environmentObject(relayPool)
                .environmentObject(toastStore)
                .environment(\.mpPalette, palette)
        }
        .confirmationDialog("Share earlier notes?", isPresented: Binding(get: { joinedFromLink != nil }, set: { if !$0 { joinedFromLink = nil } }),
                            titleVisibility: .visible, presenting: joinedFromLink) { joined in
            Button("No") { toastStore.show("Added. They join with your next note", type: .success) }
            Button("Last 20") { shareEarlierNotes(groupId: joined.groupId, people: [joined.person], last: 20) }
            Button("All") { shareEarlierNotes(groupId: joined.groupId, people: [joined.person], last: nil) }
        } message: { _ in
            Text("They'll see they came from you.")
        }
        .erased()
        .sheet(item: $linkInvite) { item in
            MPLinkInviteView(store: privateChats, link: item.link, signedIn: keyManager.isLoggedIn,
                             onReply: { linkInvite = nil; act(on: item.link) },
                             onJoin: { privateChats.openInvite(item.link); await askToJoin(item.link) },
                             onGetStarted: {
                                 linkInvite = nil
                                 actOnInvite = true
                                 pendingLink = .invite(item.link)
                                 DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { signIn {} }
                             })
                .environment(\.mpPalette, palette)
                .onAppear { if keyManager.isLoggedIn { privateChats.openInvite(item.link) } }
        }
        .sheet(isPresented: $showShareMe) { MPShareMeView(pubkey: keyManager.publicKeyHex).environment(\.mpPalette, palette) }
        .erased()
        .sheet(isPresented: $askInvite, onDismiss: finishInviteQuestion) {
            MPInvitePasteView { pastedLink = $0 }
                .environment(\.mpPalette, palette)
        }
        .sheet(isPresented: $showLogin, onDismiss: finishSignIn) {
            MPSignInView(relayPool: relayPool, suggestions: suggestedPeople, invitedBy: invitedBy,
                         followOnJoin: [MiniPicksConfig.ownerPubkey, invitedBy, linkAuthor?.pubkey].compactMap { $0 }, onCreated: { [link = pendingLink] in joined(from: link) })
                .environmentObject(keyManager)
                .environmentObject(contactList)
                .environmentObject(toastStore)
                .environment(\.mpPalette, palette)
        }
    }

    // MARK: Header and filters

    private var hasUnreadNotifications: Bool {
        notifications.hasUnread(for: keyManager.publicKeyHex)
    }

    /// Ask and Profile, shown over the Home tab (which stays alive underneath).
    @ViewBuilder
    private var otherTab: some View {
        VStack(spacing: 0) {
            if tab == "profile" { profileHeader }
            switch tab {
            case "talk":
                MPTalkView(onStartTalking: {
                    resumeAfterTalk = audioPlayer.state == .playing
                    audioPlayer.pause(); replyPlayer.pause()
                }, onFinishedTalking: {
                    if resumeAfterTalk { audioPlayer.play() }
                    resumeAfterTalk = false
                }, onSignIn: { showLogin = true }, onPlayClip: { post in
                    // On Home, in the cassette card at the top of the feed.
                    resumeAfterTalk = false
                    tab = "listen"
                    if let index = feedVM.posts.firstIndex(where: { $0.id == post.id }) { feedVM.play(at: index) }
                    else { feedVM.insertPreviewPost(post) }
                })
            case "profile":
                MPProfileView(pubkey: keyManager.publicKeyHex, relayPool: relayPool, audioPlayer: audioPlayer,
                              feedVM: feedVM, onZap: { zapPost = $0 },
                              onEdit: { profile, onSaved in editRequest = EditRequest(profile: profile, onSaved: onSaved) },
                              barHidden: $barHidden, onAddAccount: { showLogin = true },
                              friendCount: friendList.friends.count, onFriends: { showFriends = true })
                .id(keyManager.publicKeyHex)
            default:
                EmptyView()
            }
        }
    }

    private var profileHeader: some View {
        MPTopBar(title: "Profile") {
            EmptyView()
        } trailing: {
            MPCircleButton(systemImage: "bell", accessibilityLabel: "Notifications", size: MPTopBarMetrics.button) {
                showNotifications = true
            }
            .overlay(alignment: .topTrailing) {
                if hasUnreadNotifications { MPUnreadDot().offset(x: -1, y: 2) }
            }
            .accessibilityValue(hasUnreadNotifications ? "Unread notifications" : "")
            MPCircleButton(systemImage: "gearshape", accessibilityLabel: "Settings", size: MPTopBarMetrics.button) {
                showSettings = true
            }
        }
    }

    // MARK: New clip

    /// The plus on Home: record or upload, then choose Everyone or Friends.
    private func startPosting(_ draft: DraftPost?) {
        if let draft { openDraft(draft) }
    }

    /// Opens New clip with a saved draft, so it can be posted like any clip; it's deleted once it's out.
    private func openDraft(_ draft: DraftPost) {
        draftStore.donePosting()
        guard keyManager.isLoggedIn, draft.owner == keyManager.publicKeyHex else { return }
        if let old = recordVM, old.phase == .recording { Task { try? await old.stopRecording() } }
        let vm = RecordingViewModel(relayPool: relayPool, keyManager: keyManager)
        recordVM = vm
        postingDraft = draft
        vm.title = draft.title
        Task { await vm.importAudioFile(from: URL(fileURLWithPath: draft.fileURL)) }
        tab = "listen"
        openMenu = nil
        menuPost = nil
        showRecord = true
    }

    private func openRecord() {
        openMenu = nil
        menuPost = nil
        if recordVM == nil {
            recordVM = RecordingViewModel(relayPool: relayPool, keyManager: keyManager)
            #if DEBUG
            // `-mpTestClip <path>` opens New clip with that sound file instead of using the microphone.
            if let i = ProcessInfo.processInfo.arguments.firstIndex(of: "-mpTestClip"),
               i + 1 < ProcessInfo.processInfo.arguments.count, let vm = recordVM {
                Task { await vm.importAudioFile(from: URL(fileURLWithPath: ProcessInfo.processInfo.arguments[i + 1])) }
            }
            #endif
        }
        showRecord = true
    }

    /// Closing keeps the clip: it's still there the next time the plus is tapped.
    private func closeRecord() {
        guard let recordVM else { showRecord = false; return }
        if recordVM.phase == .recording { Task { try? await recordVM.stopRecording() } }
        if recordVM.recordedFileURL != nil, audioPlayer.currentURL == recordVM.recordedFileURL { audioPlayer.pause() }
        showRecord = false
    }

    private var recordPage: some View {
        VStack(spacing: 0) {
            MPTopBar(title: "New clip") {
                MPCircleButton(systemImage: "xmark", accessibilityLabel: "Close", size: MPTopBarMetrics.button) { closeRecord() }
            } trailing: {
                EmptyView()
            }
            .padding(.bottom, 4)
            if let recordVM {
                MPRecordView(vm: recordVM, audioPlayer: audioPlayer, isSignedIn: keyManager.isLoggedIn,
                             onSignIn: { showLogin = true },
                             onPosted: {
                                 showRecord = false; tab = "listen"
                                 // A new person's first clip: nobody follows them yet, so next is sending it to family.
                                 if InviteBook.newAccount == keyManager.publicKeyHex {
                                     InviteBook.newAccount = nil
                                     DispatchQueue.main.asyncAfter(deadline: .now() + 0.9) { showShareMe = true }
                                 }
                                 // Only if what went out is still that draft, not something recorded over it.
                                 if let d = postingDraft, abs(recordVM.finalDuration - d.duration) < 0.5 { draftStore.posted(d) }
                                 postingDraft = nil
                             },
                             friendList: friendList, privateChats: privateChats,
                             onFriends: { showFriends = true },
                             makeSigner: { try keyManager.makePrivateSigner() },
                             blossomServers: { [relayPool] in await BlossomServers.list(for: $0, relayPool: relayPool) },
                             usesSignerApp: keyManager.bunkerClient != nil)
            }
        }
        .background(palette.background.ignoresSafeArea())
    }

    /// Moves the full view one clip forward (1) or back (-1) and plays it.
    private func pageExpanded(_ step: Int, from post: AudioPost) {
        guard let index = feedVM.posts.firstIndex(where: { $0.id == post.id }) else { return }
        var target = index + step
        while feedVM.posts.indices.contains(target),
              !feedVM.isVisible(feedVM.posts[target]) {
            target += step
        }
        guard feedVM.posts.indices.contains(target) else {
            if step > 0 { Task { await feedVM.loadNextPage() } }
            return
        }
        Haptics.trigger(.light)
        expandDirection = step
        lastCurrentId = feedVM.posts[target].id
        withAnimation(.spring(response: 0.42, dampingFraction: 0.9)) { expandedPost = feedVM.posts[target] }
        feedVM.play(at: target)
    }

    /// A full clip, search or "New clip" is open over the page.
    private var coversPage: Bool { expandedPost != nil || showSearch || showRecord }

    private var timeLabel: String {
        filters.range == .any ? feedVM.clipSort.rawValue : filters.range.rawValue.replacingOccurrences(of: "Last ", with: "")
    }

    /// One row: search, the feed's name (its menu: feeds, topics, time) and the plus. Chats shows its name.
    private var filterRow: some View {
        ZStack {
            if listenMode != nil {
                MPTopBarTitle(text: "Chats")
            } else {
                topTab(feedLabel, isOn: true, isOpen: openMenu == "feed") { toggleMenu("feed") }
                    .fixedSize()
                    .padding(.top, 8)
                    .accessibilityLabel("Feeds: \(activeFeedNames.joined(separator: ", ")). Topics: \(filters.topicsLabel). Time: \(timeLabel)")
                HStack {
                    MPCircleButton(systemImage: "magnifyingglass", accessibilityLabel: "Search", size: MPTopBarMetrics.button) {
                        showSearch = true
                    }
                    Spacer()
                    Button { Haptics.trigger(.light); openRecord() } label: {
                        Image(systemName: "plus").font(.system(size: 20, weight: .bold)).foregroundColor(palette.onSignal)
                            .frame(width: MPTopBarMetrics.button, height: MPTopBarMetrics.button)
                            .background(Circle().fill(palette.signal))
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("New clip")
                    .accessibilityHint("Record or upload, then choose who hears it")
                }
            }
        }
        .frame(maxWidth: .infinity)
        .padding(.horizontal, 16)
        .frame(height: Self.topRowHeight)
        .overlay(alignment: .bottomLeading) {
            if showsPills {
                let onHome = listenMode == nil
                let showCatchUp = !onHome && keyManager.isLoggedIn && catchUpCount > 0
                let showNew = onHome && feedVM.pendingNewPostsCount > 0
                let toApprove = onHome ? waitingPicks.count : 0
                HStack(spacing: 8) {
                    if toApprove > 0 {
                        // Only the MiniPicks account: clips to hear before they're public.
                        Button { showPicks = true } label: {
                            Label("Approve · \(toApprove)", systemImage: "checkmark.seal.fill")
                                .font(.system(size: 14, weight: .semibold))
                                .foregroundColor(palette.onSignal)
                                .padding(.horizontal, 14)
                                .frame(minHeight: 36)
                                .background(Capsule().fill(palette.signal))
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("Waiting for you: \(toApprove) to approve")
                    }
                    if showCatchUp {
                        // Plays your new private notes, then group notes, one after another.
                        Button { startCatchUp() } label: {
                            Label("Play new notes · \(catchUpCount)", systemImage: "play.fill")
                                .font(.system(size: 14, weight: .semibold))
                                .foregroundColor(palette.onSignal)
                                .padding(.horizontal, 14)
                                .frame(minHeight: 36)
                                .background(Capsule().fill(palette.signal))
                        }
                        .buttonStyle(.plain)
                        .accessibilityHint("Plays your new private and group notes one after another")
                    }
                    if showNew {
                        Button {
                            feedVM.applyPendingNewPosts()
                        } label: {
                            Label("\(feedVM.pendingNewPostsCount) new", systemImage: "arrow.up")
                                .font(.system(size: 14, weight: .semibold))
                                .foregroundColor(palette.onAccent)
                                .padding(.horizontal, 14)
                                .frame(minHeight: 36)
                                .background(Capsule().fill(palette.accent))
                        }
                        .buttonStyle(.plain)
                    }
                }
                .frame(maxWidth: .infinity)
                .offset(y: Self.pillRowHeight - 4)
                .transition(.opacity)
            }
        }
    }

    private func topTab(_ title: String, isOn: Bool, isOpen: Bool, badge: Int = 0, chevron: Bool = true,
                        action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(spacing: 8) {
                HStack(spacing: 6) {
                    Text(title).font(.system(size: 17, weight: isOn ? .semibold : .regular)).lineLimit(1)
                    if badge > 0 {
                        Text("\(min(badge, 99))")
                            .font(.system(size: 11, weight: .bold)).foregroundColor(palette.onSignal)
                            .padding(.horizontal, 5).frame(minWidth: 18, minHeight: 18)
                            .background(Capsule().fill(palette.signal))
                            .accessibilityLabel("\(badge) unheard")
                    }
                    if chevron {
                        Image(systemName: "chevron.down").font(.system(size: 11, weight: .bold))
                            .rotationEffect(.degrees(isOpen ? 180 : 0))
                    }
                }
                .foregroundColor(isOn || isOpen ? palette.hiText : palette.secondaryText)
                Capsule()
                    .fill(isOn ? palette.signal : .clear)
                    .frame(width: 80, height: 3.5)
                    .shadow(color: isOn ? palette.signal.opacity(0.6) : .clear, radius: 4)
            }
            .frame(maxWidth: .infinity)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    private func toggleMenu(_ name: String) {
        menuPost = nil
        barHidden = false
        openMenu = openMenu == name ? nil : name
    }

    @ViewBuilder
    private func headerMenu(_ name: String) -> some View {
        Group {
            switch name {
            case "topics":
                MPTopicsMenu(filters: $filters)
                    .padding(.horizontal, 16)
            case "time":
                MPTimeMenu(sort: $feedVM.clipSort, range: $filters.range)
                    .padding(.horizontal, 16)
            default:
                feedMenu.padding(.horizontal, 16)
            }
        }
        .padding(.top, Self.topRowHeight)
        .transition(.opacity.combined(with: .scale(scale: 0.96, anchor: .top)))
    }

    /// The feeds that are on, in menu order.
    private var activeFeedNames: [String] {
        [FeedFilter.miniPicks, .following, .global].filter { feedVM.selection.isActive($0) }.map { Self.title(for: $0) }
    }

    /// "MiniPicks", or "2 feeds" when feeds are mixed (the menu shows which; the tab has little room).
    private var feedLabel: String {
        let names = activeFeedNames
        guard let first = names.first else { return "MiniPicks" }
        return names.count > 1 ? "\(names.count) feeds" : first
    }

    private var feedMenu: some View {
        let replies = !feedVM.selection.repliesEnabled.isEmpty
        var items: [MPMenuItem?] = [
            feedItem(.miniPicks, "sparkles"),
            feedItem(.following, "person"),
            feedItem(.global, "globe"),
            nil,
            // Topics and Time live here now (same menus as before, one tap further in).
            MPMenuItem(id: "topics", title: "Topics: \(filters.isTopicsDefault ? "All" : filters.topicsLabel)", systemImage: "number") { openMenu = "topics" },
            MPMenuItem(id: "time", title: "Time: \(timeLabel)", systemImage: "clock") { openMenu = "time" }
        ]
        items.append(nil)
        items.append(MPMenuItem(id: "replies", title: "Include replies", accessory: .toggle(replies)) {
            Task { await feedVM.setRepliesForAll(!replies) }
        })
        return MPDropdownMenu(items: items, width: 270, note: "Tap a feed to switch to it. Tap ⊕ to mix it in.")
    }

    private func feedItem(_ filter: FeedFilter, _ image: String) -> MPMenuItem {
        MPMenuItem(id: filter.rawValue, title: Self.title(for: filter), systemImage: image,
                   accessory: .mix(feedVM.selection.isActive(filter)),
                   mixAction: {
            // The circle mixes feeds; the menu stays open so several can be ticked in one go.
            if filter == .following && !keyManager.isLoggedIn {
                openMenu = nil
                signIn { Task { await feedVM.toggleFilterCombined(filter) } }
                return
            }
            if feedVM.selection.activeFilters == [filter] {
                toastStore.show("Keep at least one feed on", type: .info)
                return
            }
            Task { await feedVM.toggleFilterCombined(filter) }
        }) {
            // The name switches to just that feed, and the menu gets out of the way.
            openMenu = nil
            if filter == .following && !keyManager.isLoggedIn { signIn { Task { await feedVM.toggleFilter(filter) } }; return }
            guard feedVM.selection.activeFilters != [filter] else { return }
            Task { await feedVM.toggleFilter(filter) }
        }
    }

    private static func title(for filter: FeedFilter) -> String {
        switch filter {
        case .miniPicks: return "MiniPicks"
        case .following: return "Follow"
        case .global: return "Global"
        case .custom: return "Custom"
        }
    }

    /// After a filter change, moves off a clip the filters now hide.
    private func jumpToFirstVisibleIfNeeded() {
        guard let current = feedVM.currentPost, !feedVM.isVisible(current),
              let index = feedVM.posts.firstIndex(where: { feedVM.isVisible($0) }) else { return }
        feedVM.play(at: index)
    }

    /// The feed, with the top bar and the pills floating over it. Like Twitter, the top bar steps
    /// away while reading down and comes back on the first scroll up. It slides over the list
    /// rather than resizing it: a list that changes size mid-drag drops the drag.
    private var listenTab: some View {
        ZStack(alignment: .top) {
            feedList.erased()
                .opacity(showsChatsList ? 0 : 1)
                .allowsHitTesting(!showsChatsList)
                .accessibilityHidden(showsChatsList)
            if showsChatsList { chatsPage.erased() }
            VStack(spacing: 0) {
                if !inConversation { filterRow }
                if inConversation {
                    conversationBar
                        .background(GeometryReader { geo in
                            Color.clear
                                .onAppear { conversationBarHeight = geo.size.height }
                                .onChange(of: geo.size.height) { _, height in conversationBarHeight = height }
                        })
                }
            }
            .background(palette.background.ignoresSafeArea(edges: .top))
        }
    }

    private var showsChatsList: Bool { listenMode != nil && !inConversation }

    /// Which list or conversation is open; the feed scrolls to the right place when it changes.
    private var openedPlace: String {
        let parts: [String?] = [listenMode, privatePeer, selectedGroup]
        return parts.map { $0 ?? "" }.joined()
    }

    /// The list of chats scrolls on its own. Sharing the feed's list, it could stay blank on
    /// iOS 27 when the feed had been scrolled far down.
    private var chatsPage: some View {
        ScrollView {
            chatsList
                .padding(.top, 9)
                .padding(.bottom, 150)
        }
        .scrollIndicators(.hidden)
        .safeAreaInset(edge: .top, spacing: 0) { Color.clear.frame(height: topRow) }
        .refreshable {
            if let signer = try? keyManager.makePrivateSigner() { await privateChats.refresh(signer: signer, force: true) }
        }
    }

    private var feedList: some View {
        ScrollViewReader { proxy in
            // Built in steps, so the compiler can check each in reasonable time.
            let base = ScrollView {
                LazyVStack(alignment: .leading, spacing: 0) {
                    Color.clear.frame(height: 1).id("page-top")
                    if inConversation {
                        conversationContent
                    } else if listenMode == nil {
                        feedContent
                    }
                }
                .padding(.top, 8)
                // Room below, so even the last clips can play at the top.
                .padding(.bottom, listenMode != nil ? 150 : (feedVM.posts.isEmpty ? 120 : 340))
            }
            // Room for the floating top bar and pills, the same whether the bar is showing or not.
            .opacity(listHidden ? 0 : 1)
            .safeAreaInset(edge: .top, spacing: 0) {
                Color.clear.frame(height: topRow + (inConversation ? conversationBarHeight : 0))
            }
            .refreshable {
                // Friends' clips and clips to approve show on Home too, and come with the private notes.
                Task { if let signer = try? keyManager.makePrivateSigner() { await privateChats.refresh(signer: signer, force: true) } }
                await feedVM.retryLoad()
            }
            let following = base
            .onChange(of: feedVM.currentPost?.id) { _, id in
                // The playing clip always settles at the top; clips played before it stay above, a
                // scroll up away. Only a list being scrolled right now is left alone.
                guard let id, scrollTrack.startOffset == nil, Date().timeIntervalSince(scrollTrack.lastUserScroll) > 2.5 else { return }
                // The next clip lands at the top in one clean move. The finished card shrinks
                // and the new one grows at the same moment, so an animated scroll aims at a spot
                // that is still moving and has to correct itself (the "jump"). Instead the list is
                // placed straight away, then placed again once the new card has its real height.
                barHidden = false
                var cut = Transaction()
                cut.disablesAnimations = true
                withTransaction(cut) { listHidden = true }
                // Only as long as the first two placings take: a longer gap reads as a glitch.
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.14) {
                    withAnimation(.easeOut(duration: 0.2)) { listHidden = false }
                }
                for delay in [0.02, 0.1, 0.25, 0.6] {
                    DispatchQueue.main.asyncAfter(deadline: .now() + delay) {
                        guard scrollTrack.startOffset == nil, feedVM.currentPost?.id == id,
                              Date().timeIntervalSince(scrollTrack.lastUserScroll) > 2.5 else { return }
                        var t = Transaction()
                        t.disablesAnimations = true
                        withTransaction(t) { proxy.scrollTo(id, anchor: UnitPoint(x: 0.5, y: 0.015)) }
                    }
                }
            }
            let scroll = following
            .onChange(of: openedPlace) { _, _ in
                // Lists open at the top; a conversation at its newest note (the bottom, like a chat).
                for delay in [0.05, 0.3, 0.7] {
                    DispatchQueue.main.asyncAfter(deadline: .now() + delay) {
                        if inConversation {
                            proxy.scrollTo("conv-bottom", anchor: .bottom)
                        } else if listenMode != nil {
                            proxy.scrollTo("page-top", anchor: .top)
                        } else if let id = feedVM.currentPost?.id {
                            proxy.scrollTo(id, anchor: UnitPoint(x: 0.5, y: 0.015))
                        }
                    }
                }
            }
            .onChange(of: scrollToBottomTick) { _, _ in
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) { proxy.scrollTo("conv-bottom", anchor: .bottom) }
            }
            .onChange(of: conversationMessages.count) { _, _ in
                if inConversation {
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) { proxy.scrollTo("conv-bottom", anchor: .bottom) }
                }
            }
            .onChange(of: feedVM.posts.isEmpty) { _, empty in
                // First load: start with the playing clip at the top too.
                guard !empty, let id = feedVM.currentPost?.id else { return }
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) { proxy.scrollTo(id, anchor: UnitPoint(x: 0.5, y: 0.015)) }
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.8) { proxy.scrollTo(id, anchor: UnitPoint(x: 0.5, y: 0.015)) }
            }

            Group {
                scroll
                    .scrollIndicators(.hidden)
                    .overlay(alignment: .topTrailing) { scrollLine }
                    .onScrollGeometryChange(for: [CGFloat].self) {
                        [$0.contentOffset.y + $0.contentInsets.top, $0.contentSize.height,
                         $0.containerSize.height - $0.contentInsets.top - $0.contentInsets.bottom]
                    } action: { _, g in
                        let scrollable = max(1, g[1] - g[2])
                        scrollTrack.fraction = min(1, max(0, g[0] / scrollable))
                        scrollTrack.visible = min(1, max(0.06, g[2] / max(1, g[1])))
                    }
                    .onScrollPhaseChange { _, phase, context in
                        let scrolling = phase != .idle
                        if scrollTrack.isScrolling != scrolling { withAnimation(.easeOut(duration: 0.25)) { scrollTrack.isScrolling = scrolling } }
                        switch phase {
                        case .tracking, .interacting, .decelerating:
                            if scrollTrack.startOffset == nil { scrollTrack.startOffset = context.geometry.contentOffset.y + context.geometry.contentInsets.top }
                            scrollTrack.lastUserScroll = Date()
                        default:
                            scrollTrack.startOffset = nil
                        }
                    }
                    .onScrollGeometryChange(for: CGFloat.self) { $0.contentOffset.y + $0.contentInsets.top } action: { _, offset in
                        // At the top the bar always shows (a pull to refresh springs back "down").
                        if offset < 40 {
                            if barHidden { barHidden = false }
                            if scrollTrack.startOffset != nil { scrollTrack.startOffset = offset }
                            return
                        }
                        guard let start = scrollTrack.startOffset, abs(offset - start) >= 24 else { return }
                        barHidden = listenMode == nil && offset > start
                        scrollTrack.startOffset = offset
                    }
                    .onDisappear { scrollTrack.startOffset = nil }
            }
        }
    }

    /// A thin line on the right that always shows there's more above or below, and where you are.
    private var scrollLine: some View { MPScrollLine(model: scrollTrack, top: topRow + 6) }

    // MARK: Feed

    @ViewBuilder
    private var feedContent: some View {
        let loaded = feedVM.posts.enumerated().filter { !feedVM.hiddenIds.contains($0.element.id) }
        let visible = loaded.filter { feedVM.isVisible($0.element) }
        if visible.isEmpty, feedVM.isLooking {
            lookingView
        } else if visible.isEmpty, !loaded.isEmpty {
            noMatchesView
        } else if visible.isEmpty {
            statusView
        } else {
            // No "you've heard every MiniPick" banner; the cards speak for themselves.
            ForEach(Array(visible.enumerated()), id: \.element.element.id) { order, item in
                let index = item.offset, post = item.element
                // One view per clip: with the heading loose beside the card, the list had to build
                // every card at once to count them.
                VStack(alignment: .leading, spacing: 0) {
                    if order > 0, visible[order - 1].offset == feedVM.currentIndex {
                        HStack(spacing: 8) {
                            Text("UP NEXT")
                                .font(.system(size: 12.5, weight: .semibold)).tracking(1.6)
                                .foregroundColor(palette.text)
                            Text("\(visible.count - order)\(feedVM.hasMore ? "+" : "")")
                                .font(.system(size: 11, weight: .semibold, design: .monospaced))
                                .foregroundColor(palette.secondaryText)
                                .padding(.horizontal, 7).padding(.vertical, 2)
                                .background(Capsule().fill(palette.idleButton.opacity(0.3)))
                            Rectangle().fill(LinearGradient(colors: [palette.rim, .clear], startPoint: .leading, endPoint: .trailing))
                                .frame(height: 1)
                        }
                        .padding(.leading, 24)
                        .padding(.trailing, 18)
                        .padding(.top, 4)
                        .padding(.bottom, 10)
                        .accessibilityElement(children: .combine)
                        .accessibilityAddTraits(.isHeader)
                    }
                    ListenCard(
                        post: post,
                        isCurrent: index == feedVM.currentIndex,
                        audioPlayer: audioPlayer,
                        isFollowing: contactList.isFollowing(post.pubkey),
                        showFollow: !post.isFriendsOnly && keyManager.isLoggedIn && post.pubkey != keyManager.publicKeyHex && post.pubkey != MiniPicksConfig.ownerPubkey,
                        onPlay: { scrollTrack.lastUserScroll = .distantPast; feedVM.play(at: index) },
                        onSeek: { fraction in
                            if index == feedVM.currentIndex { audioPlayer.seek(to: fraction) } else { scrollTrack.lastUserScroll = .distantPast; feedVM.play(at: index) }
                        },
                        onProfile: { profilePost = post },
                        onFollow: { requireLogin { contactList.toggle(pubkey: post.pubkey) { toastStore.show("Couldn't load your follows. Try again", type: .error) } } },
                        onExpand: { expandedPost = post },
                        actions: actions(for: post),
                        compact: true,
                        isHeard: heard.contains(post.id) || ((showsCaughtUp || index != feedVM.currentIndex) && feedVM.isHeard(post)),
                        isSilent: feedVM.isSilent(post),
                        footer: openThreadId == post.id ? AnyView(
                            MPReplyThread(
                                loader: threads.loader(for: post, relayPool: relayPool),
                                player: replyPlayer,
                                playingId: $playingReplyId,
                                onLike: { reply in
                                    requireLogin {
                                        threads.loader(for: post, relayPool: relayPool).toggleLike(reply, keyManager: keyManager)
                                    }
                                },
                                onViewAll: { allRepliesPost = post },
                                onReply: { requireLogin { replyRecordPost = post } }
                            )
                        ) : nil,
                        onReply: post.isMine(keyManager.publicKeyHex) && post.isFriendsOnly ? nil : { reply(to: post) },
                        position: String(format: "%02d/%02d", order + 1, visible.count),
                        replies: index == feedVM.currentIndex && post.commentsCount > 0 ? threads.loader(for: post, relayPool: relayPool) : nil,
                        feedOnly: true,
                        audience: post.audience,
                        onAudience: post.isFriendsOnly && !post.isOnlyMe && post.isMine(keyManager.publicKeyHex) ? { showFriends = true } : nil,
                        onShelf: true
                    )
                    // As in the design: the playing card a little wider than the up-next cards.
                    .padding(.horizontal, index == feedVM.currentIndex ? 10 : 12)
                    .padding(.bottom, 14)
                }
                .id(post.id)
                .onAppear {
                    if order >= visible.count - 4 { Task { await feedVM.loadNextPage() } }
                }
            }
            feedFooter
        }
    }

    private var isMiniPicksOnly: Bool { feedVM.selection.activeFilters == [.miniPicks] }

    private var showsCaughtUp: Bool { isMiniPicksOnly ? feedVM.miniPicksCaughtUp : feedVM.feedCaughtUp }

    /// Under the last card: a small spinner while more clips load, or a calm end-of-feed card.
    @ViewBuilder
    private var feedFooter: some View {
        if feedVM.isLooking {
            feedSpinner
        } else if case .loadingMore = feedVM.status {
            feedSpinner
        }
        // No "You're caught up" message at the end of the list.
    }

    private var feedSpinner: some View {
        ProgressView().tint(palette.secondaryText).frame(maxWidth: .infinity).padding(.vertical, 18)
    }

    private var lookingView: some View {
        VStack(spacing: 12) {
            ProgressView().tint(palette.secondaryText)
            Text("Looking for clips…").font(MPFont.meta).foregroundColor(palette.secondaryText)
        }
        .frame(maxWidth: .infinity)
        .padding(.top, 80)
    }

    /// Grey placeholder cards in the shape of real ones, so the screen doesn't jump when clips
    /// arrive (instead of a lone spinner).
    private var loadingCards: some View {
        VStack(spacing: 9) {
            ForEach(0..<4, id: \.self) { index in
                MPLoadingCard(seed: index)
                    .padding(.leading, 20)
                    .padding(.trailing, 16)
            }
        }
        .padding(.top, 4)
        .accessibilityElement()
        .accessibilityLabel("Loading clips")
    }

    @ViewBuilder
    private var statusView: some View {
        if case .loading = feedVM.status { loadingCards } else if case .idle = feedVM.status { loadingCards } else {
            statusMessage
        }
    }

    private var statusMessage: some View {
        VStack(spacing: 14) {
            switch feedVM.status {
            case .idle, .loading:
                EmptyView()
            case .failed(let message):
                Text("Couldn't load the feed").font(MPFont.cardTitle).foregroundColor(palette.text)
                Text(message).font(MPFont.meta).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
                retryButton
            default:
                Text("Nothing here yet").font(MPFont.cardTitle).foregroundColor(palette.text)
                retryButton
                if keyManager.isLoggedIn { shareMeButton }
            }
        }
        .frame(maxWidth: .infinity)
        .padding(.top, 80)
        .padding(.horizontal, 32)
    }

    /// Clips are loaded, but the Topics or Time filters hide them all.
    private var noMatchesView: some View {
        VStack(spacing: 14) {
            Text(filters == MPClipFilters() ? "Nothing new here." : "Nothing matches these filters.")
                .font(MPFont.cardTitle).foregroundColor(palette.text)
            Text(filters == MPClipFilters() ? "News older than \(MPClipFilters.newsDays) days leaves the feeds. Pull down to check for new clips."
                 : "No clips like this in your feeds yet. Try another topic, or add Global from the feed menu.")
                .font(MPFont.meta).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
            if filters != MPClipFilters() {
                Button {
                    filters = MPClipFilters()
                    feedVM.clipSort = .newest
                } label: {
                    Text("Clear filters").font(MPFont.pill).foregroundColor(palette.text)
                        .padding(.horizontal, 18).frame(minHeight: 42).mpGlassCapsule()
                }
                .buttonStyle(.plain)
            }
        }
        .frame(maxWidth: .infinity)
        .padding(.top, 80)
        .padding(.horizontal, 32)
    }

    private var retryButton: some View {
        Button { Task { await feedVM.retryLoad() } } label: {
            Text("Try again").font(MPFont.pill).foregroundColor(palette.text)
                .padding(.horizontal, 18).frame(minHeight: 42).mpGlassCapsule()
        }
        .buttonStyle(.plain)
    }

    private func actions(for post: AudioPost, inExpanded: Bool = false) -> [MPAction] {
        if post.isFriendsOnly {
            return privateChats.messages.first { $0.id == post.id }.map(privateActions) ?? []
        }
        return [
            MPAction(id: "like", systemImage: "heart", activeSystemImage: "heart.fill", count: post.likes,
                     isActive: post.isLiked, accessibilityLabel: "Like, \(post.likes)") {
                requireLogin { feedVM.toggleLike(postId: post.id) }
            },
            MPAction(id: "replies", systemImage: "bubble.left", activeSystemImage: "bubble.left.fill",
                     count: post.commentsCount, isActive: !inExpanded && openThreadId == post.id,
                     accessibilityLabel: "Voice replies, \(post.commentsCount)") {
                if inExpanded {
                    allRepliesPost = post
                } else {
                    withAnimation(.spring(response: 0.3, dampingFraction: 0.9)) {
                        openThreadId = openThreadId == post.id ? nil : post.id
                    }
                }
            },
            MPAction(id: "repost", systemImage: "arrow.2.squarepath", count: post.reposts,
                     isActive: post.isReposted, accessibilityLabel: "Repost, \(post.reposts)") {
                requireLogin { feedVM.toggleRepost(postId: post.id) }
            },
            MPAction(id: "zap", systemImage: "bolt", activeSystemImage: "bolt.fill", count: post.zaps,
                     isActive: post.isZapped, accessibilityLabel: "Zap, \(post.zaps) sats") {
                requireLogin { zapPost = post }
            },
            MPAction(id: "save", systemImage: "bookmark", activeSystemImage: "bookmark.fill", count: post.saves,
                     isActive: post.isBookmarked,
                     accessibilityLabel: (post.isBookmarked ? "Saved" : "Save") + ", \(post.saves ?? 0)") {
                requireLogin {
                    toastStore.show(post.isBookmarked ? "Removed from saved" : "Saved", type: .success)
                    feedVM.toggleBookmark(postId: post.id)
                }
            },
            MPAction(id: "more", systemImage: "square.and.arrow.up", accessibilityLabel: "Share and more") {
                openMenu = nil
                menuPost = menuPost?.id == post.id ? nil : post
            }
        ]
    }

    /// A public clip gets a public voice reply; a friend's clip is answered in your chat with them.
    private func reply(to post: AudioPost) {
        guard post.isFriendsOnly else { requireLogin { replyRecordPost = post }; return }
        guard !post.isMine(keyManager.publicKeyHex), let message = privateChats.messages.first(where: { $0.id == post.id }) else { return }
        expandedPost = nil
        openPrivateChat(post.pubkey, autoplay: false)
        replyTarget = message
    }

    // MARK: Clips from friends

    /// Changes when someone is followed, made a friend or accepted, or the account changes.
    private var friendsKey: Int {
        var hasher = Hasher()
        hasher.combine(contactList.followedPubkeys)
        hasher.combine(friendList.friends)
        hasher.combine(keyManager.publicKeyHex)
        return hasher.finalize()
    }

    private var friendsClips: [NIP17.Message] {
        keyManager.isLoggedIn ? privateChats.friendsClips(blocked: blockList.blockedPubkeys) : []
    }

    /// The clips friends shared, for the feed: they play in Follow among the public ones.
    private var friendPosts: [AudioPost] {
        friendsClips.map { message in
            var post = privatePost(message)
            post.title = message.title ?? ""
            post.friendsOnly = privateChats.isOnlyMe(message) ? AudioPost.onlyMe : message.friendCount ?? 0
            return post
        }
    }

    /// Clips from friends not heard yet: a row above the chats, so an alert never leads nowhere.
    private var newFriendsClips: [NIP17.Message] { friendsClips.filter(privateChats.isUnheard) }

    private func playFriendsClip(_ message: NIP17.Message) {
        feedVM.showFriendClips(friendPosts)
        if listenMode != nil { closePrivateChat() }
        tab = "listen"
        Task { await feedVM.playFriendClip(message.id) }
    }

    @ViewBuilder
    private var friendsClipsRow: some View {
        let new = newFriendsClips
        if let first = new.last {
            let name = firstName(first.sender)
            Button { playFriendsClip(first) } label: {
                HStack(spacing: 12) {
                    MPAvatar(name: name, imageURL: privateChats.avatar(for: first.sender), size: 42)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(new.count == 1 ? "New clip from \(name)" : "\(new.count) new clips from friends")
                            .font(.system(size: 16, weight: .semibold)).foregroundColor(palette.hiText).lineLimit(1)
                        Text("Plays in Follow").font(.system(size: 13.5)).foregroundColor(palette.secondaryText)
                    }
                    Spacer()
                    Image(systemName: "play.fill").font(.system(size: 14)).foregroundColor(palette.signal)
                }
                .padding(12)
                .background(RoundedRectangle(cornerRadius: 16).fill(palette.signal.opacity(0.08)))
                .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(palette.signal.opacity(0.35), lineWidth: 1))
            }
            .buttonStyle(.plain)
            .padding(.bottom, 6)
        }
    }

    /// MiniPicks clips to approve, behind a button on Home. Empty for every account but MiniPicks itself.
    private var waitingPicks: [NIP17.Message] {
        keyManager.isLoggedIn ? privateChats.waitingPicks(blocked: blockList.blockedPubkeys) : []
    }

    // MARK: Share menu

    private func shareMenu(for post: AudioPost) -> some View {
        var items: [MPMenuItem?] = [
            MPMenuItem(id: "share", title: "Share", systemImage: "square.and.arrow.up") { menuPost = nil; share(post) },
            MPMenuItem(id: "video", title: "Share as video", systemImage: "play.rectangle") {
                menuPost = nil
                Task {
                    let link = await ClipLink.short(for: post, relayHints: settings.activeRelays)
                    ClipVideoShare.shared.share(post, link: link) { toastStore.show("Couldn't make the video. Try again.", type: .error) }
                }
            },
            MPMenuItem(id: "copy", title: "Copy link", systemImage: "link") {
                menuPost = nil
                ClipLink.copy(post, relayHints: settings.activeRelays) { toastStore.show("Link copied", type: .success) }
            },
            MPMenuItem(id: "hide", title: "Not interested", systemImage: "eye.slash") {
                menuPost = nil
                feedVM.hide(post.id)
                toastStore.show("Hidden. You'll see less like this", type: .info)
            }
        ]
        if post.pubkey != keyManager.publicKeyHex {
            items.append(MPMenuItem(id: "block", title: "Block \(post.username)", systemImage: "nosign", isDestructive: true) {
                menuPost = nil
                blockPost = post
            })
            items.append(MPMenuItem(id: "report", title: "Report", systemImage: "flag", isDestructive: true) {
                menuPost = nil
                reportTarget = MPReportTarget(pubkey: post.pubkey, name: post.username, eventId: post.id)
            })
        }
        return MPDropdownMenu(items: items, width: 250)
        .padding(.trailing, 16)
        .padding(.bottom, 96)
        .transition(.opacity.combined(with: .scale(scale: 0.96, anchor: .bottomTrailing)))
    }

    private var dismissLayer: some View {
        Color.black.opacity(0.001)
            .ignoresSafeArea()
            .onTapGesture { openMenu = nil; menuPost = nil }
    }

    // MARK: Private chat on Listen (design screen 2)

    private var privateUnheard: Int {
        privateChats.unheardCount(follows: contactList.followedPubkeys, blocked: blockList.blockedPubkeys)
    }

    /// Checks the inbox now and then while the app is open. Only new notes are opened each time.
    /// Not with the screen locked or another app in front, where only the sound plays on: an alert
    /// tells about new notes there, and coming back checks at once.
    private func keepPrivateNotesFresh() async {
        while !Task.isCancelled {
            if UIApplication.shared.applicationState != .background,
               keyManager.isLoggedIn, let signer = try? keyManager.makePrivateSigner() {
                await privateChats.refresh(signer: signer)
            }
            try? await Task.sleep(nanoseconds: 90 * 1_000_000_000)
        }
    }

    private var groupUnheard: Int {
        privateChats.groupUnheard(follows: contactList.followedPubkeys, blocked: blockList.blockedPubkeys)
    }

    // MARK: Private and Groups (a list first, then one conversation)

    /// An alert was tapped: open the chats, once there is a signed-in screen to open them on.
    private func openChatsFromAlert() {
        guard PushNotifications.shared.openPrivateWaiting, linksReady, keyManager.isLoggedIn else { return }
        // For another account on this phone: that one first. Once it's in use this runs again.
        if let account = PushNotifications.shared.openAccount {
            PushNotifications.shared.openAccount = nil
            if account != keyManager.publicKeyHex, keyManager.switchTo(account) {
                FeedCache.shared.clearAll()
                toastStore.show("Switched to your other account", type: .success)
                return
            }
        }
        PushNotifications.shared.openPrivateWaiting = false
        openChats()
    }

    /// Private tab: the list of private chats. Tapping it again inside a chat goes back to the list.
    /// Chats: groups and private chats in one list.
    private func openChats() {
        openMenu = nil
        feedVM.goQuiet()
        if isPlayingPrivate, inConversation { audioPlayer.pause() }
        listenMode = "chats"
        selectedGroup = nil
        privatePeer = nil
        privateCurrentId = nil
        replyTarget = nil
        if tab != "chats" { tab = "chats" }
        privateChats.markNewPeopleSeen(follows: contactList.followedPubkeys, blocked: blockList.blockedPubkeys)
        refreshPrivate()
        askAboutNotificationsOnce()
    }

    private var showsListenLayer: Bool { tab == "listen" || (tab == "chats" && listenMode != nil) }
    private var chatsUnheard: Int { keyManager.isLoggedIn ? privateUnheard + groupUnheard + newFriendsClips.count + newPeople : 0 }
    private var newPeople: Int { privateChats.newPeopleCount(follows: contactList.followedPubkeys, blocked: blockList.blockedPubkeys) }

    /// Once, after signing in or when Chats first opens: would they like to hear about new notes?
    private func askAboutNotificationsOnce() {
        guard keyManager.isLoggedIn, !PushNotifications.shared.asked, !PushNotifications.shared.enabled else { return }
        askPush = true
    }

    private func refreshPrivate() {
        Task { if let signer = try? keyManager.makePrivateSigner() { await privateChats.refresh(signer: signer) } }
    }

    private var inConversation: Bool { listenMode != nil && (privatePeer != nil || selectedGroup != nil) }

    /// ‹ back: from a conversation to its list.
    private func backToList() {
        catchingUp = false
        if listenMode != nil { listenMode = "chats" }
        if isPlayingPrivate { audioPlayer.pause() }
        privatePeer = nil
        selectedGroup = nil
        privateCurrentId = nil
        replyTarget = nil
    }

    /// `autoplay: false` when looking inside a group before joining: nothing plays until tapped.
    private func openGroup(_ id: String, autoplay: Bool = true) {
        feedVM.goQuiet()
        listenMode = "groups"
        if tab != "chats" { tab = "chats" }
        privatePeer = nil
        replyTarget = nil
        selectedGroup = id
        startConversation(privateChats.group(id, blocked: blockList.blockedPubkeys)?.messages ?? [], autoplay: autoplay)
    }

    /// /u/<npub> opens a private chat with that person (after sign-in); /clip/<id> plays the clip.
    private func openLink(_ link: AppLink) {
        showSearch = false
        switch link {
        case .person(let pubkey):
            guard pubkey != keyManager.publicKeyHex else { return }
            if keyManager.isLoggedIn {
                openPrivateChat(pubkey)
                // Nothing has been said yet, so nothing else asks for their name.
                Task { await privateChats.loadProfiles([pubkey]) }
            } else {
                // Signing in reloads the chats; the link opens once that's done.
                pendingLink = link
                feedVM.goQuiet()
                signIn {}
            }
        case .profile(let pubkey):
            feedVM.goQuiet()
            // Another sheet may just be closing.
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.8) { profilePost = personPost(pubkey) }
        case .short(let short):
            // Kept until there's an account, in case MiniPod is closed before that.
            if short.isPrivate { InviteBook.pending = short.url }
            if short.kind != .clip { feedVM.goQuiet() }
            Task {
                do {
                    switch short.kind {
                    case .clip: openLink(.clip(id: try await ShortLinks.openClip(short.code)))
                    case .person:
                        let pubkey = try await ShortLinks.openPerson(short.code)
                        openLink(short.profile ? .profile(pubkey: pubkey) : .person(pubkey: pubkey))
                    case .note, .group: openLink(.invite(try await ShortLinks.open(short)))
                    }
                } catch {
                    if case ShortLinks.Trouble.offline = error {} else { InviteBook.pending = nil }
                    toastStore.show(error.localizedDescription, type: .error)
                }
            }
        case .invite(let invite):
            if keyManager.isLoggedIn { InviteBook.pending = nil }
            // They tapped Reply or Join, then made a profile: do it now.
            if keyManager.isLoggedIn, actOnInvite { actOnInvite = false; act(on: invite); return }
            feedVM.goQuiet()
            if showLogin || linkInvite != nil {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.8) { linkInvite = .init(link: invite) }
            } else {
                linkInvite = .init(link: invite)
            }
        case .clip(let id):
            if let index = feedVM.posts.firstIndex(where: { $0.id == id }) {
                expandedPost = nil
                listenMode = nil
                tab = "listen"
                if !keyManager.isLoggedIn { linkAuthor = feedVM.posts[index] }
                feedVM.play(at: index)
                return
            }
            Task {
                let post = await FeedService(relayPool: relayPool).fetchPostsByIds([id]).first
                guard let post else {
                    toastStore.show("Couldn't find this clip", type: .error)
                    return
                }
                // Just installed: wait for the first feed load, or it would replace the clip.
                var waited = 0
                while !feedVM.firstLoadDone && waited < 60 { try? await Task.sleep(nanoseconds: 250_000_000); waited += 1 }
                listenMode = nil
                tab = "listen"
                if !keyManager.isLoggedIn { linkAuthor = post }
                feedVM.insertPreviewPost(post)
                // On a first launch the feed can load again just after; keep the clip on top
                // until it settles, unless the listener has moved on.
                let opened = Date()
                for _ in 0..<20 {
                    try? await Task.sleep(nanoseconds: 500_000_000)
                    if scrollTrack.lastUserScroll > opened || tab != "listen" { break }
                    if !feedVM.posts.contains(where: { $0.id == post.id }) || feedVM.currentPost?.id != post.id {
                        feedVM.insertPreviewPost(post)
                    }
                }
            }
        }
    }

    /// Who sent the invite that is waiting for this person to sign in.
    private var invitedBy: String? {
        if case .person(let pubkey)? = pendingLink { return pubkey }
        if case .invite(let invite)? = pendingLink { return invite.from }
        return nil
    }

    /// A new account was just made from someone's link: they hear about it (asking to join a group says
    /// it already), and their latest clip comes first on Home.
    private func joined(from link: AppLink?) {
        var inviter: String?, note: String?, tell = true
        switch link {
        case .person(let pubkey)?: inviter = pubkey
        case .invite(let invite)?: inviter = invite.from; note = invite.id; tell = invite.group == nil
        default: break
        }
        guard let inviter else { return }
        if tell, let signer = try? keyManager.makePrivateSigner() {
            Task { await privateChats.tellInviter(inviter, invite: note, signer: signer) }
        }
        Task {
            guard let post = await FeedService(relayPool: relayPool).fetchUserPosts(pubkey: inviter, limit: 5).first else { return }
            // Making the account loads the feed again: after that, or it would be replaced.
            for _ in 0..<20 {
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                if feedVM.firstLoadDone, !feedVM.posts.isEmpty { break }
            }
            feedVM.placeOnTop(post)
        }
    }

    /// Reply: their note waits in your chat with them. Join: asks them to add you.
    private func act(on invite: InviteLink) {
        privateChats.openInvite(invite)
        if invite.group != nil {
            tab = "chats"
            Task { await askToJoin(invite) }
        } else {
            openPrivateChat(invite.from, autoplay: false)
        }
    }

    private func askToJoin(_ invite: InviteLink) async {
        do {
            let signer = try keyManager.makePrivateSigner()
            try await privateChats.askToJoin(invite, signer: signer)
            let name = privateChats.firstName(for: invite.from)
            toastStore.show("Asked to join. You'll hear the group once \(name) adds you.", type: .success)
        } catch {
            toastStore.show("The request didn't reach them. Try again.", type: .error)
        }
    }

    /// "Not on MiniPod? Send a link": the note goes up scrambled and the link carries its key.
    private func sendAsLink(_ note: PendingNote) async {
        do {
            let signer = try keyManager.makePrivateSigner()
            let link = try await privateChats.makeNoteLink(note.url, seconds: note.seconds, signer: signer)
            let sheet = UIActivityViewController(activityItems: [link.message()], applicationActivities: nil)
            sheet.completionWithItemsHandler = { activity, completed, _, _ in
                // Closed without sending it anywhere: nobody has the link, so it's taken back.
                guard completed else { if activity == nil { InviteBook.stop(signer.publicKey, id: link.id) }; return }
                sentFromSheet = note.id
                sendToNote = nil
                toastStore.show("Link shared. They join, hear your note and reply.", type: .success)
            }
            ShareSheet.present(sheet)
        } catch {
            toastStore.show("Couldn't make the link. Check your connection and try again.", type: .error)
        }
    }
    private var opensPerson: Bool { invitedBy != nil }

    /// "Did someone invite you?" closed: open the pasted link, or start the clips that waited behind it.
    private func finishInviteQuestion() {
        if let link = pastedLink {
            pastedLink = nil
            openLink(link)
        } else if tab == "listen" {
            feedVM.startIfWaiting()
        }
    }

    private func openPrivateChat(_ peer: String, autoplay: Bool = true) {
        feedVM.goQuiet()
        listenMode = "private"
        if tab != "chats" { tab = "chats" }
        selectedGroup = nil
        replyTarget = nil
        privatePeer = peer
        startConversation(privateChats.conversation(with: peer)?.messages ?? [], autoplay: autoplay)
    }

    /// The oldest unheard voice note goes in the cassette and starts playing; new notes then play
    /// one after another. With nothing new, the newest note waits in the cassette.
    private func startConversation(_ newestFirst: [NIP17.Message], autoplay: Bool = true) {
        barHidden = false
        let voice = newestFirst.filter(\.isVoiceNote)
        if autoplay, let firstNew = voice.reversed().first(where: privateChats.isUnheard) {
            privateCurrentId = firstNew.id
            playPrivate(firstNew)
        } else {
            privateCurrentId = voice.first?.id
        }
    }

    /// Follow tab: back to the feed.
    private func closePrivateChat() {
        if isPlayingPrivate { audioPlayer.pause() }
        privatePeer = nil
        selectedGroup = nil
        privateCurrentId = nil
        replyTarget = nil
        listenMode = nil
    }

    private var isPlayingPrivate: Bool {
        !audioPlayer.isFeedPlayback && (audioPlayer.currentURL?.path.contains("/PrivateNotes/") ?? false)
    }

    /// The open conversation, oldest first (newest at the bottom, like a chat).
    private var conversationMessages: [NIP17.Message] {
        if let id = selectedGroup {
            return (privateChats.group(id, blocked: blockList.blockedPubkeys)?.messages ?? []).reversed()
        }
        if let peer = privatePeer { return (privateChats.conversation(with: peer)?.messages ?? []).reversed() }
        return []
    }

    /// When a private note ends, the next unheard one in the same conversation plays.
    private func playNextUnheard() {
        guard isPlayingPrivate, inConversation, let current = privateCurrentId else { return }
        let messages = conversationMessages
        guard let index = messages.firstIndex(where: { $0.id == current }) else { return }
        if let next = messages[(index + 1)...].first(where: { $0.isVoiceNote && privateChats.isUnheard($0) }) {
            playPrivate(next)
        } else if catchingUp {
            nextCatchUp()
        }
    }

    // MARK: Catch up and new-note banner

    private var catchUpCount: Int { privateUnheard + groupUnheard }

    private func hasNewVoice(_ messages: [NIP17.Message]) -> Bool {
        messages.contains { $0.isVoiceNote && privateChats.isUnheard($0) }
    }

    /// "Hey MiniPod, next": the same actions as the buttons.
    private func connectHandsFree() {
        let handsFree = HandsFree.shared
        handsFree.onAwake = { awake in
            audioPlayer.setVolume(awake ? 0.15 : 1)
            replyPlayer.setVolume(awake ? 0.15 : 1)
        }
        handsFree.onProblem = { toastStore.show($0, type: .error) }
        handsFree.onCommand = { command in
            #if DEBUG
            let before = feedVM.currentIndex
            defer { print("[hands-free test] \(command?.rawValue ?? "unknown"): clip \(before) -> \(feedVM.currentIndex), \(audioPlayer.state)") }
            #endif
            switch command {
            case .stop:
                AudioPlayer.pauseOthers(except: nil)
            case .play:
                guard audioPlayer.state != .playing, audioPlayer.state != .loading else { return }
                // Every way of playing a private note by voice goes through the same check.
                if isPlayingPrivate, Self.onPhoneSpeaker { toastStore.show(Self.tapForPrivate, type: .info); return }
                if audioPlayer.currentURL != nil { audioPlayer.play() } else { feedVM.play(at: feedVM.currentIndex) }
            case .next:
                if isPlayingPrivate, inConversation {
                    guard !Self.onPhoneSpeaker else { toastStore.show("Tap to play the next private message.", type: .info); return }
                    playNextUnheard()
                } else { feedVM.navigateNext() }
            case .back:
                if isPlayingPrivate {
                    guard !Self.onPhoneSpeaker else { toastStore.show(Self.tapForPrivate, type: .info); return }
                    audioPlayer.restartCurrent()
                } else { feedVM.navigatePrevious() }
            case .messages:
                guard keyManager.isLoggedIn, catchUpCount > 0 else { toastStore.show("No new messages", type: .info); return }
                // A voice isn't proof of who's asking: out loud on the phone's speaker, anyone nearby
                // would hear private notes. By voice they play on headphones, a car or a speaker you connected.
                guard !Self.onPhoneSpeaker else { toastStore.show(Self.tapForPrivate, type: .info); return }
                expandedPost = nil
                showSearch = false
                openChats()
                tab = "chats"
                startCatchUp()
            case nil:
                toastStore.show("Try: play, stop, next, go back, play my messages", type: .info)
            }
        }
        #if DEBUG
        // Development only: `-mpHear "hey minipod next|hey minipod stop"` acts as if that had been said.
        if let i = ProcessInfo.processInfo.arguments.firstIndex(of: "-mpHear"), i + 1 < ProcessInfo.processInfo.arguments.count {
            let sentences = ProcessInfo.processInfo.arguments[i + 1].components(separatedBy: "|")
            Task {
                try? await Task.sleep(nanoseconds: 25_000_000_000)
                await handsFree.hearText(sentences)
                print("[hands-free test] done")
            }
        }
        #endif
    }

    private static let tapForPrivate = "Private messages play by voice only with headphones or a connected speaker. Tap to play them here."

    /// Sound is coming out of the phone itself (not headphones, a car or a connected speaker).
    private static var onPhoneSpeaker: Bool {
        AVAudioSession.sharedInstance().currentRoute.outputs.contains { $0.portType == .builtInSpeaker || $0.portType == .builtInReceiver }
    }

    private func startCatchUp() {
        noteBanner = nil
        catchingUp = true
        nextCatchUp()
    }

    /// Opens the next chat with new notes (private first, then groups); its new notes play in order.
    private func nextCatchUp() {
        let follows = contactList.followedPubkeys, blocked = blockList.blockedPubkeys
        if let chat = privateChats.chats(follows: follows, blocked: blocked)
            .first(where: { !privateChats.mutedPeers.contains($0.peer) && hasNewVoice($0.messages) }) {
            openPrivateChat(chat.peer)
            return
        }
        if let group = privateChats.groups(follows: follows, blocked: blocked)
            .first(where: { !privateChats.mutedGroups.contains($0.id) && hasNewVoice($0.messages) }) {
            openGroup(group.id)
            return
        }
        catchingUp = false
        backToList()
        toastStore.show("You're all caught up", type: .info)
    }

    /// A new note from someone you talk to: say so with a banner rather than cutting in.
    private func announceNewNote() {
        let follows = contactList.followedPubkeys, blocked = blockList.blockedPubkeys
        let now = Int(Date().timeIntervalSince1970)
        let chats = privateChats.chats(follows: follows, blocked: blocked).filter { !privateChats.mutedPeers.contains($0.peer) }
        let groups = privateChats.groups(follows: follows, blocked: blocked).filter { !privateChats.mutedGroups.contains($0.id) }
        let candidates = chats.flatMap(\.messages) + groups.flatMap(\.messages)
            + friendsClips.filter { !privateChats.mutedPeers.contains($0.sender) }
        guard let newest = candidates
            .filter({ $0.isVoiceNote && privateChats.isUnheard($0) && $0.createdAt > now - 15 * 60 && !banneredIds.contains($0.id) })
            .max(by: { $0.createdAt < $1.createdAt }) else { return }
        banneredIds.formUnion(candidates.map(\.id))
        // Not while that chat is open or you're already in Private/Groups.
        guard listenMode == nil else { return }
        withAnimation(.spring(response: 0.35, dampingFraction: 0.9)) { noteBanner = newest }
        let id = newest.id
        Task {
            try? await Task.sleep(nanoseconds: 9_000_000_000)
            if noteBanner?.id == id { withAnimation { noteBanner = nil } }
        }
    }

    private func openBannerNote(_ message: NIP17.Message) {
        noteBanner = nil
        if privateChats.isFriendsClip(message) { playFriendsClip(message); return }
        let blocked = blockList.blockedPubkeys
        if let group = privateChats.groups(follows: contactList.followedPubkeys, blocked: blocked)
            .first(where: { $0.messages.contains { $0.id == message.id } }) {
            openGroup(group.id)
        } else {
            openPrivateChat(message.sender)
        }
    }

    @ViewBuilder
    private var noteBannerView: some View {
        if let message = noteBanner {
            let group = privateChats.groups(follows: contactList.followedPubkeys, blocked: blockList.blockedPubkeys)
                .first(where: { $0.messages.contains { $0.id == message.id } })
            HStack(spacing: 10) {
                MPAvatar(name: privateChats.name(for: message.sender), imageURL: privateChats.avatar(for: message.sender), size: 34)
                VStack(alignment: .leading, spacing: 1) {
                    Text(group.map { "\(firstName(message.sender)) in \($0.name)" } ?? "\(firstName(message.sender)) \(privateChats.isFriendsClip(message) ? "shared a clip" : "sent you a note")")
                        .font(.system(size: 15, weight: .semibold)).foregroundColor(palette.hiText).lineLimit(1)
                    Text(message.summary).font(.system(size: 12.5)).foregroundColor(palette.secondaryText)
                }
                Spacer(minLength: 4)
                Button("Listen") { openBannerNote(message) }
                    .font(.system(size: 15, weight: .bold)).foregroundColor(palette.onSignal)
                    .padding(.horizontal, 14).frame(minHeight: 40)
                    .background(Capsule().fill(palette.signal))
                Button { withAnimation { noteBanner = nil } } label: {
                    Image(systemName: "xmark").font(.system(size: 12, weight: .bold)).foregroundColor(palette.secondaryText)
                        .frame(width: 32, height: 40)
                }
                .accessibilityLabel("Dismiss")
            }
            .buttonStyle(.plain)
            .padding(.leading, 10).padding(.trailing, 4).padding(.vertical, 6)
            .mpGlass(in: RoundedRectangle(cornerRadius: 22, style: .continuous))
            .padding(.horizontal, 12)
            .transition(.move(edge: .bottom).combined(with: .opacity))
            .accessibilityElement(children: .contain)
        }
    }

    private func firstName(_ pubkey: String) -> String {
        pubkey == privateChats.myPubkey ? "You" : privateChats.firstName(for: pubkey)
    }

    // MARK: Lists

    /// Chats: groups and private chats in one list, newest first. Invites to groups and
    /// notes from people you don't follow (Requests) sit at the top.
    private var chatsList: some View {
        let follows = contactList.followedPubkeys, blocked = blockList.blockedPubkeys
        let chats = privateChats.chats(follows: follows, blocked: blocked)
        let groups = privateChats.groups(follows: follows, blocked: blocked)
        let invites = privateChats.groupInvites(follows: follows, blocked: blocked)
        let waiting = privateChats.requests(follows: follows, blocked: blocked).count
        let joinedPeople = privateChats.joinedFromLinks(blocked: blocked)
        let noteLinks = InviteBook.waitingNotes(privateChats.myPubkey)
        let rows: [(id: String, date: Int, group: PrivateChatStore.Group?, chat: PrivateChatStore.Conversation?)] =
            (groups.map { (id: "g" + $0.id, date: $0.latest?.createdAt ?? privateChats.localGroups[$0.id]?.updatedAt ?? 0, group: Optional($0), chat: nil) }
             + chats.map { (id: "p" + $0.peer, date: $0.latest.createdAt, group: nil, chat: Optional($0)) })
            .sorted { $0.date > $1.date }
        return VStack(alignment: .leading, spacing: 0) {
            friendsClipsRow
            if !push.enabled, !hidePushRow { turnOnRow }
            if rows.isEmpty && invites.isEmpty && waiting == 0 && privateChats.joinRequests(blocked: blocked).isEmpty
                && joinedPeople.isEmpty && noteLinks.isEmpty {
                // "No chats" only once the inbox was really read.
                if privateChats.isLoading && !privateChats.hasChecked {
                    checking
                } else if privateChats.couldNotCheck && !privateChats.hasChecked {
                    Text(keyManager.loginMethod == .bunker
                         ? "Couldn't open your chats. Your signer app may need you to allow MiniPod to read private notes. Pull down to try again."
                         : "Couldn't check your chats. Pull down to try again.")
                        .font(.system(size: 14.5)).foregroundColor(palette.secondaryText)
                        .multilineTextAlignment(.center).frame(maxWidth: .infinity).padding(.top, 60)
                } else {
                    welcome
                }
            } else {
                HStack(spacing: 8) {
                    Label("Only the people in a chat can hear it.", systemImage: "lock")
                        .font(.system(size: 12.5)).foregroundColor(palette.secondaryText)
                    Spacer(minLength: 4)
                    newGroupButton(big: false)
                }
                .padding(.bottom, 8)
                if waiting > 0 {
                    Button { showRequests = true } label: {
                        HStack(spacing: 12) {
                            Image(systemName: "tray").font(.system(size: 17)).foregroundColor(palette.signal)
                                .frame(width: 42, height: 42)
                                .overlay(Circle().strokeBorder(palette.signal, style: StrokeStyle(lineWidth: 1, dash: [3, 3])))
                            VStack(alignment: .leading, spacing: 1) {
                                Text("Requests").font(.system(size: 16, weight: .semibold)).foregroundColor(palette.hiText)
                                Text(waiting == 1 ? "1 new person sent you a note" : "\(waiting) new people sent you notes")
                                    .font(.system(size: 13.5)).foregroundColor(palette.secondaryText)
                            }
                            Spacer()
                            Image(systemName: "chevron.right").font(.system(size: 12, weight: .semibold)).foregroundColor(palette.secondaryText)
                        }
                        .padding(12)
                        .background(RoundedRectangle(cornerRadius: 16).fill(palette.signal.opacity(0.08)))
                        .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(palette.signal.opacity(0.35), lineWidth: 1))
                    }
                    .buttonStyle(.plain)
                    .padding(.bottom, 6)
                    .accessibilityLabel("Requests, \(waiting) waiting")
                }
                ForEach(privateChats.joinRequests(blocked: blocked), id: \.message.id) { request in
                    joinRequestCard(request.message, group: request.group)
                }
                ForEach(joinedPeople, id: \.id) { joinedCard($0) }
                ForEach(noteLinks) { noteLinkRow($0) }
                ForEach(privateChats.waitingToJoin(blocked: blocked), id: \.id) { item in
                    listRow(face: AnyView(groupIcon(size: 46)), title: item.asked.name,
                            summary: "Asked to join · \(firstName(item.asked.from)) will add you", time: "", unheard: false, isGroup: true) {}
                }
                ForEach(invites) { invite in
                    VStack(alignment: .leading, spacing: 8) {
                        HStack(spacing: 12) {
                            MPGroupFaces(store: privateChats, members: invite.members.subtracting([privateChats.myPubkey]).sorted(), size: 32)
                            VStack(alignment: .leading, spacing: 1) {
                                Text(invite.name).font(.system(size: 16, weight: .semibold)).foregroundColor(palette.hiText).lineLimit(1)
                                Text("\(firstName(invite.creator)) added you · \(invite.members.count) people")
                                    .font(.system(size: 13.5)).foregroundColor(palette.secondaryText).lineLimit(1)
                            }
                        }
                        HStack(spacing: 8) {
                            Button("Join") { privateChats.joinGroup(invite) }
                                .font(.system(size: 14, weight: .semibold)).foregroundColor(palette.onSignal)
                                .padding(.horizontal, 16).frame(height: 34).background(Capsule().fill(palette.signal))
                            // See who's in it and play its notes first. Nobody is told you looked.
                            Button("Look inside") { openGroup(invite.id, autoplay: false) }
                                .font(.system(size: 14, weight: .semibold)).foregroundColor(palette.text)
                                .padding(.horizontal, 16).frame(height: 34).background(Capsule().fill(palette.idleButton.opacity(0.25)))
                            Button("Leave") { privateChats.leave(invite) }
                                .font(.system(size: 14, weight: .semibold)).foregroundColor(palette.text)
                                .padding(.horizontal, 16).frame(height: 34).background(Capsule().fill(palette.idleButton.opacity(0.25)))
                        }
                        .buttonStyle(.plain)
                        .padding(.leading, 66)
                    }
                    .padding(12)
                    .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(palette.rim, lineWidth: 1))
                    .padding(.bottom, 6)
                }
                ForEach(rows, id: \.id) { row in
                    if let group = row.group {
                        let unheard = privateChats.mutedGroups.contains(group.id) ? 0 : group.messages.filter(privateChats.isUnheard).count
                        let last = group.latest.map { "\(firstName($0.sender)): \($0.isVoiceNote ? "voice note" : ($0.text ?? ""))" } ?? "No notes yet"
                        listRow(face: AnyView(groupIcon(size: 46)),
                                title: group.name, summary: "\(group.members.count == 1 ? "Only you" : "\(group.members.count) people") · \(last)", time: group.latest?.age ?? "",
                                unheard: unheard > 0, isGroup: true) { openGroup(group.id) }
                    } else if let chat = row.chat {
                        let unheard = privateChats.mutedPeers.contains(chat.peer) ? 0 : chat.messages.filter(privateChats.isUnheard).count
                        listRow(face: AnyView(MPAvatar(name: privateChats.name(for: chat.peer), imageURL: privateChats.avatar(for: chat.peer), size: 46)),
                                title: privateChats.name(for: chat.peer),
                                summary: unheard > 1 ? "\(unheard) new voice notes"
                                    : (chat.latest.sender == privateChats.myPubkey ? "You: " : "") + chat.latest.summary,
                                time: chat.latest.age, unheard: unheard > 0) { openPrivateChat(chat.peer) }
                    }
                }
            }
        }
        .padding(.horizontal, 14)
    }

    /// While notifications are off: without them, a note is only found by opening MiniPod.
    private var turnOnRow: some View {
        HStack(spacing: 0) {
            Button { askPush = true } label: {
                HStack(spacing: 12) {
                    Image(systemName: "bell").font(.system(size: 17)).foregroundColor(palette.signal)
                        .frame(width: 42, height: 42).background(Circle().fill(palette.signal.opacity(0.14)))
                    VStack(alignment: .leading, spacing: 1) {
                        Text("Turn on notifications").font(.system(size: 16, weight: .semibold)).foregroundColor(palette.hiText)
                        Text("Know when a voice note arrives").font(.system(size: 13.5)).foregroundColor(palette.secondaryText)
                    }
                    Spacer(minLength: 0)
                }
                .contentShape(Rectangle())
            }
            Button { hidePushRow = true } label: {
                Image(systemName: "xmark").font(.system(size: 13, weight: .semibold)).foregroundColor(palette.secondaryText)
                    .frame(width: 40, height: 40).contentShape(Rectangle())
            }
            .accessibilityLabel("Dismiss")
        }
        .buttonStyle(.plain)
        .padding(12)
        .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(palette.rim, lineWidth: 1))
        .padding(.bottom, 6)
    }

    /// A group's picture: the same group sign for every group, so it never looks like one person's chat.
    private func groupIcon(size: CGFloat) -> some View {
        Image(systemName: "person.2.fill").font(.system(size: size * 0.36)).foregroundColor(palette.signal)
            .frame(width: size, height: size)
            .background(Circle().fill(palette.signal.opacity(0.14)))
            .overlay(Circle().strokeBorder(palette.signal.opacity(0.35), lineWidth: 1))
            .accessibilityHidden(true)
    }

    /// "Sam wants to join Book club": from a link you made. Only someone in the group can add them.
    private func joinRequestCard(_ message: NIP17.Message, group: PrivateChatStore.Group) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 12) {
                MPAvatar(name: privateChats.name(for: message.sender), imageURL: privateChats.avatar(for: message.sender), size: 42)
                VStack(alignment: .leading, spacing: 1) {
                    Text(privateChats.name(for: message.sender)).font(.system(size: 16, weight: .semibold)).foregroundColor(palette.hiText).lineLimit(1)
                    Text("Wants to join \(group.name) · from your link")
                        .font(.system(size: 13.5)).foregroundColor(palette.secondaryText).lineLimit(1)
                }
            }
            HStack(spacing: 8) {
                Button("Add") {
                    privateChats.doneWithJoin(message.id)
                    guard group.members.count < NIP17.maxParticipants else { toastStore.show("This group is full.", type: .error); return }
                    privateChats.addMembers([message.sender], to: group)
                    if group.messages.contains(where: \.isVoiceNote) {
                        joinedFromLink = JoinedFromLink(groupId: group.id, person: message.sender)
                    } else {
                        toastStore.show("Added. They join with your next note", type: .success)
                    }
                }
                .font(.system(size: 14, weight: .semibold)).foregroundColor(palette.onSignal)
                .padding(.horizontal, 16).frame(height: 34).background(Capsule().fill(palette.signal))
                Button("Not now") { privateChats.doneWithJoin(message.id) }
                    .font(.system(size: 14, weight: .semibold)).foregroundColor(palette.text)
                    .padding(.horizontal, 16).frame(height: 34).background(Capsule().fill(palette.idleButton.opacity(0.25)))
            }
            .buttonStyle(.plain)
            .padding(.leading, 54)
        }
        .padding(12)
        .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(palette.rim, lineWidth: 1))
        .padding(.bottom, 6)
        .task { await privateChats.loadProfiles([message.sender]) }
    }

    /// "Amina joined from your link": the quickest moment to say hello or make them a friend.
    private func joinedCard(_ message: NIP17.Message) -> some View {
        let person = message.sender
        return VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 12) {
                MPAvatar(name: privateChats.name(for: person), imageURL: privateChats.avatar(for: person), size: 42)
                VStack(alignment: .leading, spacing: 1) {
                    Text(privateChats.name(for: person)).font(.system(size: 16, weight: .semibold)).foregroundColor(palette.hiText).lineLimit(1)
                    Text("Joined from your link").font(.system(size: 13.5)).foregroundColor(palette.secondaryText)
                }
                Spacer(minLength: 0)
                Button { privateChats.doneWithJoin(message.id) } label: {
                    Image(systemName: "xmark").font(.system(size: 13, weight: .semibold)).foregroundColor(palette.secondaryText)
                        .frame(width: 40, height: 40).contentShape(Rectangle())
                }
                .accessibilityLabel("Dismiss")
            }
            HStack(spacing: 8) {
                Button("Say hello") {
                    privateChats.doneWithJoin(message.id)
                    privateChats.acceptPerson(person)
                    openPrivateChat(person)
                }
                .font(.system(size: 14, weight: .semibold)).foregroundColor(palette.onSignal)
                .padding(.horizontal, 16).frame(height: 34).background(Capsule().fill(palette.signal))
                if !friendList.friends.contains(person) {
                    Button("Add to Friends") {
                        Task {
                            do {
                                try await friendList.add([person])
                                privateChats.acceptPerson(person)
                                toastStore.show("Added to Friends", type: .success)
                            } catch { toastStore.show(error.localizedDescription, type: .error) }
                        }
                    }
                    .font(.system(size: 14, weight: .semibold)).foregroundColor(palette.text)
                    .padding(.horizontal, 16).frame(height: 34).background(Capsule().fill(palette.idleButton.opacity(0.25)))
                }
            }
            .padding(.leading, 54)
        }
        .buttonStyle(.plain)
        .padding(12)
        .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(palette.rim, lineWidth: 1))
        .padding(.bottom, 6)
        .task { await privateChats.loadProfiles([person]) }
    }

    /// A voice note sent as a link that nobody has answered yet.
    private func noteLinkRow(_ link: InviteBook.Made) -> some View {
        HStack(spacing: 12) {
            Image(systemName: "link").font(.system(size: 16, weight: .semibold)).foregroundColor(palette.signal)
                .frame(width: 42, height: 42).background(Circle().fill(palette.signal.opacity(0.14)))
            VStack(alignment: .leading, spacing: 1) {
                Text("Voice note link · \(MPRecordView.clock(TimeInterval(link.note?.duration ?? 0)))")
                    .font(.system(size: 16, weight: .semibold)).foregroundColor(palette.hiText).lineLimit(1)
                Text("No reply yet · ends in \(link.daysLeft) day\(link.daysLeft == 1 ? "" : "s")")
                    .font(.system(size: 13.5)).foregroundColor(palette.secondaryText).lineLimit(1)
            }
            Spacer(minLength: 0)
            Menu {
                Button { ShareSheet.present(UIActivityViewController(activityItems: [link.message()], applicationActivities: nil)) } label: { Label("Share again", systemImage: "square.and.arrow.up") }
                Button(role: .destructive) {
                    InviteBook.stop(privateChats.myPubkey, id: link.id)
                    privateChats.objectWillChange.send()
                    toastStore.show("Link switched off", type: .success)
                } label: { Label("Switch off", systemImage: "xmark.circle") }
            } label: {
                Text("Manage").font(.system(size: 14, weight: .medium)).foregroundColor(palette.text).frame(minHeight: 44)
            }
        }
        .padding(12)
        .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(palette.rim, lineWidth: 1))
        .padding(.bottom, 6)
    }

    private func listRow(face: AnyView, title: String, summary: String, time: String, unheard: Bool,
                         isGroup: Bool = false, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 12) {
                face.frame(width: 54, height: 46, alignment: .leading)
                VStack(alignment: .leading, spacing: 2) {
                    Text(title).font(.system(size: 16.5, weight: .semibold)).foregroundColor(palette.hiText).lineLimit(1)
                    HStack(spacing: 5) {
                        Image(systemName: isGroup ? "person.2" : "mic").font(.system(size: 11))
                        Text(summary).lineLimit(1)
                    }
                    .font(.system(size: 14)).foregroundColor(unheard ? palette.text : palette.secondaryText)
                }
                Spacer(minLength: 6)
                VStack(alignment: .trailing, spacing: 6) {
                    Text(time).font(.system(size: 12.5)).foregroundColor(palette.secondaryText)
                    Circle().fill(unheard ? palette.signal : .clear).frame(width: 10, height: 10)
                        .shadow(color: unheard ? palette.signal : .clear, radius: 4)
                }
            }
            .padding(.vertical, 11).padding(.horizontal, 4)
            .overlay(alignment: .bottom) { Rectangle().fill(palette.rim).frame(height: 1) }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("\(title), \(summary), \(time)\(unheard ? ", unheard" : "")")
    }

    private var checking: some View {
        VStack(spacing: 12) {
            ProgressView().tint(palette.signal)
            Text("Checking for your chats…").font(.system(size: 14.5)).foregroundColor(palette.secondaryText)
        }
        .frame(maxWidth: .infinity).padding(.top, 60)
        .accessibilityElement(children: .combine)
    }

    /// First time: three short lines instead of an empty page.
    private var welcome: some View {
        let steps = ["Start a chat with one person or a group.",
                     "Hold the button and talk. Let go to send.",
                     "Notes from people you don't follow wait in Requests."]
        return VStack(spacing: 8) {
            Image(systemName: "lock.fill").font(.system(size: 26)).foregroundColor(palette.signal)
                .frame(width: 66, height: 66).background(Circle().fill(palette.signal.opacity(0.12)))
            Text("Your chats").font(.system(size: 22, weight: .bold)).foregroundColor(palette.hiText)
            Text("Voice notes for one person or a small group. Only they can hear them.")
                .font(.system(size: 14.5)).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
            VStack(spacing: 0) {
                ForEach(Array(steps.enumerated()), id: \.offset) { index, step in
                    HStack(alignment: .top, spacing: 12) {
                        Text("\(index + 1)").font(.system(size: 13, weight: .bold)).foregroundColor(palette.onSignal)
                            .frame(width: 26, height: 26).background(Circle().fill(palette.signal))
                        Text(step).font(.system(size: 14.5)).foregroundColor(palette.text).frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .padding(.vertical, 10)
                    .overlay(alignment: .bottom) { Rectangle().fill(palette.rim).frame(height: 1) }
                }
            }
            .padding(.top, 14)
            newGroupButton(big: true).padding(.top, 18)
            shareMeButton.padding(.top, 6)
        }
        .padding(.horizontal, 12).padding(.top, 24)
    }

    private var shareMeButton: some View {
        Button { showShareMe = true } label: {
            Label("Share with family", systemImage: "square.and.arrow.up")
                .font(.system(size: 15.5, weight: .semibold)).foregroundColor(palette.text)
                .padding(.horizontal, 20).frame(height: 46).mpGlassCapsule()
        }
        .buttonStyle(.plain)
    }

    /// Starts a group with just a name: no note to record first, people can come later.
    private func newGroupButton(big: Bool) -> some View {
        Button {
            noteForNewChat = nil
            showNewGroup = true
        } label: {
            Label("New group", systemImage: "person.2")
                .font(.system(size: big ? 15.5 : 13, weight: .semibold))
                .foregroundColor(palette.signal)
                .padding(.horizontal, big ? 18 : 12).frame(height: big ? 44 : 32)
                .overlay(Capsule().strokeBorder(palette.signal.opacity(0.6), lineWidth: 1))
                .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .frame(minHeight: 44)
    }

    // MARK: Conversation

    /// ‹ back, who it's with (🔒 Private or 👥 Group), and ··· for the rest.
    private var conversationBar: some View {
        let group = selectedGroup.flatMap { privateChats.group($0, blocked: blockList.blockedPubkeys) }
        return VStack(spacing: 0) {
            conversationTitleRow
            if let group, privateChats.isGroupInvite(group, follows: contactList.followedPubkeys) {
                inviteBar(group)
            }
        }
    }

    @ViewBuilder
    private var conversationTitleRow: some View {
        let group = selectedGroup.flatMap { privateChats.group($0, blocked: blockList.blockedPubkeys) }
        HStack(spacing: 10) {
            Button { backToList() } label: {
                Image(systemName: "chevron.left").font(.system(size: 20, weight: .semibold)).foregroundColor(palette.text)
                    .frame(width: 36, height: 40)
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Back to chats")
            // A group's name opens its people and settings.
            HStack(spacing: 10) {
                if let group {
                    groupIcon(size: 38)
                } else if let peer = privatePeer {
                    MPAvatar(name: privateChats.name(for: peer), imageURL: privateChats.avatar(for: peer), size: 38)
                }
                VStack(alignment: .leading, spacing: 1) {
                    Text(group?.name ?? privatePeer.map { privateChats.name(for: $0) } ?? "")
                        .font(.system(size: 17, weight: .bold)).foregroundColor(palette.hiText).lineLimit(1)
                    HStack(spacing: 4) {
                        Image(systemName: group == nil ? "lock.fill" : "person.2.fill").font(.system(size: 10.5)).foregroundColor(palette.signal)
                        Text(group.map { "Group · " + ($0.members.count == 1 ? "Only you" : "\($0.members.count) people") } ?? "Only you two can hear this")
                    }
                    .font(.system(size: 12.5)).foregroundColor(palette.secondaryText)
                }
            }
            .contentShape(Rectangle())
            .onTapGesture { if let group, !privateChats.isGroupInvite(group, follows: contactList.followedPubkeys) { groupInfo = MPPeer(id: group.id) } }
            .accessibilityElement(children: .combine)
            .accessibilityAddTraits(group == nil ? [] : .isButton)
            Spacer(minLength: 4)
            // Playback speed for voice notes (1×, 1.25×, 1.5×, 2×).
            Button { audioPlayer.cyclePlaybackRate() } label: {
                Text(Self.rateLabel(audioPlayer.playbackRate)).font(.system(size: 13, weight: .bold, design: .rounded))
                    .foregroundColor(audioPlayer.playbackRate == 1 ? palette.text : palette.signal)
                    .frame(minWidth: 44, minHeight: 36)
                    .overlay(Capsule().strokeBorder(audioPlayer.playbackRate == 1 ? palette.rim : palette.signal, lineWidth: 1))
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Playback speed \(Self.rateLabel(audioPlayer.playbackRate))")
            .accessibilityHint("Double tap to change")
            Menu {
                if let group {
                    Button { groupInfo = MPPeer(id: group.id) } label: { Label("People and settings", systemImage: "person.2") }
                    Button { privateChats.toggleMute(group) } label: {
                        Label(privateChats.mutedGroups.contains(group.id) ? "Unmute" : "Mute", systemImage: "bell.slash")
                    }
                } else if let peer = privatePeer {
                    Button { privateChats.toggleMute(peer: peer) } label: {
                        Label(privateChats.mutedPeers.contains(peer) ? "Unmute" : "Mute", systemImage: "bell.slash")
                    }
                    Button(role: .destructive) {
                        blockList.block(peer)
                        toastStore.show("Blocked \(privateChats.name(for: peer))", type: .info)
                        backToList()
                    } label: { Label("Block", systemImage: "hand.raised") }
                    Button(role: .destructive) {
                        reportTarget = MPReportTarget(pubkey: peer, name: privateChats.name(for: peer))
                    } label: { Label("Report", systemImage: "exclamationmark.bubble") }
                }
            } label: {
                Image(systemName: "ellipsis").font(.system(size: 16, weight: .bold)).foregroundColor(palette.text)
                    .frame(width: 36, height: 36).overlay(Circle().strokeBorder(palette.rim, lineWidth: 1))
            }
            .accessibilityLabel("More")
        }
        .padding(.horizontal, 10).padding(.vertical, 6)
        .overlay(alignment: .bottom) { Rectangle().fill(palette.rim).frame(height: 1) }
    }

    /// Looking inside a group before joining: who added you, and Join or Leave.
    private func inviteBar(_ group: PrivateChatStore.Group) -> some View {
        HStack(spacing: 10) {
            VStack(alignment: .leading, spacing: 2) {
                Text("\(firstName(group.creator)) added you").font(.system(size: 14.5, weight: .semibold)).foregroundColor(palette.hiText)
                Text("You haven't joined yet. Nobody is told you looked.")
                    .font(.system(size: 12.5)).foregroundColor(palette.secondaryText)
                    .fixedSize(horizontal: false, vertical: true)
            }
            Spacer(minLength: 4)
            Button("Join") { privateChats.joinGroup(group) }
                .font(.system(size: 14, weight: .semibold)).foregroundColor(palette.onSignal)
                .padding(.horizontal, 16).frame(height: 34).background(Capsule().fill(palette.signal))
            Button("Leave") { privateChats.leave(group); backToList() }
                .font(.system(size: 14, weight: .semibold)).foregroundColor(palette.text)
                .padding(.horizontal, 14).frame(height: 34).background(Capsule().fill(palette.idleButton.opacity(0.25)))
        }
        .buttonStyle(.plain)
        .padding(.horizontal, 14).padding(.vertical, 10)
        .background(palette.signal.opacity(0.08))
        .overlay(alignment: .bottom) { Rectangle().fill(palette.rim).frame(height: 1) }
    }

    static func rateLabel(_ rate: Double) -> String {
        rate == 1 ? "1×" : (rate == 2 ? "2×" : String(format: "%g×", rate))
    }

    /// The conversation like a chat: oldest at the top, the note playing now in the cassette.
    @ViewBuilder
    private var conversationContent: some View {
        let group = selectedGroup.flatMap { privateChats.group($0, blocked: blockList.blockedPubkeys) }
        let messages = conversationMessages
        if messages.isEmpty {
            VStack(spacing: 10) {
                Image(systemName: group == nil ? "lock" : "person.2").font(.system(size: 24)).foregroundColor(palette.signal)
                let nobody = (group?.members.count ?? 2) < 2
                Text(nobody ? "Nobody here yet" : "No notes yet").font(.system(size: 17, weight: .semibold)).foregroundColor(palette.hiText)
                Text(nobody ? "Tap the group's name to add people or invite them by link."
                     : group == nil ? "Hold the button below and say hello." : "Hold the button below. Everyone in the group hears it.")
                    .font(.system(size: 14.5)).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
            }
            .frame(maxWidth: .infinity).padding(.top, 70).padding(.horizontal, 30)
        } else {
            let firstNewId = messages.first(where: privateChats.isUnheard)?.id
            ForEach(messages) { message in
                if let group { groupLines(group, before: message.id) }
                if message.id == firstNewId && message.id != privateCurrentId {
                    let newCount = messages.filter { $0.isVoiceNote && privateChats.isUnheard($0) }.count
                    if newCount > 1 && !isPlayingPrivate {
                        // "3 NEW · PLAY ALL": plays the new notes one after another.
                        Button { startConversation(Array(messages.reversed())) } label: {
                            Label("\(newCount) NEW · PLAY ALL", systemImage: "play.fill")
                                .font(.system(size: 11.5, weight: .bold, design: .monospaced)).tracking(1.2)
                                .foregroundColor(palette.onSignal)
                                .padding(.horizontal, 14).frame(minHeight: 34)
                                .background(Capsule().fill(palette.signal))
                        }
                        .buttonStyle(.plain)
                        .frame(maxWidth: .infinity).padding(.bottom, 8)
                    } else {
                        Text("● NEW").font(.system(size: 11, weight: .semibold, design: .monospaced)).tracking(1.4)
                            .foregroundColor(palette.signal).frame(maxWidth: .infinity).padding(.bottom, 8)
                    }
                }
                noteBubble(message, in: messages)
            }
            if let group { groupLines(group, before: "end") }
        }
        Color.clear.frame(height: 1).id("conv-bottom")
    }

    /// A note in the chat: their notes on the left with face and name, yours orange on the right.
    private func noteBubble(_ message: NIP17.Message, in messages: [NIP17.Message]) -> some View {
        let mine = message.sender == privateChats.myPubkey
        let repliedTo = message.replyTo.flatMap { id in messages.first { $0.id == id } }
        let aboutClip = privateChats.clipTitle(message)
        let unheard = privateChats.isUnheard(message)
        return HStack(spacing: 0) {
            if mine { Spacer(minLength: 54) }
            VStack(alignment: mine ? .trailing : .leading, spacing: 4) {
            if let aboutClip {
                Label("About “\(aboutClip)”", systemImage: "arrowshape.turn.up.left")
                    .font(.system(size: 12.5)).foregroundColor(palette.signal).lineLimit(1)
                    .padding(.horizontal, 8)
            }
            HStack(spacing: 9) {
                if !mine { MPAvatar(name: privateChats.name(for: message.speaker), imageURL: privateChats.avatar(for: message.speaker), size: 32) }
                VStack(alignment: .leading, spacing: 2) {
                    if aboutClip == nil, let repliedTo {
                        Label("replying to \(firstName(repliedTo.sender))", systemImage: "arrowshape.turn.up.left")
                            .font(.system(size: 11.5)).foregroundColor(palette.signal)
                    }
                    HStack(spacing: 4) {
                        Text(firstName(message.speaker)).font(.system(size: 13, weight: .semibold)).foregroundColor(palette.hiText)
                        Text("· " + message.age + (message.sharedFrom == nil ? "" : " · shared by \(firstName(message.sender))"))
                            .font(.system(size: 12)).foregroundColor(palette.secondaryText).lineLimit(1)
                    }
                    if let text = message.text {
                        Text(text).font(.system(size: 15)).foregroundColor(palette.hiText)
                            .fixedSize(horizontal: false, vertical: true).textSelection(.enabled)
                    }
                    if let words = noteText.text(for: message.id) {
                        Text(words).font(.system(size: 14.5)).foregroundColor(palette.hiText)
                            .fixedSize(horizontal: false, vertical: true).textSelection(.enabled)
                            .padding(.top, 2)
                    } else if noteText.working.contains(message.id) {
                        Text("Making text on this phone…").font(.system(size: 12.5)).foregroundColor(palette.secondaryText)
                    }
                }
                if message.isVoiceNote {
                    Spacer(minLength: 4)
                    MPBubbleDots(seed: message.id).frame(width: 52, height: 18)
                    Text(message.file?.durationSeconds.map { "\($0 / 60):" + String(format: "%02d", $0 % 60) } ?? "")
                        .font(.system(size: 11.5, weight: .semibold, design: .monospaced)).foregroundColor(palette.secondaryText)
                    let playingThis = message.id == privateCurrentId && isPlayingPrivate && audioPlayer.state == .playing
                    Image(systemName: privateLoadingId == message.id ? "hourglass" : (playingThis ? "pause.fill" : "play.fill")).font(.system(size: 11))
                        .foregroundColor(playingThis ? palette.onSignal : palette.text)
                        .frame(width: 30, height: 30)
                        .background(Circle().fill(playingThis ? AnyShapeStyle(palette.signal) : AnyShapeStyle(LinearGradient(colors: [palette.keyTop, palette.keyBottom], startPoint: .top, endPoint: .bottom))))
                        .overlay(Circle().strokeBorder(palette.rim, lineWidth: 1))
                }
                if unheard { Circle().fill(palette.signal).frame(width: 8, height: 8) }
            }
            .padding(.horizontal, 11).padding(.vertical, 8)
            .overlay(alignment: .bottomLeading) {
                // How far the note has played, while it's the one in the player.
                if message.id == privateCurrentId, isPlayingPrivate, audioPlayer.duration > 0 {
                    GeometryReader { geo in
                        Capsule().fill(palette.signal).frame(width: max(4, geo.size.width * audioPlayer.progress), height: 3)
                    }
                    .frame(height: 3).padding(.horizontal, 14).padding(.bottom, 3)
                }
            }
            .background(RoundedRectangle(cornerRadius: 18, style: .continuous)
                .fill(mine ? AnyShapeStyle(palette.signal.opacity(0.16)) : AnyShapeStyle(LinearGradient(colors: [palette.cardTop, palette.cardBottom], startPoint: .top, endPoint: .bottom))))
            .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous)
                .strokeBorder(mine ? palette.signal.opacity(0.4) : palette.rim, lineWidth: 1))
            if !message.fromInvite { noteReactions(message, mine: mine) }
            }
            if !mine { Spacer(minLength: 54) }
        }
        .padding(.horizontal, 12).padding(.bottom, 8)
        .contentShape(Rectangle())
        .onTapGesture(count: 2) { heartPrivate(message) }
        .onTapGesture { if message.isVoiceNote { playPrivate(message) } }
        .contextMenu {
            Button { replyTarget = message } label: { Label("Reply", systemImage: "arrowshape.turn.up.left") }
            Button { heartPrivate(message) } label: {
                Label(privateChats.hasHeart(message) ? "Remove heart" : "Heart", systemImage: "heart")
            }
            if !mine {
                Button { chatZapMessage = message } label: { Label("Zap", systemImage: "bolt") }
            }
            Button { privateChats.toggleSaved(message) } label: {
                Label(privateChats.saved.contains(message.id) ? "Remove from saved" : "Save on this phone", systemImage: "bookmark")
            }
            if message.isVoiceNote {
                if noteText.text(for: message.id) != nil {
                    Button { noteText.hide(message.id) } label: { Label("Hide text", systemImage: "text.bubble") }
                } else {
                    Button { showText(message) } label: { Label("Show text", systemImage: "text.bubble") }
                }
            }
            if !mine {
                Button(role: .destructive) {
                    reportTarget = MPReportTarget(pubkey: message.sender, name: privateChats.name(for: message.sender))
                } label: { Label("Report", systemImage: "exclamationmark.bubble") }
            }
        }
        .accessibilityElement(children: .combine)
        .accessibilityLabel("\(firstName(message.speaker)), \(message.summary), \(message.age)\(message.sharedFrom == nil ? "" : ", shared by \(firstName(message.sender))")\(unheard ? ", new" : "")")
        .accessibilityHint(message.isVoiceNote ? "Double tap to play. Hold for Reply, Heart, Save and Show text." : "")
        .id(message.id)
    }

    /// Bottom of Private and Groups: hold to talk in a conversation, or start one from a list.
    @ViewBuilder
    private var bottomAction: some View {
        if inConversation {
            failedNoteRow
            // Fixed here, so a note always goes to the chat it was recorded in, even if you've left it.
            let to = NoteTarget(groupId: selectedGroup, peer: privatePeer, replyTo: replyTarget?.id, aboutClip: replyTarget?.clipId)
            let name = selectedGroup.flatMap { privateChats.group($0, blocked: blockList.blockedPubkeys)?.name }
                ?? privatePeer.map(firstName) ?? ""
            MPHoldToTalkBar(
                title: "Hold to talk to \(name)",
                replyingTo: replyTarget.map { "\(firstName($0.sender)) · \($0.clipId == nil ? $0.summary : $0.title ?? "Clip for friends")" },
                isSending: sendingNote,
                relayPool: relayPool, keyManager: keyManager,
                onStart: { if audioPlayer.state == .playing { audioPlayer.pause() } },
                onCancelReply: { replyTarget = nil },
                onRecorded: { url, seconds in sendRecorded(url, seconds: seconds, to: to) },
                onTooShort: { toastStore.show("Keep holding the button while you talk", type: .info) }
            )
            .id((selectedGroup ?? "") + (privatePeer ?? ""))
        } else {
            // Record first, then choose who gets it.
            MPHoldToTalkBar(
                title: "Hold to talk", replyingTo: nil, isSending: sendingNote,
                relayPool: relayPool, keyManager: keyManager, asksWho: true,
                onStart: { if audioPlayer.state == .playing { audioPlayer.pause() } },
                onCancelReply: {},
                onRecorded: { url, seconds in sendToNote = PendingNote(url: url, seconds: seconds) },
                onTooShort: { toastStore.show("Keep holding the button while you talk", type: .info) }
            )
            .id("chats-list")
            #if DEBUG
            // `-mpTestSendTo <path>` opens Send to with that sound file instead of using the microphone.
            .onAppear {
                guard let i = ProcessInfo.processInfo.arguments.firstIndex(of: "-mpTestSendTo"),
                      i + 1 < ProcessInfo.processInfo.arguments.count else { return }
                let copy = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".m4a")
                try? FileManager.default.copyItem(at: URL(fileURLWithPath: ProcessInfo.processInfo.arguments[i + 1]), to: copy)
                DispatchQueue.main.asyncAfter(deadline: .now() + 1) { sendToNote = PendingNote(url: copy, seconds: 7) }
            }
            #endif
        }
    }

    /// A note recorded on the list of chats, before it has somewhere to go.
    struct PendingNote: Identifiable, Equatable {
        let url: URL
        let seconds: Int
        var id: URL { url }
    }

    private var sendToChoices: [MPSendToView.Choice] {
        let follows = contactList.followedPubkeys, blocked = blockList.blockedPubkeys
        let chats = privateChats.chats(follows: follows, blocked: blocked).map {
            (time: $0.latest.createdAt, choice: MPSendToView.Choice(target: .peer($0.peer), title: privateChats.name(for: $0.peer),
                                                                    subtitle: "", avatar: privateChats.avatar(for: $0.peer)))
        }
        let groups = privateChats.groups(follows: follows, blocked: blocked).map {
            (time: $0.latest?.createdAt ?? 0, choice: MPSendToView.Choice(target: .group($0.id), title: $0.name,
                                                                          subtitle: $0.members.count == 1 ? "Only you" : "\($0.members.count) people", avatar: nil))
        }
        return (chats + groups).sorted { $0.time > $1.time }.map(\.choice)
    }

    /// Friends and people you follow that you have no chat with yet, by name.
    private var sendToPeople: [MPSendToView.Choice] {
        let follows = contactList.followedPubkeys, blocked = blockList.blockedPubkeys
        let have = Set(privateChats.chats(follows: follows, blocked: blocked).map(\.peer))
        return follows.union(friendList.friends).subtracting(have).subtracting(blocked).subtracting([privateChats.myPubkey])
            .map { MPSendToView.Choice(target: .peer($0), title: privateChats.name(for: $0), subtitle: "", avatar: privateChats.avatar(for: $0)) }
            .sorted { ($0.title.lowercased(), $0.id) < ($1.title.lowercased(), $1.id) }
    }

    /// After adding people to a group: re-sends earlier notes to them, if that was chosen.
    private func shareEarlierNotes(groupId: String, people: [String], last: Int?) {
        Task {
            do {
                let signer = try keyManager.makePrivateSigner()
                let count = try await privateChats.shareEarlierNotes(in: groupId, with: people, last: last, signer: signer,
                                                                     blocked: blockList.blockedPubkeys)
                if count > 0 { toastStore.show("Shared \(count) earlier note\(count == 1 ? "" : "s")", type: .success) }
            } catch {
                toastStore.show("Couldn't share earlier notes. " + ((error as? LocalizedError)?.errorDescription ?? ""), type: .error)
            }
        }
    }

    /// "Someone else" or "New group" from Send to: the note waits until they're picked.
    private func pickNewChat(_ note: PendingNote, group: Bool) {
        noteForNewChat = note
        sendToNote = nil
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.45) {
            if group { showNewGroup = true } else { showNewPrivate = true }
        }
    }

    /// Picking was cancelled: the note isn't sent anywhere.
    private func dropNoteForNewChat() {
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) {
            guard let note = noteForNewChat else { return }
            noteForNewChat = nil
            try? FileManager.default.removeItem(at: note.url)
            toastStore.show("Not sent", type: .info)
        }
    }

    /// Opens the chat and sends the note there.
    private func send(_ note: PendingNote, to target: MPSendToView.Target) {
        var peer: String?, groupId: String?
        switch target {
        case .peer(let p): peer = p; openPrivateChat(p)
        case .group(let g): groupId = g; openGroup(g)
        }
        sendRecorded(note.url, seconds: note.seconds, to: NoteTarget(groupId: groupId, peer: peer, replyTo: nil, aboutClip: nil))
    }

    /// Who a voice note is for, and what it answers. Decided when it's recorded.
    struct NoteTarget: Equatable {
        let groupId: String?
        let peer: String?
        let replyTo: String?
        let aboutClip: String?
    }

    /// A note that couldn't be sent: kept on the phone until it's sent or deleted.
    struct FailedNote: Equatable {
        let url: URL
        let seconds: Int
        let target: NoteTarget
        let reason: String
        var groupId: String? { target.groupId }
        var peer: String? { target.peer }
    }

    /// Encrypts, uploads and sends what was just recorded. Only ever to `target`, never to whichever
    /// chat is open by now.
    private func sendRecorded(_ url: URL, seconds: Int, to target: NoteTarget) {
        failedNote = nil
        sendingNote = true
        Task {
            var keep = false
            defer {
                sendingNote = false
                if !keep { try? FileManager.default.removeItem(at: url) }
            }
            do {
                let signer = try keyManager.makePrivateSigner()
                let servers = await BlossomServers.list(for: signer.publicKey, relayPool: relayPool)
                if let groupId = target.groupId {
                    guard let group = privateChats.group(groupId, blocked: blockList.blockedPubkeys) else { throw NoteError.noChat }
                    try await privateChats.sendGroupNote(fileURL: url, duration: seconds, group: group, replyTo: target.replyTo,
                                                         signer: signer, blossomServers: servers)
                } else if let peer = target.peer {
                    try await privateChats.sendVoiceNote(fileURL: url, mimeType: "audio/mp4", duration: seconds, to: [peer],
                                                         replyTo: target.replyTo, aboutClip: target.aboutClip, signer: signer, blossomServers: servers)
                } else {
                    throw NoteError.noChat
                }
                if replyTarget?.id == target.replyTo { replyTarget = nil }
                Haptics.trigger(.medium)
                scrollToBottomTick += 1
            } catch {
                keep = true
                failedNote = FailedNote(url: url, seconds: seconds, target: target,
                                        reason: (error as? LocalizedError)?.errorDescription ?? "Check your connection.")
                Haptics.trigger(.light)
            }
        }
    }

    private enum NoteError: LocalizedError {
        case noChat
        var errorDescription: String? { "This chat can't be found any more." }
    }

    /// Turns a voice note into text on this phone (nothing is sent anywhere).
    private func showText(_ message: NIP17.Message) {
        Task {
            do {
                let file = try await privateChats.audioFile(for: message)
                try await noteText.make(id: message.id, file: file)
            } catch {
                toastStore.show((error as? LocalizedError)?.errorDescription ?? "The text couldn't be made.", type: .info)
            }
        }
    }

    /// "Couldn't send · Retry · Delete", above the talk button of the chat it belongs to.
    @ViewBuilder
    private var failedNoteRow: some View {
        if let failed = failedNote, failed.groupId == selectedGroup, failed.groupId != nil || failed.peer == privatePeer {
            HStack(spacing: 8) {
                Image(systemName: "exclamationmark.circle.fill").foregroundColor(Color(hex: 0xFF8A80))
                VStack(alignment: .leading, spacing: 1) {
                    Text("Couldn't send your note").font(.system(size: 14, weight: .semibold)).foregroundColor(palette.hiText)
                    Text(failed.reason).font(.system(size: 12)).foregroundColor(palette.secondaryText).lineLimit(2)
                }
                Spacer(minLength: 4)
                Button("Delete") {
                    try? FileManager.default.removeItem(at: failed.url)
                    failedNote = nil
                }
                .font(.system(size: 14, weight: .semibold)).foregroundColor(palette.secondaryText)
                .frame(minHeight: 44)
                Button("Retry") { sendRecorded(failed.url, seconds: failed.seconds, to: failed.target) }
                    .font(.system(size: 14, weight: .bold)).foregroundColor(palette.signal)
                    .frame(minHeight: 44).padding(.leading, 4)
            }
            .buttonStyle(.plain)
            .padding(.horizontal, 12).padding(.vertical, 4)
            .background(RoundedRectangle(cornerRadius: 14).fill(palette.background.opacity(0.95)))
            .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(Color(hex: 0xFF8A80).opacity(0.5), lineWidth: 1))
            .accessibilityElement(children: .contain)
        }
    }

    /// "Lena added Kofi · 1h": where the people in a group changed.
    @ViewBuilder
    private func groupLines(_ group: PrivateChatStore.Group, before messageId: String) -> some View {
        ForEach(group.lines.filter { $0.beforeMessageId == messageId }, id: \.text) { line in
            HStack(spacing: 5) {
                Image(systemName: "person.2").font(.system(size: 11))
                Text(line.text + " · " + Self.ageText(line.createdAt)).font(.system(size: 13))
            }
            .foregroundColor(palette.secondaryText)
            .frame(maxWidth: .infinity)
            .padding(.bottom, 8)
            .accessibilityElement(children: .combine)
        }
    }

    private static func ageText(_ timestamp: Int) -> String {
        let diff = Date().timeIntervalSince1970 - TimeInterval(timestamp)
        if diff < 3600 { return "\(max(1, Int(diff / 60)))m" }
        if diff < 86400 { return "\(Int(diff / 3600))h" }
        return "\(Int(diff / 86400))d"
    }

    /// Someone known only by their key: their page finds the rest.
    private func personPost(_ pubkey: String) -> AudioPost {
        AudioPost(
            id: "profile-" + pubkey, pubkey: pubkey, username: NostrName.shortNpub(pubkey), avatarUrl: nil,
            avatarPattern: String(pubkey.prefix(6)), title: "", description: "", tags: [], audioUrl: "", duration: 0, waveformData: [], timestamp: 0,
            likes: 0, zaps: 0, reposts: 0, commentsCount: 0, saves: nil,
            isLiked: false, isBookmarked: false, isZapped: false, isReposted: false, lightningAddress: nil, replyToId: nil, nostrEvent: nil
        )
    }

    private func privatePost(_ message: NIP17.Message) -> AudioPost {
        AudioPost(
            id: message.id, pubkey: message.sender,
            username: privateChats.name(for: message.sender),
            avatarUrl: privateChats.avatar(for: message.sender)?.absoluteString,
            avatarPattern: String(message.sender.prefix(6)),
            title: "Voice note", description: "", tags: [],
            audioUrl: privateChats.localFile(for: message.id).absoluteString,
            duration: message.file?.durationSeconds ?? 0, waveformData: [], timestamp: message.createdAt,
            likes: privateChats.hearts[message.reactionKey]?.count ?? 0, zaps: 0, reposts: 0, commentsCount: 0, saves: nil,
            isLiked: privateChats.hasHeart(message), isBookmarked: privateChats.saved.contains(message.id),
            isZapped: false, isReposted: false, lightningAddress: nil, replyToId: nil, nostrEvent: nil
        )
    }

    /// The heart and zap under a note in the chat. Tap the heart (or double-tap the note) to
    /// heart it; tap the bolt to zap. Zaps on your own notes only show their total.
    private func noteReactions(_ message: NIP17.Message, mine: Bool) -> some View {
        let hearts = privateChats.hearts[message.reactionKey]?.count ?? 0
        let liked = privateChats.hasHeart(message)
        let sats = privateChats.zapSats(message)
        let zapped = privateChats.hasZapped(message)
        return HStack(spacing: 6) {
            Button { heartPrivate(message) } label: {
                HStack(spacing: 4) {
                    Image(systemName: liked ? "heart.fill" : "heart").font(.system(size: 12, weight: .semibold))
                    if hearts > 0 { Text("\(hearts)").font(.system(size: 12, weight: .semibold, design: .monospaced)) }
                }
                .foregroundColor(liked ? palette.signal : palette.secondaryText)
                .padding(.horizontal, 9).frame(minHeight: 26)
                .background(Capsule().fill(palette.cardBottom)).overlay(Capsule().strokeBorder(palette.rim, lineWidth: 1))
            }
            .buttonStyle(.plain)
            .accessibilityLabel(liked ? "Remove heart, \(hearts)" : "Heart, \(hearts)")
            if !mine || sats > 0 {
                Button { if !mine { chatZapMessage = message } } label: {
                    HStack(spacing: 4) {
                        Image(systemName: zapped ? "bolt.fill" : "bolt").font(.system(size: 12, weight: .semibold))
                        if sats > 0 { Text(sats.formatted()).font(.system(size: 12, weight: .semibold, design: .monospaced)) }
                    }
                    .foregroundColor(zapped || (mine && sats > 0) ? palette.signal : palette.secondaryText)
                    .padding(.horizontal, 9).frame(minHeight: 26)
                    .background(Capsule().fill(palette.cardBottom)).overlay(Capsule().strokeBorder(palette.rim, lineWidth: 1))
                }
                .buttonStyle(.plain)
                .disabled(mine)
                .accessibilityLabel(mine ? "Zapped \(sats) sats" : "Zap, \(sats) sats")
            }
        }
        .padding(.horizontal, mine ? 4 : 44)
    }

    private func heartPrivate(_ message: NIP17.Message) {
        // A note that came by link never went through the inbox, so a heart would reach nobody.
        guard !message.fromInvite else { return }
        // Your own Friends clip went to each friend apart, so there's nobody to tell.
        if message.clipId != nil, message.sender == privateChats.myPubkey {
            toastStore.show("Hearts from your friends show here", type: .info)
            return
        }
        Task {
            guard let signer = try? keyManager.makePrivateSigner() else { return }
            if !(await privateChats.toggleHeart(message, signer: signer)) {
                toastStore.show("The heart couldn't be sent", type: .error)
            }
        }
    }

    private func zapPrivate(_ message: NIP17.Message, sats: Int) {
        guard let wallet = settings.nwcClient else { showSettings = true; return }
        let name = privateChats.name(for: message.sender)
        toastStore.show("Zapping \(name)…", type: .info)
        Task {
            guard let signer = try? keyManager.makePrivateSigner() else { return }
            do {
                try await privateChats.zap(message, sats: sats, wallet: wallet, signer: signer)
                toastStore.show("⚡ Zapped \(name) \(sats) sats", type: .success)
            } catch {
                toastStore.show(error.localizedDescription, type: .error)
            }
        }
    }

    /// Private notes keep Heart, Zap and Save; nothing here can spread them (agreed design).
    private func privateActions(_ message: NIP17.Message) -> [MPAction] {
        let hearts = privateChats.hearts[message.reactionKey]?.count ?? 0
        let liked = privateChats.hasHeart(message)
        let saved = privateChats.saved.contains(message.id)
        let sats = privateChats.zapSats(message)
        let mine = message.sender == privateChats.myPubkey
        let actions = [
            MPAction(id: "like", systemImage: "heart", activeSystemImage: "heart.fill", count: hearts > 0 ? hearts : nil,
                     isActive: liked, accessibilityLabel: liked ? "Remove heart" : "Heart") {
                heartPrivate(message)
            },
            MPAction(id: "zap", systemImage: "bolt", activeSystemImage: "bolt.fill", count: sats > 0 ? sats : nil,
                     isActive: privateChats.hasZapped(message), accessibilityLabel: "Zap, \(sats) sats") {
                if mine { toastStore.show(sats > 0 ? "Zapped \(sats) sats" : "You can't zap your own note", type: .info) }
                else { chatZapMessage = message }
            },
            MPAction(id: "save", systemImage: "bookmark", activeSystemImage: "bookmark.fill",
                     isActive: saved, accessibilityLabel: saved ? "Saved on this phone" : "Save on this phone") {
                privateChats.toggleSaved(message)
                toastStore.show(saved ? "Removed from saved" : "Saved on this phone only", type: .success)
            }
        ]
        guard mine, message.clipId != nil else { return actions }
        // Nobody else can heart or zap a clip that's only yours.
        return (privateChats.isOnlyMe(message) ? actions.filter { $0.id == "save" } : actions)
            + [MPAction(id: "delete", systemImage: "trash", accessibilityLabel: "Delete clip") { deleteTarget = message }]
    }

    private func deleteOwnClip(_ message: NIP17.Message) {
        Task {
            do {
                let clean = try await privateChats.deleteOwnClip(message, signer: try keyManager.makePrivateSigner())
                toastStore.show(clean ? "Clip deleted" : "Clip deleted. A server may keep a scrambled copy", type: clean ? .success : .info)
            } catch {
                toastStore.show("Couldn't delete it. Check your connection and try again", type: .error)
            }
        }
    }

    /// Plays a private note: decrypted from this phone, downloaded first only when tapped.
    private func playPrivate(_ message: NIP17.Message) {
        let local = privateChats.localFile(for: message.id)
        privateCurrentId = message.id
        if audioPlayer.currentURL == local { audioPlayer.togglePlayPause(); return }
        privateLoadingId = message.id
        Task {
            defer { privateLoadingId = nil }
            do {
                let url = try await privateChats.audioFile(for: message)
                audioPlayer.load(url: url, autoplay: true)
                privateChats.markHeard(message)
            } catch {
                toastStore.show("This note couldn't be played", type: .error)
            }
        }
    }

    // MARK: Helpers

    private func play(_ post: AudioPost) {
        if let index = feedVM.posts.firstIndex(where: { $0.id == post.id }) { feedVM.play(at: index); return }
        // A clip found by search that isn't in the feed plays on its own.
        if isPlayingOutside(post) { audioPlayer.togglePlayPause(); return }
        guard let url = URLSafety.publicHTTPS(post.audioUrl) else {
            toastStore.show("This clip can't be played", type: .error)
            return
        }
        feedVM.track(post)
        audioPlayer.load(url: url, autoplay: true)
    }

    private func isPlayingOutside(_ post: AudioPost) -> Bool {
        !audioPlayer.isFeedPlayback && audioPlayer.currentURL != nil && audioPlayer.currentURL?.absoluteString == post.audioUrl
    }

    private func requireLogin(_ action: @escaping () -> Void) {
        if keyManager.isLoggedIn { action() } else { signIn(then: action) }
    }

    /// Opens sign-in and remembers what to do once the person is in.
    private func signIn(then action: @escaping () -> Void) {
        afterSignIn = action
        showLogin = true
    }

    /// The sign-in sheet closed: carry on with what was tapped, or forget it if they cancelled.
    private func finishSignIn() {
        let action = afterSignIn
        afterSignIn = nil
        if !keyManager.isLoggedIn { pendingLink = nil; actOnInvite = false }
        guard keyManager.isLoggedIn else { return }
        if let action { DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) { action() } }
        // Not on top of something they went on to open, like the recorder: Chats asks later then.
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) {
            if !showRecord, !showSearch, !showLogin, linkInvite == nil { askAboutNotificationsOnce() }
        }
    }

    /// A few people from the feed to follow when the account is new. Only names with a clip
    /// already loaded, so each one is someone worth hearing.
    private var suggestedPeople: [MPSignInView.Person] {
        var seen = Set<String>([keyManager.publicKeyHex])
        // First whoever's clip link brought them here, then MiniPicks: both suggested at sign-up.
        var first: [MPSignInView.Person] = []
        if let author = linkAuthor, seen.insert(author.pubkey).inserted {
            first.append(MPSignInView.Person(pubkey: author.pubkey, name: author.username, avatar: author.avatarUrl))
        }
        let picks = MiniPicksConfig.ownerPubkey
        if !picks.isEmpty, seen.insert(picks).inserted {
            let post = feedVM.posts.first { $0.pubkey == picks }
            first.append(MPSignInView.Person(pubkey: picks, name: "MiniPicks", avatar: post?.avatarUrl))
        }
        return first + feedVM.posts
            .filter { !$0.username.isEmpty && seen.insert($0.pubkey).inserted }
            .prefix(5 - first.count)
            .map { MPSignInView.Person(pubkey: $0.pubkey, name: $0.username, avatar: $0.avatarUrl) }
    }

    private func share(_ post: AudioPost) {
        ClipLink.share(post, relayHints: settings.activeRelays)
    }
}

// MARK: - Card

/// The card. The clip that's playing is a graphite slab with the dot screen, a ringed play
/// button, speed and a voice-reply mic, its description and the replies row. Every other clip is a
/// slim row: who, title, a small dot waveform, length and play, with its actions underneath.
struct ListenCard: View {
    @Environment(\.mpPalette) private var palette
    let post: AudioPost
    let isCurrent: Bool
    /// Not observed here: only the playing card's controls follow the player, so the rest of the
    /// list doesn't redraw many times a second while a clip plays.
    let audioPlayer: AudioPlayer
    let isFollowing: Bool
    let showFollow: Bool
    let onPlay: () -> Void
    let onSeek: (Double) -> Void
    let onProfile: () -> Void
    let onFollow: () -> Void
    let onExpand: () -> Void
    let actions: [MPAction]
    var compact = false
    /// Already listened to: dimmed and marked, so the listener sees where they left off.
    var isHeard = false
    /// A video with no sound: skipped when the feed plays on, marked "No audio".
    var isSilent = false
    /// Shown inside the card under the actions (the reply thread).
    var footer: AnyView? = nil
    /// The mic on the playing card: record a voice reply. Hidden where replying isn't offered.
    var onReply: (() -> Void)? = nil
    /// "01/07": where the playing clip sits in the list, shown on the dot screen.
    var position: String? = nil
    /// The playing clip's voice replies, for the faces on the screen and in the replies row.
    var replies: MPRepliesLoader? = nil
    /// False when this is the big card but its audio isn't loaded yet (Profile, before Play), so
    /// it doesn't show another clip's progress.
    var isLoaded = true
    /// The feed's card: it only shows progress while the player holds a feed clip, not a clip
    /// started on Profile.
    var feedOnly = false
    /// Who can hear it: the badge under Follow (Public, or the lock for private notes).
    var audience: MPAudience = .publicPost
    /// Tapping the badge (groups: opens the group page).
    var onAudience: (() -> Void)? = nil
    /// Home: a clip that isn't playing is a cassette case seen from the spine, stacked like on a shelf.
    var onShelf = false

    @State private var showsMore = false

    private var title: String { post.title.isEmpty ? "Voice note" : post.title }

    var body: some View {
        Group {
            if isCurrent { playingCard } else { restingCard }
        }
        .background { if isCurrent { MPCassetteFrame() } else if !onShelf { MPCardBackground(isPlaying: false) } }
        .animation(.easeOut(duration: 0.22), value: footer != nil)
    }

    // MARK: Playing

    private var playingCard: some View {
        // The cassette card: header panel, the cassette, keys and
        // actions, then the replies row, all inside a metal frame.
        VStack(alignment: .leading, spacing: 6) {
            headerPanel
            MPPlayingScreen(post: post, audioPlayer: audioPlayer, onSeek: onSeek, position: position,
                            isLoaded: isLoaded, feedOnly: feedOnly, isSilent: isSilent)
                .padding(6)
                .background(RoundedRectangle(cornerRadius: 20, style: .continuous)
                    .fill(LinearGradient(colors: [palette.shellBottom, palette.shellTop], startPoint: .top, endPoint: .bottom)))
                .overlay(RoundedRectangle(cornerRadius: 20, style: .continuous).strokeBorder(palette.rim, lineWidth: 1))
            VStack(spacing: 0) {
                MPPlayingKeys(audioPlayer: audioPlayer, isLoaded: isLoaded, feedOnly: feedOnly, onPlay: onPlay, onReply: onReply)
                Rectangle().fill(palette.rim).frame(height: 1).padding(.top, 9)
                MPActionRow(actions: actions, compactHeight: true)
            }
            .padding(.horizontal, 10)
            .padding(.top, 7)
            .modifier(MPCassettePanel(radius: 16))
            repliesRow
            if post.isFriendsOnly, onReply != nil {
                Text("Only \(post.username) hears your reply.")
                    .font(.system(size: 13)).foregroundColor(palette.secondaryText).lineLimit(1)
                    .frame(maxWidth: .infinity).padding(.vertical, 3)
            }
            if let footer { footer.padding(.top, 2) }
        }
        .padding(9)
    }

    /// Who, when, Follow and who can listen on the right, then the title and one line of description.
    private var headerPanel: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(alignment: .top, spacing: 8) {
                VStack(alignment: .leading, spacing: 5) {
                    if post.replyToId != nil {
                        Label("Reply", systemImage: "arrowshape.turn.up.left")
                            .font(.system(size: 12.5)).foregroundColor(palette.secondaryText)
                    }
                    HStack(spacing: 7) {
                        Button(action: onProfile) {
                            MPAvatar(name: post.username, imageURL: post.avatarUrl.flatMap(URL.init(string:)), size: 26)
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("\(post.username)'s profile")
                        Button(action: onProfile) {
                            Text(post.username).font(.system(size: 14, weight: .semibold)).foregroundColor(palette.text).lineLimit(1)
                        }
                        .buttonStyle(.plain)
                        Text("· " + post.relativeTimestamp)
                            .font(.system(size: 14)).foregroundColor(palette.secondaryText).fixedSize()
                            .accessibilityLabel("Posted \(Self.spokenAge(post.timestamp))")
                    }
                    Text(title)
                        .font(.system(size: 18.5, weight: .bold))
                        .tracking(-0.3)
                        .foregroundColor(palette.hiText)
                        .lineLimit(2)
                        .multilineTextAlignment(.leading)
                        .accessibilityAddTraits(.isHeader)
                }
                Spacer(minLength: 4)
                VStack(alignment: .trailing, spacing: 5) {
                    if showFollow {
                        Button(action: onFollow) {
                            HStack(spacing: 5) {
                                if isFollowing {
                                    Image(systemName: "checkmark").font(.system(size: 10.5, weight: .heavy)).foregroundColor(palette.signal)
                                }
                                Text(isFollowing ? "Following" : "Follow").font(.system(size: 13, weight: .semibold))
                            }
                            .foregroundColor(isFollowing ? palette.text : palette.background)
                            .padding(.horizontal, 10)
                            .frame(minHeight: 28)
                            .background(RoundedRectangle(cornerRadius: 9, style: .continuous)
                                .fill(isFollowing ? AnyShapeStyle(LinearGradient(colors: [palette.keyTop, palette.keyBottom], startPoint: .top, endPoint: .bottom))
                                                  : AnyShapeStyle(palette.text)))
                            .overlay(RoundedRectangle(cornerRadius: 9, style: .continuous).strokeBorder(isFollowing ? palette.rim : .clear, lineWidth: 1))
                        }
                        .buttonStyle(.plain)
                    }
                    Button { onAudience?() } label: { HStack(spacing: 4) {
                        Image(systemName: audience.systemImage).font(.system(size: 11))
                            .foregroundColor(audience == .publicPost ? palette.text : palette.signal)
                        Text(audience.title).font(.system(size: 12))
                    }
                    .foregroundColor(palette.text)
                    .padding(.horizontal, 9)
                    .padding(.vertical, 3)
                    .background(Capsule().fill(palette.idleButton.opacity(0.25)))
                    .overlay(Capsule().strokeBorder(audience == .publicPost ? palette.rim : palette.signal.opacity(0.5), lineWidth: 1))
                    }
                    .buttonStyle(.plain)
                    .disabled(onAudience == nil)
                    .accessibilityHint(onAudience == nil ? "" : "Opens the group's people and settings")
                }
            }
            if !description.isEmpty { descriptionBlock }
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 8)
        .modifier(MPCassettePanel())
    }

    /// The description without the hashtags already shown as chips (as in the expanded view).
    private var description: String {
        guard !post.tags.isEmpty else { return post.description }
        return post.description
            .replacingOccurrences(of: #"(^|\s)#[\p{L}\p{N}_]+"#, with: "", options: .regularExpression)
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// One line with More; More opens the whole text and the hashtags in place.
    @ViewBuilder
    private var descriptionBlock: some View {
        if showsMore {
            VStack(alignment: .leading, spacing: 8) {
                Text(description).font(.system(size: 14.5)).lineSpacing(2).foregroundColor(palette.secondaryText)
                    .fixedSize(horizontal: false, vertical: true)
                if !post.tags.isEmpty {
                    MPFlowLayout(spacing: 6) {
                        ForEach(post.tags.prefix(8), id: \.self) { tag in
                            Text("#" + tag)
                                .font(.system(size: 13, weight: .semibold))
                                .foregroundColor(palette.text)
                                .padding(.horizontal, 11)
                                .frame(minHeight: 30)
                                .background(Capsule().fill(palette.glassFill))
                                .overlay(Capsule().strokeBorder(palette.rim, lineWidth: 1))
                        }
                    }
                }
                Button("Less") { withAnimation(.easeOut(duration: 0.2)) { showsMore = false } }
                    .font(.system(size: 13.5, weight: .semibold)).foregroundColor(palette.text)
            }
        } else {
            HStack(alignment: .firstTextBaseline, spacing: 6) {
                Text(description).font(.system(size: 14)).foregroundColor(palette.secondaryText).lineLimit(1)
                Spacer(minLength: 0)
                Button { withAnimation(.easeOut(duration: 0.2)) { showsMore = true } } label: {
                    HStack(spacing: 3) {
                        Text("More")
                        Image(systemName: "chevron.down").font(.system(size: 10, weight: .bold))
                    }
                }
                .font(.system(size: 14, weight: .semibold)).foregroundColor(palette.signal)
            }
        }
    }

    /// "6 voice replies ›" under the actions; opens the same thread as the replies button.
    @ViewBuilder
    private var repliesRow: some View {
        if let replyAction = actions.first(where: { $0.id == "replies" }) {
            let none = post.commentsCount == 0
            Button(action: {
                Haptics.trigger(.light)
                if none, let onReply { onReply() } else { replyAction.action() }
            }) {
                HStack(spacing: 10) {
                    if !none, let replies {
                        MPReplierFaces(loader: replies)
                    } else {
                        Image(systemName: "waveform")
                            .font(.system(size: 10.5, weight: .semibold))
                            .foregroundColor(palette.text)
                            .frame(width: 22, height: 22)
                            .background(Circle().fill(palette.idleButton))
                    }
                    if none {
                        Text("Be the first to reply with your voice")
                            .font(.system(size: 11.5, weight: .medium)).foregroundColor(palette.secondaryText).lineLimit(1)
                    } else {
                        HStack(spacing: 0) {
                            Text(post.commentsCount == 1 ? "1 voice reply" : "\(post.commentsCount) voice replies")
                                .font(.system(size: 12, weight: .semibold)).foregroundColor(palette.text)
                            if let replies { MPReplierNames(loader: replies, total: post.commentsCount) }
                        }
                        .lineLimit(1)
                    }
                    Spacer(minLength: 4)
                    Image(systemName: replyAction.isActive ? "chevron.up" : "chevron.right")
                        .font(.system(size: 12, weight: .semibold)).foregroundColor(palette.secondaryText)
                }
                .padding(.horizontal, 8)
                .frame(minHeight: 30)
                .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(palette.idleButton.opacity(0.28)))
                .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(palette.rim, lineWidth: 1))
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .padding(.top, 1)
            .accessibilityLabel(none ? "Reply with your voice" : replyAction.isActive ? "Hide voice replies" : "Show \(post.commentsCount) voice replies")
        }
    }

    // MARK: Resting

    private var restingCard: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 10) {
                Button(action: onProfile) {
                    MPAvatar(name: post.username, imageURL: post.avatarUrl.flatMap(URL.init(string:)), size: 36)
                        .overlay(Circle().strokeBorder(Color.white.opacity(0.10), lineWidth: 1))
                }
                .buttonStyle(.plain)
                .accessibilityLabel("\(post.username)'s profile")
                Button(action: onPlay) {
                    VStack(alignment: .leading, spacing: 3) {
                        Text(title)
                            .font(.system(size: 15, weight: .semibold))
                            .tracking(-0.2)
                            .foregroundColor(palette.hiText)
                            .lineLimit(1)
                        HStack(spacing: 5) {
                            if post.replyToId != nil { Text("Reply ·") }
                            if post.isFriendsOnly {
                                Image(systemName: "lock.fill").font(.system(size: 9.5)).foregroundColor(palette.signal)
                                    .accessibilityLabel(post.isOnlyMe ? "Only me" : "Friends only")
                            }
                            Text(post.username).lineLimit(1)
                            Text("·")
                            Text(post.relativeTimestamp).fixedSize()
                                .accessibilityLabel("Posted \(Self.spokenAge(post.timestamp))")
                            // Heard clips are skipped when the one playing ends, so they say so.
                            if isSilent {
                                HStack(spacing: 3) {
                                    Image(systemName: "speaker.slash").font(.system(size: 8.5, weight: .heavy))
                                    Text("NO AUDIO").font(.system(size: 9.5, weight: .semibold, design: .monospaced)).tracking(1)
                                }
                                .fixedSize()
                                .padding(.leading, 2)
                                .accessibilityLabel("No audio")
                            } else if isHeard {
                                HStack(spacing: 3) {
                                    Image(systemName: "checkmark").font(.system(size: 8.5, weight: .heavy))
                                    Text("HEARD").font(.system(size: 9.5, weight: .semibold, design: .monospaced)).tracking(1)
                                }
                                .fixedSize()
                                .padding(.leading, 2)
                            }
                        }
                        .font(.system(size: 12.5))
                        .foregroundColor(palette.secondaryText)
                        .lineLimit(1)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .buttonStyle(.plain)
                .accessibilityLabel(title)
                MPMiniDots(seed: Self.seed(post.id), columns: onShelf ? 9 : 14)
                    .accessibilityHidden(true)
                if post.duration > 0 {
                    Text(Self.clock(post.duration))
                        .font(MPFont.readout)
                        .foregroundColor(palette.icon)
                        .lineLimit(1)
                        .fixedSize()
                }
                MPPlayButton(isPlaying: false, isCurrent: false, size: 32, action: onPlay)
                    .frame(width: 36, height: 36)
            }
            if onShelf {
                // On a cassette case the row spans the label, as on the playing cassette.
                MPActionRow(actions: actions, compactHeight: true)
                    .padding(.horizontal, 2)
            } else {
                MPActionRow(actions: actions, quiet: true, compactHeight: true)
                    .padding(.leading, 40)
                    .padding(.top, 2)
            }
            if let footer { footer.padding(.top, 2) }
        }
        .padding(.top, onShelf ? 9 : 11)
        .padding(.leading, onShelf ? 10 : 13)
        .padding(.trailing, onShelf ? 7 : 9)
        .padding(.bottom, onShelf ? 1 : 2)
        .modifier(MPCassetteCase(on: onShelf))
        // Heard clips step back a little, but stay readable.
        .opacity(isHeard ? 0.62 : 1)
    }

    static func clock(_ seconds: Int) -> String {
        "\(seconds / 60):" + String(format: "%02d", seconds % 60)
    }

    static func rateLabel(_ rate: Double) -> String {
        String(format: "%.1f", rate) + "×"
    }

    private static let spokenAgeFormatter: RelativeDateTimeFormatter = {
        let formatter = RelativeDateTimeFormatter()
        formatter.unitsStyle = .full
        return formatter
    }()

    static func spokenAge(_ timestamp: Int) -> String {
        spokenAgeFormatter.localizedString(for: Date(timeIntervalSince1970: TimeInterval(timestamp)), relativeTo: Date())
    }

    static func seed(_ id: String) -> Int {
        id.unicodeScalars.prefix(12).reduce(0) { ($0 &* 31 &+ Int($1.value)) & 0x7fff_ffff }
    }
}

/// Follows a player without the screen around it redrawing on every tick.
/// Notices when the main player reaches the end of a note (private notes then play the next new one).
private struct MPEndWatcher: View {
    @ObservedObject var audioPlayer: AudioPlayer
    let onEnd: () -> Void

    var body: some View {
        Color.clear
            .onChange(of: audioPlayer.state) { _, state in
                if state == .paused, audioPlayer.progress >= 0.97 { onEnd() }
            }
            .accessibilityHidden(true)
    }
}

/// A small dot waveform for a note in a conversation, the same dots as the cassette screen.
struct MPBubbleDots: View {
    @Environment(\.mpPalette) private var palette
    let seed: String

    var body: some View {
        let heights: [Int] = seed.utf8.prefix(10).map { 1 + Int($0) % 4 }
        HStack(alignment: .bottom, spacing: 1.6) {
            ForEach(Array(heights.enumerated()), id: \.offset) { _, h in
                VStack(spacing: 1.6) {
                    ForEach(0..<h, id: \.self) { _ in Circle().fill(palette.secondaryText.opacity(0.8)).frame(width: 3.6, height: 3.6) }
                }
            }
        }
        .accessibilityHidden(true)
    }
}

private struct MPPlayerWatcher: View {
    @ObservedObject var audioPlayer: AudioPlayer
    let onHeard: () -> Void
    let onPlaying: () -> Void

    var body: some View {
        Color.clear
            .onChange(of: audioPlayer.progress >= 0.9) { _, reached in if reached { onHeard() } }
            .onChange(of: audioPlayer.state) { _, state in if state == .playing { onPlaying() } }
            .accessibilityHidden(true)
    }
}

/// The cassette for the playing card, following the player.
private struct MPPlayingScreen: View {
    let post: AudioPost
    @ObservedObject var audioPlayer: AudioPlayer
    let onSeek: (Double) -> Void
    var position: String? = nil
    var isLoaded = true
    var feedOnly = false
    var isSilent = false

    private var loaded: Bool { isLoaded && (!feedOnly || audioPlayer.isFeedPlayback) }

    var body: some View {
        MPCassetteScreen(seed: ListenCard.seed(post.id),
                         progress: loaded ? audioPlayer.progress : 0,
                         isPlaying: loaded && audioPlayer.state == .playing,
                         elapsed: loaded ? Int(audioPlayer.currentTime) : 0,
                         length: post.duration > 0 || !loaded ? post.duration : Int(audioPlayer.duration),
                         rate: audioPlayer.playbackRate,
                         isLoading: loaded && audioPlayer.state == .loading,
                         isSilent: isSilent,
                         onSeek: onSeek)
    }
}

/// The cassette's keys: speed, a wide orange play/pause, and Reply with your voice.
private struct MPPlayingKeys: View {
    @Environment(\.mpPalette) private var palette
    @ObservedObject var audioPlayer: AudioPlayer
    var isLoaded = true
    var feedOnly = false
    let onPlay: () -> Void
    let onReply: (() -> Void)?

    private var isPlaying: Bool { isLoaded && (!feedOnly || audioPlayer.isFeedPlayback) && audioPlayer.state == .playing }

    var body: some View {
        HStack(spacing: 10) {
            Button { audioPlayer.cyclePlaybackRate() } label: {
                Text(ListenCard.rateLabel(audioPlayer.playbackRate))
                    .font(.system(size: 15.5, weight: .semibold))
                    .foregroundColor(palette.text)
                    .frame(width: 84)
            }
            .buttonStyle(MPKeyStyle())
            .accessibilityLabel("Playback speed \(ListenCard.rateLabel(audioPlayer.playbackRate))")

            Button { Haptics.trigger(.light); onPlay() } label: {
                Image(systemName: isPlaying ? "pause.fill" : "play.fill")
                    .font(.system(size: 21, weight: .semibold))
                    .foregroundColor(palette.signal)
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(MPKeyStyle(glow: true))
            .accessibilityLabel(isPlaying ? "Pause" : "Play")

            if let onReply {
                Button { Haptics.trigger(.light); onReply() } label: {
                    HStack(spacing: 7) {
                        Image(systemName: "mic").font(.system(size: 16, weight: .medium))
                        Text("Reply").font(.system(size: 16, weight: .semibold))
                    }
                    .foregroundColor(palette.text)
                    .frame(width: 108)
                }
                .buttonStyle(MPKeyStyle())
                .accessibilityLabel("Reply with your voice")
            }
        }
    }
}

/// Keeps one replies loader per clip, so an open thread doesn't reload while the feed redraws.
@MainActor
final class MPThreadStore: ObservableObject {
    private var loaders: [String: MPRepliesLoader] = [:]
    /// The signed-in account, so each thread knows which replies it has liked.
    var myPubkey = "" {
        didSet { if myPubkey != oldValue { loaders = [:] } }
    }

    func loader(for post: AudioPost, relayPool: RelayPool) -> MPRepliesLoader {
        if let existing = loaders[post.id] { return existing }
        let loader = MPRepliesLoader(post: post, relayPool: relayPool)
        loader.myPubkey = myPubkey
        loaders[post.id] = loader
        return loader
    }
}

/// A placeholder card shown while clips load: the card's shape with soft, slowly pulsing bars.
struct MPLoadingCard: View {
    @Environment(\.mpPalette) private var palette
    let seed: Int
    @State private var dim = false

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 11) {
                RoundedRectangle(cornerRadius: 9, style: .continuous).fill(palette.idleButton).frame(width: 34, height: 34)
                VStack(alignment: .leading, spacing: 7) {
                    Capsule().fill(palette.idleButton).frame(width: CGFloat(150 + (seed * 37) % 80), height: 11)
                    Capsule().fill(palette.idleButton).frame(width: 90, height: 9)
                }
            }
            HStack(spacing: 10) {
                Circle().fill(palette.idleButton).frame(width: 44, height: 44)
                MPWaveform(seed: seed * 13 + 5).frame(height: 30).opacity(0.6)
            }
            Capsule().fill(palette.idleButton.opacity(0.6)).frame(height: 9).padding(.trailing, 60)
        }
        .padding(14)
        .background(MPCardBackground())
        .opacity(dim ? 0.45 : 0.9)
        .onAppear {
            withAnimation(.easeInOut(duration: 0.9).repeatForever(autoreverses: true).delay(Double(seed) * 0.12)) { dim = true }
        }
    }
}

/// Clips this device has played to the end (or nearly). Kept on the device only.
@MainActor
final class MPHeardStore: ObservableObject {
    @Published private var ids: Set<String>
    private static let key = "mp2.heard"

    init() { ids = Set(UserDefaults.standard.stringArray(forKey: Self.key) ?? []) }

    func contains(_ id: String) -> Bool { ids.contains(id) }

    func insert(_ id: String) {
        guard ids.insert(id).inserted else { return }
        UserDefaults.standard.set(Array(ids.suffix(1000)), forKey: Self.key)
    }
}

/// A person to send a private note to (a sheet needs something Identifiable).
struct MPPeer: Identifiable { let id: String }

extension AudioPost {
    /// The badge on its card. Your own Friends clips also say how many friends got it.
    var audience: MPAudience {
        guard let friendsOnly else { return .publicPost }
        if isOnlyMe { return .friends("Only me") }
        return .friends(friendsOnly > 0 ? "Friends · \(friendsOnly)" : "Friends")
    }
}

// MARK: - Scroll line

/// Where the feed is scrolled. Only the scroll line watches it, so scrolling doesn't rebuild the page.
final class MPScrollLineModel: ObservableObject {
    @Published var fraction: CGFloat = 0
    @Published var visible: CGFloat = 1
    @Published var isScrolling = false
    // Not drawn, so not published: where this scroll started and when the listener last scrolled.
    var startOffset: CGFloat?
    var lastUserScroll = Date.distantPast
}

/// A thin line on the right that always shows there's more above or below, and where you are.
private struct MPScrollLine: View {
    @Environment(\.mpPalette) private var palette
    @ObservedObject var model: MPScrollLineModel
    let top: CGFloat

    var body: some View {
        GeometryReader { geo in
            let track = max(40, geo.size.height - top - 110)
            let thumb = max(28, track * model.visible)
            ZStack(alignment: .top) {
                Capsule().fill(palette.rim).frame(width: 3, height: track)
                Capsule()
                    .fill(model.isScrolling ? palette.signal : palette.secondaryText.opacity(0.7))
                    .frame(width: 3, height: thumb)
                    .offset(y: (track - thumb) * model.fraction)
                    .shadow(color: model.isScrolling ? palette.signal.opacity(0.6) : .clear, radius: 3)
            }
            .frame(width: 3, height: track)
            .position(x: geo.size.width - 5, y: top + track / 2)
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}

/// Always on screen while the phone listens for "Hey MiniPod". A tap turns it off.
private struct MPHandsFreeSign: View {
    @ObservedObject private var handsFree = HandsFree.shared
    @Environment(\.mpPalette) private var palette

    var body: some View {
        if handsFree.phase == .waiting || handsFree.phase == .awake {
            let awake = handsFree.phase == .awake
            Button { handsFree.turnOff() } label: {
                Label(awake ? "Yes?" : "Hey MiniPod", systemImage: "mic.fill")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundColor(awake ? palette.onSignal : palette.signal)
                    .padding(.horizontal, 12).frame(minHeight: 30)
                    .background(Capsule().fill(awake ? palette.signal : palette.background))
                    .overlay(Capsule().strokeBorder(palette.signal, lineWidth: 1))
                    .frame(minHeight: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Hands-free is listening. Turn off")
        }
    }
}
