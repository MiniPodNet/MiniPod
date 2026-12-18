import SwiftUI

// MARK: - Notifications
// Activity comes from relays. Read IDs stay on this device and are scoped to the account.

@MainActor
final class MPNotificationsStore: ObservableObject {
    struct Item: Identifiable, Equatable {
        let id: String
        let actor: String
        let icon: String
        let text: String
        let timestamp: Int
    }

    @Published private(set) var items: [Item] = []
    @Published private var unread = false
    private var recipient = ""
    private var readIDs: [String] = []
    private static let limit = 80

    func hasUnread(for pubkey: String) -> Bool { recipient == pubkey && unread }

    func observe(pubkey: String, relayPool: RelayPool) async {
        guard !Task.isCancelled else { return }
        if recipient != pubkey {
            recipient = pubkey
            readIDs = pubkey.isEmpty ? [] : UserDefaults.standard.stringArray(forKey: readKey) ?? []
            items = []
            unread = false
        }
        guard !pubkey.isEmpty else { return }

        let subscriptionID = "notifications-\(UUID().uuidString)"
        let stream = AsyncStream<NostrEvent>(bufferingPolicy: .bufferingNewest(Self.limit * 2)) { continuation in
            relayPool.subscribe(id: subscriptionID, filters: [Self.filter(for: pubkey)]) { event in
                continuation.yield(event)
            }
            continuation.onTermination = { _ in relayPool.unsubscribe(subscriptionID) }
        }
        for await event in stream {
            guard !Task.isCancelled, recipient == pubkey else { return }
            merge([event])
        }
    }

    func refresh(pubkey: String, relayPool: RelayPool) async {
        guard !pubkey.isEmpty, recipient == pubkey else { return }
        let events = await relayPool.queryCoordinated(filters: [Self.filter(for: pubkey)], timeout: 4.0, eoseQuorum: 0.8)
        guard !Task.isCancelled, recipient == pubkey else { return }
        merge(events)
    }

    func markRead(for pubkey: String) {
        guard hasUnread(for: pubkey) else { return }
        let displayed = items.map(\.id)
        let displayedIDs = Set(displayed)
        readIDs = Array((displayed + readIDs.filter { !displayedIDs.contains($0) }).prefix(Self.limit * 4))
        UserDefaults.standard.set(readIDs, forKey: readKey)
        unread = false
    }

    private var readKey: String { "mp2.notifications.read.\(recipient)" }

    private static func filter(for pubkey: String) -> NostrFilter {
        NostrFilter(kinds: [NostrKind.reaction, NostrKind.repost, NostrKind.genericRepost, NostrKind.zapReceipt, NostrKind.voiceComment, 1244],
                    limit: limit, p: [pubkey])
    }

    private func merge(_ events: [NostrEvent]) {
        var byID = Dictionary(uniqueKeysWithValues: items.map { ($0.id, $0) })
        for event in events where byID[event.id] == nil {
            byID[event.id] = item(for: event)
        }
        guard byID.count > items.count else { return }
        let latest = Array(byID.values.sorted {
            $0.timestamp == $1.timestamp ? $0.id < $1.id : $0.timestamp > $1.timestamp
        }.prefix(Self.limit))
        guard latest != items else { return }
        let seen = Set(readIDs)
        items = latest
        unread = latest.contains { !seen.contains($0.id) }
    }

    private func item(for event: NostrEvent) -> Item? {
        guard event.tags.contains(where: { $0.count >= 2 && $0[0] == "p" && $0[1] == recipient }) else { return nil }
        // Zap receipts are published by wallets. The uppercase P tag identifies the sender.
        let actor = event.kind == NostrKind.zapReceipt
            ? (event.tags.first { $0.count >= 2 && $0[0] == "P" }?[1] ?? event.pubkey)
            : event.pubkey
        guard actor != recipient else { return nil }

        let icon: String
        let text: String
        switch event.kind {
        case NostrKind.reaction where event.content != "-":
            (icon, text) = ("heart.fill", "liked your clip")
        case NostrKind.repost, NostrKind.genericRepost:
            (icon, text) = ("arrow.2.squarepath", "reposted your clip")
        case NostrKind.zapReceipt:
            (icon, text) = ("bolt.fill", "zapped you")
        case NostrKind.voiceComment, 1244:
            (icon, text) = ("mic.fill", "replied with their voice")
        default:
            return nil
        }
        return Item(id: event.id, actor: actor, icon: icon, text: text, timestamp: event.created_at)
    }
}

struct MPNotificationsView: View {
    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss
    let pubkey: String
    let relayPool: RelayPool
    @ObservedObject var notifications: MPNotificationsStore

    @State private var names: [String: (name: String, avatar: String?)] = [:]
    @State private var loading = true

    private var actors: [String] { Set(notifications.items.map(\.actor)).sorted() }

    var body: some View {
        NavigationStack {
            ScrollView(showsIndicators: false) {
                VStack(spacing: 8) {
                    if !notifications.items.isEmpty {
                        ForEach(notifications.items) { item in row(item) }
                    } else if loading {
                        ProgressView().tint(palette.text).padding(.top, 60)
                    } else {
                        VStack(spacing: 10) {
                            Image(systemName: "bell").font(.system(size: 30)).foregroundColor(palette.icon)
                            Text("Nothing yet").font(MPFont.cardTitle).foregroundColor(palette.text)
                            Text("Likes, reposts, zaps and voice replies on your clips show up here.")
                                .font(MPFont.meta).foregroundColor(palette.secondaryText).multilineTextAlignment(.center)
                        }
                        .padding(.top, 70)
                        .padding(.horizontal, 30)
                    }
                }
                .padding(16)
            }
            .refreshable { await refresh() }
            .background(palette.background.ignoresSafeArea())
            .navigationTitle("Notifications")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Done") { dismiss() }.font(.system(size: 16, weight: .semibold)).foregroundColor(palette.text)
                }
            }
        }
        .onAppear { notifications.markRead(for: pubkey) }
        .onChange(of: notifications.items) { _ in notifications.markRead(for: pubkey) }
        .task { await refresh() }
        .task(id: actors) { await loadProfiles(for: actors) }
    }

    private func row(_ item: MPNotificationsStore.Item) -> some View {
        let person = names[item.actor]
        let name = person?.name ?? NostrName.shortNpub(item.actor)
        return HStack(spacing: 12) {
            MPAvatar(name: name, imageURL: person?.avatar.flatMap(URL.init(string:)))
                .overlay(alignment: .bottomTrailing) {
                    Image(systemName: item.icon)
                        .font(.system(size: 10, weight: .bold))
                        .foregroundColor(palette.onAccent)
                        .frame(width: 20, height: 20)
                        .background(Circle().fill(palette.accent))
                        .offset(x: 4, y: 4)
                }
            (Text(name).fontWeight(.semibold) + Text(" " + item.text))
                .font(.system(size: 15))
                .foregroundColor(palette.text)
                .lineLimit(2)
            Spacer(minLength: 8)
            Text(Self.age(item.timestamp)).font(MPFont.meta).foregroundColor(palette.secondaryText)
        }
        .padding(.horizontal, 12)
        .frame(minHeight: 60)
        .background(RoundedRectangle(cornerRadius: 18, style: .continuous)
            .fill(LinearGradient(colors: [palette.cardTop, palette.cardBottom], startPoint: .top, endPoint: .bottom)))
        .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).strokeBorder(palette.rim, lineWidth: 1))
        .accessibilityElement(children: .combine)
    }

    private func refresh() async {
        await notifications.refresh(pubkey: pubkey, relayPool: relayPool)
        if !Task.isCancelled { loading = false }
    }

    private func loadProfiles(for actors: [String]) async {
        let missing = actors.filter { names[$0] == nil }
        guard !missing.isEmpty else { return }
        let profiles = await ProfileService(relayPool: relayPool).fetchProfiles(pubkeys: missing)
        guard !Task.isCancelled else { return }
        for profile in profiles { names[profile.id] = (profile.displayUsername, profile.avatarUrl) }
    }

    private static func age(_ timestamp: Int) -> String {
        let diff = Date().timeIntervalSince1970 - TimeInterval(timestamp)
        if diff < 60 { return "now" }
        if diff < 3600 { return "\(Int(diff / 60))m" }
        if diff < 86400 { return "\(Int(diff / 3600))h" }
        return "\(Int(diff / 86400))d"
    }
}
