import SwiftUI
import NaturalLanguage

// MARK: - Listen filters
// The Topics and Time pills. A topic matches a clip's hashtags; only a clip with none is matched by the
// words in its title and description instead. The language is the one the clip declares
// (NIP-32 `l` tag) or the one its text is written in.

struct MPClipFilters: Equatable {
    enum Range: String, CaseIterable, Identifiable {
        case any = "Any time", day = "Last 24 hours", week = "Last 7 days"
        var id: String { rawValue }
        var seconds: Int? {
            switch self {
            case .any: return nil
            case .day: return 24 * 3600
            case .week: return 7 * 24 * 3600
            }
        }
    }

    var topics: [String] = []
    var subtopics: [String: [String]] = [:]
    var languages: [String] = []
    var range: Range = .any

    /// Topics and their sub-topics, as in the design.
    /// Music isn't a listening topic here (clips can still be about it; it just isn't offered).
    static let topicList: [(name: String, subs: [String])] = [
        ("News", ["Local", "World", "Politics", "Business"]),
        ("Sports", ["Football", "Basketball", "Running", "Boxing"]),
        ("Science", ["Nature", "Space", "Health"]),
        ("Tech", ["AI", "Phones", "Bitcoin"]),
        ("Culture", ["Food", "Travel", "Books", "History"]),
        ("Faith", ["Islam", "Christianity"]),
        ("Learning", ["Languages", "Explainers"])
    ]

    /// Words that put a clip in a topic or sub-topic, besides the name itself.
    private static let keywords: [String: [String]] = [
        "News": ["news", "breaking", "headlines", "radio", "crime", "worldnews"],
        "Local": ["local", "community", "city"],
        "World": ["world", "international", "global"],
        "Politics": ["politics", "election", "government", "governance", "democracy", "parliament", "policy", "law"],
        "Sports": ["sport", "sports"],
        "Football": ["football", "soccer", "premierleague"],
        "Basketball": ["basketball", "nba"],
        "Running": ["running", "marathon", "run"],
        "Boxing": ["boxing", "ufc", "mma"],
        "Science": ["science", "research", "physics", "chemistry", "biology", "geology", "math", "materials", "engineering", "electricity", "metals", "measurement"],
        "Nature": ["nature", "wildlife", "climate", "weather", "ocean", "water", "volcanoes", "agriculture", "farming"],
        "Space": ["space", "nasa", "astronomy"],
        "Health": ["health", "medicine", "fitness", "wellness"],
        "Tech": ["tech", "technology", "software", "computing", "internet", "networks", "semiconductors", "cryptography", "nostr", "security", "gps", "unicode"],
        "AI": ["ai", "llm", "chatgpt", "claude"],
        "Phones": ["phone", "phones", "iphone", "android"],
        "Bitcoin": ["bitcoin", "btc", "lightning", "sats"],
        "Music": ["music", "song", "songs", "album"],
        "Production": ["production", "producer", "beats", "mixing"],
        "Hip-hop": ["hiphop", "hip-hop", "rap"],
        "Classical": ["classical", "orchestra", "piano"],
        "Culture": ["culture", "art", "film", "architecture", "craft", "chess"],
        "Food": ["food", "cooking", "recipe", "coffee", "cheese"],
        "Travel": ["travel", "trip", "aviation", "passports", "maps", "navigation", "rail", "transport"],
        "Books": ["books", "book", "reading"],
        "Faith": ["faith", "quran", "bible", "prayer", "religion"],
        "Islam": ["islam", "quran", "muslim", "ramadan"],
        "Christianity": ["christian", "christianity", "bible", "church"],
        "Business": ["business", "economy", "economics", "markets", "finance", "trade", "retail", "shipping", "logistics", "manufacturing", "pricing", "property", "smallbusiness", "franchising", "cashflow"],
        "History": ["history", "ancient", "historical", "archaeology"],
        "Learning": ["learn", "learning", "education", "explainer", "productivity", "careers", "personaldevelopment", "psychology", "habits"],
        "Languages": ["language", "languages", "linguistics", "writing", "arabic"],
        "Explainers": ["explainer", "explained"]
    ]

    /// The most spoken languages first; "More…" opens the rest, roughly by number of speakers.
    static let languages: [(code: String, name: String)] = [
        ("en", "English"), ("ar", "العربية"), ("es", "Español"), ("zh", "中文")
    ]
    static let moreLanguages: [(code: String, name: String)] = [
        ("hi", "हिन्दी"), ("fr", "Français"), ("pt", "Português"), ("ru", "Русский"), ("ur", "اردو"),
        ("de", "Deutsch"), ("ja", "日本語"), ("tr", "Türkçe"), ("sw", "Kiswahili")
    ]

    var isTopicsDefault: Bool { topics.isEmpty && languages.isEmpty }

    /// The Topics pill's label, as in the design: "Topics", "Sports · Football", "2 topics · 1 lang".
    var topicsLabel: String {
        var label: String
        switch topics.count {
        case 0: label = "Topics"
        case 1:
            let subs = subtopics[topics[0]] ?? []
            label = subs.isEmpty ? topics[0] : topics[0] + " · " + subs.joined(separator: ", ")
        default: label = "\(topics.count) topics"
        }
        if !languages.isEmpty { label += " · \(languages.count) lang" }
        // Keep the pill short so all three fit on one line.
        return label.count > 18 ? String(label.prefix(17)) + "…" : label
    }

    func matches(_ post: AudioPost, now: Int = Int(Date().timeIntervalSince1970)) -> Bool {
        if let window = range.seconds, post.timestamp < now - window { return false }
        // Picking the News topic is asking for news, so then the older ones show too.
        if !topics.contains("News"), Self.isOldNews(post, now: now) { return false }
        if !languages.isEmpty {
            guard let language = MPLanguage.code(for: post), languages.contains(language) else { return false }
        }
        if !topics.isEmpty {
            let words = Self.words(in: post)
            let hit = topics.contains { topic in
                let subs = subtopics[topic] ?? []
                let terms = subs.isEmpty ? [topic] + (Self.topicList.first { $0.name == topic }?.subs ?? []) : subs
                return terms.contains { term in Self.terms(for: term).contains { words.contains($0) } }
            }
            if !hit { return false }
        }
        return true
    }

    /// News leaves the feeds after a week. It isn't deleted: it stays on profiles, in search, in
    /// Saved and behind its link. Only the poster's own hashtags make a clip news; an explainer
    /// that mentions the news never goes away.
    static let newsDays = 7
    private static let newsHashtags: Set<String> = ["news", "breaking", "breakingnews", "worldnews", "localnews", "headlines"]

    static func isNews(hashtags: [String]) -> Bool { hashtags.contains { newsHashtags.contains($0) } }

    static func isOldNews(_ post: AudioPost, now: Int = Int(Date().timeIntervalSince1970)) -> Bool {
        guard post.timestamp < now - newsDays * 24 * 3600 else { return false }
        return isNews(hashtags: hashtags(of: post))
    }

    private static func hashtags(of post: AudioPost) -> [String] {
        post.tags.map { $0.lowercased().trimmingCharacters(in: CharacterSet(charactersIn: "#")) }
            + MPHashtags.inText(post.title + " " + post.description)
    }

    private static func terms(for name: String) -> [String] {
        [name.lowercased()] + (keywords[name] ?? [])
    }

    private static func words(in post: AudioPost) -> Set<String> {
        let text = (post.title + " " + post.description).lowercased()
        let tags = hashtags(of: post)
        // The hashtags are the poster's own answer to "what is this about?", so they decide. Words
        // in the text only stand in for clips without any.
        guard tags.isEmpty else { return Set(tags) }
        var words = Set<String>()
        for token in text.components(separatedBy: CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "-")).inverted)
        where !token.isEmpty {
            words.insert(token)
        }
        return words
    }
}

/// Hashtags as written by people: cleaned up, lowercase, without the "#".
enum MPHashtags {
    /// At most this many per clip: more looks like spam, and several relays drop such notes.
    static let limit = 6

    /// "#News, tech  Jamaica" -> ["news", "tech", "jamaica"]
    static func parse(_ text: String) -> [String] {
        text.lowercased()
            .components(separatedBy: CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "_-")).inverted)
            .map { $0.trimmingCharacters(in: CharacterSet(charactersIn: "-_")) }
            .filter { !$0.isEmpty && $0.count <= 30 }
    }

    /// The #hashtags inside a sentence.
    static func inText(_ text: String) -> [String] {
        text.lowercased().components(separatedBy: .whitespacesAndNewlines)
            .filter { $0.hasPrefix("#") && $0.count > 1 }
            .compactMap { parse($0).first }
    }
}

/// A clip's language: the one it declares (NIP-32 `l` tag with an ISO-639-1 code), otherwise
/// the one its title and description are written in, when that can be told reliably.
enum MPLanguage {
    private static let spokenKey = "mp2.language"

    /// The language the person records in: their last choice, or the phone's language.
    static var spoken: String {
        get { UserDefaults.standard.string(forKey: spokenKey) ?? phoneLanguage }
        set { UserDefaults.standard.set(newValue, forKey: spokenKey) }
    }

    private static var phoneLanguage: String {
        let code = Locale.preferredLanguages.first.map { String($0.prefix { $0 != "-" }) } ?? "en"
        return code.count == 2 ? code.lowercased() : "en"
    }

    /// What the Record page offers: the filter's languages, and the phone's own if it isn't one.
    static var spokenChoices: [(code: String, name: String)] {
        var all = MPClipFilters.languages + MPClipFilters.moreLanguages
        for code in [phoneLanguage, spoken] where !all.contains(where: { $0.code == code }) {
            all.append((code, name(of: code)))
        }
        return all
    }

    static func name(of code: String) -> String {
        (MPClipFilters.languages + MPClipFilters.moreLanguages).first { $0.code == code }?.name
            ?? Locale(identifier: code).localizedString(forLanguageCode: code)?.capitalized ?? code.uppercased()
    }

    private static var cache: [String: String] = [:]
    private static let lock = NSLock()

    static func code(for post: AudioPost) -> String? {
        lock.lock()
        if let cached = cache[post.id] { lock.unlock(); return cached.isEmpty ? nil : cached }
        lock.unlock()

        var result = ""
        if let tag = post.nostrEvent?.tags.first(where: { $0.count >= 2 && $0[0] == "l" && $0[1].count == 2 }) {
            result = tag[1].lowercased()
        } else {
            let text = post.title + " " + post.description
            if text.trimmingCharacters(in: .whitespaces).count >= 12 {
                let recognizer = NLLanguageRecognizer()
                recognizer.processString(text)
                if let best = recognizer.languageHypotheses(withMaximum: 1).first, best.value >= 0.6 {
                    result = String(best.key.rawValue.prefix(2))
                }
            }
        }
        lock.lock()
        cache[post.id] = result
        lock.unlock()
        return result.isEmpty ? nil : result
    }
}

// MARK: - Topics menu

struct MPTopicsMenu: View {
    @Environment(\.mpPalette) private var palette
    @Binding var filters: MPClipFilters
    @State private var openTopic: String?
    @State private var moreLanguages = false

    var body: some View {
        ScrollView(showsIndicators: false) {
            VStack(alignment: .leading, spacing: 10) {
                // Substack-style: every topic is a chip; tapping one picks it and opens its
                // subcategories just below, and tapping again closes it.
                HStack {
                    Text("TOPICS").font(.system(size: 12, weight: .semibold)).tracking(0.5)
                        .foregroundColor(palette.secondaryText)
                    Spacer()
                    if !filters.topics.isEmpty {
                        Button("Clear") { filters.topics = []; filters.subtopics = [:]; openTopic = nil }
                            .font(.system(size: 13, weight: .semibold)).foregroundColor(palette.text)
                    }
                }
                MPFlowLayout(spacing: 8) {
                    ForEach(MPClipFilters.topicList, id: \.name) { topic in
                        topicChip(topic.name, hasSubs: !topic.subs.isEmpty)
                    }
                }
                if let open = openTopic, let topic = MPClipFilters.topicList.first(where: { $0.name == open }), !topic.subs.isEmpty {
                    VStack(alignment: .leading, spacing: 8) {
                        Text("In \(open)").font(.system(size: 13, weight: .medium)).foregroundColor(palette.secondaryText)
                        chips(topic.subs.map { ($0, (filters.subtopics[open] ?? []).contains($0)) }) { sub in toggleSub(sub, of: open) }
                    }
                    .padding(12)
                    .background(RoundedRectangle(cornerRadius: 16, style: .continuous).fill(palette.glassSelected))
                    .transition(.opacity.combined(with: .move(edge: .top)))
                }
                divider.padding(.horizontal, -10)
                Text("LANGUAGE").font(.system(size: 12, weight: .semibold)).tracking(0.5)
                    .foregroundColor(palette.secondaryText)
                let all = MPClipFilters.languages + (moreLanguages ? MPClipFilters.moreLanguages : [])
                chips([("Any", filters.languages.isEmpty)] + all.map { ($0.name, filters.languages.contains($0.code)) }
                      + [(moreLanguages ? "Fewer" : "More…", false)]) { name in
                    if name == "Any" { filters.languages = [] }
                    else if name == "More…" || name == "Fewer" { moreLanguages.toggle() }
                    else if let code = all.first(where: { $0.name == name })?.code {
                        if let i = filters.languages.firstIndex(of: code) { filters.languages.remove(at: i) } else { filters.languages.append(code) }
                    }
                }
            }
            .padding(14)
            .animation(.easeOut(duration: 0.2), value: openTopic)
        }
        .frame(maxHeight: 560)
        .fixedSize(horizontal: false, vertical: true)
        .mpGlass(in: RoundedRectangle(cornerRadius: 22, style: .continuous))
    }

    private func topicChip(_ name: String, hasSubs: Bool) -> some View {
        let selected = filters.topics.contains(name)
        let subs = filters.subtopics[name] ?? []
        return Button {
            if selected && openTopic == name {
                filters.topics.removeAll { $0 == name }
                filters.subtopics[name] = nil
                openTopic = nil
            } else {
                if !selected { filters.topics.append(name) }
                openTopic = hasSubs ? name : nil
            }
        } label: {
            HStack(spacing: 6) {
                Text(subs.isEmpty ? name : "\(name) · \(subs.count)").font(.system(size: 15, weight: .semibold))
                if hasSubs {
                    Image(systemName: "chevron.down").font(.system(size: 10, weight: .bold))
                        .rotationEffect(.degrees(openTopic == name ? 180 : 0))
                }
            }
            .foregroundColor(selected ? palette.onAccent : palette.text)
            .padding(.horizontal, 14)
            .frame(minHeight: 40)
            .background(Capsule().fill(selected ? palette.accent : palette.glassFill))
            .overlay(Capsule().strokeBorder(selected ? .clear : palette.rim, lineWidth: 1))
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(selected ? .isSelected : [])
        .accessibilityHint(hasSubs ? "Shows subcategories" : "")
    }

    private var divider: some View {
        Rectangle().fill(palette.rim).frame(height: 1).padding(.horizontal, 10).padding(.vertical, 4)
    }

    private func toggleSub(_ sub: String, of topic: String) {
        var subs = filters.subtopics[topic] ?? []
        if let i = subs.firstIndex(of: sub) { subs.remove(at: i) } else { subs.append(sub) }
        filters.subtopics[topic] = subs
        if !filters.topics.contains(topic) { filters.topics.append(topic) }
    }

    private func chips(_ items: [(String, Bool)], tap: @escaping (String) -> Void) -> some View {
        MPFlowLayout(spacing: 6) {
            ForEach(items, id: \.0) { name, on in
                Button { tap(name) } label: {
                    Text(name)
                        .font(.system(size: 14, weight: .medium))
                        .foregroundColor(on ? palette.onAccent : palette.text)
                        .padding(.horizontal, 13)
                        .frame(minHeight: 36)
                        .background(Capsule().fill(on ? palette.accent : palette.glassFill))
                        .overlay(Capsule().strokeBorder(on ? .clear : palette.rim, lineWidth: 1))
                }
                .buttonStyle(.plain)
                .accessibilityAddTraits(on ? .isSelected : [])
            }
        }
    }
}

// MARK: - Time menu

struct MPTimeMenu: View {
    @Environment(\.mpPalette) private var palette
    @Binding var sort: FeedViewModel.ClipSort
    @Binding var range: MPClipFilters.Range

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            header("SORT")
            ForEach(FeedViewModel.ClipSort.allCases) { option in
                item(option.rawValue, checked: sort == option) { sort = option }
            }
            Rectangle().fill(palette.rim).frame(height: 1).padding(.horizontal, 10).padding(.vertical, 4)
            header("FROM")
            ForEach(MPClipFilters.Range.allCases) { option in
                item(option.rawValue, checked: range == option) { range = option }
            }
        }
        .padding(6)
        .frame(width: 230)
        .mpGlass(in: RoundedRectangle(cornerRadius: 22, style: .continuous))
    }

    private func header(_ text: String) -> some View {
        Text(text)
            .font(.system(size: 12, weight: .semibold))
            .tracking(0.5)
            .foregroundColor(palette.secondaryText)
            .padding(.horizontal, 12)
            .padding(.top, 6)
            .padding(.bottom, 2)
            .accessibilityAddTraits(.isHeader)
    }

    private func item(_ title: String, checked: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack {
                Text(title).font(.system(size: 16))
                Spacer()
                if checked {
                    Image(systemName: "checkmark").font(.system(size: 14, weight: .bold)).foregroundColor(palette.accent)
                }
            }
            .foregroundColor(palette.text)
            .padding(.horizontal, 12)
            .frame(minHeight: 46)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(checked ? .isSelected : [])
    }
}

// MARK: - Flow layout

/// Lays chips out in rows, wrapping to the next row when one is full.
struct MPFlowLayout: Layout {
    var spacing: CGFloat = 6

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width ?? .infinity
        var x: CGFloat = 0, y: CGFloat = 0, rowHeight: CGFloat = 0, maxX: CGFloat = 0
        for view in subviews {
            let size = view.sizeThatFits(.unspecified)
            if x > 0, x + size.width > width {
                x = 0
                y += rowHeight + spacing
                rowHeight = 0
            }
            x += size.width + spacing
            maxX = max(maxX, x - spacing)
            rowHeight = max(rowHeight, size.height)
        }
        return CGSize(width: min(maxX, width), height: y + rowHeight)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        var x = bounds.minX, y = bounds.minY, rowHeight: CGFloat = 0
        for view in subviews {
            let size = view.sizeThatFits(.unspecified)
            if x > bounds.minX, x + size.width > bounds.maxX {
                x = bounds.minX
                y += rowHeight + spacing
                rowHeight = 0
            }
            view.place(at: CGPoint(x: x, y: y), proposal: ProposedViewSize(size))
            x += size.width + spacing
            rowHeight = max(rowHeight, size.height)
        }
    }
}
