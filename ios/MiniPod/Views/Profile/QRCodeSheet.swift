import SwiftUI
import CoreImage.CIFilterBuiltins

/// Someone else's page, as a link anyone can open.
struct QRCodeSheet: View {
    let pubkey: String
    let displayName: String?
    @State private var link: URL?
    @State private var qrImage: UIImage?

    @EnvironmentObject private var settings: SettingsViewModel
    @EnvironmentObject private var toastStore: ToastStore
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            ZStack {
                settings.colors.appBgGradient.ignoresSafeArea()

                VStack(spacing: 32) {
                    Spacer()

                    // QR card
                    VStack(spacing: 20) {
                        Group {
                            if let qrImage {
                                Image(uiImage: qrImage).interpolation(.none).resizable().scaledToFit()
                                    .accessibilityLabel("A code that opens this profile")
                            } else { ProgressView().tint(.black) }
                        }
                            .frame(width: 220, height: 220)
                            .padding(16)
                            .background(Color.white)
                            .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
                            .shadow(color: settings.colors.accent.opacity(0.2), radius: 20, y: 8)

                        VStack(spacing: 6) {
                            if let name = displayName, !name.isEmpty {
                                Text(name)
                                    .font(.system(size: 17, weight: .bold))
                                    .foregroundColor(settings.colors.textPrimary)
                            }
                            Text(link?.absoluteString.replacingOccurrences(of: "https://", with: "") ?? " ")
                                .font(.system(size: 13))
                                .foregroundColor(settings.colors.textSecondary)
                                .lineLimit(2)
                                .multilineTextAlignment(.center)
                                .padding(.horizontal, 24)
                        }
                    }
                    .padding(24)
                    .background(
                        RoundedRectangle(cornerRadius: 24, style: .continuous)
                            .fill(settings.colors.cardBg.opacity(settings.colorMode == .dark ? 0.88 : 0.97))
                            .overlay(RoundedRectangle(cornerRadius: 24, style: .continuous)
                                .stroke(settings.colors.borderBase.opacity(0.3), lineWidth: 0.6))
                    )
                    .padding(.horizontal, 32)

                    // Action buttons
                    HStack(spacing: 16) {
                        actionButton(icon: "doc.on.doc", label: "Copy link", color: settings.colors.accent) {
                            guard let link else { return }
                            UIPasteboard.general.url = link
                            Haptics.trigger(.light)
                            toastStore.show("Link copied", type: .success)
                        }

                        ShareLink(item: "\(displayName ?? "Someone") on MiniPod: \(link?.absoluteString ?? "")") {
                            VStack(spacing: 6) {
                                ZStack {
                                    RoundedRectangle(cornerRadius: 14, style: .continuous)
                                        .fill(settings.colors.accentSurface)
                                        .frame(width: 52, height: 52)
                                    Image(systemName: "square.and.arrow.up")
                                        .font(.system(size: 20, weight: .semibold))
                                        .foregroundColor(settings.colors.accent)
                                }
                                Text("Share")
                                    .font(.system(size: 12, weight: .medium))
                                    .foregroundColor(settings.colors.textSecondary)
                            }
                        }
                        .buttonStyle(ScaleButtonStyle())
                    }
                    .disabled(link == nil)

                    Spacer()
                }
            }
            .navigationTitle("Share profile")
            .navigationBarTitleDisplayMode(.inline)
            .toolbarBackground(settings.colors.cardBg.opacity(0.9), for: .navigationBar)
            .toolbarBackground(.visible, for: .navigationBar)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Done") { dismiss() }
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundColor(settings.colors.accent)
                }
            }
        }
        .preferredColorScheme(settings.colorMode.colorScheme)
        .task {
            link = await ShortLinks.profile(pubkey)
            qrImage = link.map { makeQRCode($0.absoluteString) }
        }
    }

    private func actionButton(icon: String, label: String, color: Color, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(spacing: 6) {
                ZStack {
                    RoundedRectangle(cornerRadius: 14, style: .continuous)
                        .fill(color.opacity(0.12))
                        .frame(width: 52, height: 52)
                    Image(systemName: icon)
                        .font(.system(size: 20, weight: .semibold))
                        .foregroundColor(color)
                }
                Text(label)
                    .font(.system(size: 12, weight: .medium))
                    .foregroundColor(settings.colors.textSecondary)
            }
        }
        .buttonStyle(ScaleButtonStyle())
    }

    private func makeQRCode(_ string: String) -> UIImage {
        let data = Data(string.utf8)
        let filter = CIFilter.qrCodeGenerator()
        filter.message = data
        filter.correctionLevel = "M"
        guard let output = filter.outputImage else { return UIImage() }
        let scaled = output.transformed(by: CGAffineTransform(scaleX: 10, y: 10))
        let context = CIContext()
        guard let cgImage = context.createCGImage(scaled, from: scaled.extent) else { return UIImage() }
        return UIImage(cgImage: cgImage)
    }
}
