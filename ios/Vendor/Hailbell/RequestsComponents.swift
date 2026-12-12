import SwiftUI
import UIKit

// The small pieces the Requests screens share: the status chip, the vote buttons, the Team badge,
// the menu on someone's post and the line that reports a failed action.

extension ChatTheme {
    /// The surface of a card on the board: one step up from the background.
    var card: Color { incoming }
    var hairline: Color { Color.primary.opacity(0.09) }
}

extension RequestStatus {
    var symbol: String {
        switch self {
        case .inReview: return "eye.fill"
        case .planned: return "calendar"
        case .inProgress: return "hammer.fill"
        case .completed: return "checkmark.circle.fill"
        case .notPlanned: return "minus.circle.fill"
        }
    }

    /// Each status has its own tint, dark enough to read on its own pale fill in light mode and
    /// light enough on a dark one.
    func tint(dark: Bool) -> Color {
        switch self {
        case .inReview: return dark ? Color(red: 0.69, green: 0.67, blue: 1.0) : Color(red: 0.29, green: 0.27, blue: 0.74)
        case .planned: return dark ? Color(red: 0.45, green: 0.71, blue: 1.0) : Color(red: 0.04, green: 0.37, blue: 0.78)
        case .inProgress: return dark ? Color(red: 1.0, green: 0.68, blue: 0.33) : Color(red: 0.66, green: 0.30, blue: 0.0)
        case .completed: return dark ? Color(red: 0.40, green: 0.83, blue: 0.51) : Color(red: 0.09, green: 0.46, blue: 0.20)
        case .notPlanned: return dark ? Color(red: 0.68, green: 0.69, blue: 0.72) : Color(red: 0.36, green: 0.38, blue: 0.41)
        }
    }
}

struct StatusChip: View {
    let status: RequestStatus
    @Environment(\.colorScheme) private var scheme

    var body: some View {
        let tint = status.tint(dark: scheme == .dark)
        HStack(spacing: 4) {
            Image(systemName: status.symbol).imageScale(.small)
            Text(L10n.text(status.labelKey)).lineLimit(1)
        }
        .font(.caption.weight(.semibold))
        .foregroundStyle(tint)
        .padding(.horizontal, 8)
        .padding(.vertical, 4)
        .background(tint.opacity(scheme == .dark ? 0.2 : 0.12), in: Capsule())
        // A chip is a label, not reading text: past this size it would not fit beside the vote box.
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(L10n.text(status.labelKey))
    }
}

/// "Team", beside the name of someone who answers for the app.
struct TeamBadge: View {
    let theme: ChatTheme

    var body: some View {
        Text(L10n.text("team"))
            .font(.caption2.weight(.bold))
            .foregroundStyle(theme.accent)
            .padding(.horizontal, 6)
            .padding(.vertical, 2)
            .background(theme.accent.opacity(0.14), in: Capsule())
    }
}

/// "Waiting for review", on a post only its author can see yet.
struct PendingNote: View {
    var body: some View {
        HStack(spacing: 4) {
            Image(systemName: "clock.fill").imageScale(.small)
            Text(L10n.text("waitingReview"))
        }
        .font(.caption.weight(.medium))
        .foregroundStyle(.secondary)
        .accessibilityElement(children: .combine)
    }
}

extension Animation {
    /// A quick spring without bounce, for direct feedback (`.snappy` needs iOS 17).
    static var hbSnappy: Animation { .spring(response: 0.3, dampingFraction: 0.9) }
    /// A calmer one, for things that travel.
    static var hbSmooth: Animation { .spring(response: 0.42, dampingFraction: 1) }
}

enum RequestsFormat {
    /// 351, then 1.2K: the box stays one width.
    static func count(_ n: Int) -> String {
        n < 1000 ? String(n) : n.formatted(.number.notation(.compactName).precision(.fractionLength(0...1)))
    }

    static func votes(_ n: Int) -> String {
        n == 1 ? L10n.text("votesOne") : L10n.text("votesMany", ["n": n.formatted()])
    }

    static func comments(_ n: Int) -> String {
        n == 1 ? L10n.text("commentsOne") : L10n.text("commentsMany", ["n": n.formatted()])
    }

    /// What VoiceOver reads for a vote button: "Vote, 351 votes, voted".
    static func voteLabel(votes n: Int, voted: Bool) -> String {
        ([L10n.text("vote"), votes(n)] + (voted ? [L10n.text("voted").lowercased()] : [])).joined(separator: ", ")
    }

    private static let relative: RelativeDateTimeFormatter = {
        let f = RelativeDateTimeFormatter()
        f.unitsStyle = .short
        return f
    }()

    /// "2 hr. ago". Nothing in the future: a phone clock a little behind the server's still reads "now".
    static func age(_ date: Date, now: Date = Date()) -> String {
        relative.localizedString(for: min(date, now.addingTimeInterval(-1)), relativeTo: now)
    }
}

/// Dims and shrinks a little on touch-down, so every tap answers at once.
struct TapStyle: ButtonStyle {
    var scale: CGFloat = 0.96

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed ? scale : 1)
            .opacity(configuration.isPressed ? 0.8 : 1)
            .animation(.hbSnappy, value: configuration.isPressed)
    }
}

/// A row that tints while it is held, like a system list row.
struct RowPressStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .background(Color.primary.opacity(configuration.isPressed ? 0.06 : 0))
            .animation(.easeOut(duration: 0.12), value: configuration.isPressed)
    }
}

/// The vote box at the end of a row: an up chevron over the count, tinted once I voted.
struct VoteBox: View {
    let votes: Int
    let voted: Bool
    let theme: ChatTheme
    let action: () -> Void

    var body: some View {
        Button {
            Haptics.tap()
            action()
        } label: {
            VStack(spacing: 2) {
                Image(systemName: "chevron.up").font(.footnote.weight(.bold))
                Text(RequestsFormat.count(votes))
                    .font(.subheadline.weight(.semibold))
                    .monospacedDigit()
                    .contentTransition(.numericText())
                    .lineLimit(1)
                    .minimumScaleFactor(0.7)
            }
            .foregroundStyle(voted ? theme.accent : Color.primary)
            .frame(minWidth: 44, minHeight: 50)
            .padding(.horizontal, 4)
            .background(voted ? theme.accent.opacity(0.16) : theme.card, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous).strokeBorder(voted ? theme.accent.opacity(0.5) : .clear, lineWidth: 1))
            .contentShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
        }
        .buttonStyle(TapStyle(scale: 0.92))
        .animation(.hbSnappy, value: votes)
        .animation(.hbSnappy, value: voted)
        .accessibilityLabel(RequestsFormat.voteLabel(votes: votes, voted: voted))
        .accessibilityAddTraits(voted ? .isSelected : [])
    }
}

/// The larger vote button on a request's own screen: filled with the accent once I voted.
struct VoteButton: View {
    let votes: Int
    let voted: Bool
    let theme: ChatTheme
    let action: () -> Void

    var body: some View {
        Button {
            Haptics.tap()
            action()
        } label: {
            HStack(spacing: 8) {
                Image(systemName: "chevron.up").font(.subheadline.weight(.bold))
                Text(RequestsFormat.count(votes))
                    .font(.headline)
                    .monospacedDigit()
                    .contentTransition(.numericText())
                // Both words share one slot, so the button keeps its width when it flips.
                ZStack {
                    Text(L10n.text("vote")).opacity(voted ? 0 : 1)
                    Text(L10n.text("voted")).opacity(voted ? 1 : 0)
                }
                .font(.subheadline.weight(.semibold))
            }
            .foregroundStyle(voted ? theme.onAccent : theme.accent)
            .padding(.horizontal, 16)
            .frame(minHeight: 44)
            .background(voted ? theme.accent : theme.accent.opacity(0.14), in: Capsule())
            .contentShape(Capsule())
        }
        .buttonStyle(TapStyle())
        .animation(.hbSnappy, value: votes)
        .animation(.hbSnappy, value: voted)
        .accessibilityLabel(RequestsFormat.voteLabel(votes: votes, voted: voted))
        .accessibilityAddTraits(voted ? .isSelected : [])
    }
}

/// What can be done to a post: Delete when it is mine, Report and "Hide this person" when it is not
/// (App Store guideline 1.2 asks for both on anything users write).
struct PostMenuItems: View {
    let mine: Bool
    /// The team's posts can be reported but not hidden.
    var team = false
    let onReport: () -> Void
    let onHide: () -> Void
    let onDelete: () -> Void

    var body: some View {
        if mine {
            Button(role: .destructive) { Haptics.tap(); onDelete() } label: { Label(L10n.text("delete"), systemImage: "trash") }
        } else {
            Button { Haptics.tap(); onReport() } label: { Label(L10n.text("report"), systemImage: "flag") }
            if !team {
                Button(role: .destructive) { Haptics.tap(); onHide() } label: { Label(L10n.text("hidePerson"), systemImage: "eye.slash") }
            }
        }
    }
}

/// The question before something is deleted or someone is hidden.
struct PostConfirm: Identifiable, Equatable {
    enum Kind: Equatable { case delete, hide }
    let kind: Kind
    let target: RequestsTarget
    var id: String { "\(kind)-\(target)" }

    var title: String {
        switch (kind, target) {
        case (.hide, _): return L10n.text("hidePerson")
        case (.delete, .request): return L10n.text("deleteRequestConfirm")
        case (.delete, .comment): return L10n.text("deleteCommentConfirm")
        }
    }

    var message: String? { kind == .hide ? L10n.text("hideConfirm") : nil }
    var action: String { kind == .hide ? L10n.text("hidePerson") : L10n.text("delete") }
}

extension View {
    /// A light tap as a menu or a picker opens. Neither runs code of ours when it is pressed, so
    /// the tap rides beside its own gesture. A gesture added this way still fires on a control that
    /// is `.disabled`, so pass `enabled` whenever the control can be: a greyed-out button is silent.
    func menuHaptic(enabled: Bool = true) -> some View {
        simultaneousGesture(TapGesture().onEnded { Haptics.tapBeside(enabled: enabled) })
    }

    /// Asks before deleting or hiding, then runs `perform`.
    func postConfirm(_ item: Binding<PostConfirm?>, perform: @escaping (PostConfirm) -> Void) -> some View {
        confirmationDialog(item.wrappedValue?.title ?? "", isPresented: Binding(get: { item.wrappedValue != nil }, set: { if !$0 { item.wrappedValue = nil } }),
                           titleVisibility: .visible, presenting: item.wrappedValue) { confirm in
            Button(confirm.action, role: .destructive) { Haptics.tap(); perform(confirm) }
            Button(L10n.text("cancel"), role: .cancel) {}
        } message: { confirm in
            if let message = confirm.message { Text(message) }
        }
    }

    /// Shows the store's short line (a failed vote, "Thanks. We'll take a look.") near the top for a
    /// few seconds, and reads it to VoiceOver.
    func requestsNotice(_ store: RequestsStore, theme: ChatTheme) -> some View {
        modifier(NoticeModifier(store: store, theme: theme))
    }
}

private struct NoticeModifier: ViewModifier {
    @ObservedObject var store: RequestsStore
    let theme: ChatTheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    func body(content: Content) -> some View {
        content
            .overlay(alignment: .top) {
                if let notice = store.notice {
                    HStack(spacing: 8) {
                        Image(systemName: notice.isError ? "exclamationmark.circle.fill" : "checkmark.circle.fill")
                            .foregroundStyle(notice.isError ? Color.red : Color.green)
                        Text(notice.text).font(.subheadline.weight(.medium)).foregroundStyle(.primary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    .padding(.horizontal, 14)
                    .padding(.vertical, 10)
                    .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                    .overlay(RoundedRectangle(cornerRadius: 16, style: .continuous).strokeBorder(theme.hairline))
                    .shadow(color: .black.opacity(0.12), radius: 12, y: 4)
                    .padding(.horizontal, 16)
                    .padding(.top, 8)
                    .transition(reduceMotion ? .opacity : .move(edge: .top).combined(with: .opacity))
                    .id(notice.id)
                    .onTapGesture { store.notice = nil }
                    .accessibilityAddTraits(.isStaticText)
                }
            }
            .animation(.hbSnappy, value: store.notice)
            .task(id: store.notice?.id) {
                guard let notice = store.notice else { return }
                UIAccessibility.post(notification: .announcement, argument: notice.text)
                try? await Task.sleep(nanoseconds: 3_500_000_000)
                if !Task.isCancelled, store.notice?.id == notice.id { store.notice = nil }
            }
    }
}

/// Grey bars where rows will be, at the rows' own size, while the first page loads.
struct RequestRowSkeleton: View {
    let theme: ChatTheme

    var body: some View {
        HStack(alignment: .top, spacing: 12) {
            VStack(alignment: .leading, spacing: 8) {
                RoundedRectangle(cornerRadius: 5).fill(theme.card).frame(width: 190, height: 16)
                RoundedRectangle(cornerRadius: 5).fill(theme.card).frame(height: 12)
                RoundedRectangle(cornerRadius: 5).fill(theme.card).frame(width: 84, height: 20)
            }
            Spacer(minLength: 0)
            RoundedRectangle(cornerRadius: 12, style: .continuous).fill(theme.card).frame(width: 52, height: 50)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 14)
        .accessibilityHidden(true)
    }
}

/// One prompt per composer. No choice survives the submission that asked for it.
@MainActor
final class ModerationPrompt: ObservableObject {
    @Published var presented = false
    private(set) var provider = ""
    private var pending: CheckedContinuation<RequestsStore.Review, Never>?

    func ask(_ offer: RequestsConfig.Moderation) async -> RequestsStore.Review {
        guard !Task.isCancelled, pending == nil else { return .cancel }
        return await withCheckedContinuation { answer in
            pending = answer
            provider = offer.provider
            presented = true
        }
    }

    func finish(_ choice: RequestsStore.Review) {
        let answer = pending
        pending = nil
        presented = false
        answer?.resume(returning: choice)
    }
}

extension View {
    @MainActor
    func moderationAlert(_ prompt: ModerationPrompt) -> some View {
        alert(L10n.text("moderationTitle"), isPresented: Binding(
            get: { prompt.presented }, set: { prompt.presented = $0 }
        )) {
            Button(L10n.text("moderationShare")) { prompt.finish(.share) }
            Button(L10n.text("moderationManual")) { prompt.finish(.manual) }
            Button(L10n.text("cancel"), role: .cancel) { prompt.finish(.cancel) }
        } message: {
            Text(verbatim: L10n.text("moderationMessage", ["provider": prompt.provider]))
        }
        .onDisappear { prompt.finish(.cancel) }
    }
}
