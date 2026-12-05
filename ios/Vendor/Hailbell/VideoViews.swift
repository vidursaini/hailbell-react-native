import AVFoundation
import AVKit
import SwiftUI

/// A video in the chat: its first frame with a play button and its length. Tapping it plays it full
/// screen with sound. A video the server removed after 30 days shows a quiet "no longer available"
/// tile that does nothing.
struct VideoTile: View {
    /// The file to play: the server's for a sent video, the local file for one on its way.
    let url: URL?
    var poster: UIImage? = nil
    let width: Double?
    let height: Double?
    let duration: Double?
    var expired = false
    /// Faded while it uploads, and not playable until it has an address.
    var sending = false

    @State private var loaded: UIImage?
    @State private var playing = false

    private static let maxWidth: CGFloat = 220
    private static let maxHeight: CGFloat = 280

    var body: some View {
        if expired {
            expiredTile
        } else {
            Button { if url != nil { playing = true } } label: { tile }
                .buttonStyle(.plain)
                .disabled(url == nil || sending)
                .accessibilityLabel("\(L10n.text("video")), \(VideoMath.clock(duration))")
                .accessibilityHint(L10n.text("playVideo"))
                .fullScreenCover(isPresented: $playing) {
                    if let url { VideoPlayerScreen(url: url) }
                }
        }
    }

    private var size: CGSize {
        guard let width, let height, width > 0, height > 0 else { return CGSize(width: 160, height: 220) }
        let aspect = width / height
        var w = Self.maxWidth, h = w / aspect
        if h > Self.maxHeight { h = Self.maxHeight; w = h * aspect }
        return CGSize(width: max(w, 120), height: max(h, 90))
    }

    private var tile: some View {
        let image = poster ?? loaded ?? url.flatMap(VideoPoster.cached)
        return ZStack {
            Color.black
            if let image { Image(uiImage: image).resizable().scaledToFill() }
            Image(systemName: "play.fill")
                .font(.system(size: 20, weight: .semibold))
                .foregroundStyle(.white)
                .frame(width: 48, height: 48)
                .background(.black.opacity(0.45), in: Circle())
        }
        .frame(width: size.width, height: size.height)
        .overlay(alignment: .bottomLeading) {
            if duration != nil {
                Text(VideoMath.clock(duration))
                    .font(.caption2.weight(.semibold)).monospacedDigit()
                    .foregroundStyle(.white)
                    .padding(.horizontal, 6).padding(.vertical, 3)
                    .background(.black.opacity(0.5), in: Capsule())
                    .padding(8)
            }
        }
        .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(Color.primary.opacity(0.1), lineWidth: 1))
        .opacity(sending ? 0.6 : 1)
        .task(id: url) {
            guard poster == nil, let url, loaded == nil else { return }
            loaded = await VideoPoster.load(url)
        }
    }

    private var expiredTile: some View {
        VStack(spacing: 6) {
            Image(systemName: "video.slash").font(.system(size: 20))
            Text(L10n.text("videoExpired")).font(.footnote).multilineTextAlignment(.center)
        }
        .foregroundStyle(.secondary)
        .padding(14)
        .frame(width: 180, height: 110)
        .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        .accessibilityElement(children: .combine)
    }
}

/// A video full screen with the system's controls. It plays with sound even when the ring switch is
/// on silent, then gives the audio session back as it was.
struct VideoPlayerScreen: View {
    let url: URL
    @State private var player: AVPlayer?
    @State private var previous: (AVAudioSession.Category, AVAudioSession.Mode, AVAudioSession.CategoryOptions)?
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        ZStack(alignment: .topTrailing) {
            Color.black.ignoresSafeArea()
            if let player {
                VideoPlayer(player: player).ignoresSafeArea()
            } else {
                ProgressView().tint(.white).frame(maxWidth: .infinity, maxHeight: .infinity)
            }
            Button { dismiss() } label: {
                Image(systemName: "xmark").font(.system(size: 15, weight: .semibold))
                    .foregroundStyle(.white)
                    .frame(width: 36, height: 36)
                    .background(.black.opacity(0.5), in: Circle())
            }
            .padding(.trailing, 16).padding(.top, 8)
            .accessibilityLabel(L10n.text("closeVideo"))
        }
        .onAppear {
            let session = AVAudioSession.sharedInstance()
            if session.category != .playback {
                previous = (session.category, session.mode, session.categoryOptions)
                try? session.setCategory(.playback, mode: .moviePlayback)
            }
            let p = AVPlayer(url: url)
            player = p
            p.play()
        }
        .onDisappear {
            player?.pause()
            player = nil
            if let (category, mode, options) = previous { try? AVAudioSession.sharedInstance().setCategory(category, mode: mode, options: options) }
        }
    }
}
