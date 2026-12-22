import SwiftUI

// MARK: - Groups (design: concepts/design/private-groups1.html, screens 4–7)

/// Overlapping faces for a group.
struct MPGroupFaces: View {
    @ObservedObject var store: PrivateChatStore
    let members: [String]
    var size: CGFloat = 26

    var body: some View {
        HStack(spacing: -size * 0.3) {
            ForEach(Array(members.prefix(2)), id: \.self) { pubkey in
                MPAvatar(name: store.name(for: pubkey), imageURL: store.avatar(for: pubkey), size: size)
                    .overlay(Circle().strokeBorder(Color.black, lineWidth: 2))
            }
        }
        .frame(width: members.count > 1 ? size * 1.7 : size, alignment: .leading)
        .accessibilityHidden(true)
    }
}

// MARK: - New group / add people (screen 5)

/// Pick people you follow for the group. With `existing` it adds people to
/// that group instead of making a new one.
struct MPNewGroupView: View {
    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss
    @ObservedObject var store: PrivateChatStore
    let follows: Set<String>
    let blocked: Set<String>
    var existing: PrivateChatStore.Group? = nil
    /// After adding: share earlier notes with the new people (nil = all of them).
    var onShare: (_ groupId: String, _ people: [String], _ last: Int?) -> Void = { _, _, _ in }
    let onDone: (String) -> Void
    @State private var name = ""
    @State private var askShare = false
    @State private var picked: [String] = []
    @State private var query = ""
    @State private var others: [String] = []

    private var alreadyIn: Set<String> { existing?.members ?? [store.myPubkey] }
    /// Everyone in the group after this, the user included.
    private var total: Int { alreadyIn.count + picked.count }
    private var full: Bool { total >= NIP17.maxParticipants }
    private var canFinish: Bool {
        // Adding needs someone; a new group needs only a name: people can be added or invited by link later.
        existing != nil ? !picked.isEmpty : !name.trimmingCharacters(in: .whitespaces).isEmpty
    }

    private var people: [String] {
        let pool = follows.subtracting(blocked).subtracting(alreadyIn)
        let sorted = pool.sorted { store.name(for: $0).lowercased() < store.name(for: $1).lowercased() }
        let q = query.trimmingCharacters(in: .whitespaces).lowercased()
        let matching = q.isEmpty ? sorted : sorted.filter { store.name(for: $0).lowercased().contains(q) }
        // People you don't follow, found by name or npub.
        let extra = others.filter { !matching.contains($0) && !blocked.contains($0) && !alreadyIn.contains($0) }
        return matching + extra
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    if existing == nil {
                        VStack(alignment: .leading, spacing: 3) {
                            Text("NAME").font(.system(size: 10.5, weight: .semibold, design: .monospaced)).tracking(1.3)
                                .foregroundColor(palette.secondaryText)
                            TextField("Book club", text: $name)
                                .font(.system(size: 17)).foregroundColor(palette.hiText)
                        }
                        .padding(.horizontal, 14).padding(.vertical, 10)
                        .background(MPCardBackground())
                    }

                    HStack {
                        Text("PEOPLE").font(.system(size: 11, weight: .semibold)).tracking(1.3).foregroundColor(palette.secondaryText)
                        Spacer()
                        Text(full ? "FULL" : "\(total)").font(.system(size: 11, weight: .semibold)).tracking(1)
                            .foregroundColor(palette.signal)
                            .accessibilityLabel(full ? "This group is full" : "\(total) people, you included")
                    }
                    .padding(.top, 18).padding(.bottom, 8).padding(.horizontal, 6)

                    if !picked.isEmpty {
                        FlowChips(items: picked) { pubkey in
                            Button { picked.removeAll { $0 == pubkey } } label: {
                                HStack(spacing: 6) {
                                    MPAvatar(name: store.name(for: pubkey), imageURL: store.avatar(for: pubkey), size: 22)
                                    Text(store.name(for: pubkey).components(separatedBy: " ").first ?? "").font(.system(size: 14))
                                        .foregroundColor(palette.text)
                                    Image(systemName: "xmark").font(.system(size: 9, weight: .bold)).foregroundColor(palette.secondaryText)
                                }
                                .padding(.leading, 4).padding(.trailing, 10).padding(.vertical, 4)
                                .background(Capsule().fill(palette.idleButton.opacity(0.25)))
                            }
                            .buttonStyle(.plain)
                            .accessibilityLabel("Remove \(store.name(for: pubkey))")
                        }
                        .padding(.bottom, 10)
                    }

                    HStack(spacing: 9) {
                        Image(systemName: "magnifyingglass").foregroundColor(palette.secondaryText)
                        TextField("Name, or paste a Nostr address", text: $query)
                            .foregroundColor(palette.hiText).autocorrectionDisabled().textInputAutocapitalization(.never)
                    }
                    .padding(.horizontal, 13).frame(height: 42)
                    .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(palette.rim, lineWidth: 1))

                    Text(query.isEmpty ? "PEOPLE YOU FOLLOW" : "PEOPLE").font(.system(size: 11, weight: .semibold)).tracking(1.3)
                        .foregroundColor(palette.secondaryText).padding(.top, 16).padding(.bottom, 7).padding(.leading, 6)

                    if people.isEmpty {
                        Text("Search a name or paste an npub to find someone.")
                            .font(.system(size: 14)).foregroundColor(palette.secondaryText).padding(.horizontal, 6)
                    } else {
                        LazyVStack(spacing: 0) {
                            ForEach(people, id: \.self) { pubkey in personRow(pubkey) }
                        }
                        .padding(.horizontal, 12).padding(.vertical, 4)
                        .background(MPCardBackground())
                    }
                }
                .padding(16)
            }
            .background(palette.background.ignoresSafeArea())
            .navigationTitle(existing == nil ? "New group" : "Add people")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) { Button("Cancel") { dismiss() }.foregroundColor(palette.text) }
                ToolbarItem(placement: .topBarTrailing) {
                    Button(existing == nil ? "Create" : "Add") { finish() }
                        .font(.system(size: 16, weight: .semibold))
                        .foregroundColor(canFinish ? palette.signal : palette.secondaryText)
                        .disabled(!canFinish)
                }
            }
        }
        .confirmationDialog("Share earlier notes?", isPresented: $askShare, titleVisibility: .visible) {
            Button("No") { add(share: nil) }
            Button("Last 20") { add(share: 20) }
            Button("All") { add(share: 0) }
            Button("Cancel", role: .cancel) { askShare = false }
        } message: {
            Text("They'll see they came from you.")
        }
        .task { await store.loadProfiles(Array(follows.prefix(300))) }
        .task(id: query) {
            others = []
            guard query.trimmingCharacters(in: .whitespaces).count >= 2 else { return }
            try? await Task.sleep(nanoseconds: 400_000_000)
            guard !Task.isCancelled else { return }
            others = await store.searchPeople(query)
        }
    }

    private func personRow(_ pubkey: String) -> some View {
        let on = picked.contains(pubkey)
        let disabled = !on && full
        return Button {
            if on { picked.removeAll { $0 == pubkey } } else if !full { picked.append(pubkey) }
        } label: {
            HStack(spacing: 11) {
                MPAvatar(name: store.name(for: pubkey), imageURL: store.avatar(for: pubkey), size: 38)
                VStack(alignment: .leading, spacing: 1) {
                    Text(store.name(for: pubkey)).font(.system(size: 16, weight: .semibold)).foregroundColor(palette.hiText)
                    if let user = store.profiles[pubkey]?.username, user != store.name(for: pubkey) {
                        Text("@" + user).font(.system(size: 13.5)).foregroundColor(palette.secondaryText)
                    }
                }
                Spacer()
                Image(systemName: on ? "checkmark.circle.fill" : "circle")
                    .font(.system(size: 22)).foregroundColor(on ? palette.signal : palette.rim)
            }
            .padding(.vertical, 9)
            .opacity(disabled ? 0.35 : 1)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(disabled)
        .accessibilityAddTraits(on ? .isSelected : [])
    }

    private func finish() {
        // Only MiniPod groups, and only when there's something to share.
        if let existing, !existing.id.hasPrefix("room:"), existing.messages.contains(where: \.isVoiceNote), !askShare {
            askShare = true
            return
        }
        add(share: nil)
    }

    /// `share`: nil = don't, 0 = all, n = the last n.
    private func add(share: Int?) {
        if let existing {
            store.addMembers(picked, to: existing)
            if let share { onShare(existing.id, picked, share == 0 ? nil : share) }
            onDone(existing.id)
        } else {
            onDone(store.createGroup(name: name.trimmingCharacters(in: .whitespaces), members: picked))
        }
        dismiss()
    }
}

/// Chips that wrap onto new lines.
private struct FlowChips<Content: View>: View {
    let items: [String]
    let content: (String) -> Content

    var body: some View {
        if #available(iOS 16.0, *) {
            FlowLayout(spacing: 7) { ForEach(items, id: \.self) { content($0) } }
        }
    }
}

private struct FlowLayout: Layout {
    var spacing: CGFloat = 7

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width ?? 360
        var x: CGFloat = 0, y: CGFloat = 0, rowHeight: CGFloat = 0
        for view in subviews {
            let size = view.sizeThatFits(.unspecified)
            if x + size.width > width, x > 0 { x = 0; y += rowHeight + spacing; rowHeight = 0 }
            x += size.width + spacing
            rowHeight = max(rowHeight, size.height)
        }
        return CGSize(width: width, height: y + rowHeight)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        var x = bounds.minX, y = bounds.minY, rowHeight: CGFloat = 0
        for view in subviews {
            let size = view.sizeThatFits(.unspecified)
            if x + size.width > bounds.maxX, x > bounds.minX { x = bounds.minX; y += rowHeight + spacing; rowHeight = 0 }
            view.place(at: CGPoint(x: x, y: y), proposal: ProposedViewSize(size))
            x += size.width + spacing
            rowHeight = max(rowHeight, size.height)
        }
    }
}

// MARK: - Group page (screen 7)

struct MPGroupInfoView: View {
    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss
    @ObservedObject var store: PrivateChatStore
    let groupId: String
    let follows: Set<String>
    let blocked: Set<String>
    /// Signs the group's link.
    let makeSigner: () throws -> PrivateSigner
    var onShare: (_ groupId: String, _ people: [String], _ last: Int?) -> Void = { _, _, _ in }
    let onLeft: () -> Void
    @State private var showAdd = false
    @State private var renaming = false
    @State private var newName = ""
    @State private var confirmLeave = false
    @State private var linkOn = false
    @State private var linkFailed = false

    /// A link to this group, shared at once. Anyone with it can ask; nobody gets in without being added.
    private func shareLink(_ group: PrivateChatStore.Group) {
        Task {
            do {
                let link = try await store.groupLink(group, signer: try makeSigner())
                linkOn = true
                ShareSheet.present(UIActivityViewController(activityItems: [link.message(group: group.name.isEmpty ? "Group" : group.name)], applicationActivities: nil))
            } catch { linkFailed = true }
        }
    }

    var body: some View {
        NavigationStack {
            if let group = store.group(groupId, blocked: blocked) {
                content(group)
            } else {
                Text("This group is gone.").foregroundColor(palette.secondaryText)
            }
        }
        .onAppear { linkOn = InviteBook.groupLink(store.myPubkey, group: groupId) != nil }
        .alert("Couldn't make the link", isPresented: $linkFailed) {} message: { Text("Check your connection and try again.") }
    }

    private func content(_ group: PrivateChatStore.Group) -> some View {
        let members = [store.myPubkey] + group.members.subtracting([store.myPubkey]).sorted { store.name(for: $0) < store.name(for: $1) }
        return ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                VStack(spacing: 6) {
                    MPGroupFaces(store: store, members: Array(members.dropFirst()), size: 40)
                        .frame(width: 70)
                    Text(group.name).font(.system(size: 21, weight: .bold)).foregroundColor(palette.hiText)
                    Text("\(group.members.count == 1 ? "Only you" : "\(group.members.count) people") · end-to-end encrypted").font(.system(size: 13.5)).foregroundColor(palette.secondaryText)
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 6)

                HStack {
                    Text("PEOPLE").font(.system(size: 11, weight: .semibold)).tracking(1.3)
                    Spacer()
                    Text(group.members.count >= NIP17.maxParticipants ? "FULL" : "\(group.members.count)").font(.system(size: 11, weight: .semibold))
                }
                .foregroundColor(palette.secondaryText)
                .padding(.top, 16).padding(.bottom, 7).padding(.horizontal, 6)

                VStack(spacing: 0) {
                    if group.members.count < NIP17.maxParticipants {
                        Button { showAdd = true } label: {
                            HStack(spacing: 11) {
                                Image(systemName: "plus").font(.system(size: 16, weight: .semibold)).foregroundColor(palette.signal)
                                    .frame(width: 38, height: 38)
                                    .overlay(Circle().strokeBorder(palette.signal, style: StrokeStyle(lineWidth: 1, dash: [3, 3])))
                                Text("Add people").font(.system(size: 16, weight: .semibold)).foregroundColor(palette.signal)
                                Spacer()
                            }
                            .padding(.vertical, 8).contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        Rectangle().fill(palette.rim).frame(height: 1)
                        if !group.id.hasPrefix("room:") {
                            // For people not on MiniPod: they ask, and someone in the group adds them.
                            Button { shareLink(group) } label: {
                                HStack(spacing: 11) {
                                    Image(systemName: "link").font(.system(size: 15, weight: .semibold)).foregroundColor(palette.signal)
                                        .frame(width: 38, height: 38)
                                        .overlay(Circle().strokeBorder(palette.signal, style: StrokeStyle(lineWidth: 1, dash: [3, 3])))
                                    VStack(alignment: .leading, spacing: 1) {
                                        Text("Invite by link").font(.system(size: 16, weight: .semibold)).foregroundColor(palette.signal)
                                        Text("For people not on MiniPod. You choose who gets in.").font(.system(size: 13)).foregroundColor(palette.secondaryText)
                                    }
                                    Spacer()
                                }
                                .padding(.vertical, 8).contentShape(Rectangle())
                            }
                            .buttonStyle(.plain)
                            Rectangle().fill(palette.rim).frame(height: 1)
                            if linkOn {
                                Button {
                                    InviteBook.switchOff(store.myPubkey, group: group.id)
                                    linkOn = false
                                } label: {
                                    HStack {
                                        Text("Switch off the invite link").font(.system(size: 16)).foregroundColor(palette.hiText)
                                        Spacer()
                                    }
                                    .padding(.vertical, 12).contentShape(Rectangle())
                                }
                                .buttonStyle(.plain)
                                Rectangle().fill(palette.rim).frame(height: 1)
                            }
                        }
                    }
                    ForEach(Array(members.enumerated()), id: \.element) { index, pubkey in
                        if index > 0 { Rectangle().fill(palette.rim).frame(height: 1) }
                        HStack(spacing: 11) {
                            MPAvatar(name: store.name(for: pubkey), imageURL: store.avatar(for: pubkey), size: 38)
                            VStack(alignment: .leading, spacing: 1) {
                                Text(store.name(for: pubkey)).font(.system(size: 16, weight: .semibold)).foregroundColor(palette.hiText)
                                if pubkey == group.creator && pubkey != store.myPubkey {
                                    Text("Started the group").font(.system(size: 13.5)).foregroundColor(palette.secondaryText)
                                }
                            }
                            Spacer()
                        }
                        .padding(.vertical, 8)
                    }
                }
                .padding(.horizontal, 12).padding(.vertical, 4)
                .background(MPCardBackground())

                Text("When you add people, you can share earlier notes with them. Changes go out with the next note.")
                    .font(.system(size: 12.5)).foregroundColor(palette.secondaryText)
                    .padding(.horizontal, 6).padding(.top, 8)

                Text("SETTINGS").font(.system(size: 11, weight: .semibold)).tracking(1.3).foregroundColor(palette.secondaryText)
                    .padding(.top, 18).padding(.bottom, 7).padding(.leading, 6)
                VStack(spacing: 0) {
                    Button { newName = group.name; renaming = true } label: {
                        HStack {
                            Text("Rename group").font(.system(size: 15.5)).foregroundColor(palette.hiText)
                            Spacer()
                            Image(systemName: "chevron.right").font(.system(size: 12, weight: .semibold)).foregroundColor(palette.secondaryText)
                        }
                        .padding(.vertical, 12).contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    Rectangle().fill(palette.rim).frame(height: 1)
                    Toggle(isOn: Binding(get: { store.mutedGroups.contains(group.id) }, set: { _ in store.toggleMute(group) })) {
                        Text("Mute").font(.system(size: 15.5)).foregroundColor(palette.hiText)
                    }
                    .tint(palette.signal)
                    .padding(.vertical, 7)
                }
                .padding(.horizontal, 12).padding(.vertical, 4)
                .background(MPCardBackground())

                Button(role: .destructive) { confirmLeave = true } label: {
                    Text("Leave group").font(.system(size: 16, weight: .semibold)).foregroundColor(Color(hex: 0xFF5A52))
                        .frame(maxWidth: .infinity, minHeight: 48)
                        .overlay(RoundedRectangle(cornerRadius: 15).strokeBorder(palette.rim, lineWidth: 1))
                }
                .buttonStyle(.plain)
                .padding(.top, 16)
            }
            .padding(16)
        }
        .background(palette.background.ignoresSafeArea())
        .navigationTitle(group.name)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar { ToolbarItem(placement: .topBarLeading) { Button("Done") { dismiss() }.foregroundColor(palette.text) } }
        .sheet(isPresented: $showAdd) {
            MPNewGroupView(store: store, follows: follows, blocked: blocked, existing: group, onShare: onShare) { _ in }
                .environment(\.mpPalette, palette)
        }
        .alert("Rename group", isPresented: $renaming) {
            TextField("Name", text: $newName)
            Button("Cancel", role: .cancel) {}
            Button("Save") {
                let trimmed = newName.trimmingCharacters(in: .whitespaces)
                if !trimmed.isEmpty { store.rename(group, to: trimmed) }
            }
        } message: {
            Text("Everyone sees the new name with your next note.")
        }
        .confirmationDialog("Leave \(group.name)?", isPresented: $confirmLeave, titleVisibility: .visible) {
            Button("Leave group", role: .destructive) { store.leave(group); dismiss(); onLeft() }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("The group disappears from MiniPod on this phone and its notes are ignored.")
        }
    }
}
