import SwiftUI
import UIKit

// MARK: - Profile
// The Profile tab: picture, name, handle and Edit profile,
// a line of counts, then My clips / Saved / Groups. Settings sits in the top corner. Data comes
// from ProfileViewModel, the same as the current profile screen.

struct MPProfileView: View {
    /// What Edit profile saved (the shape EditProfileSheet reports).
    typealias EditValues = (displayName: String, bio: String, avatarURL: String, bannerURL: String)

    let pubkey: String
    @ObservedObject var audioPlayer: AudioPlayer
    /// Likes, reposts, zaps and saves go through the feed, so Profile cards act and
    /// count exactly like the feed's.
    @ObservedObject var feedVM: FeedViewModel
    let onZap: (AudioPost) -> Void
    let onEdit: (UserProfile?, @escaping (MPProfileView.EditValues) -> Void) -> Void
    var barHidden: Binding<Bool> = .constant(false)
    /// Opens sign-in to add another account to this phone.
    var onAddAccount: () -> Void = {}
    /// The people who hear your Friends clips.
    var friendCount = 0
    var onFriends: () -> Void = {}

    @EnvironmentObject private var toastStore: ToastStore
    @EnvironmentObject private var draftStore: DraftStore
    @EnvironmentObject private var settings: SettingsViewModel
    @EnvironmentObject private var keyManager: KeyManager
    @Environment(\.mpPalette) private var palette
    @StateObject private var vm: ProfileViewModel

    enum Tab: String, CaseIterable { case clips = "Clips", saved = "Saved", drafts = "Drafts" }
    @State private var tab: Tab = .clips
    @State private var playingId: String?
    @State private var showQR = false
    @State private var showAccounts = false
    @State private var peopleList: MPPeopleListTarget?
    /// The clip open full screen, the clip whose replies are open, the clip being replied to,
    /// the clip whose More menu is open and the clip waiting for a delete confirmation.
    @State private var expandedPost: AudioPost?
    @State private var repliesPost: AudioPost?
    @State private var replyRecordPost: AudioPost?
    @State private var morePost: AudioPost?
    @State private var deletePost: AudioPost?
    /// Bumped to reload reply and like counts (after a reply, or pull to refresh).
    @State private var countsToken = 0
    /// The voice replies of the big card, for the faces on its screen and its replies row.
    @StateObject private var threads = MPThreadStore()
    private let relayPool: RelayPool

    init(pubkey: String, relayPool: RelayPool, audioPlayer: AudioPlayer, feedVM: FeedViewModel,
         onZap: @escaping (AudioPost) -> Void,
         onEdit: @escaping (UserProfile?, @escaping (MPProfileView.EditValues) -> Void) -> Void,
         barHidden: Binding<Bool> = .constant(false), onAddAccount: @escaping () -> Void = {},
         friendCount: Int = 0, onFriends: @escaping () -> Void = {}) {
        self.friendCount = friendCount
        self.onFriends = onFriends
        self.pubkey = pubkey
        self.audioPlayer = audioPlayer
        self.feedVM = feedVM
        self.onZap = onZap
        self.onEdit = onEdit
        self.barHidden = barHidden
        self.onAddAccount = onAddAccount
        self.relayPool = relayPool
        _vm = StateObject(wrappedValue: ProfileViewModel(
            profileService: ProfileService(relayPool: relayPool),
            feedService: FeedService(relayPool: relayPool),
            bookmarkService: BookmarkService(relayPool: relayPool)
        ))
    }

    var body: some View {
        ScrollView(showsIndicators: false) {
            VStack(alignment: .leading, spacing: 14) {
                identity
                if let bio = vm.profile?.bio?.trimmingCharacters(in: .whitespacesAndNewlines), !bio.isEmpty {
                    Text(bio)
                        .font(.system(size: 15))
                        .foregroundColor(palette.text)
                        .lineLimit(4)
                        .padding(.horizontal, 2)
                }
                buttons
                stats
                tabs
                content
            }
            .padding(.horizontal, 16)
            .padding(.top, 4)
            .padding(.bottom, 110)
        }
        .mpHidesBarOnScroll(barHidden)
        .refreshable { await vm.loadProfile(pubkey: pubkey, lists: false); countsToken += 1 }
        .sheet(isPresented: $showQR) {
            MPShareMeView(pubkey: pubkey).environment(\.mpPalette, palette)
        }
        .sheet(item: $peopleList) { target in
            MPPeopleListView(target: target, relayPool: relayPool, feedVM: feedVM, onSignIn: {})
        }
        .sheet(isPresented: $showAccounts) {
            MPAccountsSheet(relayPool: relayPool, onAdd: onAddAccount)
                .environmentObject(keyManager)
                .environmentObject(toastStore)
                .environment(\.mpPalette, palette)
        }
        .task { if vm.profile == nil { await vm.loadProfile(pubkey: pubkey, lists: false) } }
        // Reply (and like) counts, which the clips don't come with.
        .task(id: (vm.audioPosts + vm.saved).map(\.id).joined() + "#\(countsToken)") { await loadCounts() }
        .modifier(clipSheets(active: expandedPost == nil))
        .fullScreenCover(item: $expandedPost) { post in
            MPExpandedView(
                post: post,
                isCurrent: playingId == post.id && !audioPlayer.isFeedPlayback,
                audioPlayer: audioPlayer,
                actions: actions(for: live(post), inExpanded: true),
                onCollapse: { expandedPost = nil },
                onPlay: { togglePlay(post) },
                onSeek: { fraction in
                    if playingId == post.id { audioPlayer.seek(to: fraction) } else { togglePlay(post) }
                },
                onProfile: { expandedPost = nil },
                onReply: { replyRecordPost = post },
                onNext: nil,
                onTag: { _ in }
            )
            .environment(\.mpPalette, palette)
            .modifier(clipSheets(active: true))
            .onAppear { if playingId != post.id || audioPlayer.isFeedPlayback { togglePlay(post) } }
        }
    }

    // MARK: Clip actions

    /// The feed's six actions (like, replies, repost, zap, save, share), so a clip looks
    /// and works the same on Profile as on Listen. Share opens Profile's menu, which also has
    /// Copy link and, for your own clips, Delete.
    private func actions(for post: AudioPost, inExpanded: Bool = false) -> [MPAction] {
        [
            MPAction(id: "like", systemImage: "heart", activeSystemImage: "heart.fill", count: post.likes,
                     isActive: post.isLiked, accessibilityLabel: "Like, \(post.likes)") {
                feedVM.track(post); feedVM.toggleLike(postId: post.id)
            },
            MPAction(id: "replies", systemImage: "bubble.left", activeSystemImage: "bubble.left.fill",
                     count: post.commentsCount, accessibilityLabel: "Voice replies, \(post.commentsCount)") { repliesPost = post },
            MPAction(id: "repost", systemImage: "arrow.2.squarepath", count: post.reposts,
                     isActive: post.isReposted, accessibilityLabel: "Repost, \(post.reposts)") {
                feedVM.track(post); feedVM.toggleRepost(postId: post.id)
            },
            MPAction(id: "zap", systemImage: "bolt", activeSystemImage: "bolt.fill", count: post.zaps,
                     isActive: post.isZapped, accessibilityLabel: "Zap, \(post.zaps) sats") {
                feedVM.track(post); onZap(post)
            },
            MPAction(id: "save", systemImage: "bookmark", activeSystemImage: "bookmark.fill", count: post.saves,
                     isActive: post.isBookmarked,
                     accessibilityLabel: (post.isBookmarked ? "Saved" : "Save") + ", \(post.saves ?? 0)") {
                toastStore.show(post.isBookmarked ? "Removed from saved" : "Saved", type: .success)
                feedVM.track(post); feedVM.toggleBookmark(postId: post.id)
            },
            MPAction(id: "more", systemImage: "square.and.arrow.up", accessibilityLabel: "Share and more") { morePost = post }
        ]
    }

    /// The clip as the feed knows it now (after a like here or there), else as Profile loaded it.
    private func live(_ post: AudioPost) -> AudioPost { feedVM.livePost(post.id) ?? post }

    /// Replies, voice reply, More and delete, attached to whichever layer is on top (the
    /// profile, or the full-screen clip while it's open).
    private func clipSheets(active: Bool) -> MPProfileClipSheets {
        MPProfileClipSheets(
            repliesPost: active ? $repliesPost : .constant(nil),
            replyRecordPost: active ? $replyRecordPost : .constant(nil),
            morePost: active ? $morePost : .constant(nil),
            deletePost: active ? $deletePost : .constant(nil),
            relayPool: relayPool,
            keyManager: keyManager,
            palette: palette,
            isOwn: { $0.pubkey == keyManager.publicKeyHex },
            onPause: { audioPlayer.pause() },
            onShare: share,
            onCopyLink: { post in
                ClipLink.copy(post, relayHints: settings.activeRelays) { toastStore.show("Link copied", type: .success) }
            },
            onDelete: delete,
            onRepliesChanged: { countsToken += 1 }
        )
    }

    private func share(_ post: AudioPost) {
        ClipLink.share(post, relayHints: settings.activeRelays)
    }

    private func loadCounts() async {
        await vm.loadEngagement(relayPool: relayPool, viewer: keyManager.isLoggedIn ? keyManager.publicKeyHex : nil)
        for post in vm.audioPosts + vm.saved { feedVM.track(post) }
    }

    /// Publishes a NIP-09 deletion for the clip, then removes it here and from the feed.
    private func delete(_ post: AudioPost) {
        guard let signer = try? keyManager.makeSigner() else {
            toastStore.show("Sign in again to delete this clip", type: .error)
            return
        }
        Task { @MainActor in
            do {
                let event = try await NIP09.makeDeletion(of: [(post.id, post.nostrEvent?.kind ?? 1222)], signer: signer)
                let confirmed = await relayPool.publishConfirmed(event: event)
                MPDeletedClips.add(post.id)
                feedVM.clipWasHidden(id: post.id)
                if playingId == post.id { audioPlayer.pause(); playingId = nil }
                expandedPost = nil
                vm.removePost(id: post.id)
                toastStore.show(confirmed ? "Clip deleted" : "Deleted here. Some relays may keep a copy",
                                type: confirmed ? .success : .info)
            } catch {
                toastStore.show("Couldn't delete this clip. Try again", type: .error)
            }
        }
    }

    // MARK: Header

    private var identity: some View {
        HStack(spacing: 14) {
            avatar
            VStack(alignment: .leading, spacing: 2) {
                if hasName {
                    // Like other social apps: the name opens your accounts, to switch or add one.
                    Button { showAccounts = true } label: {
                        HStack(spacing: 6) {
                            Text(displayName)
                                .font(.system(size: 21, weight: .bold))
                                .lineLimit(1)
                            Image(systemName: "chevron.down").font(.system(size: 13, weight: .bold))
                        }
                        .foregroundColor(palette.text)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("\(displayName). Switch or add account")
                } else {
                    // No name yet: say so instead of showing the key as a name.
                    HStack(spacing: 6) {
                        Button { editProfile() } label: {
                            Text("Add your name")
                                .font(.system(size: 21, weight: .bold))
                                .foregroundColor(palette.secondaryText)
                                .lineLimit(1)
                        }
                        .buttonStyle(.plain)
                        Button { showAccounts = true } label: {
                            Image(systemName: "chevron.down").font(.system(size: 13, weight: .bold))
                                .foregroundColor(palette.text)
                                .frame(width: 32, height: 32)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("Switch or add account")
                    }
                }
                MPProfileHandle(pubkey: pubkey, nip05: vm.profile?.nip05)
            }
            Spacer(minLength: 0)
        }
    }

    private var buttons: some View {
        HStack(spacing: 8) {
            glassButton("Edit profile", icon: "pencil") { editProfile() }
            glassButton("Share", icon: "qrcode") { showQR = true }
            glassButton(friendCount > 0 ? "Friends · \(friendCount)" : "Friends", icon: "person.2", action: onFriends)
        }
    }

    private func glassButton(_ title: String, icon: String, action: @escaping () -> Void) -> some View {
        MPProfileButton(title: title, icon: icon, action: action)
    }

    private var stats: some View {
        MPProfileStats(clips: vm.audioPosts.count, followers: vm.profile?.followersCount ?? 0, following: vm.profile?.followingCount ?? 0) {
            peopleList = MPPeopleListTarget(pubkey: pubkey, name: myName, followers: $0)
        }
    }

    private var myName: String {
        if let n = vm.profile?.displayName, !n.isEmpty { return n }
        return "You"
    }

    /// Accounts without a name get the short npub as their name; those are offered "Add a name".
    private var hasName: Bool { displayName != NostrName.shortNpub(pubkey) }

    private func editProfile() {
        onEdit(vm.profile) { values in
            vm.applyEdit(displayName: values.displayName, bio: values.bio,
                         avatarUrl: values.avatarURL, bannerUrl: values.bannerURL)
        }
    }


    private var avatar: some View {
        let shape = Circle()
        return ZStack {
            shape.fill(palette.avatarFill)
            Text(String(displayName.prefix(1)).uppercased())
                .font(.system(size: 30, weight: .heavy))
                .foregroundColor(palette.avatarText)
            if let url = vm.profile?.avatarUrl.flatMap(URL.init(string:)) {
                AsyncImage(url: url) { image in
                    image.resizable().scaledToFill()
                } placeholder: { Color.clear }
            }
        }
        .frame(width: 64, height: 64)
        .clipShape(shape)
        .accessibilityHidden(true)
    }

    private var displayName: String {
        if let name = vm.profile?.displayName, !name.isEmpty { return name }
        if let name = vm.profile?.username, !name.isEmpty { return name }
        return NostrName.shortNpub(pubkey)
    }

    // MARK: Tabs

    private var tabs: some View {
        HStack(spacing: 4) {
            ForEach(Tab.allCases, id: \.self) { option in
                Button { tab = option } label: {
                    Text(option.rawValue)
                        .font(.system(size: 14, weight: .semibold))
                        // The chosen tab is solid white, like the chosen feed pill.
                        .foregroundColor(tab == option ? palette.background : palette.text)
                        .frame(maxWidth: .infinity, minHeight: 36)
                        .background(Capsule().fill(tab == option ? palette.text : .clear))
                }
                .buttonStyle(.plain)
                .accessibilityAddTraits(tab == option ? .isSelected : [])
            }
        }
        .padding(4)
        .background(Capsule().fill(palette.glassFill))
        .overlay(Capsule().strokeBorder(palette.rim, lineWidth: 1))
    }

    @ViewBuilder
    private var content: some View {
        switch tab {
        case .clips: clipList(vm.audioPosts, empty: "No clips yet. Tap + on Home to record your first one.")
        case .saved: clipList(vm.saved, empty: "Nothing saved yet. Tap the bookmark on any clip.")
        case .drafts: draftList
        }
    }

    @ViewBuilder
    private func clipList(_ posts: [AudioPost], empty: String) -> some View {
        if vm.isLoading && posts.isEmpty {
            ProgressView().tint(palette.text).frame(maxWidth: .infinity).padding(.vertical, 30)
        } else if posts.isEmpty {
            Text(empty)
                .font(.system(size: 15))
                .foregroundColor(palette.secondaryText)
                .multilineTextAlignment(.center)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 20)
        } else {
            // The same two cards as Listen. The clip playing here (else the first) is the
            // big card; the rest are up-next cards with their actions.
            let loadedId = audioPlayer.isFeedPlayback ? nil : playingId
            let currentId = posts.contains(where: { $0.id == loadedId }) ? loadedId : posts.first?.id
            VStack(alignment: .leading, spacing: 0) {
                ForEach(Array(posts.enumerated()), id: \.element.id) { order, stored in
                    let post = live(stored)
                    let isCurrent = post.id == currentId
                    if order > 0, posts[order - 1].id == currentId {
                        Text("UP NEXT")
                            .font(MPFont.sectionHeader).tracking(1.2)
                            .foregroundColor(palette.secondaryText)
                            .padding(.leading, 12)
                            .padding(.bottom, 8)
                            .accessibilityAddTraits(.isHeader)
                    }
                    ListenCard(
                        post: post,
                        isCurrent: isCurrent,
                        audioPlayer: audioPlayer,
                        isFollowing: true,
                        showFollow: false,
                        onPlay: { togglePlay(post) },
                        onSeek: { fraction in
                            if playingId == post.id, !audioPlayer.isFeedPlayback { audioPlayer.seek(to: fraction) } else { togglePlay(post) }
                        },
                        onProfile: {},
                        onFollow: {},
                        onExpand: { expandedPost = post },
                        actions: actions(for: post),
                        compact: true,
                        onReply: { replyRecordPost = post },
                        position: String(format: "%02d/%02d", order + 1, posts.count),
                        replies: isCurrent && post.commentsCount > 0 ? threads.loader(for: post, relayPool: relayPool) : nil,
                        isLoaded: post.id == loadedId
                    )
                    .padding(.bottom, isCurrent ? 14 : 8)
                }
            }
        }
    }

    @ViewBuilder
    private var draftList: some View {
        if draftStore.drafts.isEmpty {
            Text("No drafts. If a clip can't be posted, you can save it here.")
                .font(.system(size: 15))
                .foregroundColor(palette.secondaryText)
                .multilineTextAlignment(.center)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 20)
        } else {
            VStack(spacing: 10) {
                ForEach(draftStore.drafts) { draft in draftRow(draft) }
            }
        }
    }

    private func draftRow(_ draft: DraftPost) -> some View {
        let isPlaying = playingId == draft.id && audioPlayer.state == .playing
        return HStack(spacing: 12) {
            MPPlayButton(isPlaying: isPlaying, isCurrent: playingId == draft.id) {
                if playingId == draft.id { audioPlayer.togglePlayPause(); return }
                let url = draft.fileURL.hasPrefix("file:") ? (URL(string: draft.fileURL) ?? URL(fileURLWithPath: draft.fileURL))
                    : URL(fileURLWithPath: draft.fileURL)
                playingId = draft.id
                audioPlayer.load(url: url)
            }
            VStack(alignment: .leading, spacing: 2) {
                Text(draft.title.isEmpty ? "Untitled draft" : draft.title)
                    .font(MPFont.cardTitle).foregroundColor(palette.text).lineLimit(1)
                Text("\(MPRecordView.clock(draft.duration)) · \(draft.createdAt.formatted(date: .abbreviated, time: .shortened))")
                    .font(MPFont.meta).foregroundColor(palette.secondaryText)
            }
            Spacer(minLength: 4)
            Button {
                if playingId == draft.id { audioPlayer.pause() }
                draftStore.post(draft)
            } label: {
                Text("Post").font(.system(size: 14, weight: .semibold)).foregroundColor(palette.onAccent)
                    .padding(.horizontal, 14).frame(minHeight: 36)
                    .background(Capsule().fill(palette.accent))
            }
            .buttonStyle(.plain)
            Button {
                if draftStore.delete(draft) {
                    toastStore.show("Draft deleted", type: .info)
                } else {
                    toastStore.show("The draft couldn't be deleted. Try again", type: .error)
                }
            } label: {
                Image(systemName: "trash").font(.system(size: 15)).foregroundColor(palette.secondaryText)
                    .frame(width: 40, height: 40)
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Delete draft")
        }
        .padding(12)
        .background(MPCardBackground(isPlaying: playingId == draft.id))
    }

    private func togglePlay(_ post: AudioPost) {
        if playingId == post.id, !audioPlayer.isFeedPlayback {
            audioPlayer.togglePlayPause()
            return
        }
        guard let url = URL(string: post.audioUrl) else {
            toastStore.show("This clip can't be played", type: .error)
            return
        }
        playingId = post.id
        audioPlayer.load(url: url)
    }
}

// MARK: - Profile pieces
// Shared with other people's profiles (MPWhoView), so the two pages always look the same.

/// The @name or short key under the name. A tap copies the public key, or on your own page the link that
/// invites people to talk with you (your key is in Settings).
struct MPProfileHandle: View {
    @Environment(\.mpPalette) private var palette
    @EnvironmentObject private var toastStore: ToastStore
    @EnvironmentObject private var keyManager: KeyManager
    let pubkey: String
    let nip05: String?
    private var isMe: Bool { keyManager.isLoggedIn && pubkey == keyManager.publicKeyHex }

    /// Set once the domain in the address confirms it; anyone can type any address in their profile.
    @State private var isVerified = false
    private var handle: String {
        if let nip05, !nip05.isEmpty { return "@" + nip05.replacingOccurrences(of: "_@", with: "") }
        return NostrName.shortNpub(pubkey)
    }

    var body: some View {
        Button {
            if isMe {
                Task {
                    guard let link = await ShortLinks.person(pubkey) else { toastStore.show("Couldn't copy the link", type: .error); return }
                    UIPasteboard.general.url = link
                    toastStore.show("Invite link copied", type: .success)
                }
            } else {
                UIPasteboard.general.string = (try? NIP19.encodePubkey(hexPubkey: pubkey)) ?? pubkey
                toastStore.show("Public key copied", type: .success)
            }
        } label: {
            HStack(spacing: 5) {
                if isVerified { Image(systemName: "checkmark.seal.fill").font(.system(size: 12)) }
                Text(handle).lineLimit(1).truncationMode(.middle)
                Image(systemName: "doc.on.doc").font(.system(size: 11))
            }
            .font(MPFont.meta)
            .foregroundColor(palette.secondaryText)
            .frame(minHeight: 30)
        }
        .buttonStyle(.plain)
        .accessibilityLabel("\(handle). Copy \(isMe ? "your invite link" : "public key")")
        .task(id: (nip05 ?? "") + pubkey) {
            isVerified = false
            if let nip05, !nip05.isEmpty { isVerified = await NIP05.belongs(nip05, to: pubkey) }
        }
    }
}

/// One of the buttons in a row under the name. `filled` is the main one (Follow).
struct MPProfileButton: View {
    @Environment(\.mpPalette) private var palette
    let title: String
    let icon: String
    var filled = false
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            let label = Label(title, systemImage: icon)
                .font(.system(size: 14, weight: .semibold))
                .lineLimit(1).minimumScaleFactor(0.75)
                .foregroundColor(filled ? palette.background : palette.text)
                .frame(maxWidth: .infinity, minHeight: 38)
            if filled { label.background(Capsule().fill(palette.text)) } else { label.mpGlassCapsule() }
        }
        .buttonStyle(.plain)
    }
}

/// Clips, followers and following. A tap on the last two opens the list (true: followers).
struct MPProfileStats: View {
    @Environment(\.mpPalette) private var palette
    let clips: Int
    /// A count that couldn't be found (nil) shows as a dash, never as a wrong 0.
    let followers: Int?
    let following: Int?
    let onPeople: (Bool) -> Void

    var body: some View {
        HStack(spacing: 0) {
            stat(clips, "Clips")
            Rectangle().fill(palette.rim).frame(width: 1, height: 30)
            Button { onPeople(true) } label: { stat(followers, "Followers") }.buttonStyle(.plain)
            Rectangle().fill(palette.rim).frame(width: 1, height: 30)
            Button { onPeople(false) } label: { stat(following, "Following") }.buttonStyle(.plain)
        }
        .padding(.vertical, 4)
    }

    private func stat(_ value: Int?, _ label: String) -> some View {
        VStack(spacing: 2) {
            Text(value.map { $0.formatted(.number.notation(.compactName)) } ?? "–")
                .font(.system(size: 17, weight: .bold))
                .monospacedDigit()
                .foregroundColor(palette.text)
            // Labels in mono, like a readout.
            Text(label.uppercased()).font(.system(size: 9.5, weight: .semibold, design: .monospaced)).tracking(1)
                .foregroundColor(palette.secondaryText)
        }
        .frame(maxWidth: .infinity)
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
    }
}

// MARK: - Profile clip sheets

/// The sheets and dialogs a clip in Profile can open: its replies, a voice reply, the More menu
/// (Share, Copy link, Delete for your own clips) and the delete confirmation.
struct MPProfileClipSheets: ViewModifier {
    @Binding var repliesPost: AudioPost?
    @Binding var replyRecordPost: AudioPost?
    @Binding var morePost: AudioPost?
    @Binding var deletePost: AudioPost?
    let relayPool: RelayPool
    let keyManager: KeyManager
    let palette: MPPalette
    let isOwn: (AudioPost) -> Bool
    let onPause: () -> Void
    let onShare: (AudioPost) -> Void
    let onCopyLink: (AudioPost) -> Void
    let onDelete: (AudioPost) -> Void
    /// A reply was posted or deleted, or the replies list closed: counts may have changed.
    let onRepliesChanged: () -> Void

    func body(content: Content) -> some View {
        content
            .sheet(item: $repliesPost, onDismiss: onRepliesChanged) { post in
                MPRepliesSheet(post: post, relayPool: relayPool, myPubkey: keyManager.publicKeyHex,
                               onLike: { loader, reply in loader.toggleLike(reply, keyManager: keyManager) }) {
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { replyRecordPost = post }
                }
                .environment(\.mpPalette, palette)
                .onAppear(perform: onPause)
            }
            .sheet(item: $replyRecordPost) { post in
                MPReplyRecordView(post: post, relayPool: relayPool, keyManager: keyManager) {
                    // Relays take a moment to return the new reply.
                    DispatchQueue.main.asyncAfter(deadline: .now() + 2, execute: onRepliesChanged)
                }
                    .environment(\.mpPalette, palette)
                    .onAppear(perform: onPause)
            }
            .confirmationDialog(morePost.map { $0.title.isEmpty ? "Voice note" : $0.title } ?? "",
                                isPresented: Binding(get: { morePost != nil }, set: { if !$0 { morePost = nil } }),
                                titleVisibility: .visible, presenting: morePost) { post in
                Button("Share") { onShare(post) }
                Button("Copy link") { onCopyLink(post) }
                if isOwn(post) {
                    Button("Delete clip", role: .destructive) {
                        DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) { deletePost = post }
                    }
                }
                Button("Cancel", role: .cancel) {}
            }
            .alert("Delete this clip?",
                   isPresented: Binding(get: { deletePost != nil }, set: { if !$0 { deletePost = nil } }),
                   presenting: deletePost) { post in
                Button("Delete", role: .destructive) { onDelete(post) }
                Button("Cancel", role: .cancel) {}
            } message: { _ in
                Text("MiniPod asks every relay to remove it. Most do, but some may keep a copy.")
            }
    }
}
