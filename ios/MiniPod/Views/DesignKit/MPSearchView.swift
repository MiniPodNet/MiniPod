import SwiftUI

// MARK: - Search
// Search: a see-through layer over the feed with one search field and
// Cancel. Before typing it suggests topics and people from the feed; while typing it shows
// matching people, topics and clips. People and clips also come from the relays (Nostr
// search), through the same SearchViewModel the current search uses.

struct MPSearchView: View {
    @Environment(\.mpPalette) private var palette
    @StateObject private var vm: SearchViewModel
    @EnvironmentObject private var blockList: BlockList
    @FocusState private var focused: Bool
    /// Names and pictures for authors of clips found on relays (those come without a profile).
    @State private var stats: [String: ReactionsService.EngagementStats] = [:]
    @State private var authors: [String: (name: String, avatar: String?)] = [:]
    private let relayPool: RelayPool

    /// Clips already loaded in the feed, searched instantly before the relays answer.
    let loadedPosts: [AudioPost]
    let onCancel: () -> Void
    let onTopic: (String) -> Void
    let onPerson: (AudioPost) -> Void
    let onClip: (AudioPost) -> Void

    init(relayPool: RelayPool, loadedPosts: [AudioPost], onCancel: @escaping () -> Void,
         onTopic: @escaping (String) -> Void, onPerson: @escaping (AudioPost) -> Void,
         onClip: @escaping (AudioPost) -> Void) {
        _vm = StateObject(wrappedValue: SearchViewModel(mainRelayPool: relayPool))
        self.relayPool = relayPool
        self.loadedPosts = loadedPosts
        self.onCancel = onCancel
        self.onTopic = onTopic
        self.onPerson = onPerson
        self.onClip = onClip
    }

    private var query: String { vm.query.trimmingCharacters(in: .whitespaces).lowercased().replacingOccurrences(of: "#", with: "") }

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 10) {
                HStack(spacing: 8) {
                    Image(systemName: "magnifyingglass").font(.system(size: 16, weight: .semibold))
                        .foregroundColor(palette.secondaryText)
                    TextField("", text: $vm.query, prompt: Text("Names, npub, #hashtags, topics").foregroundColor(palette.secondaryText))
                        .font(.system(size: 16))
                        .foregroundColor(palette.text)
                        .focused($focused)
                        .submitLabel(.search)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                        .onSubmit { vm.search() }
                        .onChange(of: vm.query) { _ in vm.queryChanged() }
                        .accessibilityLabel("Search people, topics and clips")
                    if !vm.query.isEmpty {
                        Button { vm.clear() } label: {
                            Image(systemName: "xmark.circle.fill").foregroundColor(palette.secondaryText)
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("Clear search")
                    }
                }
                .padding(.horizontal, 14)
                .frame(height: 46)
                .mpGlassCapsule()

                Button("Cancel", action: onCancel)
                    .font(.system(size: 16))
                    .foregroundColor(palette.text)
                    .frame(minHeight: 44)
            }
            .padding(.top, 8)

            ScrollView(showsIndicators: false) {
                VStack(alignment: .leading, spacing: 6) {
                    if query.isEmpty { suggestions } else { results }
                }
                .padding(.top, 14)
                .padding(.bottom, 40)
                .padding(.horizontal, 16)
            }
            // Full width, so the cards' shadows aren't cut off in a hard line at the sides.
            .padding(.horizontal, -16)
            .scrollDismissesKeyboard(.interactively)
        }
        .padding(.horizontal, 16)
        // Solid theme background, so search looks like the rest of the app in every theme.
        .background(palette.background.ignoresSafeArea())
        .onAppear { focused = true }
        .task(id: vm.postResults.map(\.pubkey)) { await loadAuthors() }
        .task(id: vm.postResults.map(\.id)) { await loadStats() }
    }

    // MARK: Before typing

    @ViewBuilder
    private var suggestions: some View {
        header("Topics")
        chips(MPClipFilters.topicList.map(\.name))
        let people = uniquePeople(loadedPosts.filter { !blockList.isBlocked($0.pubkey) }).prefix(4)
        if !people.isEmpty {
            header("People")
            ForEach(Array(people)) { post in personRow(name: post.username, avatar: post.avatarUrl, meta: NostrName.shortNpub(post.pubkey)) { onPerson(post) } }
        }
    }

    // MARK: While typing

    @ViewBuilder
    private var results: some View {
        let loadedPosts = loadedPosts.filter { !blockList.isBlocked($0.pubkey) }
        let foundPeople = vm.userResults.filter { !blockList.isBlocked($0.id) }
        let localPeople = uniquePeople(loadedPosts).filter { $0.username.lowercased().contains(query) }
        let topics = MPClipFilters.topicList.flatMap { [$0.name] + $0.subs }.filter { $0.lowercased().contains(query) }
        let localClips = loadedPosts.filter { !MPReportedClips.contains($0.id) && !MPDeletedClips.contains($0.id) }.filter {
            ($0.title + " " + $0.username + " " + $0.tags.joined(separator: " ")).lowercased().contains(query)
        }
        let remoteClips = vm.postResults.filter { remote in !blockList.isBlocked(remote.pubkey) && !MPReportedClips.contains(remote.id) && !MPDeletedClips.contains(remote.id) && !localClips.contains { $0.id == remote.id } }

        if !localPeople.isEmpty || !foundPeople.isEmpty {
            header("People")
            ForEach(localPeople.prefix(4)) { post in
                personRow(name: post.username, avatar: post.avatarUrl, meta: NostrName.shortNpub(post.pubkey)) { onPerson(post) }
            }
            let shown = Set(localPeople.prefix(4).map(\.pubkey))
            ForEach(foundPeople.filter { !shown.contains($0.id) }.prefix(6)) { user in
                personRow(name: user.displayUsername, avatar: user.avatarUrl, meta: (user.nip05?.isEmpty == false ? user.nip05! : NostrName.shortNpub(user.id))) {
                    onPerson(Self.placeholderPost(for: user))
                }
            }
        }
        let word = query.trimmingCharacters(in: .whitespaces)
        if !topics.isEmpty || (!word.isEmpty && !word.contains(" ") && !word.hasPrefix("npub") && !vm.query.hasPrefix("#")) {
            header("Topics and hashtags")
            MPFlowLayout(spacing: 6) {
                if !word.isEmpty, !word.contains(" "), !vm.query.hasPrefix("#") {
                    Button {
                        vm.query = "#" + word
                        vm.search()
                    } label: {
                        Label("#" + word, systemImage: "number")
                            .labelStyle(.titleOnly)
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundColor(palette.onAccent)
                            .padding(.horizontal, 13)
                            .frame(minHeight: 36)
                            .background(Capsule().fill(palette.accent))
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Search hashtag \(word)")
                }
                ForEach(topics, id: \.self) { name in
                    Button { onTopic(name) } label: {
                        Text(name)
                            .font(.system(size: 14, weight: .medium))
                            .foregroundColor(palette.text)
                            .padding(.horizontal, 13)
                            .frame(minHeight: 36)
                            .background(Capsule().fill(palette.glassFill))
                            .overlay(Capsule().strokeBorder(palette.rim, lineWidth: 1))
                    }
                    .buttonStyle(.plain)
                }
            }
        }
        if !localClips.isEmpty || !remoteClips.isEmpty {
            header("Clips")
            ForEach(localClips.prefix(8) + remoteClips.prefix(10)) { post in
                let author = authors[post.pubkey]
                // The same look as the cards waiting in the feed.
                MPClipRow(post: withCounts(post), name: author?.name ?? post.username, avatar: author?.avatar ?? post.avatarUrl) {
                    onClip(post)
                }
            }
        }
        if vm.isSearching {
            HStack(spacing: 10) {
                ProgressView().tint(palette.secondaryText)
                Text("Searching relays…").font(MPFont.meta).foregroundColor(palette.secondaryText)
            }
            .frame(maxWidth: .infinity)
            .padding(.vertical, 12)
        } else if localPeople.isEmpty && foundPeople.isEmpty && topics.isEmpty && localClips.isEmpty && remoteClips.isEmpty
                    && vm.hasSearched {
            Text("No results. Try another word.")
                .font(.system(size: 15))
                .foregroundColor(palette.secondaryText)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 20)
        }
    }

    // MARK: Pieces

    private func header(_ text: String) -> some View {
        Text(text.uppercased())
            .font(MPFont.sectionHeader)
            .tracking(0.5)
            .foregroundColor(palette.secondaryText)
            .padding(.horizontal, 2)
            .padding(.top, 10)
            .padding(.bottom, 4)
            .accessibilityAddTraits(.isHeader)
    }

    private func chips(_ names: [String]) -> some View {
        MPFlowLayout(spacing: 6) {
            ForEach(names, id: \.self) { name in
                Button { onTopic(name) } label: {
                    Text(name)
                        .font(.system(size: 14, weight: .medium))
                        .foregroundColor(palette.text)
                        .padding(.horizontal, 13)
                        .frame(minHeight: 36)
                        .background(Capsule().fill(palette.glassFill))
                        .overlay(Capsule().strokeBorder(palette.rim, lineWidth: 1))
                }
                .buttonStyle(.plain)
            }
        }
    }

    private func personRow(name: String, avatar: String?, meta: String, initial: String? = nil, counts: AudioPost? = nil,
                           action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 12) {
                MPAvatar(name: initial ?? name, imageURL: avatar.flatMap(URL.init(string:)))
                VStack(alignment: .leading, spacing: 1) {
                    Text(name).font(.system(size: 15.5, weight: .medium)).foregroundColor(palette.text).lineLimit(1)
                    Text(meta).font(MPFont.meta).foregroundColor(palette.secondaryText).lineLimit(1)
                    if let counts { MPCounts(post: counts).padding(.top, 2) }
                }
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 6)
            .frame(minHeight: 56)
            .background(RoundedRectangle(cornerRadius: 18, style: .continuous)
                .fill(LinearGradient(colors: [palette.cardTop, palette.cardBottom], startPoint: .top, endPoint: .bottom)))
            .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).strokeBorder(palette.rim, lineWidth: 1))
        }
        .buttonStyle(.plain)
    }

    private func withCounts(_ post: AudioPost) -> AudioPost {
        guard let s = stats[post.id] else { return post }
        var post = post
        post.likes = s.likes
        post.reposts = s.reposts
        post.zaps = s.zapSats
        post.saves = s.saves
        post.commentsCount = s.comments
        return post
    }

    /// Clips found on relays come without their counts (the feed's own already have them).
    private func loadStats() async {
        let missing = vm.postResults.prefix(10).map(\.id).filter { stats[$0] == nil }
        guard !missing.isEmpty else { return }
        stats.merge(await ReactionsService(relayPool: relayPool).fetchEngagementStats(eventIds: missing)) { _, new in new }
    }

    private func loadAuthors() async {
        let missing = Array(Set(vm.postResults.map(\.pubkey))).filter { authors[$0] == nil }
        guard !missing.isEmpty else { return }
        let profiles = await ProfileService(relayPool: relayPool).fetchProfiles(pubkeys: missing)
        for profile in profiles { authors[profile.id] = (profile.displayUsername, profile.avatarUrl) }
    }

    private func uniquePeople(_ posts: [AudioPost]) -> [AudioPost] {
        var seen = Set<String>()
        return posts.filter { seen.insert($0.pubkey).inserted }
    }

    /// Opening a profile goes through a post (CreatorProfileModal takes one); a person found by
    /// search has none, so a minimal stand-in carries their key, name and picture.
    private static func placeholderPost(for user: UserProfile) -> AudioPost {
        AudioPost(id: "profile-" + user.id, pubkey: user.id, username: user.displayUsername, avatarUrl: user.avatarUrl,
                  avatarPattern: user.avatarPattern, title: "", description: "", tags: [], audioUrl: "", duration: 0,
                  waveformData: [], timestamp: 0, likes: 0, zaps: 0, reposts: 0, commentsCount: 0,
                  isLiked: false, isBookmarked: false, isZapped: false, isReposted: false, nostrEvent: nil)
    }
}
