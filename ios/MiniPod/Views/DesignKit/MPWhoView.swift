import SwiftUI
import UIKit

// MARK: - Someone's profile
// Opened from someone's picture: their picture and name, handle and followers,
// Follow, a short bio, then their clips to play. Data comes from ProfileViewModel.

struct MPWhoView: View {
    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject private var contactList: ContactListManager
    @EnvironmentObject private var keyManager: KeyManager
    @EnvironmentObject private var toastStore: ToastStore
    @EnvironmentObject private var blockList: BlockList
    @EnvironmentObject private var settings: SettingsViewModel
    @StateObject private var vm: ProfileViewModel
    /// Likes, reposts, zaps and saves go through the feed, so these cards act and count
    /// exactly like the main page's.
    @ObservedObject var feedVM: FeedViewModel
    @StateObject private var threads = MPThreadStore()
    @State private var repliesPost: AudioPost?
    @State private var replyRecordPost: AudioPost?
    @State private var zapPost: AudioPost?
    @State private var reportTarget: MPReportTarget?
    @State private var confirmBlock = false
    @State private var peopleList: MPPeopleListTarget?
    @State private var showQR = false
    /// From their own follow list, when the stats relay has nothing.
    @State private var followingCount: Int?
    private let relayPool: RelayPool
    @StateObject private var player = AudioPlayer()
    @State private var playingId: String?
    let pubkey: String
    let fallbackName: String
    let fallbackAvatar: String?
    let onSignIn: () -> Void

    init(pubkey: String, name: String, avatar: String?, relayPool: RelayPool, feedVM: FeedViewModel,
         onSignIn: @escaping () -> Void) {
        self.feedVM = feedVM
        self.pubkey = pubkey
        self.fallbackName = name
        self.fallbackAvatar = avatar
        self.onSignIn = onSignIn
        self.relayPool = relayPool
        _vm = StateObject(wrappedValue: ProfileViewModel(
            profileService: ProfileService(relayPool: relayPool),
            feedService: FeedService(relayPool: relayPool),
            bookmarkService: BookmarkService(relayPool: relayPool)
        ))
    }

    private var name: String {
        if let n = vm.profile?.displayName, !n.isEmpty { return n }
        if let n = vm.profile?.username, !n.isEmpty, n != NostrName.shortNpub(pubkey) { return n }
        return fallbackName
    }

    private var isBlocked: Bool { blockList.blockedPubkeys.contains(pubkey) }
    private var isMe: Bool { pubkey == keyManager.publicKeyHex }
    private var isCurator: Bool { pubkey == MiniPicksConfig.ownerPubkey }
    private var following: Bool { contactList.isFollowing(pubkey) }
    private var followingPrivately: Bool { contactList.isFollowingPrivately(pubkey) }

    var body: some View {
        NavigationStack {
            ScrollView(showsIndicators: false) {
                VStack(alignment: .leading, spacing: 14) {
                    HStack(spacing: 14) {
                        MPAvatar(name: name, imageURL: (vm.profile?.avatarUrl ?? fallbackAvatar).flatMap(URL.init(string:)), size: 64)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(name).font(.system(size: 21, weight: .bold)).foregroundColor(palette.text).lineLimit(1)
                            MPProfileHandle(pubkey: pubkey, nip05: vm.profile?.nip05)
                        }
                        Spacer(minLength: 0)
                    }

                    if let bio {
                        Text(bio).font(.system(size: 15)).foregroundColor(palette.text).lineLimit(4).padding(.horizontal, 2)
                    }

                    buttons

                    MPProfileStats(clips: clips.count, followers: known(vm.profile?.followersCount), following: known(vm.profile?.followingCount) ?? followingCount) {
                        peopleList = MPPeopleListTarget(pubkey: pubkey, name: name, followers: $0)
                    }

                    if vm.isLoading && clips.isEmpty {
                        ProgressView().tint(palette.text).frame(maxWidth: .infinity).padding(.top, 20)
                    } else if clips.isEmpty {
                        Text("No clips yet.").font(.system(size: 15)).foregroundColor(palette.secondaryText)
                            .frame(maxWidth: .infinity).padding(.top, 20)
                    }
                    clipCards
                }
                .padding(.horizontal, 16)
                .padding(.top, 4)
                .padding(.bottom, 16)
            }
            .background(palette.background.ignoresSafeArea())
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if !isMe {
                    ToolbarItem(placement: .topBarLeading) {
                        Menu {
                            if isBlocked {
                                Button { blockList.unblock(pubkey) } label: { Label("Unblock", systemImage: "person.badge.plus") }
                            } else {
                                Button(role: .destructive) { confirmBlock = true } label: { Label("Block", systemImage: "nosign") }
                            }
                            Button(role: .destructive) {
                                reportTarget = MPReportTarget(pubkey: pubkey, name: name)
                            } label: { Label("Report", systemImage: "flag") }
                        } label: {
                            Image(systemName: "ellipsis").foregroundColor(palette.text)
                        }
                        .accessibilityLabel("Block or report")
                    }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Done") { dismiss() }.font(.system(size: 16, weight: .semibold)).foregroundColor(palette.text)
                }
            }
        }
        .task {
            await vm.loadProfile(pubkey: pubkey, lists: false, saved: false)
            await vm.loadEngagement(relayPool: relayPool, viewer: keyManager.isLoggedIn ? keyManager.publicKeyHex : nil)
            for post in vm.audioPosts { feedVM.track(post) }
        }
        .task { followingCount = known(await ProfileService(relayPool: relayPool).fetchFollowList(pubkey: pubkey).count) }
        .sheet(item: $repliesPost) { post in
            MPRepliesSheet(post: post, relayPool: relayPool, myPubkey: keyManager.publicKeyHex,
                           onLike: { loader, reply in requireLogin { loader.toggleLike(reply, keyManager: keyManager) } }) {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { requireLogin { replyRecordPost = post } }
            }
            .environment(\.mpPalette, palette)
            .onAppear { player.pause() }
        }
        .sheet(item: $replyRecordPost) { post in
            MPReplyRecordView(post: post, relayPool: relayPool, keyManager: keyManager) {}
                .environment(\.mpPalette, palette)
                .onAppear { player.pause() }
        }
        .confirmationDialog(
            "Zap \(zapPost?.username ?? "")",
            isPresented: Binding(get: { zapPost != nil }, set: { if !$0 { zapPost = nil } }),
            titleVisibility: .visible,
            presenting: zapPost
        ) { post in
            ForEach([21, 100, 500, 1_000, 5_000, 21_000], id: \.self) { sats in
                Button("⚡ \(sats.formatted()) sats") {
                    feedVM.toggleZap(postId: post.id, amountSats: sats, nwcClient: settings.nwcClient, toastStore: toastStore)
                }
            }
            Button("Cancel", role: .cancel) {}
        } message: { _ in
            Text(settings.nwcClient == nil
                 ? "Opens your Lightning wallet app. Connect a wallet in Settings to zap without leaving MiniPod."
                 : "Send a Lightning tip from your connected wallet.")
        }
        .onDisappear { player.pause() }
        .onChange(of: player.state) { state in
            // Otherwise a silent video or dead link just looks like nothing happened.
            guard case .failed(let message) = state, playingId != nil else { return }
            playingId = nil
            toastStore.show(message == AudioPlayer.silentVideoMessage ? message : "This clip can't be played", type: .error)
        }
        .sheet(item: $peopleList) { target in
            MPPeopleListView(target: target, relayPool: relayPool, feedVM: feedVM, onSignIn: onSignIn)
        }
        .sheet(isPresented: $showQR) {
            QRCodeSheet(npub: (try? NIP19.encodePubkey(hexPubkey: pubkey)) ?? pubkey, displayName: name, title: isMe ? "My Nostr ID" : "Share profile")
                .environmentObject(settings)
                .environmentObject(toastStore)
        }
        .sheet(item: $reportTarget) { target in
            // A blocked person's page closes, which also lets the confirmation show.
            MPReportSheet(target: target, relayPool: relayPool) { player.pause(); dismiss() }
                .environment(\.mpPalette, palette)
        }
        .alert("Block \(name)?", isPresented: $confirmBlock) {
            Button("Block", role: .destructive) {
                player.pause()
                blockList.block(pubkey)
                toastStore.show("Blocked \(name)", type: .info)
                dismiss()
            }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("You won't hear their clips anymore.")
        }
    }

    private func known(_ count: Int?) -> Int? { (count ?? 0) > 0 ? count : nil }

    private var bio: String? {
        if let bio = vm.profile?.bio?.trimmingCharacters(in: .whitespacesAndNewlines), !bio.isEmpty { return bio }
        return isCurator ? "Short audio stories from online discussions" : nil
    }

    /// The same row of buttons as your own profile, with Follow where yours has Edit.
    private var buttons: some View {
        HStack(spacing: 8) {
            if !isMe && !isCurator {
                MPProfileButton(title: following ? "Following" : "Follow", icon: followingPrivately ? "lock.fill" : following ? "checkmark" : "plus",
                                filled: !following, action: toggleFollow)
                    .accessibilityLabel(followingPrivately ? "Following privately" : following ? "Following" : "Follow \(name)")
                    .accessibilityAddTraits(following ? .isSelected : [])
            }
            MPProfileButton(title: "Share", icon: "qrcode") { player.pause(); showQR = true }
            if !isMe && !isCurator && !following && keyManager.isLoggedIn {
                // Private follows: in your Following feed, but not on your public list.
                MPProfileButton(title: "Private", icon: "lock") {
                    contactList.followPrivately(pubkey: pubkey) { toastStore.show("Couldn't load your follows. Try again", type: .error) }
                    toastStore.show("Following \(name) privately. Only you can see it", type: .success)
                }
                .accessibilityLabel("Follow \(name) privately. Only you can see it")
            }
        }
    }

    /// Their clips: from their profile, or the ones already in the feed when the profile
    /// lookup finds none (MiniPicks clips live on their own relays).
    private var clips: [AudioPost] {
        let own = vm.audioPosts.isEmpty ? feedVM.posts.filter { $0.pubkey == pubkey } : vm.audioPosts
        return own.filter { !MPDeletedClips.contains($0.id) }.map { stored in
            // Their name and picture from the profile, even where the clip came without them.
            var post = feedVM.livePost(stored.id) ?? stored
            if post.pubkey == pubkey {
                post.username = name
                if let avatar = vm.profile?.avatarUrl ?? fallbackAvatar { post.avatarUrl = avatar }
            }
            return post
        }
    }

    /// The main page's two cards. The clip playing here (else the newest) is the big card.
    @ViewBuilder
    private var clipCards: some View {
        let list = clips
        let currentId = list.contains(where: { $0.id == playingId }) ? playingId : list.first?.id
        VStack(alignment: .leading, spacing: 0) {
            ForEach(Array(list.enumerated()), id: \.element.id) { order, post in
                let isCurrent = post.id == currentId
                if order > 0, list[order - 1].id == currentId {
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
                    audioPlayer: player,
                    isFollowing: true,
                    showFollow: false,
                    onPlay: { togglePlay(post) },
                    onSeek: { fraction in
                        if playingId == post.id { player.seek(to: fraction) } else { togglePlay(post) }
                    },
                    onProfile: {},
                    onFollow: {},
                    onExpand: {},
                    actions: actions(for: post),
                    compact: true,
                    onReply: { requireLogin { replyRecordPost = post } },
                    position: String(format: "%02d/%02d", order + 1, list.count),
                    replies: isCurrent && post.commentsCount > 0 ? threads.loader(for: post, relayPool: relayPool) : nil,
                    isLoaded: post.id == playingId
                )
                .padding(.bottom, isCurrent ? 14 : 8)
            }
        }
    }

    /// The main page's six actions.
    private func actions(for post: AudioPost) -> [MPAction] {
        [
            MPAction(id: "like", systemImage: "heart", activeSystemImage: "heart.fill", count: post.likes,
                     isActive: post.isLiked, accessibilityLabel: "Like, \(post.likes)") {
                requireLogin { feedVM.track(post); feedVM.toggleLike(postId: post.id) }
            },
            MPAction(id: "replies", systemImage: "bubble.left", activeSystemImage: "bubble.left.fill",
                     count: post.commentsCount, accessibilityLabel: "Voice replies, \(post.commentsCount)") { repliesPost = post },
            MPAction(id: "repost", systemImage: "arrow.2.squarepath", count: post.reposts,
                     isActive: post.isReposted, accessibilityLabel: "Repost, \(post.reposts)") {
                requireLogin { feedVM.track(post); feedVM.toggleRepost(postId: post.id) }
            },
            MPAction(id: "zap", systemImage: "bolt", activeSystemImage: "bolt.fill", count: post.zaps,
                     isActive: post.isZapped, accessibilityLabel: "Zap, \(post.zaps) sats") {
                requireLogin { feedVM.track(post); zapPost = post }
            },
            MPAction(id: "save", systemImage: "bookmark", activeSystemImage: "bookmark.fill", count: post.saves,
                     isActive: post.isBookmarked,
                     accessibilityLabel: (post.isBookmarked ? "Saved" : "Save") + ", \(post.saves ?? 0)") {
                requireLogin {
                    toastStore.show(post.isBookmarked ? "Removed from saved" : "Saved", type: .success)
                    feedVM.track(post); feedVM.toggleBookmark(postId: post.id)
                }
            },
            MPAction(id: "more", systemImage: "square.and.arrow.up", accessibilityLabel: "Share") { share(post) }
        ]
    }

    private func requireLogin(_ action: () -> Void) {
        if keyManager.isLoggedIn { action() } else { player.pause(); dismiss(); onSignIn() }
    }

    private func share(_ post: AudioPost) {
        guard let url = ClipLink.url(for: post, relayHints: settings.activeRelays) else { return }
        let vc = UIActivityViewController(activityItems: [url], applicationActivities: nil)
        ShareSheet.present(vc)
    }

    private func meta(_ post: AudioPost) -> String {
        var parts: [String] = []
        if post.duration > 0 { parts.append("\(post.duration / 60):" + String(format: "%02d", post.duration % 60)) }
        parts.append(post.relativeTimestamp)
        return parts.joined(separator: " · ")
    }

    private func togglePlay(_ post: AudioPost) {
        if playingId == post.id { player.togglePlayPause(); return }
        guard let url = URLSafety.publicHTTPS(post.audioUrl) else {
            toastStore.show("This clip can't be played", type: .error)
            return
        }
        playingId = post.id
        player.load(url: url, autoplay: true)
    }

    private func toggleFollow() {
        guard keyManager.isLoggedIn else { dismiss(); onSignIn(); return }
        contactList.toggle(pubkey: pubkey) { toastStore.show("Couldn't load your follows. Try again", type: .error) }
    }
}

// MARK: - Followers and following

/// Whose list is open, and which half (followers or following).
struct MPPeopleListTarget: Identifiable {
    let pubkey: String
    let name: String
    let followers: Bool
    var id: String { pubkey + (followers ? "#followers" : "#following") }
}

/// Someone's followers and the people they follow. Tapping a person opens their profile.
struct MPPeopleListView: View {
    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss
    let target: MPPeopleListTarget
    let relayPool: RelayPool
    @ObservedObject var feedVM: FeedViewModel
    let onSignIn: () -> Void
    @State private var showFollowers: Bool
    @State private var followers: [String]?
    @State private var following: [String]?
    @State private var profiles: [String: UserProfile] = [:]
    @State private var person: MPPeopleListTarget?

    init(target: MPPeopleListTarget, relayPool: RelayPool, feedVM: FeedViewModel, onSignIn: @escaping () -> Void) {
        self.target = target
        self.relayPool = relayPool
        self.feedVM = feedVM
        self.onSignIn = onSignIn
        _showFollowers = State(initialValue: target.followers)
    }

    /// People with a name first; accounts with no profile (often spam) go to the end.
    private var shown: [String]? {
        (showFollowers ? followers : following).map { keys in
            keys.enumerated().sorted { a, b in
                let an = hasName(a.element), bn = hasName(b.element)
                return an != bn ? an : a.offset < b.offset
            }.map(\.element)
        }
    }

    private func hasName(_ key: String) -> Bool {
        guard let p = profiles[key] else { return false }
        return !(p.displayName ?? "").isEmpty || (!p.username.isEmpty && p.username != NostrName.shortNpub(key))
    }

    private func name(_ key: String) -> String {
        if let n = profiles[key]?.displayName, !n.isEmpty { return n }
        if let n = profiles[key]?.username, !n.isEmpty { return n }
        return NostrName.shortNpub(key)
    }

    var body: some View {
        NavigationStack {
            ScrollView(showsIndicators: false) {
                LazyVStack(spacing: 8) {
                    tabs.padding(.bottom, 4)
                    if let shown {
                        if shown.isEmpty {
                            Text(showFollowers ? "No followers found." : "Not following anyone yet.")
                                .font(.system(size: 15)).foregroundColor(palette.secondaryText)
                                .frame(maxWidth: .infinity).padding(.top, 40)
                        }
                        ForEach(shown, id: \.self) { key in row(key) }
                    } else {
                        ProgressView().tint(palette.text).frame(maxWidth: .infinity).padding(.top, 40)
                    }
                }
                .padding(16)
            }
            .background(palette.background.ignoresSafeArea())
            .navigationTitle(target.name)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Done") { dismiss() }.font(.system(size: 16, weight: .semibold)).foregroundColor(palette.text)
                }
            }
        }
        .task(id: showFollowers) { await load() }
        .sheet(item: $person) { p in
            MPWhoView(pubkey: p.pubkey, name: p.name, avatar: profiles[p.pubkey]?.avatarUrl, relayPool: relayPool, feedVM: feedVM, onSignIn: onSignIn)
        }
    }

    private var tabs: some View {
        HStack(spacing: 4) {
            ForEach([true, false], id: \.self) { isFollowers in
                let on = showFollowers == isFollowers
                Button { showFollowers = isFollowers } label: {
                    Text(isFollowers ? "Followers" : "Following")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundColor(on ? palette.background : palette.text)
                        .frame(maxWidth: .infinity, minHeight: 36)
                        .background(Capsule().fill(on ? palette.text : .clear))
                }
                .buttonStyle(.plain)
                .accessibilityAddTraits(on ? .isSelected : [])
            }
        }
        .padding(4)
        .background(Capsule().fill(palette.glassFill))
        .overlay(Capsule().strokeBorder(palette.rim, lineWidth: 1))
    }

    private func row(_ key: String) -> some View {
        let profile = profiles[key]
        return Button { person = MPPeopleListTarget(pubkey: key, name: name(key), followers: false) } label: {
            HStack(spacing: 12) {
                MPAvatar(name: name(key), imageURL: profile?.avatarUrl.flatMap(URL.init(string:)), size: 40)
                VStack(alignment: .leading, spacing: 2) {
                    Text(name(key)).font(.system(size: 15, weight: .semibold)).foregroundColor(palette.text).lineLimit(1)
                    if let nip05 = profile?.nip05, !nip05.isEmpty {
                        Text("@" + nip05.replacingOccurrences(of: "_@", with: ""))
                            .font(MPFont.meta).foregroundColor(palette.secondaryText).lineLimit(1)
                    }
                }
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 12).padding(.vertical, 8)
            .frame(maxWidth: .infinity, minHeight: 60, alignment: .leading)
            .background(RoundedRectangle(cornerRadius: 18).fill(palette.glassFill))
            .overlay(RoundedRectangle(cornerRadius: 18).strokeBorder(palette.rim, lineWidth: 1))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    private func load() async {
        let service = ProfileService(relayPool: relayPool)
        if showFollowers, followers == nil {
            let keys = await service.fetchFollowers(of: target.pubkey, limit: 300)
            followers = keys
            await loadNames(keys, service)
        } else if !showFollowers, following == nil {
            let keys = await service.fetchFollowList(pubkey: target.pubkey)
            following = keys
            await loadNames(keys, service)
        }
    }

    private func loadNames(_ keys: [String], _ service: ProfileService) async {
        let missing = keys.filter { profiles[$0] == nil }
        for start in stride(from: 0, to: missing.count, by: 100) {
            let part = Array(missing[start..<min(start + 100, missing.count)])
            for p in await service.fetchProfiles(pubkeys: part) { profiles[p.id] = p }
        }
    }
}
