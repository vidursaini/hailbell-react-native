import UIKit

/// The small taps the SDK's screens give under the finger. One place, so every control feels the
/// same: a light tap for a press, a firmer one when a vote lands, a tick for a switch or a filter,
/// and the system's success and error patterns for a post that went through or was refused.
@MainActor
enum Haptics {
    enum Kind: Equatable {
        /// A button was pressed.
        case tap
        /// The server took the vote.
        case landed
        /// A switch, a tab or the sort order changed.
        case selection
        /// A request was posted.
        case success
        /// A post was refused.
        case error
    }

    /// Tests read what was played here; a simulator and a test host have no Taptic Engine.
    static var played: ((Kind) -> Void)?

    private static let light = UIImpactFeedbackGenerator(style: .light)
    private static let firm = UIImpactFeedbackGenerator(style: .medium)
    private static let picker = UISelectionFeedbackGenerator()
    private static let notice = UINotificationFeedbackGenerator()

    /// Wakes the Taptic Engine just before a tap that must land on time (a drag about to arm).
    static func prepare() { light.prepare() }

    static func play(_ kind: Kind) {
        played?(kind)
        switch kind {
        case .tap: light.impactOccurred()
        case .landed: firm.impactOccurred()
        case .selection: picker.selectionChanged()
        case .success: notice.notificationOccurred(.success)
        case .error: notice.notificationOccurred(.error)
        }
    }

    static func tap() { play(.tap) }
    /// The tap for a control that runs no code of ours (a menu, the photo picker), given from a
    /// gesture beside it. That gesture also fires when the control is disabled; the tap does not.
    static func tapBeside(enabled: Bool) { if enabled { tap() } }
    static func landed() { play(.landed) }
    static func selection() { play(.selection) }
    static func success() { play(.success) }
    static func error() { play(.error) }
}
