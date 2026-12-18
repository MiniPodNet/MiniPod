import SwiftUI

struct ToastView: View {
    @EnvironmentObject private var toastStore: ToastStore
    @EnvironmentObject private var settings: SettingsViewModel

    var body: some View {
        VStack(spacing: 8) {
            ForEach(toastStore.toasts) { toast in
                toastRow(toast)
                    .transition(
                        .asymmetric(
                            insertion: .move(edge: .top).combined(with: .opacity),
                            removal: .opacity
                        )
                    )
            }
            Spacer()
        }
        .padding(.top, 60)
        .padding(.horizontal, 16)
        .animation(.spring(response: 0.32, dampingFraction: 0.9), value: toastStore.toasts.count)
        .allowsHitTesting(false)
    }

    private func toastRow(_ toast: Toast) -> some View {
        HStack(spacing: 10) {
            Image(systemName: toast.type.icon)
                .foregroundColor(toast.type.color)
                .font(.system(size: 16, weight: .semibold))

            Text(toast.message)
                .font(.system(size: 14, weight: .medium))
                .foregroundColor(settings.colors.textPrimary)
                .lineLimit(2)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 12)
        .background(
            // Solid underneath, so a message over the pills or a card stays readable.
            RoundedRectangle(cornerRadius: 16)
                .fill(Color(uiColor: .systemBackground))
                .overlay(RoundedRectangle(cornerRadius: 16).fill(settings.colors.cardBg))
                .overlay(
                    RoundedRectangle(cornerRadius: 16)
                        .stroke(settings.colors.borderBase, lineWidth: 1)
                )
                .shadow(color: .black.opacity(0.3), radius: 12, y: 4)
        )
        .onTapGesture { toastStore.dismiss(id: toast.id) }
    }
}
