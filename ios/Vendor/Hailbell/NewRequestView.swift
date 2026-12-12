import SwiftUI

/// The sheet for a new request: a title and optional details. While the title is typed it offers up
/// to three requests that already say the same, each with "Vote for this instead". On a board that
/// shows names, a switch posts this one without the person's name.
struct NewRequestView: View {
    @ObservedObject var store: RequestsStore
    @ObservedObject var chat: ChatModel
    /// The name this request would show. Nil hides the "Post anonymously" switch: the board
    /// shows no names, or this person has none.
    var postAs: String?
    /// The picture it would show before that name, or nil for none.
    var postAsPhoto: String?
    /// The same name, asked for as the request is posted. It waits while the name is not known
    /// yet (the session for whoever is here has not answered), so a post never goes without it.
    var postName: (() async throws -> String?)?
    /// Open this request on the board (after voting for an existing one instead).
    var onOpen: (String) -> Void

    /// Starts as the person last left it on this phone.
    @State private var anonymous: Bool
    @State private var title = ""
    @State private var details = ""
    @State private var similar: [FeatureRequest] = []
    @StateObject private var review = ModerationPrompt()
    @State private var sending = false
    /// The post on its way, so Cancel can stop one that is still waiting for the name.
    @State private var posting: Task<Void, Never>?
    @State private var error: String?
    @FocusState private var focus: Field?
    @Environment(\.dismiss) private var dismiss
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private enum Field { case title, details }

    init(store: RequestsStore, chat: ChatModel, postAs: String? = nil, postAsPhoto: String? = nil,
         postName: (() async throws -> String?)? = nil, onOpen: @escaping (String) -> Void = { _ in }) {
        self.store = store
        self.chat = chat
        self.postAs = postAs
        self.postAsPhoto = postAsPhoto
        self.postName = postName
        self.onOpen = onOpen
        _anonymous = State(initialValue: store.postAnonymously)
    }

    private var canSend: Bool { !sending && !title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    var body: some View {
        let theme = ChatTheme(chat.appearance, dark: scheme == .dark)
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    form(theme)
                    if let postAs { nameChoice(postAs, theme) }
                    if let error {
                        Text(error).font(.footnote).foregroundStyle(.red)
                            .fixedSize(horizontal: false, vertical: true)
                            .padding(.horizontal, 4)
                            .transition(.opacity)
                    }
                    if !similar.isEmpty { suggestions(theme) }
                }
                // Keep the visible draft identical to the post awaiting the session or consent.
                .disabled(sending)
                .padding(16)
                .animation(reduceMotion ? .easeOut(duration: 0.15) : .hbSmooth, value: similar.map(\.id))
                .animation(.easeOut(duration: 0.15), value: error)
            }
            .scrollDismissesKeyboard(.interactively)
            .hailbellBackdrop(theme)
            .navigationTitle(L10n.text("newRequest"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(L10n.text("cancel")) { Haptics.tap(); posting?.cancel(); dismiss() }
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
        .moderationAlert(review)
        .interactiveDismissDisabled(sending)
        .onDisappear { posting?.cancel() }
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

    /// "Post anonymously", and under it what that means for this request.
    private func nameChoice(_ name: String, _ theme: ChatTheme) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Toggle(L10n.text("postAnonymously"), isOn: Binding(get: { anonymous }, set: { on in
                anonymous = on
                // Kept for the next request, sent or not.
                store.postAnonymously = on
                Haptics.selection()
            }))
            .tint(theme.accent)
            .padding(.horizontal, 16)
            .padding(.vertical, 10)
            .background(theme.card, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
            HStack(spacing: 6) {
                // The picture goes with the name: hidden with it when the switch is on.
                if !anonymous { AuthorPhoto(url: postAsPhoto, theme: theme) }
                Text(anonymous ? L10n.text("postNameHidden") : L10n.text("postShownAs", ["name": name]))
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .padding(.horizontal, 16)
            .accessibilityElement(children: .combine)
        }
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
            Haptics.tap()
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
        Haptics.tap()
        sending = true
        error = nil
        let shown = postAs
        posting = Task {
            do {
                // The store gives the success or the error haptic when the server answers.
                try await Self.post(title: title.trimmingCharacters(in: .whitespacesAndNewlines),
                                    details: details.trimmingCharacters(in: .whitespacesAndNewlines),
                                    anonymous: anonymous, name: postName ?? { shown }, store: store, ask: review.ask)
                dismiss()
            } catch is CancellationError {
                // Cancelling the alert keeps the draft.
            } catch {
                self.error = error.localizedDescription
            }
            sending = false
        }
    }

    /// Posts the request. `anonymous` is the switch as the person left it, on this form or an
    /// earlier one; it is sent only when a name would otherwise show. `name` answers once that is
    /// known, so a switch left on is never dropped because the session had not answered yet.
    @MainActor
    static func post(title: String, details: String, anonymous: Bool, name: () async throws -> String?,
                     store: RequestsStore, ask: RequestsStore.Ask? = nil) async throws {
        let shown: String?
        do {
            // With no connection to the server at all, say so now instead of waiting for a name.
            guard store.canAsk else { throw APIError(status: 0, message: L10n.text("requestsOffline")) }
            shown = try await name()
        } catch {
            Haptics.error()
            throw error
        }
        try Task.checkCancellation()
        try await store.create(title: title, body: details, anonymous: shown != nil && anonymous, ask: ask)
    }
}
