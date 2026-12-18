import SwiftUI

// MARK: - MiniPod design kit: app chrome
// The top bar (the page's name with its own buttons on either side), the M mark, the About sheet,
// and the scroll tracking that hides the bottom bar while the listener scrolls down and brings it back when they scroll up.

/// The saved theme, shared by the theme button and the root view.
enum MPStyleSetting {
    static let key = "mp2.style"
}

/// The M mark: the app's logo, on sign-in and About.
struct MPLogoMark: View {
    @Environment(\.mpPalette) private var palette
    var size: CGFloat = 40

    var body: some View {
        // An orange tile with a dark M, the same in every theme.
        Text("M")
            .font(.system(size: size * 0.56, weight: .heavy, design: .rounded))
            .foregroundColor(Color(hex: 0x1A0D00))
            .frame(width: size, height: size)
            .background(RoundedRectangle(cornerRadius: size * 0.26, style: .continuous)
                .fill(LinearGradient(colors: [Color(hex: 0xFFB04D), Color(hex: 0xE8740C)],
                                     startPoint: .topLeading, endPoint: .bottomTrailing)))
            .accessibilityElement()
            .accessibilityLabel("MiniPod")
            .accessibilityAddTraits(.isHeader)
    }
}

/// The name of the page, in the middle of its top bar.
struct MPTopBarTitle: View {
    @Environment(\.mpPalette) private var palette
    let text: String

    var body: some View {
        Text(text).font(.system(size: 17, weight: .semibold)).foregroundColor(palette.hiText)
            .lineLimit(1)
            .accessibilityAddTraits(.isHeader)
    }
}

/// The top bar: the page's name in the middle, with its own small buttons on either side.
struct MPTopBar<Leading: View, Trailing: View>: View {
    let title: String
    @ViewBuilder var leading: () -> Leading
    @ViewBuilder var trailing: () -> Trailing

    var body: some View {
        ZStack {
            MPTopBarTitle(text: title)
            HStack(spacing: 8) {
                leading()
                Spacer()
                trailing()
            }
        }
        .frame(minHeight: 52)
        .padding(.horizontal, 16)
    }
}

enum MPTopBarMetrics {
    /// Top-bar buttons: smaller than the main controls, still easy to tap.
    static let button: CGFloat = 44
}

// MARK: - About

struct MPAboutView: View {
    @Environment(\.mpPalette) private var palette
    @Environment(\.dismiss) private var dismiss
    /// False when pushed inside Settings, which has its own Back and Done.
    var showsDone = true

    private var version: String {
        let short = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? ""
        let build = Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? ""
        return build.isEmpty ? short : "\(short) (\(build))"
    }

    var body: some View {
        ScrollView(showsIndicators: false) {
            VStack(spacing: 18) {
                if showsDone { Capsule().fill(palette.rim).frame(width: 40, height: 5).padding(.top, 10) }
                MPLogoMark(size: 72).padding(.top, 8)
                VStack(spacing: 4) {
                    Text("MiniPod").font(.system(size: 26, weight: .bold)).foregroundColor(palette.text)
                    Text("Version \(version)").font(MPFont.meta).foregroundColor(palette.secondaryText)
                }
                Text("Short voice clips from people, not algorithms. Listen hands-free, reply with your voice, and keep your own account.")
                    .font(.system(size: 16))
                    .foregroundColor(palette.text)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 8)

                VStack(alignment: .leading, spacing: 0) {
                    fact("antenna.radiowaves.left.and.right", "Built on Nostr", "Your clips and followers live on open relays, not on our servers.")
                    divider
                    fact("eye.slash", "No tracking", "MiniPod collects no analytics and shows no ads.")
                    divider
                    fact("chevron.left.forwardslash.chevron.right", "Open source", "Anyone can read and check the code.")
                    divider
                    fact("key", "Your keys", "Your account is a key you own. Keep it safe; we can't recover it.")
                }
                .padding(.horizontal, 14)
                .background(RoundedRectangle(cornerRadius: 24, style: .continuous).fill(palette.glassFill))
                .overlay(RoundedRectangle(cornerRadius: 24, style: .continuous).strokeBorder(palette.rim, lineWidth: 1))

                link("Website", "https://minipod.net")

                if showsDone {
                    Button("Done") { dismiss() }
                        .font(.system(size: 17, weight: .bold))
                        .foregroundColor(palette.onAccent)
                        .frame(maxWidth: .infinity, minHeight: 54)
                        .background(Capsule().fill(palette.accent))
                        .padding(.top, 4)
                }
            }
            .padding(.horizontal, 20)
            .padding(.bottom, 30)
        }
        .background(palette.background.ignoresSafeArea())
    }

    private var divider: some View { Rectangle().fill(palette.rim).frame(height: 1) }

    private func fact(_ icon: String, _ title: String, _ text: String) -> some View {
        HStack(alignment: .top, spacing: 12) {
            Image(systemName: icon).font(.system(size: 17)).foregroundColor(palette.icon).frame(width: 24).padding(.top, 2)
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.system(size: 16, weight: .semibold)).foregroundColor(palette.text)
                Text(text).font(.system(size: 14.5)).foregroundColor(palette.secondaryText)
            }
            Spacer(minLength: 0)
        }
        .padding(.vertical, 12)
        .accessibilityElement(children: .combine)
    }

    private func link(_ title: String, _ url: String) -> some View {
        Link(destination: URL(string: url)!) {
            HStack {
                Text(title).font(.system(size: 16, weight: .medium))
                Spacer()
                Image(systemName: "arrow.up.right").font(.system(size: 14))
            }
            .foregroundColor(palette.text)
            .padding(.horizontal, 16)
            .frame(minHeight: 50)
            .background(RoundedRectangle(cornerRadius: 16, style: .continuous).fill(palette.glassFill))
        }
    }
}

// MARK: - Scroll direction

extension View {
    /// Hides the bottom bar while the finger drags the content up (scrolling down) and brings
    /// it back on a drag down, like Safari and Photos. Doesn't block the scroll itself.
    func mpHidesBarOnScroll(_ hidden: Binding<Bool>) -> some View {
        simultaneousGesture(
            DragGesture(minimumDistance: 12).onChanged { value in
                let dy = value.translation.height
                if dy < -24, !hidden.wrappedValue { hidden.wrappedValue = true }
                if dy > 24, hidden.wrappedValue { hidden.wrappedValue = false }
            }
        )
    }
}
