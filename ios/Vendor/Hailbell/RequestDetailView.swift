import SwiftUI

/// One request: its card with the full text, status and vote button, then the comments, with the
/// field for a new comment pinned above the keyboard.
struct RequestDetailView: View {
    /// The id it was opened with. The server may answer with the request this one was merged into.
    let id: String
    @ObservedObject var store: RequestsStore
    @ObservedObject var chat: ChatModel
    /// Takes this screen down once its request is deleted or its author hidden. The board does it
    /// itself, so that leaving this way gives no back tap: nobody pressed back.
    var onGone: (() -> Void)?

    @State private var draft = ""
    /// This view, to the store: what it shows loads again after `Hailbell.reset()`.
    @State private var viewer = UUID()
    @State private var replyingTo: RequestComment?
    @StateObject private var review = ModerationPrompt()
    @State private var sending = false
    @State private var sendError: String?
    @State private var confirm: PostConfirm?
    @FocusState private var composing: Bool
    @Environment(\.colorScheme) private var scheme
    @Environment(\.dismiss) private var dismiss
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private var requestId: String { store.resolved(id) }

    var body: some View {
        let theme = ChatTheme(chat.appearance, dark: scheme == .dark)
        let state = store.detail(id)
        let request = store.byId[requestId]
        ScrollViewReader { proxy in
            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    if let request {
                        card(request, theme)
                        commentsSection(request, state, theme)
                    } else if state.gone {
                        EmptyNote(symbol: "tray", title: L10n.text("requestGone"), theme: theme)
                    } else if state.failed != nil {
                        EmptyNote(symbol: "wifi.slash", title: L10n.text("requestsOffline"), theme: theme,
                                  button: L10n.text("retry")) { Task { await store.loadDetail(id) } }
                    } else {
                        loadingCard(theme)
                    }
                    Color.clear.frame(height: 1).id(Self.bottom)
                }
                .padding(.horizontal, 16)
                .padding(.top, 12)
                .padding(.bottom, 12)
            }
            .scrollDismissesKeyboard(.interactively)
            .refreshable {
                // Pulled down to refresh: pictures that did not load get another try too.
                PhotoLoader.shared.retry()
                await store.loadDetail(id)
            }
            .onChange(of: state.comments.count) { _ in
                // A comment I just sent: bring it into view.
                guard sending || composing else { return }
                withAnimation(reduceMotion ? nil : .hbSmooth) { proxy.scrollTo(Self.bottom, anchor: .bottom) }
            }
            .safeAreaInset(edge: .bottom, spacing: 0) {
                if request != nil { composer(theme) }
            }
        }
        .hailbellBackdrop(theme)
        .requestsNotice(store, theme: theme)
        .navigationTitle("")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                if let request {
                    Menu {
                        PostMenuItems(mine: request.mine, team: request.team,
                                      onReport: { Task { await store.report(.request(request.id)) } },
                                      onHide: { confirm = PostConfirm(kind: .hide, target: .request(request.id)) },
                                      onDelete: { confirm = PostConfirm(kind: .delete, target: .request(request.id)) })
                    } label: {
                        Image(systemName: "ellipsis")
                    }
                    .menuHaptic()
                    .accessibilityLabel(L10n.text("more"))
                }
            }
        }
        .moderationAlert(review)
        .postConfirm($confirm) { c in perform(c) }
        .tint(theme.accent)
        .task(id: id) {
            store.watch(detail: id, by: viewer)
            await store.loadDetail(id)
        }
        .onDisappear { store.unwatch(viewer) }
    }

    private static let bottom = "hailbell-request-bottom"

    private func perform(_ c: PostConfirm) {
        Task {
            let done: Bool
            if c.kind == .delete { done = await store.delete(c.target, in: requestId) } else { done = await store.hideAuthor(of: c.target, in: requestId) }
            // The request itself went: nothing left to show here.
            if done, case .request = c.target {
                if let onGone { onGone() } else { dismiss() }
            }
        }
    }

    // MARK: the request

    private func card(_ r: FeatureRequest, _ theme: ChatTheme) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(verbatim: r.title)
                .font(.title3.weight(.bold))
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityAddTraits(.isHeader)
            if !r.body.isEmpty {
                Text(verbatim: r.body)
                    .font(.body)
                    .foregroundStyle(.primary.opacity(0.85))
                    .fixedSize(horizontal: false, vertical: true)
                    .textSelection(.enabled)
            }
            byline(r.author, date: r.date, theme)
            if r.pending { PendingNote() }
            ViewThatFits(in: .horizontal) {
                HStack {
                    StatusChip(status: r.status)
                    Spacer(minLength: 12)
                    VoteButton(votes: r.votes, voted: r.voted, theme: theme) { store.toggleVote(r.id) }
                }
                VStack(alignment: .leading, spacing: 12) {
                    StatusChip(status: r.status)
                    VoteButton(votes: r.votes, voted: r.voted, theme: theme) { store.toggleVote(r.id) }
                }
            }
            .padding(.top, 4)
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(theme.card, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
    }

    /// Who wrote it and how long ago, in one quiet line.
    private func byline(_ author: RequestAuthor, date: Date, _ theme: ChatTheme) -> some View {
        HStack(spacing: 6) {
            AuthorPhoto(url: author.photo, theme: theme)
            Text(verbatim: author.displayName(appName: chat.appName)).lineLimit(1)
            if author.team { TeamBadge(theme: theme) }
            Text(verbatim: "·").accessibilityHidden(true)
            Text(RequestsFormat.age(date)).lineLimit(1)
        }
        .font(.footnote)
        .foregroundStyle(.secondary)
        .accessibilityElement(children: .combine)
    }

    private func loadingCard(_ theme: ChatTheme) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            RoundedRectangle(cornerRadius: 6).fill(theme.hairline).frame(width: 220, height: 20)
            RoundedRectangle(cornerRadius: 5).fill(theme.hairline).frame(height: 14)
            RoundedRectangle(cornerRadius: 5).fill(theme.hairline).frame(height: 14)
            RoundedRectangle(cornerRadius: 5).fill(theme.hairline).frame(width: 160, height: 14)
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(theme.card, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
        .accessibilityHidden(true)
    }

    // MARK: comments

    @ViewBuilder
    private func commentsSection(_ r: FeatureRequest, _ state: RequestsStore.DetailState, _ theme: ChatTheme) -> some View {
        let threads = CommentThread.build(state.comments)
        VStack(alignment: .leading, spacing: 10) {
            Text(L10n.text("comments"))
                .font(.headline)
                .padding(.horizontal, 4)
                .accessibilityAddTraits(.isHeader)
            if threads.isEmpty {
                Group {
                    if state.loaded {
                        Text(L10n.text("noComments")).font(.subheadline).foregroundStyle(.secondary)
                    } else if state.failed != nil {
                        Button(L10n.text("retry")) { Haptics.tap(); Task { await store.loadDetail(id) } }.font(.subheadline.weight(.medium))
                    } else {
                        ProgressView()
                    }
                }
                .frame(maxWidth: .infinity, alignment: .center)
                .padding(.vertical, 20)
                .background(theme.card, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
            } else {
                VStack(alignment: .leading, spacing: 0) {
                    ForEach(Array(threads.enumerated()), id: \.element.id) { index, thread in
                        if index > 0 { Rectangle().fill(theme.hairline).frame(height: 1).padding(.leading, 16) }
                        commentRow(thread.comment, theme)
                        ForEach(thread.replies) { reply in
                            commentRow(reply, theme)
                                .padding(.leading, 20)
                                .overlay(alignment: .leading) {
                                    // The line that ties a reply to the comment above it.
                                    Capsule().fill(theme.hairline).frame(width: 2).padding(.leading, 18).padding(.vertical, 8)
                                }
                        }
                    }
                }
                .background(theme.card, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
                .animation(.hbSmooth, value: state.comments.map(\.id))
            }
        }
    }

    private func commentRow(_ c: RequestComment, _ theme: ChatTheme) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(alignment: .firstTextBaseline, spacing: 6) {
                AuthorPhoto(url: c.author.photo, theme: theme).centredOnText(.subheadline)
                Text(verbatim: c.author.displayName(appName: chat.appName))
                    .font(.subheadline.weight(.semibold))
                    .lineLimit(1)
                if c.author.team { TeamBadge(theme: theme) }
                Spacer(minLength: 8)
                Text(RequestsFormat.age(c.date)).font(.caption).foregroundStyle(.secondary).lineLimit(1)
                Menu {
                    commentMenu(c)
                } label: {
                    Image(systemName: "ellipsis")
                        .font(.footnote.weight(.semibold))
                        .foregroundStyle(.secondary)
                        .frame(width: 32, height: 24)
                        .contentShape(Rectangle())
                }
                .menuHaptic()
                .accessibilityLabel(L10n.text("more"))
            }
            Text(verbatim: c.body)
                .font(.subheadline)
                .fixedSize(horizontal: false, vertical: true)
            HStack(spacing: 12) {
                Button(L10n.text("reply")) {
                    Haptics.tap()
                    replyingTo = c
                    composing = true
                }
                .font(.footnote.weight(.semibold))
                .buttonStyle(TapStyle())
                if c.pending { PendingNote() }
            }
            .padding(.top, 2)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .contentShape(Rectangle())
        .contextMenu { commentMenu(c) }
        .transition(reduceMotion ? .opacity : .move(edge: .bottom).combined(with: .opacity))
    }

    @ViewBuilder
    private func commentMenu(_ c: RequestComment) -> some View {
        PostMenuItems(mine: c.author.you, team: c.author.team,
                      onReport: { Task { await store.report(.comment(c.id)) } },
                      onHide: { confirm = PostConfirm(kind: .hide, target: .comment(c.id)) },
                      onDelete: { confirm = PostConfirm(kind: .delete, target: .comment(c.id)) })
    }

    // MARK: the field

    private var canSend: Bool { !sending && !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    private func composer(_ theme: ChatTheme) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            if let sendError {
                Text(sendError).font(.footnote).foregroundStyle(.red)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, 4)
                    .transition(.opacity)
            }
            if let replyingTo {
                HStack(spacing: 8) {
                    Capsule().fill(theme.accent).frame(width: 3, height: 18)
                    Text(L10n.text("replyingTo", ["name": replyingTo.author.displayName(appName: chat.appName)]))
                        .font(.footnote.weight(.semibold)).foregroundStyle(theme.accent).lineLimit(1)
                    Spacer(minLength: 0)
                    Button { Haptics.tap(); self.replyingTo = nil } label: {
                        Image(systemName: "xmark").font(.system(size: 11, weight: .bold))
                            .foregroundStyle(.secondary)
                            .frame(width: 24, height: 24)
                            .background(Color.primary.opacity(0.08), in: Circle())
                            .frame(width: 44, height: 32)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(L10n.text("cancelReply"))
                }
                .padding(.leading, 4)
                .transition(reduceMotion ? .opacity : .move(edge: .bottom).combined(with: .opacity))
            }
            HStack(alignment: .bottom, spacing: 6) {
                TextField(L10n.text("addComment"), text: $draft, axis: .vertical)
                    .font(.body)
                    .lineLimit(1...5)
                    .focused($composing)
                    .padding(.vertical, 8)
                    .frame(minHeight: 36)
                    .onChange(of: draft) { value in
                        if value.count > RequestsLimits.comment { draft = String(value.prefix(RequestsLimits.comment)) }
                        if sendError != nil { sendError = nil }
                    }
                // Like the chat's field: on glass the send button only shows once there is something to send.
                if canSend || sending || !theme.glass {
                Button(action: send) {
                    ZStack {
                        Image(systemName: "arrow.up").font(.system(size: 14, weight: .bold))
                            .foregroundStyle(canSend ? theme.onAccent : Color.secondary)
                            .opacity(sending ? 0 : 1)
                        if sending { ProgressView().controlSize(.small).tint(theme.onAccent) }
                    }
                    .frame(width: 28, height: 28)
                }
                .glassSendButton(theme, enabled: canSend || sending)
                .disabled(!canSend)
                .accessibilityLabel(L10n.text("send"))
                .padding(.bottom, 4)
                .transition(.scale.combined(with: .opacity))
                }
            }
            .padding(.leading, 12)
            .padding(.trailing, canSend || sending || !theme.glass ? 4 : 12)
            .animation(.easeOut(duration: 0.15), value: canSend)
            .glassField(theme, focused: composing)
        }
        .padding(.horizontal, theme.glass ? 16 : 12)
        .padding(.top, 8)
        .padding(.bottom, theme.glass ? 4 : 8)
        // On glass the comments scroll under the field; they fade out behind it so its words stay readable.
        .background {
            if Hailbell.supportBackground != nil || theme.gradient != nil {
                // The same fade, of this strip's own part of the screen's gradient.
                SurfaceBand(theme: theme)
                    .mask { LinearGradient(colors: theme.glass ? [.clear, .black.opacity(0.94), .black] : [.black, .black], startPoint: .top, endPoint: .bottom) }
                    .ignoresSafeArea(edges: .bottom)
            } else if theme.glass {
                LinearGradient(colors: [theme.surface.opacity(0), theme.surface.opacity(0.94), theme.surface], startPoint: .top, endPoint: .bottom)
                    .ignoresSafeArea(edges: .bottom)
            } else {
                theme.surface
            }
        }
        .animation(reduceMotion ? .easeOut(duration: 0.15) : .hbSnappy, value: replyingTo?.id)
        .animation(.easeOut(duration: 0.15), value: sendError)
    }

    private func send() {
        let text = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty, !sending else { return }
        Haptics.tap()
        sending = true
        sendError = nil
        let parent = replyingTo
        Task {
            do {
                try await store.addComment(to: requestId, body: text, replyingTo: parent, ask: review.ask)
                draft = ""
                replyingTo = nil
            } catch is CancellationError {
                // Keep the draft and reply target.
            } catch {
                // The text stays in the field, so nothing typed is lost.
                sendError = error.localizedDescription
            }
            sending = false
        }
    }
}
