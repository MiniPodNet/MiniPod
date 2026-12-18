import SwiftUI
import Combine

// MARK: - Toast

struct Toast: Identifiable {
    let id = UUID()
    let message: String
    let type: ToastType
}

enum ToastType {
    case success, error, info

    var color: Color {
        switch self {
        case .success: return Color(hex: 0x22c55e)
        case .error:   return Color(hex: 0xef4444)
        case .info:    return Color(hex: 0x06b6d4)
        }
    }

    var icon: String {
        switch self {
        case .success: return "checkmark.circle.fill"
        case .error:   return "exclamationmark.circle.fill"
        case .info:    return "info.circle.fill"
        }
    }
}

// MARK: - ToastStore

final class ToastStore: ObservableObject {
    @Published private(set) var toasts: [Toast] = []

    func show(_ message: String, type: ToastType = .info) {
        let toast = Toast(message: message, type: type)
        DispatchQueue.main.async {
            withAnimation { self.toasts.append(toast) }
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 3.0) {
            self.dismiss(id: toast.id)
        }
    }

    func dismiss(id: UUID) {
        DispatchQueue.main.async {
            withAnimation { self.toasts.removeAll { $0.id == id } }
        }
    }
}
