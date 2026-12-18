import SwiftUI
import UIKit

// MARK: - MiniPod design kit: components
// The building blocks of the screens. They only draw; callers pass data and actions, so
// the same pieces serve the feed, profile and search.

// MARK: Speech-bubble card

/// Card background: the bubble filled with a soft gradient and a thin rim. The playing card
/// is a touch brighter.
struct MPCardBackground: View {
    @Environment(\.mpPalette) private var palette
    var isPlaying = false

    var body: some View {
        // A plain rounded card. The playing card is larger-radius solid graphite.
        let shape = RoundedRectangle(cornerRadius: isPlaying ? 28 : 22, style: .continuous)
        shape
            .fill(
                LinearGradient(
                    colors: isPlaying
                        ? [palette.playingSlabTop, palette.playingSlabBottom]
                        : [palette.cardTop, palette.cardBottom],
                    startPoint: .top,
                    endPoint: .bottom
                )
            )
            .background(shape.fill(palette.background))
            // An edge that catches light at the top and fades to almost nothing,
            // instead of an even outline, so cards look machined rather than boxed.
            .overlay(
                shape.strokeBorder(
                    LinearGradient(colors: [Color.white.opacity(0.11), Color.white.opacity(0.03), Color.white.opacity(0.015)],
                                   startPoint: .top, endPoint: .bottom),
                    lineWidth: 1)
            )
            .shadow(color: palette.cardShadow, radius: 14, y: 8)
    }
}

// MARK: Waveform

/// The thin, quiet waveform: hairline bars, mostly low with a few peaks. The played part is
/// drawn in the accent colour. Tap to seek, or drag in the expanded player.
struct MPWaveform: View {
    @Environment(\.mpPalette) private var palette
    /// Same seed, same shape, so a clip's waveform doesn't change between screens.
    let seed: Int
    var progress: Double = 0
    var barWidth: CGFloat = 1.5
    var spacing: CGFloat = 2.2
    var allowsDragToSeek = false
    var onSeek: ((Double) -> Void)?

    var body: some View {
        GeometryReader { geo in
            let waveform = Canvas { context, size in
                let count = max(1, Int((size.width + spacing) / (barWidth + spacing)))
                for i in 0..<count {
                    let height = size.height * Self.level(index: i, seed: seed)
                    let x = CGFloat(i) * (barWidth + spacing)
                    let rect = CGRect(x: x, y: (size.height - height) / 2, width: barWidth, height: height)
                    let played = Double(i) / Double(count) < progress
                    context.fill(
                        Path(roundedRect: rect, cornerRadius: barWidth / 2),
                        with: .color(played ? palette.signal : palette.wave)
                    )
                }
            }
            .contentShape(Rectangle())

            if onSeek == nil {
                waveform
            } else if allowsDragToSeek {
                // Taps and sideways drags seek; an up or down swipe is left to the page (the
                // full view pages between clips that way).
                waveform.gesture(DragGesture(minimumDistance: 0).onEnded { value in
                    let t = value.translation
                    guard abs(t.height) < 24 || abs(t.width) > abs(t.height) else { return }
                    seek(at: value.location.x, width: geo.size.width)
                })
            } else {
                waveform.onTapGesture(coordinateSpace: .local) { point in
                    seek(at: point.x, width: geo.size.width)
                }
            }
        }
        .accessibilityElement()
        .accessibilityLabel("Waveform")
        .accessibilityValue("\(Int(progress * 100)) percent played")
        .accessibilityAdjustableAction { direction in
            switch direction {
            case .increment: onSeek?(min(progress + 0.1, 0.99))
            case .decrement: onSeek?(max(progress - 0.1, 0))
            @unknown default: break
            }
        }
    }

    private func seek(at x: CGFloat, width: CGFloat) {
        guard width > 0 else { return }
        onSeek?(min(max(x / width, 0), 0.99))
    }

    /// Bar height as a fraction: mostly 18–52%, with an occasional peak, so it reads as a
    /// calm texture rather than a loud graph.
    static func level(index: Int, seed: Int) -> CGFloat {
        let wave = abs(sin(Double(index + 3) * (Double(seed % 97) * 0.13 + 2.4) * 0.61))
        let isPeak = (index * 7 + seed * 3) % 11 == 0
        return CGFloat(isPeak ? 0.62 + wave * 0.30 : 0.18 + wave * 0.34)
    }
}

// MARK: Avatar

/// A rounded-square profile picture, or the first letter while there is no picture.
struct MPAvatar: View {
    @Environment(\.mpPalette) private var palette
    let name: String
    var imageURL: URL?
    var size: CGFloat = 34

    var body: some View {
        ZStack {
            Circle()
                .fill(imageURL == nil ? Self.tint(for: name) : palette.avatarFill)
            if let imageURL {
                // Pictures are kept in memory once loaded, so they don't flash back to the
                // letter each time a card changes (e.g. when the next clip starts playing).
                MPCachedImage(url: imageURL) { initial }
            } else {
                initial
            }
        }
        .frame(width: size, height: size)
        .clipShape(Circle())
        .accessibilityHidden(true)
    }

    private var initial: some View {
        Text(String(name.prefix(1)).uppercased())
            .font(.system(size: size * 0.44, weight: .semibold))
            .foregroundColor(imageURL == nil ? Color.white.opacity(0.85) : palette.avatarText)
    }

    /// A muted colour picked from the name, so people without a photo don't all look the same.
    static func tint(for name: String) -> Color {
        let tints: [UInt64] = [0x3C3489, 0x0F6E56, 0x993C1D, 0x993556, 0x185FA5, 0x854F0B, 0x3B6D11, 0x5F5E5A]
        let hash = name.unicodeScalars.reduce(0) { ($0 &* 31 &+ Int($1.value)) & 0x7fff_ffff }
        return Color(hex: tints[hash % tints.count])
    }
}

/// A remote picture kept in memory once loaded. Shows `placeholder` only until the first load.
struct MPCachedImage<Placeholder: View>: View {
    let url: URL
    @ViewBuilder var placeholder: () -> Placeholder
    @State private var image: UIImage?

    private static var cache: NSCache<NSURL, UIImage> {
        MPImageMemory.shared
    }

    var body: some View {
        Group {
            if let shown = image ?? Self.cache.object(forKey: url as NSURL) {
                Image(uiImage: shown).resizable().scaledToFill()
            } else {
                placeholder()
            }
        }
        .task(id: url) {
            guard Self.cache.object(forKey: url as NSURL) == nil else { return }
            guard let (data, _) = try? await URLSession.shared.data(from: url) else { return }
            // Decode and shrink off the main thread, so launch and scrolling stay responsive.
            // Avatars are small on screen; a smaller copy keeps memory low.
            let small = await Task.detached(priority: .userInitiated) { () -> UIImage? in
                guard let loaded = UIImage(data: data) else { return nil }
                return loaded.preparingThumbnail(of: CGSize(width: 160, height: 160)) ?? loaded
            }.value
            guard let small else { return }
            Self.cache.setObject(small, forKey: url as NSURL)
            image = small
        }
    }
}

enum MPImageMemory {
    static let shared: NSCache<NSURL, UIImage> = {
        let cache = NSCache<NSURL, UIImage>()
        cache.countLimit = 300
        return cache
    }()
}

// MARK: Audience label

/// Who can hear a clip. Shown next to the name: an icon plus a word, never colour alone.
enum MPAudience: Equatable {
    case publicPost
    case privateNote
    case group(String)
    case friends(String)

    var title: String {
        switch self {
        case .publicPost: return "Public"
        case .privateNote: return "Private"
        case .group(let name), .friends(let name): return name
        }
    }

    var systemImage: String {
        switch self {
        case .publicPost: return "globe"
        case .privateNote, .friends: return "lock"
        case .group: return "person.2"
        }
    }
}

struct MPAudienceLabel: View {
    @Environment(\.mpPalette) private var palette
    let audience: MPAudience

    var body: some View {
        Label(audience.title, systemImage: audience.systemImage)
            .labelStyle(MPCompactLabelStyle())
            .font(MPFont.meta)
            .foregroundColor(palette.secondaryText)
    }
}

private struct MPCompactLabelStyle: LabelStyle {
    func makeBody(configuration: Configuration) -> some View {
        HStack(spacing: 4) {
            configuration.icon.imageScale(.small)
            configuration.title
        }
    }
}

// MARK: Play button

struct MPPlayButton: View {
    @Environment(\.mpPalette) private var palette
    let isPlaying: Bool
    /// The current clip uses the accent; other clips use a quiet grey.
    let isCurrent: Bool
    var size: CGFloat = 38
    let action: () -> Void

    var body: some View {
        Button(action: { Haptics.trigger(.light); action() }) {
            Image(systemName: isPlaying ? "pause.fill" : "play.fill")
                .font(.system(size: size * 0.36, weight: .semibold))
                .foregroundColor(isCurrent ? palette.signal : palette.hiText)
                .offset(x: isPlaying ? 0 : 1)
                .frame(width: size, height: size)
                // A small raised key, like the cassette's.
                .background(Circle().fill(LinearGradient(colors: [palette.keyTop, palette.keyBottom], startPoint: .top, endPoint: .bottom)))
                .overlay(Circle().strokeBorder(LinearGradient(colors: [Color.white.opacity(0.16), Color.white.opacity(0.04)],
                                                              startPoint: .top, endPoint: .bottom), lineWidth: 1))
                .shadow(color: .black.opacity(0.45), radius: 3, y: 2)
                .frame(width: max(size, 40), height: max(size, 40))
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(isPlaying ? "Pause" : "Play")
    }
}

// MARK: Action row

struct MPAction: Identifiable {
    let id: String
    let systemImage: String
    let activeSystemImage: String?
    let count: Int?
    let isActive: Bool
    let accessibilityLabel: String
    let action: () -> Void

    init(id: String, systemImage: String, activeSystemImage: String? = nil, count: Int? = nil,
         isActive: Bool = false, accessibilityLabel: String, action: @escaping () -> Void) {
        self.id = id
        self.systemImage = systemImage
        self.activeSystemImage = activeSystemImage
        self.count = count
        self.isActive = isActive
        self.accessibilityLabel = accessibilityLabel
        self.action = action
    }
}

/// Like, replies, repost, zap, save, share: icons with quiet counts, spread across the card.
struct MPActionRow: View {
    @Environment(\.mpPalette) private var palette
    let actions: [MPAction]
    /// Resting cards: smaller, softer icons, so the list stays calm but every action is there.
    var quiet = false
    /// The playing card: a slightly shorter row.
    var compactHeight = false

    var body: some View {
        HStack(spacing: 0) {
            ForEach(Array(actions.enumerated()), id: \.element.id) { index, item in
                if index > 0 { Spacer(minLength: 4) }
                Button(action: { Haptics.trigger(.light); item.action() }) {
                    HStack(spacing: 5) {
                        Image(systemName: item.isActive ? (item.activeSystemImage ?? item.systemImage) : item.systemImage)
                            .font(.system(size: quiet ? 15 : (compactHeight ? 15.5 : 17), weight: .regular))
                            .foregroundColor(item.isActive ? Self.onColor(item.id, palette) : (quiet ? palette.secondaryText : palette.icon))
                            .scaleEffect(item.isActive ? 1.0 : 0.96)
                            .animation(.spring(response: 0.28, dampingFraction: 0.45), value: item.isActive)
                        // Zero counts are noise; only real numbers are shown.
                        if let count = item.count, count > 0 {
                            Text(Self.short(count))
                                .font(MPFont.count)
                                .monospacedDigit()
                                .foregroundColor(item.isActive ? Self.onColor(item.id, palette).opacity(0.85) : palette.secondaryText)
                                .contentTransition(.numericText())
                        }
                    }
                    .frame(minWidth: 40, minHeight: quiet ? (compactHeight ? 24 : 32) : (compactHeight ? 28 : 42))
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(item.accessibilityLabel)
                .accessibilityAddTraits(item.isActive ? .isSelected : [])
            }
        }
    }

    /// Each action has its own colour once you've done it: like red, repost green, zap amber,
    /// save orange (in every theme), the rest in the theme's signal colour. Other people's counts stay grey.
    static func onColor(_ id: String, _ palette: MPPalette) -> Color {
        switch id {
        case "like": return Color(hex: 0xFF4D6D)
        case "repost": return Color(hex: 0x2FD16F)
        case "zap": return Color(hex: 0xFFB020)
        case "save": return Color(hex: 0xFF6A1A)
        default: return palette.signal
        }
    }

    static func short(_ n: Int) -> String {
        func short(_ value: Double, _ unit: String) -> String {
            String(format: "%.1f", value).replacingOccurrences(of: ".0", with: "") + unit
        }
        if n >= 1_000_000 { return short(Double(n) / 1_000_000, "M") }
        if n >= 10_000 { return "\(n / 1000)k" }
        if n >= 1_000 { return short(Double(n) / 1000, "k") }
        return "\(n)"
    }
}

/// A clip's numbers where there's no action row: likes, replies, reposts, sats zapped, saves.
/// Only real numbers; a clip with none shows nothing.
struct MPCounts: View {
    @Environment(\.mpPalette) private var palette
    let post: AudioPost

    static func hasAny(_ post: AudioPost) -> Bool {
        post.likes + post.commentsCount + post.reposts + post.zaps + (post.saves ?? 0) > 0
    }

    private var items: [(icon: String, count: Int, name: String)] {
        [("heart", post.likes, "likes"), ("bubble.left", post.commentsCount, "replies"),
         ("arrow.2.squarepath", post.reposts, "reposts"), ("bolt", post.zaps, "sats zapped"),
         ("bookmark", post.saves ?? 0, "saves")].filter { $0.count > 0 }
    }

    var body: some View {
        if !items.isEmpty {
            HStack(spacing: 12) {
                ForEach(items, id: \.icon) { item in
                    HStack(spacing: 4) {
                        Image(systemName: item.icon).font(.system(size: 12))
                        Text(MPActionRow.short(item.count)).font(MPFont.count).monospacedDigit()
                    }
                }
            }
            .foregroundColor(palette.secondaryText)
            .accessibilityElement()
            .accessibilityLabel(items.map { "\($0.count) \($0.name)" }.joined(separator: ", "))
        }
    }
}

// MARK: Glass pill (dropdown trigger)

/// A round glass button, used for search and settings.
struct MPCircleButton: View {
    @Environment(\.mpPalette) private var palette
    let systemImage: String
    let accessibilityLabel: String
    var size: CGFloat = 48
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Image(systemName: systemImage)
                .font(.system(size: size * 0.4, weight: .medium))
                .foregroundColor(palette.text)
                .frame(width: size, height: size)
                .background(Circle().fill(LinearGradient(colors: [palette.keyTop, palette.keyBottom], startPoint: .top, endPoint: .bottom)))
                .overlay(Circle().strokeBorder(LinearGradient(colors: [Color.white.opacity(0.16), Color.white.opacity(0.04)],
                                                              startPoint: .top, endPoint: .bottom), lineWidth: 1))
                .shadow(color: .black.opacity(0.4), radius: 6, y: 3)
        }
        .buttonStyle(.plain)
        .accessibilityLabel(accessibilityLabel)
    }
}

// MARK: Dropdown menu

struct MPMenuItem: Identifiable {
    /// `mix`: a tick circle that's its own button, to add the row to others (see `mixAction`).
    enum Accessory { case none, check, soon, toggle(Bool), mix(Bool) }

    let id: String
    let title: String
    var systemImage: String?
    var accessory: Accessory = .none
    var isDestructive = false
    var mixAction: (() -> Void)? = nil
    let action: () -> Void
}

/// The attached glass menu that drops from a pill: icon, title and a tick, a toggle or
/// "Soon". Use `nil` in the list to draw a divider. See-through so the feed shows behind it.
struct MPDropdownMenu: View {
    @Environment(\.mpPalette) private var palette
    let items: [MPMenuItem?]
    var width: CGFloat = 262
    /// A short line at the top that says how the menu works.
    var note: String? = nil

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            if let note {
                Text(note).font(.system(size: 12.5)).foregroundColor(palette.secondaryText)
                    .padding(.horizontal, 12).padding(.top, 6).padding(.bottom, 4)
                    .fixedSize(horizontal: false, vertical: true)
            }
            ForEach(Array(items.enumerated()), id: \.offset) { _, item in
                if let item {
                    HStack(spacing: 0) {
                        Button(action: item.action) { row(item) }
                            .buttonStyle(.plain)
                            .accessibilityAddTraits(isChecked(item) ? .isSelected : [])
                        if case .mix(let on) = item.accessory, let mix = item.mixAction {
                            Button(action: mix) {
                                Image(systemName: on ? "checkmark.circle.fill" : "plus.circle")
                                    .font(.system(size: 21))
                                    .foregroundColor(on ? palette.signal : palette.secondaryText)
                                    .frame(width: 48, height: 46)
                                    .contentShape(Rectangle())
                            }
                            .buttonStyle(.plain)
                            .accessibilityLabel(on ? "Remove \(item.title) from the mix" : "Add \(item.title) to the mix")
                        }
                    }
                } else {
                    Rectangle().fill(palette.rim).frame(height: 1).padding(.horizontal, 10).padding(.vertical, 4)
                }
            }
        }
        .padding(6)
        .frame(width: width)
        .mpGlass(in: RoundedRectangle(cornerRadius: 22, style: .continuous))
    }

    private func row(_ item: MPMenuItem) -> some View {
        HStack(spacing: 12) {
            if let image = item.systemImage {
                Image(systemName: image).font(.system(size: 17)).frame(width: 22)
            }
            Text(item.title).font(.system(size: 16))
            Spacer(minLength: 8)
            switch item.accessory {
            case .none, .mix: EmptyView()
            case .check: Image(systemName: "checkmark").font(.system(size: 14, weight: .bold)).foregroundColor(palette.signal)
            case .soon: Text("Soon").font(.system(size: 13, weight: .semibold)).foregroundColor(palette.secondaryText)
            case .toggle(let on): MPToggleKnob(isOn: on)
            }
        }
        .foregroundColor(item.isDestructive ? Color(hex: 0xFF8A80) : palette.text)
        .padding(.horizontal, 12)
        .frame(minHeight: 46)
        .contentShape(Rectangle())
    }

    private func isChecked(_ item: MPMenuItem) -> Bool {
        if case .check = item.accessory { return true }
        if case .toggle(true) = item.accessory { return true }
        if case .mix(true) = item.accessory { return true }
        return false
    }
}

/// A small switch drawn to match the glass menus (the system Toggle can't sit inside a Button).
struct MPToggleKnob: View {
    @Environment(\.mpPalette) private var palette
    let isOn: Bool

    var body: some View {
        Capsule()
            .fill(isOn ? palette.signal : palette.idleButton)
            .frame(width: 46, height: 28)
            .overlay(alignment: isOn ? .trailing : .leading) {
                Circle().fill(isOn ? Color.white : palette.text).frame(width: 22, height: 22).padding(3)
            }
            .animation(.easeOut(duration: 0.15), value: isOn)
            .accessibilityHidden(true)
    }
}

// MARK: Bottom bar

struct MPTab: Identifiable {
    let id: String
    let title: String
    let systemImage: String
    var hasUnread = false
}

/// The Talk tab: a circle with two eyes, like the Talk page's face (design concept).
struct MPTalkIcon: View {
    static let name = "mp.talk"

    var body: some View {
        GeometryReader { geo in
            let size = min(geo.size.width, geo.size.height)
            let eye = size * 0.13
            ZStack {
                Circle().stroke(style: StrokeStyle(lineWidth: size * 0.075))
                Circle().frame(width: eye, height: eye).offset(x: -size * 0.15, y: -size * 0.04)
                Circle().frame(width: eye, height: eye).offset(x: size * 0.15, y: -size * 0.04)
            }
            .frame(width: size, height: size)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
        .accessibilityHidden(true)
    }
}

struct MPUnreadDot: View {
    @Environment(\.mpPalette) private var palette

    var body: some View {
        Circle()
            .fill(Color.red)
            .frame(width: 9, height: 9)
            .overlay(Circle().strokeBorder(palette.background, lineWidth: 1))
            .allowsHitTesting(false)
            .accessibilityHidden(true)
    }
}

/// Floating glass bar with Listen, Record and Profile. The current tab sits in a brighter
/// capsule.
struct MPBottomBar: View {
    @Environment(\.mpPalette) private var palette
    let tabs: [MPTab]
    @Binding var selection: String
    /// The tab just tapped. The lens moves to it at once, and the screen switches a moment
    /// later, so a tap always answers even while a heavy screen is being built.
    @State private var tapped: String?

    var body: some View {
        HStack(spacing: 4) {
            ForEach(tabs) { tab in
                let isOn = tab.id == (tapped ?? selection)
                Button {
                    guard tab.id != selection else { return }
                    Haptics.trigger(.light)
                    tapped = tab.id
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) {
                        selection = tab.id
                        tapped = nil
                    }
                } label: {
                    // Flat tabs; the current one is orange with a short glow line above it.
                    VStack(spacing: 4) {
                        Capsule()
                            .fill(isOn ? palette.signal : .clear)
                            .frame(width: 30, height: 3)
                            .shadow(color: isOn ? palette.signal : .clear, radius: 5)
                            .padding(.bottom, 5)
                        Group {
                            if tab.systemImage == MPTalkIcon.name {
                                MPTalkIcon().frame(width: 23, height: 23)
                            } else {
                                Image(systemName: tab.systemImage).font(.system(size: 23, weight: .regular))
                            }
                        }
                            .frame(height: 26)
                            .overlay(alignment: .topTrailing) {
                                if tab.hasUnread { MPUnreadDot().offset(x: 4, y: -2) }
                            }
                        Text(tab.title).font(.system(size: 14.5, weight: isOn ? .semibold : .regular))
                    }
                    .foregroundColor(isOn ? palette.signal : palette.secondaryText)
                    .frame(maxWidth: .infinity)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityValue(tab.hasUnread ? "Unread notifications" : "")
                .accessibilityAddTraits(isOn ? .isSelected : [])
            }
        }
        .padding(.horizontal, 8)
        .padding(.bottom, 2)
        // A solid bar with a short fade above, so cards never show through it.
        .background(alignment: .top) {
            Rectangle()
                .fill(LinearGradient(stops: [.init(color: palette.background.opacity(0), location: 0),
                                             .init(color: palette.background, location: 0.22),
                                             .init(color: palette.background, location: 1)],
                                     startPoint: .top, endPoint: .bottom))
                .frame(height: 140)
                .offset(y: -26)
                .padding(.horizontal, -40)
                .allowsHitTesting(false)
        }
    }
}

// MARK: - Dot screen

/// The black screen inside the playing card: a dot-matrix waveform where the played part lights
/// orange and the playhead column glows white, with a status light, the length and the time in
/// mono. Tap or drag across it to seek.
struct MPDotScreen: View {
    @Environment(\.mpPalette) private var palette
    let seed: Int
    let progress: Double
    let isPlaying: Bool
    /// Seconds played and the clip length (0 when not known yet).
    let elapsed: Int
    let length: Int
    /// Shown at the top right, e.g. "01/07".
    var trailing: String? = nil
    /// Small faces above the dots (people who replied), spread evenly across the clip.
    var faces: [(name: String, url: String?)] = []
    var columns = 42
    var rows = 6
    var onSeek: ((Double) -> Void)?

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 5) {
                Circle()
                    .fill(isPlaying ? palette.signal : palette.signal.opacity(0.3))
                    .frame(width: 6, height: 6)
                    .shadow(color: isPlaying ? palette.signal : .clear, radius: 4)
                Text(isPlaying ? "PLAYING" : "PAUSED")
                    .font(.system(size: 9, weight: .semibold, design: .monospaced)).tracking(1.4).foregroundColor(Color(hex: 0xE9E9E4))
                if length > 0 {
                    Text("· " + Self.clock(length)).font(.system(size: 9, weight: .semibold, design: .monospaced)).tracking(1).foregroundColor(Color(hex: 0x7D7D78))
                }
                Spacer(minLength: 0)
                if let trailing {
                    Text(trailing).font(.system(size: 9, weight: .semibold, design: .monospaced)).tracking(1).foregroundColor(Color(hex: 0x7D7D78))
                }
            }
            if !faces.isEmpty {
                GeometryReader { geo in
                    ForEach(Array(faces.enumerated()), id: \.offset) { i, face in
                        let x = geo.size.width * CGFloat(i + 1) / CGFloat(faces.count + 1)
                        MPAvatar(name: face.name, imageURL: face.url.flatMap(URL.init(string:)), size: 13)
                            .overlay(Circle().strokeBorder(Color.white.opacity(0.4), lineWidth: 1))
                            .position(x: x, y: 7)
                    }
                }
                .frame(height: 14)
                .padding(.bottom, -2)
                .accessibilityHidden(true)
            }
            GeometryReader { geo in
                Canvas { context, size in
                    let gap: CGFloat = 1.6
                    let dot = max(1.5, (size.width - gap * CGFloat(columns - 1)) / CGFloat(columns))
                    let headColumn = min(columns - 1, Int(progress * Double(columns)))
                    for c in 0..<columns {
                        let lit = Self.litRows(column: c, seed: seed, rows: rows)
                        for r in 0..<rows {
                            let x = CGFloat(c) * (dot + gap)
                            let y = size.height - CGFloat(r + 1) * dot - CGFloat(r) * gap
                            let rect = CGRect(x: x, y: y, width: dot, height: dot)
                            let color: Color
                            if r >= lit { color = palette.dotOff }
                            else if progress > 0, c == headColumn { color = .white }
                            else if Double(c) / Double(columns) < progress { color = palette.signal }
                            else { color = palette.dotQuiet }
                            context.fill(Path(ellipseIn: rect), with: .color(color))
                        }
                    }
                }
                .contentShape(Rectangle())
                .gesture(DragGesture(minimumDistance: 0).onEnded { value in
                    let t = value.translation
                    guard abs(t.height) < 24 || abs(t.width) > abs(t.height), geo.size.width > 0 else { return }
                    onSeek?(min(max(value.location.x / geo.size.width, 0), 0.99))
                })
            }
            // Height follows the width, so the dots stay round and fill the screen edge to edge.
            .aspectRatio(Self.aspect(columns: columns, rows: rows), contentMode: .fit)
            HStack {
                Text(Self.clock2(elapsed))
                    .foregroundColor(Color(hex: 0xF2F2EE))
                Spacer()
                if length > 0 {
                    Text("-" + Self.clock2(max(0, length - elapsed)))
                        .foregroundColor(Color(hex: 0x7D7D78))
                }
            }
            .font(.system(size: 10.5, weight: .semibold, design: .monospaced))
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 8)
        .background(RoundedRectangle(cornerRadius: 13, style: .continuous).fill(palette.screen))
        .overlay(RoundedRectangle(cornerRadius: 13, style: .continuous).strokeBorder(Color.white.opacity(0.06), lineWidth: 1))
        .accessibilityElement()
        .accessibilityLabel(isPlaying ? "Playing" : "Paused")
        .accessibilityValue("\(Int(progress * 100)) percent played")
        .accessibilityAdjustableAction { direction in
            switch direction {
            case .increment: onSeek?(min(progress + 0.1, 0.99))
            case .decrement: onSeek?(max(progress - 0.1, 0))
            @unknown default: break
            }
        }
    }

    /// How many dots are lit in a column: the same shape as the clip's waveform, so a clip looks
    /// the same everywhere.
    static func litRows(column: Int, seed: Int, rows: Int) -> Int {
        // The waveform levels sit between about 0.18 and 0.92; spread them over the rows so the
        // screen shows clear rises and falls rather than a flat block.
        // A smooth voice-like outline (phrases rising and falling) with the clip's own texture on top.
        let level = Double(MPWaveform.level(index: column, seed: seed))
        let texture = min(1, max(0, (level - 0.16) / 0.76))
        let s = Double(seed % 97)
        let phrase = 0.5 + 0.5 * sin(Double(column) * 0.21 + s * 0.7)
        let breath = 0.5 + 0.5 * sin(Double(column) * 0.083 + s * 0.31)
        let jitter = 0.5 + 0.5 * sin(Double(column) * 1.9 + s * 2.3) * cos(Double(column) * 0.7 + s)
        let shape = 0.12 + 0.88 * (0.30 * phrase + 0.15 * breath + 0.30 * texture + 0.25 * jitter)
        return min(rows, max(1, Int((shape * Double(rows)).rounded())))
    }

    static func aspect(columns: Int, rows: Int) -> CGFloat {
        // Width over height of the dot grid with round dots and the 1.6pt gaps (approximate).
        let dot: CGFloat = 6.1, gap: CGFloat = 1.6
        return (CGFloat(columns) * dot + CGFloat(columns - 1) * gap) / (CGFloat(rows) * dot + CGFloat(rows - 1) * gap)
    }

    static func clock(_ seconds: Int) -> String { "\(seconds / 60):" + String(format: "%02d", seconds % 60) }
    static func clock2(_ seconds: Int) -> String { String(format: "%02d:%02d", seconds / 60, seconds % 60) }
}

/// A small grey dot waveform for the cards waiting to play, matching the dot screen.
struct MPMiniDots: View {
    @Environment(\.mpPalette) private var palette
    let seed: Int
    var columns = 9
    var rows = 4

    var body: some View {
        Canvas { context, size in
            let dot: CGFloat = 3.5, gap: CGFloat = 2
            for c in 0..<columns {
                let lit = MPDotScreen.litRows(column: c, seed: seed, rows: rows)
                for r in 0..<rows {
                    let rect = CGRect(x: CGFloat(c) * (dot + gap), y: size.height - CGFloat(r + 1) * dot - CGFloat(r) * gap,
                                      width: dot, height: dot)
                    context.fill(Path(ellipseIn: rect), with: .color(r < lit ? palette.secondaryText.opacity(0.75) : palette.dotOff.opacity(0.9)))
                }
            }
        }
        .frame(width: CGFloat(columns) * 3.5 + CGFloat(columns - 1) * 2, height: CGFloat(rows) * 3.5 + CGFloat(rows - 1) * 2)
    }
}

/// The playing card's play button: a solid disc with a thin orange ring that fills as the clip plays.
struct MPRingPlayButton: View {
    @Environment(\.mpPalette) private var palette
    let isPlaying: Bool
    let progress: Double
    var size: CGFloat = 58
    let action: () -> Void

    var body: some View {
        Button(action: { Haptics.trigger(.light); action() }) {
            ZStack {
                Circle().stroke(palette.rim, lineWidth: 2.5)
                Circle()
                    .trim(from: 0, to: min(progress, 1))
                    .stroke(palette.signal, style: StrokeStyle(lineWidth: 2.5, lineCap: .round))
                    .rotationEffect(.degrees(-90))
                    .opacity(progress > 0.005 ? 1 : 0)
                    .shadow(color: palette.signal.opacity(0.7), radius: 3)
                Circle()
                    .fill(LinearGradient(colors: [palette.text, palette.text.opacity(0.88)], startPoint: .top, endPoint: .bottom))
                    .frame(width: size, height: size)
                    .shadow(color: .black.opacity(0.45), radius: 10, y: 5)
                Image(systemName: isPlaying ? "pause.fill" : "play.fill")
                    .font(.system(size: size * 0.36, weight: .semibold))
                    .foregroundColor(palette.background)
                    .offset(x: isPlaying ? 0 : 2)
                    .transition(.scale.combined(with: .opacity))
                    .id(isPlaying)
            }
            // The ring hugs the button, as in the design.
            .frame(width: size + 9, height: size + 9)
            .contentShape(Circle())
            .animation(.spring(response: 0.3, dampingFraction: 0.7), value: isPlaying)
        }
        .buttonStyle(.plain)
        .accessibilityLabel(isPlaying ? "Pause" : "Play")
    }
}


// MARK: - Replier faces

/// Up to three stacked faces of the people who replied, for the replies row.
struct MPReplierFaces: View {
    @ObservedObject var loader: MPRepliesLoader
    @Environment(\.mpPalette) private var palette

    var body: some View {
        let people = Array(MPReplierFaces.unique(loader.replies).prefix(3))
        HStack(spacing: -6) {
            if people.isEmpty {
                Circle().fill(palette.idleButton).frame(width: 20, height: 20)
            }
            ForEach(people, id: \.id) { reply in
                MPAvatar(name: reply.username, imageURL: reply.avatarUrl.flatMap(URL.init(string:)), size: 20)
                    .overlay(Circle().strokeBorder(palette.playingSlabBottom, lineWidth: 1.5))
            }
        }
        .task { if loader.replies.isEmpty { await loader.load() } }
        .accessibilityHidden(true)
    }

    /// One face per person, newest first.
    static func unique(_ replies: [VoiceComment]) -> [VoiceComment] {
        var seen = Set<String>()
        return replies.filter { seen.insert($0.pubkey).inserted }
    }
}

/// " · musa, lena and others" after the reply count.
struct MPReplierNames: View {
    @ObservedObject var loader: MPRepliesLoader
    let total: Int
    @Environment(\.mpPalette) private var palette

    var body: some View {
        let names = MPReplierFaces.unique(loader.replies).prefix(2).map(\.username)
        if !names.isEmpty {
            Text(" · " + names.joined(separator: ", ") + (total > names.count ? " and others" : ""))
                .font(.system(size: 11.5)).foregroundColor(palette.secondaryText)
        }
    }
}


// MARK: - Clip row (the up-next card look, for lists like Search)

/// A clip in the up-next card style: face, title, who and when, small dots, length and play.
/// Tapping anywhere opens the clip.
struct MPClipRow: View {
    @Environment(\.mpPalette) private var palette
    let post: AudioPost
    var name: String? = nil
    var avatar: String? = nil
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            VStack(alignment: .leading, spacing: 4) {
                HStack(spacing: 10) {
                    MPAvatar(name: name ?? post.username, imageURL: (avatar ?? post.avatarUrl).flatMap(URL.init(string:)), size: 32)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(post.title.isEmpty ? "Voice note" : post.title)
                            .font(MPFont.listenTitle).foregroundColor(palette.text).lineLimit(1)
                        Text((name ?? post.username) + " · " + post.relativeTimestamp)
                            .font(.system(size: 12.5)).foregroundColor(palette.secondaryText).lineLimit(1)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    MPMiniDots(seed: ListenCard.seed(post.id), columns: 12).accessibilityHidden(true)
                    if post.duration > 0 {
                        Text(ListenCard.clock(post.duration)).font(MPFont.readout).foregroundColor(palette.icon).fixedSize()
                    }
                    Image(systemName: "play.fill")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundColor(palette.text)
                        .frame(width: 32, height: 32)
                        .background(Circle().fill(palette.idleButton))
                }
                if MPCounts.hasAny(post) { MPCounts(post: post).padding(.leading, 42) }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 9)
            .background(MPCardBackground())
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel((post.title.isEmpty ? "Voice note" : post.title) + ", by " + (name ?? post.username))
    }
}
