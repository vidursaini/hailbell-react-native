import SwiftUI

/// The sheet for a new request: a title and optional details. While the title is typed it offers up
/// to three requests that already say the same, each with "Vote for this instead".
struct NewRequestView: View {
    @ObservedObject var store: RequestsStore
    @ObservedObject var chat: ChatModel
    /// Open this request on the board (after voting for an existing one instead).
    var onOpen: (String) -> Void = { _ in }

    @State private var title = ""
    @State private var details = ""
    @State private var similar: [FeatureRequest] = []
    @State private var sending = false
    @State private var error: String?
    @FocusState private var focus: Field?
    @Environment(\.dismiss) private var dismiss
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private enum Field { case title, details }

    private var canSend: Bool { !sending && !title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    var body: some View {
        let theme = ChatTheme(chat.appearance, dark: scheme == .dark)
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    form(theme)
                    if let error {
                        Text(error).font(.footnote).foregroundStyle(.red)
                            .fixedSize(horizontal: false, vertical: true)
                            .padding(.horizontal, 4)
                            .transition(.opacity)
                    }
                    if !similar.isEmpty { suggestions(theme) }
                }
                .padding(16)
                .animation(reduceMotion ? .easeOut(duration: 0.15) : .hbSmooth, value: similar.map(\.id))
                .animation(.easeOut(duration: 0.15), value: error)
            }
            .scrollDismissesKeyboard(.interactively)
            .background(theme.surface.ignoresSafeArea())
            .navigationTitle(L10n.text("newRequest"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(L10n.text("cancel")) { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    // The word and the spinner share one slot, so the bar doesn't shift while it sends.
                    Button(action: send) {
                        ZStack {
                            Text(L10n.text("send")).fontWeight(.semibold).opacity(sending ? 0 : 1)
                            if sending { ProgressView() }
                        }
                    }
                    .disabled(!canSend)
                }
            }
        }
        .tint(theme.accent)
        .interactiveDismissDisabled(sending)
        .onAppear { focus = .title }
        // Look for the same idea once the typing pauses.
        .task(id: title) {
            let q = title.trimmingCharacters(in: .whitespacesAndNewlines)
            guard q.count >= 3 else { similar = []; return }
            try? await Task.sleep(nanoseconds: 450_000_000)
            guard !Task.isCancelled else { return }
            let found = await store.similar(to: q)
            if !Task.isCancelled { similar = found }
        }
    }

    private func form(_ theme: ChatTheme) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            TextField(L10n.text("requestTitlePrompt"), text: $title, axis: .vertical)
                .font(.body.weight(.semibold))
                .lineLimit(1...3)
                .focused($focus, equals: .title)
                .submitLabel(.next)
                .padding(16)
                .onChange(of: title) { value in
                    // Return moves on to the details instead of adding a line to the title.
                    if value.contains("\n") {
                        title = value.replacingOccurrences(of: "\n", with: " ")
                        focus = .details
                    } else if value.count > RequestsLimits.title {
                        title = String(value.prefix(RequestsLimits.title))
                    }
                    if error != nil { error = nil }
                }
            Rectangle().fill(theme.hairline).frame(height: 1).padding(.leading, 16)
            TextField(L10n.text("requestBodyPrompt"), text: $details, axis: .vertical)
                .font(.body)
                .lineLimit(5...12)
                .focused($focus, equals: .details)
                .padding(16)
                .onChange(of: details) { value in
                    if value.count > RequestsLimits.body { details = String(value.prefix(RequestsLimits.body)) }
                }
        }
        .background(theme.card, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
    }

    private func suggestions(_ theme: ChatTheme) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(L10n.text("similarTitle"))
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(.secondary)
                .padding(.horizontal, 4)
            VStack(alignment: .leading, spacing: 0) {
                ForEach(Array(similar.enumerated()), id: \.element.id) { index, r in
                    if index > 0 { Rectangle().fill(theme.hairline).frame(height: 1).padding(.leading, 16) }
                    VStack(alignment: .leading, spacing: 8) {
                        Text(verbatim: r.title).font(.subheadline.weight(.semibold)).lineLimit(2)
                            .fixedSize(horizontal: false, vertical: true)
                        ViewThatFits(in: .horizontal) {
                            HStack(spacing: 10) { suggestionMeta(r, theme) }
                            VStack(alignment: .leading, spacing: 8) { suggestionMeta(r, theme) }
                        }
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 12)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .transition(reduceMotion ? .opacity : .move(edge: .top).combined(with: .opacity))
                }
            }
            .background(theme.card, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
        }
    }

    @ViewBuilder
    private func suggestionMeta(_ r: FeatureRequest, _ theme: ChatTheme) -> some View {
        Text(RequestsFormat.votes(store.byId[r.id]?.votes ?? r.votes))
            .font(.caption.weight(.medium)).foregroundStyle(.secondary).monospacedDigit()
        Spacer(minLength: 0)
        Button {
            // Their idea is already there: add their vote to it and show it.
            if store.byId[r.id]?.voted != true { store.toggleVote(r.id) }
            dismiss()
            onOpen(r.id)
        } label: {
            Text(L10n.text("voteInstead"))
                .font(.footnote.weight(.semibold))
                .foregroundStyle(theme.accent)
                .padding(.horizontal, 12)
                .frame(minHeight: 32)
                .background(theme.accent.opacity(0.14), in: Capsule())
        }
        .buttonStyle(TapStyle())
    }

    private func send() {
        guard canSend else { return }
        sending = true
        error = nil
        Task {
            do {
                try await store.create(title: title.trimmingCharacters(in: .whitespacesAndNewlines),
                                       body: details.trimmingCharacters(in: .whitespacesAndNewlines))
                UINotificationFeedbackGenerator().notificationOccurred(.success)
                dismiss()
            } catch {
                self.error = error.localizedDescription
            }
            sending = false
        }
    }
}
