import PhotosUI
import SwiftUI
import UniformTypeIdentifiers

/// The field at the bottom: a photo button, the text, and send. Liquid Glass on iOS 26 and later. Picked photos wait above the field
/// until sent, each with a button to remove it. When the chat takes videos, the same button also
/// picks one video (a screen recording, usually), which is compressed here while it waits; removing
/// it cancels the compression.
struct Composer: View {
    let placeholder: String
    let allowsPhotos: Bool
    /// Set when the chat takes videos.
    var videoLimits: VideoLimits? = nil
    let theme: ChatTheme
    let onTyping: () -> Void
    let onSend: (String, [UIImage], PreparedVideo?) -> Void
    /// A sentence to show the customer (video too long, too large, couldn't be read).
    var onError: (String) -> Void = { _ in }
    @Binding var focused: Bool
    /// The message being answered, shown above the field.
    var reply: ReplyBarItem? = nil
    var onCancelReply: () -> Void = {}

    @State private var draft = ""
    @State private var images: [UIImage] = []
    @State private var picks: [PhotosPickerItem] = []
    /// The picked video: compressing (with its progress) or ready.
    @State private var video: VideoDraft?
    @State private var videoTask: Task<Void, Never>?
    @FocusState private var fieldFocused: Bool
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private static let maxImages = 4
    /// One line of text and the send button share this height, so both sit centred in the field.
    private static let fieldHeight: CGFloat = 36
    private static let sendSize: CGFloat = 28

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            if let reply {
                ReplyBar(item: reply, theme: theme, onCancel: onCancelReply)
                    .transition(reduceMotion ? .opacity : .move(edge: .bottom).combined(with: .opacity))
            }
            if !images.isEmpty || video != nil { previews }
            HStack(alignment: .bottom, spacing: 8) {
                if allowsPhotos {
                    PhotosPicker(selection: $picks, maxSelectionCount: max(1, Self.maxImages - attachmentCount), matching: pickerFilter) {
                        Image(systemName: theme.glass ? "plus" : "paperclip").font(.system(size: 17, weight: .medium))
                            .foregroundStyle(theme.glass ? Color.primary : Color.secondary)
                            .frame(width: Self.fieldHeight, height: Self.fieldHeight)
                    }
                    .glassAttachButton(theme)
                    .disabled(attachmentCount >= Self.maxImages)
                    // The picker runs no code of ours when it is pressed, so the tap rides beside it.
                    // Not when it is greyed out with four attachments: nothing opens then.
                    .menuHaptic(enabled: attachmentCount < Self.maxImages)
                    .accessibilityLabel(L10n.text(videoLimits == nil ? "attach" : "attachMedia"))
                }
                HStack(alignment: .bottom, spacing: 6) {
                    TextField(placeholder, text: $draft, axis: .vertical)
                        .font(.body)
                        .lineLimit(1...5)
                        .focused($fieldFocused)
                        .padding(.vertical, 8)
                        .frame(minHeight: Self.fieldHeight)
                        .onChange(of: draft) { value in if !value.isEmpty { onTyping() } }
                    // Like Messages, the send button only shows once there is something to send.
                    if canSend || !theme.glass { sendButton }
                }
                .padding(.leading, 12)
                .padding(.trailing, canSend || !theme.glass ? 4 : 12)
                .glassField(theme, focused: fieldFocused)
                .animation(.easeOut(duration: 0.15), value: canSend)
            }
        }
        .padding(.horizontal, theme.glass ? 16 : 12)
        .padding(.top, 8)
        .padding(.bottom, theme.glass ? 4 : 8)
        .background { if !theme.glass { SurfaceBand(theme: theme) } }
        .onChange(of: picks) { items in load(items) }
        .onChange(of: fieldFocused) { focused = $0 }
        // The chat closed with a video still waiting: stop compressing and drop the file.
        .onDisappear { removeVideo() }
        .animation(reduceMotion ? .easeOut(duration: 0.15) : .spring(response: 0.3, dampingFraction: 0.86), value: reply?.quote.id)
        // Picking a message to answer puts the cursor in the field.
        .onChange(of: reply?.quote.id) { id in if id != nil { fieldFocused = true } }
    }

    private var sendButton: some View {
        Button(action: send) {
            Image(systemName: "arrow.up").font(.system(size: 14, weight: .bold))
                .foregroundStyle(canSend ? theme.onAccent : Color.secondary)
                .frame(width: Self.sendSize, height: Self.sendSize)
        }
        .glassSendButton(theme, enabled: canSend)
        .disabled(!canSend)
        .accessibilityLabel(L10n.text("send"))
        .padding(.bottom, (Self.fieldHeight - Self.sendSize) / 2)
    }

    /// Nothing goes while a video is still being prepared.
    private var canSend: Bool {
        if video?.ready == false { return false }
        return !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || !images.isEmpty || video != nil
    }

    private var attachmentCount: Int { images.count + (video == nil ? 0 : 1) }

    /// Photos, plus videos when the chat takes them and none is picked yet (one per message).
    private var pickerFilter: PHPickerFilter {
        videoLimits != nil && video == nil ? .any(of: [.images, .videos]) : .images
    }

    private var previews: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(images.indices, id: \.self) { i in
                    Image(uiImage: images[i]).resizable().scaledToFill()
                        .frame(width: 64, height: 64)
                        .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                        .overlay(alignment: .topTrailing) {
                            Button { images.remove(at: i) } label: {
                                Image(systemName: "xmark.circle.fill").symbolRenderingMode(.palette)
                                    .foregroundStyle(.white, .black.opacity(0.6)).font(.system(size: 20))
                            }
                            .padding(3)
                            .accessibilityLabel(L10n.text("removeImage"))
                        }
                }
                if let video { videoPreview(video) }
            }
            .padding(.horizontal, 4)
        }
    }

    private func videoPreview(_ v: VideoDraft) -> some View {
        ZStack {
            if let poster = v.prepared?.poster {
                Image(uiImage: poster).resizable().scaledToFill()
            } else {
                Color(.secondarySystemBackground)
            }
            if let prepared = v.prepared {
                Image(systemName: "play.fill").font(.system(size: 12, weight: .bold)).foregroundStyle(.white)
                    .frame(width: 26, height: 26).background(.black.opacity(0.45), in: Circle())
                Text(VideoMath.clock(prepared.duration))
                    .font(.system(size: 10, weight: .semibold)).monospacedDigit().foregroundStyle(.white)
                    .padding(.horizontal, 4).padding(.vertical, 1)
                    .background(.black.opacity(0.5), in: Capsule())
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomLeading)
                    .padding(4)
            } else {
                ProgressView(value: v.progress).progressViewStyle(.circular).tint(theme.accent)
            }
        }
        .frame(width: 64, height: 64)
        .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
        .overlay(alignment: .topTrailing) {
            Button { removeVideo() } label: {
                Image(systemName: "xmark.circle.fill").symbolRenderingMode(.palette)
                    .foregroundStyle(.white, .black.opacity(0.6)).font(.system(size: 20))
            }
            .padding(3)
            .accessibilityLabel(L10n.text("removeVideo"))
        }
        .accessibilityElement(children: .contain)
        .accessibilityLabel(v.ready ? L10n.text("video") : L10n.text("preparingVideo"))
        .overlay(alignment: .bottom) {
            if !v.ready {
                Text(L10n.text("preparingVideo")).font(.system(size: 9, weight: .medium)).foregroundStyle(.secondary)
                    .lineLimit(1).minimumScaleFactor(0.7)
                    .offset(y: 13)
            }
        }
        .padding(.bottom, v.ready ? 0 : 12)
    }

    private func load(_ items: [PhotosPickerItem]) {
        guard !items.isEmpty else { return }
        picks = []
        Task {
            for item in items {
                if item.supportedContentTypes.contains(where: { $0.conforms(to: .movie) }) {
                    if videoLimits != nil, video == nil { startVideo(item) }
                    continue
                }
                if let data = try? await item.loadTransferable(type: Data.self), let image = UIImage(data: data),
                   attachmentCount < Self.maxImages {
                    images.append(image)
                }
            }
        }
    }

    /// Copies the video out of the picker, refuses one over the length limit, then compresses it
    /// and checks the result against the size limit. Removing it cancels all of this.
    private func startVideo(_ item: PhotosPickerItem) {
        guard let limits = videoLimits else { return }
        let id = UUID()
        video = VideoDraft(id: id)
        videoTask = Task {
            var picked: URL?
            defer { VideoFiles.remove(picked) }
            do {
                guard let movie = try await item.loadTransferable(type: PickedMovie.self) else { throw VideoError(message: L10n.text("videoFailed")) }
                picked = movie.url
                try Task.checkCancellation()
                let seconds = try await VideoCompressor.duration(of: movie.url)
                if seconds > limits.maxSeconds + 0.5 { throw VideoError(message: VideoMath.tooLongText(maxSeconds: limits.maxSeconds)) }
                let prepared = try await VideoCompressor.compress(movie.url) { p in
                    Task { @MainActor in if video?.id == id { video?.progress = p } }
                }
                guard !Task.isCancelled, video?.id == id else { VideoFiles.remove(prepared.url); return }
                if prepared.size > limits.maxBytes {
                    VideoFiles.remove(prepared.url)
                    throw VideoError(message: L10n.text("videoTooLarge"))
                }
                video?.prepared = prepared
            } catch {
                guard !(error is CancellationError), !Task.isCancelled, video?.id == id else { return }
                video = nil
                onError(error.localizedDescription)
            }
        }
    }

    /// Takes the video off the message: stops the compression and deletes what it wrote.
    private func removeVideo() {
        videoTask?.cancel()
        videoTask = nil
        VideoFiles.remove(video?.prepared?.url)
        video = nil
    }

    private func send() {
        guard canSend else { return }
        Haptics.tap()
        onSend(draft, images, video?.prepared)
        draft = ""
        images = []
        // The file now belongs to the message on its way.
        videoTask = nil
        video = nil
    }
}

/// The video in the composer while it is prepared, then ready to send.
struct VideoDraft: Equatable {
    let id: UUID
    var progress: Double = 0
    var prepared: PreparedVideo?
    var ready: Bool { prepared != nil }
}
