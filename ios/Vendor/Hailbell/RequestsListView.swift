import Combine
import SwiftUI

/// Where the board can go. Pushed with `navigationDestination(isPresented:)`, which works in any
/// NavigationStack: the SDK's own, or a host app's whatever type its path holds.
enum RequestsRoute: Hashable {
    case detail(String)
    case chat
}

/// Lets `Hailbell.open` move a board that is already on screen.
@MainActor
final class RequestsNavigator: ObservableObject {
    /// A screen the board should show now. The board clears it once it has.
    @Published var pending: RequestsRoute?
    /// Counts requests to go back to the first screen.
    @Published var popToRoot = 0

    /// `open` was called with the screen already up. It keeps the plan it opened with (`current`)
    /// and only moves: to a request, to the chat, or back to its first screen.
    func go(to wanted: RequestsLaunch, from current: RequestsLaunch) {
        if let id = wanted.requestId {
            listInstead = nil
            pending = .detail(id)
        } else if wanted.root != current.root, wanted.root == .chat, current.chatButton {
            pending = .chat
        } else if wanted.root != current.root, wanted.root == .board, current.requestsButton {
            pending = nil
            showBoard += 1
        } else {
            pending = nil
            popToRoot += 1
        }
    }

    /// Counts requests to show the board from a chat that is the first screen.
    @Published var showBoard = 0
    /// A request a push opened that the server says is gone: its screen closes (or never opens) and
    /// the list shows instead. It stays until the next request is asked for.
    @Published var listInstead: String?
}

/// The Requests list: search, the Open and Done tabs, the sort menu, the rows, and the buttons for a
/// new request and for the chat.
struct RequestsBoard: View {
    @ObservedObject var store: RequestsStore
    @ObservedObject var chat: ChatModel
    @ObservedObject var hailbell: Hailbell
    /// The owner's word for "Requests".
    var label: String?
    /// The floating button that opens the chat.
    var chatButton = true
    /// One request to open on top straight away.
    var initialRequestId: String?
    var navigator: RequestsNavigator?

    @State private var key = RequestsListKey()
    /// This view, to the store: what it shows loads again after `Hailbell.reset()`.
    @State private var viewer = UUID()
    @State private var search = ""
    @State private var route: RequestsRoute = .chat
    @State private var routeShown = false
    @State private var composing = false
    @State private var confirm: PostConfirm?
    @State private var openedInitial = false
    /// The screen that replaces the one that is up, once that one has left.
    @State private var queued: RequestsRoute?
    /// The pushed screen is being taken down by the board itself, not by the back button: no tap.
    @State private var quietPop = false
    @FocusState private var searching: Bool
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        let theme = ChatTheme(chat.appearance, dark: scheme == .dark)
        let state = store.state(key)
        let rows = store.requests(key)
        VStack(spacing: 0) {
            controls(theme)
            ScrollView {
                LazyVStack(spacing: 0) {
                    if state.failed != nil, !rows.isEmpty { savedCopyNote }
                    if rows.isEmpty {
                        placeholder(state, theme)
                    } else {
                        ForEach(rows) { r in
                            RequestRow(request: r, theme: theme, open: { show(.detail(r.id)) }, vote: { store.toggleVote(r.id) })
                                .contextMenu { menu(for: r) }
                                .transition(reduceMotion ? .opacity : .move(edge: .top).combined(with: .opacity))
                            Rectangle().fill(theme.hairline).frame(height: 1).padding(.leading, 16)
                        }
                        if state.next != nil {
                            ProgressView().padding(.vertical, 20).frame(maxWidth: .infinity)
                                .onAppear { Task { await store.loadMore(key) } }
                        }
                    }
                }
                .animation(.hbSmooth, value: rows.map(\.id))
                // Room for the floating chat button under the last row.
                .padding(.bottom, chatButton ? 88 : 16)
            }
            .scrollDismissesKeyboard(.immediately)
            .refreshable { await store.load(key) }
        }
        .hailbellBackdrop(theme)
        .overlay(alignment: .bottomTrailing) {
            if chatButton { chatFab(theme) }
        }
        .requestsNotice(store, theme: theme)
        .navigationTitle(RequestsConfig.title(label))
        .navigationBarTitleDisplayMode(.inline)
        // In the app's own NavigationStack the bar is the app's: its title takes the board's look.
        .toolbarColorScheme(scheme, for: .navigationBar)
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Button { Haptics.tap(); composing = true } label: { Image(systemName: "plus").fontWeight(.semibold) }
                    .accessibilityLabel(L10n.text("newRequest"))
            }
        }
        .navigationDestination(isPresented: $routeShown) { destination }
        .sheet(isPresented: $composing) {
            NewRequestView(store: store, chat: chat, postAs: hailbell.requestsConfig?.postAs,
                           postAsPhoto: hailbell.requestsConfig?.postAsPhoto,
                           postName: { try await hailbell.postName() }, onOpen: { id in show(.detail(id)) })
                // The board's look, read here: a sheet would otherwise take the window's.
                .hailbellSheetLook(scheme)
        }
        .postConfirm($confirm) { c in
            Task {
                guard case .request(let id) = c.target else { return }
                if c.kind == .delete { await store.delete(c.target, in: id) } else { await store.hideAuthor(of: c.target, in: id) }
            }
        }
        .tint(theme.accent)
        // Back from a request or the chat, by the bar's button or a swipe.
        .onChange(of: routeShown) { shown in
            guard !shown else { return }
            if quietPop { quietPop = false } else { Haptics.tap() }
        }
        .onChange(of: key.tab) { _ in Haptics.selection() }
        .onChange(of: key.sort) { _ in Haptics.selection() }
        // What is typed settles for a moment before it is searched.
        .task(id: search) {
            let q = search.trimmingCharacters(in: .whitespacesAndNewlines)
            guard q != key.query else { return }
            try? await Task.sleep(nanoseconds: 350_000_000)
            if !Task.isCancelled { key.query = q }
        }
        .task(id: key) {
            store.watch(key, by: viewer)
            await store.load(key)
        }
        .onDisappear { store.unwatch(viewer) }
        .onAppear {
            guard !openedInitial else { return }
            openedInitial = true
            if let id = initialRequestId { show(.detail(id)) }
        }
        .onReceive(navigator?.$pending.eraseToAnyPublisher() ?? Empty().eraseToAnyPublisher()) { wanted in
            guard let wanted else { return }
            navigator?.pending = nil
            composing = false
            show(wanted)
        }
        .onReceive(navigator?.$popToRoot.dropFirst().eraseToAnyPublisher() ?? Empty().eraseToAnyPublisher()) { _ in
            composing = false
            queued = nil
            pop()
        }
        .onReceive(navigator?.$listInstead.eraseToAnyPublisher() ?? Empty().eraseToAnyPublisher()) { gone in
            guard let gone else { return }
            if queued == .detail(gone) { queued = nil }
            if routeShown, route == .detail(gone) { pop() }
        }
    }

    @ViewBuilder
    private var destination: some View {
        switch route {
        case .detail(let id):
            // Deleted, or its author hidden, from its own screen: it leaves without the back tap.
            RequestDetailView(id: id, store: store, chat: chat, onGone: { pop() })
        case .chat:
            BoardChat(model: chat)
        }
    }

    /// Pushes a screen. With another one already pushed it swaps on the next turn of the run loop,
    /// since a stack can't change what one binding shows while it is up.
    private func show(_ next: RequestsRoute) {
        // A push opened it and the server has since said it is gone: the list stays.
        if case .detail(let id) = next, navigator?.listInstead == id { return }
        if routeShown, route != next {
            pop()
            queued = next
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.6) {
                guard let next = queued else { return }
                queued = nil
                route = next
                routeShown = true
            }
            return
        }
        queued = nil
        route = next
        routeShown = true
    }

    /// Takes the pushed screen down without the tap a back button gives.
    private func pop() {
        if routeShown { quietPop = true }
        routeShown = false
    }

    // MARK: pieces

    private func controls(_ theme: ChatTheme) -> some View {
        VStack(spacing: 10) {
            HStack(spacing: 8) {
                Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
                TextField(RequestsConfig.searchPrompt(label), text: $search)
                    .focused($searching)
                    .submitLabel(.search)
                    .autocorrectionDisabled()
                if !search.isEmpty {
                    Button { Haptics.tap(); search = "" } label: {
                        Image(systemName: "xmark.circle.fill").foregroundStyle(.secondary)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(L10n.text("cancel"))
                }
            }
            .padding(.horizontal, 12)
            .frame(minHeight: 40)
            .background(theme.card, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
            .contentShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
            .onTapGesture { searching = true }

            ViewThatFits(in: .horizontal) {
                HStack(spacing: 12) {
                    tabs
                    sortMenu(theme)
                }
                // Large text: the sort menu takes its own line rather than squeezing the tabs.
                VStack(alignment: .trailing, spacing: 8) {
                    tabs
                    sortMenu(theme)
                }
            }
        }
        .padding(.horizontal, 16)
        .padding(.top, 8)
        .padding(.bottom, 10)
        .background(SurfaceBand(theme: theme))
        .overlay(alignment: .bottom) { Rectangle().fill(theme.hairline).frame(height: 1) }
    }

    private var tabs: some View {
        Picker("", selection: $key.tab) {
            ForEach(RequestsTab.allCases, id: \.self) { tab in
                Text(tabTitle(tab)).tag(tab)
            }
        }
        .pickerStyle(.segmented)
        .labelsHidden()
    }

    /// "Open (74)", or just "Open" until the server has said how many.
    private func tabTitle(_ tab: RequestsTab) -> String {
        let name = L10n.text(tab == .open ? "tabOpen" : "tabDone")
        guard let counts = store.counts else { return name }
        return L10n.text("tabCount", ["name": name, "n": RequestsFormat.count(counts[tab])])
    }

    private func sortMenu(_ theme: ChatTheme) -> some View {
        Menu {
            Picker(L10n.text("sortBy"), selection: $key.sort) {
                ForEach(RequestsSort.allCases, id: \.self) { sort in
                    Text(L10n.text(sort.labelKey)).tag(sort)
                }
            }
        } label: {
            HStack(spacing: 4) {
                Text(L10n.text(key.sort.labelKey)).lineLimit(1)
                Image(systemName: "chevron.up.chevron.down").imageScale(.small)
            }
            .font(.subheadline.weight(.medium))
            .foregroundStyle(theme.accent)
            .padding(.vertical, 6)
            .contentShape(Rectangle())
        }
        .fixedSize()
        .menuHaptic()
        .accessibilityLabel(L10n.text("sortBy"))
        .accessibilityValue(L10n.text(key.sort.labelKey))
    }

    private var savedCopyNote: some View {
        HStack(spacing: 6) {
            Image(systemName: "wifi.slash").imageScale(.small)
            Text(L10n.text("showingSaved"))
        }
        .font(.footnote)
        .foregroundStyle(.secondary)
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.horizontal, 16)
        .padding(.vertical, 10)
    }

    /// What shows instead of rows: the loading bars, "no results", the empty board, or a retry.
    @ViewBuilder
    private func placeholder(_ state: RequestsStore.ListState, _ theme: ChatTheme) -> some View {
        if state.failed != nil {
            EmptyNote(symbol: "wifi.slash", title: L10n.text("requestsOffline"), theme: theme,
                      button: L10n.text("retry")) { Task { await store.load(key) } }
        } else if !state.loaded {
            ForEach(0..<6, id: \.self) { _ in
                RequestRowSkeleton(theme: theme)
                Rectangle().fill(theme.hairline).frame(height: 1).padding(.leading, 16)
            }
        } else if !key.query.isEmpty {
            EmptyNote(symbol: "magnifyingglass", title: L10n.text("noResults"), theme: theme)
        } else if key.tab == .done {
            EmptyNote(symbol: "checkmark.circle", title: L10n.text("emptyDone"), theme: theme)
        } else {
            EmptyNote(symbol: "lightbulb", title: L10n.text("emptyBoard"), theme: theme,
                      button: L10n.text("newRequest"), prominent: true) { composing = true }
        }
    }

    @ViewBuilder
    private func menu(for r: FeatureRequest) -> some View {
        PostMenuItems(mine: r.mine, team: r.team,
                      onReport: { Task { await store.report(.request(r.id)) } },
                      onHide: { confirm = PostConfirm(kind: .hide, target: .request(r.id)) },
                      onDelete: { confirm = PostConfirm(kind: .delete, target: .request(r.id)) })
    }

    /// The round button at the bottom corner that opens the private chat, with the unread count.
    private func chatFab(_ theme: ChatTheme) -> some View {
        Button { Haptics.tap(); show(.chat) } label: {
            Image(systemName: "bubble.left.and.bubble.right.fill")
                .font(.system(size: 21, weight: .semibold))
                .foregroundStyle(theme.onAccent)
                .frame(width: 56, height: 56)
                .background(theme.accent, in: Circle())
                .shadow(color: .black.opacity(scheme == .dark ? 0.4 : 0.18), radius: 10, y: 4)
                .overlay(alignment: .topTrailing) {
                    if hailbell.unreadCount > 0 {
                        Text(RequestsFormat.count(hailbell.unreadCount))
                            .font(.caption2.weight(.bold)).monospacedDigit()
                            .foregroundStyle(.white)
                            .padding(.horizontal, 5)
                            .frame(minWidth: 20, minHeight: 20)
                            .background(Color.red, in: Capsule())
                            .overlay(Capsule().stroke(theme.background, lineWidth: 2))
                            .offset(x: 4, y: -4)
                            .transition(.scale.combined(with: .opacity))
                    }
                }
        }
        .buttonStyle(TapStyle(scale: 0.93))
        .animation(.hbSnappy, value: hailbell.unreadCount)
        .padding(.trailing, 20)
        .padding(.bottom, 16)
        .accessibilityLabel(L10n.text("messageUs"))
        .accessibilityValue(hailbell.unreadCount > 0 ? String(hailbell.unreadCount) : "")
    }
}

/// One request in the list: its title, two lines of its text, its status and comments, and the vote box.
struct RequestRow: View {
    let request: FeatureRequest
    let theme: ChatTheme
    let open: () -> Void
    let vote: () -> Void

    var body: some View {
        HStack(alignment: .top, spacing: 12) {
            Button { Haptics.tap(); open() } label: {
                VStack(alignment: .leading, spacing: 6) {
                    Text(verbatim: request.title)
                        .font(.body.weight(.semibold))
                        .foregroundStyle(.primary)
                        .multilineTextAlignment(.leading)
                        .lineLimit(3)
                    if !request.body.isEmpty {
                        Text(verbatim: request.body)
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                            .multilineTextAlignment(.leading)
                            .lineLimit(2)
                    }
                    meta.padding(.top, 2)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.leading, 16)
                .padding(.vertical, 14)
                .contentShape(Rectangle())
            }
            .buttonStyle(RowPressStyle())

            VoteBox(votes: request.votes, voted: request.voted, theme: theme, action: vote)
                .padding(.trailing, 16)
                .padding(.top, 14)
        }
    }

    private var meta: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 10) { metaItems }
            VStack(alignment: .leading, spacing: 6) { metaItems }
        }
    }

    @ViewBuilder
    private var metaItems: some View {
        StatusChip(status: request.status)
        if request.comments > 0 {
            HStack(spacing: 4) {
                Image(systemName: "bubble.left.fill").imageScale(.small)
                Text(RequestsFormat.count(request.comments)).monospacedDigit()
            }
            .font(.caption.weight(.medium))
            .foregroundStyle(.secondary)
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(RequestsFormat.comments(request.comments))
        }
        if request.pending { PendingNote() }
    }
}

/// A symbol, a line and maybe a button, where a list has nothing to show.
struct EmptyNote: View {
    let symbol: String
    let title: String
    let theme: ChatTheme
    var button: String?
    var prominent = false
    var action: () -> Void = {}

    var body: some View {
        VStack(spacing: 14) {
            Image(systemName: symbol)
                .font(.system(size: 30, weight: .medium))
                .foregroundStyle(theme.accent)
                .frame(width: 64, height: 64)
                .background(theme.accent.opacity(0.12), in: Circle())
                .accessibilityHidden(true)
            Text(title).font(.headline).multilineTextAlignment(.center)
            if let button {
                Button { Haptics.tap(); action() } label: {
                    HStack(spacing: 6) {
                        if prominent { Image(systemName: "plus").font(.subheadline.weight(.bold)) }
                        Text(button).font(.subheadline.weight(.semibold))
                    }
                    .foregroundStyle(prominent ? theme.onAccent : theme.accent)
                    .padding(.horizontal, 18)
                    .frame(minHeight: 44)
                    .background(prominent ? theme.accent : theme.accent.opacity(0.14), in: Capsule())
                }
                .buttonStyle(TapStyle())
            }
        }
        .padding(.horizontal, 32)
        .padding(.top, 72)
        .padding(.bottom, 24)
        .frame(maxWidth: .infinity)
    }
}

/// The chat, pushed from the board: its own header with a back button, and words that say this part
/// is private.
struct BoardChat: View {
    @ObservedObject var model: ChatModel

    var body: some View {
        ChatView(model: model, chrome: ChatChrome(back: true, teamIntro: true))
            .toolbar(.hidden, for: .navigationBar)
            // Hiding the bar turns the edge swipe off too; the chat has a back button, and the swipe back stays.
            .keepsSwipeBack()
    }
}
