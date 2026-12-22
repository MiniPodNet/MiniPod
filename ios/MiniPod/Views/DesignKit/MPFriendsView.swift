import SwiftUI

// MARK: - Friends
// The people who hear the clips you send to Friends: who's on the list, invite someone new, or
// pick from people you already follow. Opened from New clip and from Profile.

struct MPFriendsView: View {
    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject private var toastStore: ToastStore
    @ObservedObject var list: FriendList
    @ObservedObject var store: PrivateChatStore
    let follows: Set<String>
    let blocked: Set<String>
    @State private var picking = false
    @State private var sharing = false
    @State private var removing: String?

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    Text("Only they hear the clips you send to Friends. Nobody is told when you add or remove them.")
                        .font(.system(size: 15.5)).foregroundColor(palette.secondaryText)
                        .fixedSize(horizontal: false, vertical: true)

                    Button { picking = true } label: {
                        Label("Add friends", systemImage: "plus")
                            .font(.system(size: 17, weight: .bold)).foregroundColor(palette.onSignal)
                            .frame(maxWidth: .infinity, minHeight: 54)
                            .background(Capsule().fill(palette.signal))
                    }
                    Button { sharing = true } label: {
                        Label("Invite someone new", systemImage: "square.and.arrow.up")
                            .font(.system(size: 16, weight: .semibold)).foregroundColor(palette.text)
                            .frame(maxWidth: .infinity, minHeight: 50)
                            .mpGlassCapsule()
                    }

                    if !list.friends.isEmpty {
                        VStack(spacing: 0) {
                            ForEach(Array(list.friends.enumerated()), id: \.element) { index, person in
                                if index > 0 { Rectangle().fill(palette.rim).frame(height: 1) }
                                row(person)
                            }
                        }
                        .padding(.leading, 14).padding(.trailing, 4)
                        .background(MPCardBackground())
                        Text("If you remove someone, they get no new clips. Clips they already have stay with them.")
                            .font(.system(size: 14)).foregroundColor(palette.secondaryText)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }
                .buttonStyle(.plain)
                .padding(16)
            }
            .background(palette.background.ignoresSafeArea())
            .navigationTitle(list.friends.isEmpty ? "Friends" : "Friends · \(list.friends.count)")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Done") { dismiss() }.font(.system(size: 16, weight: .semibold)).foregroundColor(palette.text)
                }
            }
        }
        .task { await store.loadProfiles(list.friends) }
        .sheet(isPresented: $sharing) { MPShareMeView(pubkey: store.myPubkey).environment(\.mpPalette, palette) }
        .sheet(isPresented: $picking) {
            MPFriendPicker(list: list, store: store, follows: follows, blocked: blocked)
                .environment(\.mpPalette, palette)
        }
    }

    private func row(_ person: String) -> some View {
        let name = store.name(for: person)
        return HStack(spacing: 13) {
            MPAvatar(name: name, imageURL: store.avatar(for: person), size: 40)
            VStack(alignment: .leading, spacing: 2) {
                Text(name).font(.system(size: 16.5, weight: .semibold)).foregroundColor(palette.hiText).lineLimit(1)
                if blocked.contains(person) {
                    Text("Blocked. Hears nothing from you").font(.system(size: 13.5)).foregroundColor(palette.secondaryText)
                } else if let user = store.profiles[person]?.username, user != name {
                    Text("@" + user).font(.system(size: 13.5)).foregroundColor(palette.secondaryText).lineLimit(1)
                }
            }
            Spacer(minLength: 4)
            Button {
                removing = person
                Task {
                    defer { removing = nil }
                    do {
                        try await list.remove(person)
                        toastStore.show("\(name) removed", type: .info)
                    } catch { toastStore.show(error.localizedDescription, type: .error) }
                }
            } label: {
                Group {
                    if removing == person { ProgressView() }
                    else { Image(systemName: "xmark").font(.system(size: 14, weight: .semibold)).foregroundColor(palette.secondaryText) }
                }
                .frame(width: 44, height: 44)
                .contentShape(Rectangle())
            }
            .disabled(list.isSaving)
            .accessibilityLabel("Remove \(name)")
        }
        .frame(minHeight: 62)
    }
}

/// Tick people to add: the ones you follow or chat with first, or anyone by name or address.
struct MPFriendPicker: View {
    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss
    @ObservedObject var list: FriendList
    @ObservedObject var store: PrivateChatStore
    let follows: Set<String>
    let blocked: Set<String>
    @State private var query = ""
    @State private var found: [String] = []
    @State private var picked: [String] = []
    @State private var problem: String?

    private var people: [String] {
        let chats = store.chats(follows: follows, blocked: blocked).map(\.peer)
        let known = follows.union(chats).union(picked).subtracting(blocked).subtracting([store.myPubkey]).subtracting(list.friends)
        let named = known.sorted { store.name(for: $0).lowercased() < store.name(for: $1).lowercased() }
        let q = query.trimmingCharacters(in: .whitespaces).lowercased()
        guard !q.isEmpty else { return named }
        let mine = named.filter { store.name(for: $0).lowercased().contains(q) || (store.profiles[$0]?.username.lowercased().contains(q) ?? false) }
        return mine + found.filter { !mine.contains($0) && !blocked.contains($0) && !list.friends.contains($0) && $0 != store.myPubkey }
    }

    private var room: Int { FriendList.limit - list.friends.count - picked.count }

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                HStack(spacing: 9) {
                    Image(systemName: "magnifyingglass").foregroundColor(palette.secondaryText)
                    TextField("Name, or paste a Nostr address", text: $query)
                        .foregroundColor(palette.hiText)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                }
                .padding(.horizontal, 13).frame(height: 46)
                .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(palette.rim, lineWidth: 1))
                .padding(16)

                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 0) {
                        let shown = people
                        if shown.isEmpty {
                            Text(query.isEmpty ? "Search a name, or go back and invite someone new." : "Nobody found yet.")
                                .font(.system(size: 15)).foregroundColor(palette.secondaryText).padding(.horizontal, 16)
                        }
                        ForEach(shown, id: \.self, content: row)
                    }
                    .padding(.bottom, 20)
                }

                if let problem {
                    Text(problem).font(.system(size: 14)).foregroundColor(Color(hex: 0xFF8A80))
                        .multilineTextAlignment(.center).padding(.horizontal, 16).padding(.top, 8)
                }
                Button(action: save) {
                    Group {
                        if list.isSaving { ProgressView().tint(palette.onSignal) }
                        else { Text(picked.isEmpty ? "Pick people to add" : "Add \(picked.count)") }
                    }
                    .font(.system(size: 17, weight: .bold)).foregroundColor(palette.onSignal)
                    .frame(maxWidth: .infinity, minHeight: 54)
                    .background(Capsule().fill(palette.signal))
                }
                .buttonStyle(.plain)
                .disabled(picked.isEmpty || list.isSaving)
                .opacity(picked.isEmpty ? 0.45 : 1)
                .padding(16)
            }
            .background(palette.background.ignoresSafeArea())
            .navigationTitle("Add friends")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) { Button("Cancel") { dismiss() }.foregroundColor(palette.text) }
            }
        }
        .task { await store.loadProfiles(Array(follows.prefix(300))) }
        .task(id: query) {
            found = []
            guard query.trimmingCharacters(in: .whitespaces).count >= 2 else { return }
            try? await Task.sleep(nanoseconds: 400_000_000)
            guard !Task.isCancelled else { return }
            found = await store.searchPeople(query)
        }
    }

    private func row(_ person: String) -> some View {
        let name = store.name(for: person), on = picked.contains(person)
        return Button {
            problem = nil
            if on { picked.removeAll { $0 == person } }
            else if room > 0 { picked.append(person) }
            else { problem = FriendList.ListError.full.errorDescription }
        } label: {
            HStack(spacing: 11) {
                MPAvatar(name: name, imageURL: store.avatar(for: person), size: 40)
                VStack(alignment: .leading, spacing: 1) {
                    Text(name).font(.system(size: 16, weight: .semibold)).foregroundColor(palette.hiText).lineLimit(1)
                    if let user = store.profiles[person]?.username, user != name {
                        Text("@" + user).font(.system(size: 13.5)).foregroundColor(palette.secondaryText).lineLimit(1)
                    }
                }
                Spacer()
                Image(systemName: on ? "checkmark.circle.fill" : "circle")
                    .font(.system(size: 23)).foregroundColor(on ? palette.signal : palette.secondaryText)
            }
            .padding(.vertical, 9).padding(.horizontal, 16)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(on ? .isSelected : [])
    }

    private func save() {
        Task {
            do { try await list.add(picked); dismiss() } catch { problem = error.localizedDescription }
        }
    }
}
