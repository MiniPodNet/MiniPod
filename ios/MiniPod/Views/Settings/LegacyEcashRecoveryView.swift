import SwiftUI
import UIKit
import UniformTypeIdentifiers

/// Shown only when an earlier app version left eCash on this device.
struct LegacyEcashRecoveryView: View {
    @EnvironmentObject private var settings: SettingsViewModel
    @EnvironmentObject private var toastStore: ToastStore
    @Environment(\.dismiss) private var dismiss

    @State private var balances = LegacyEcashRecovery.balances()
    @State private var showDeleteConfirm = false

    var body: some View {
        ZStack {
            settings.colors.appBgGradient.ignoresSafeArea()
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    Text("MiniPod no longer includes an eCash wallet. Copy each token below and redeem it in a Cashu wallet such as Minibits or Nutstash. A token works like cash: anyone who has it can spend it, so don't share it.")
                        .font(.system(size: 14))
                        .foregroundColor(settings.colors.textSecondary)

                    ForEach(balances) { balance in
                        VStack(alignment: .leading, spacing: 8) {
                            Text("\(balance.sats) sats")
                                .font(.system(size: 17, weight: .semibold))
                                .foregroundColor(settings.colors.textPrimary)
                            Text(balance.mintURL)
                                .font(.system(size: 12))
                                .foregroundColor(settings.colors.textSecondary)
                                .lineLimit(1)
                                .truncationMode(.middle)
                            Button("Copy token") { copy(balance) }
                                .buttonStyle(.borderedProminent)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(16)
                        .background(
                            RoundedRectangle(cornerRadius: 14, style: .continuous)
                                .fill(settings.colors.cardBg)
                        )
                    }

                    Button("I've redeemed my tokens", role: .destructive) {
                        showDeleteConfirm = true
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.top, 8)
                }
                .padding(16)
            }
        }
        .navigationTitle("Recover eCash")
        .navigationBarTitleDisplayMode(.inline)
        .confirmationDialog(
            "Delete eCash from this device?",
            isPresented: $showDeleteConfirm,
            titleVisibility: .visible
        ) {
            Button("Delete", role: .destructive) {
                LegacyEcashRecovery.deleteAll()
                dismiss()
            }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("Any token you haven't redeemed will be lost. This can't be undone.")
        }
    }

    private func copy(_ balance: LegacyEcashRecovery.Balance) {
        BiometricGate.authenticate(reason: "Copy your eCash token") {
            // Local-only and expiring, so the token doesn't reach Universal Clipboard.
            UIPasteboard.general.setItems(
                [[UTType.utf8PlainText.identifier: balance.token]],
                options: [
                    .localOnly: true,
                    .expirationDate: Date().addingTimeInterval(120)
                ]
            )
            toastStore.show("Token copied for 2 minutes", type: .success)
        }
    }
}
