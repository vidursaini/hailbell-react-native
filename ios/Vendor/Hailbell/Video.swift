import AVFoundation
import CoreTransferable
import UIKit
import UniformTypeIdentifiers

/// The session's `videos` field: present when this chat takes videos. Missing or null (an older
/// server, no storage, or attachments turned off in the dashboard) means no video button.
struct VideoLimits: Codable, Equatable {
    let maxBytes: Int
    let maxSeconds: Double
}

/// A video compressed on the phone and ready to upload. The file lives in `VideoFiles.directory`
/// until the message is sent or the customer removes it.
struct PreparedVideo: Equatable {
    let url: URL
    /// Display size in pixels, after the recording's rotation.
    let width: Int
    let height: Int
    let duration: Double
    let size: Int
    var poster: UIImage?
}

/// The numbers the contract fixes (worker video contract), kept apart so tests can check them.
enum VideoMath {
    static let maxSide: CGFloat = 1280
    static let maxFPS: Float = 30
    static let audioBitrate = 64_000

    /// min(1.5 Mbps, what keeps the file near 18 MB for this length, minus the audio). A 120 s video
    /// gets 1,136,000 bps, so it lands well under the 20 MB cap.
    static func videoBitrate(duration: Double) -> Int {
        guard duration.isFinite, duration > 0 else { return 1_500_000 }
        let budget = Int(floor(18_000_000 * 8 / duration)) - audioBitrate
        return max(100_000, min(1_500_000, budget))
    }

    /// The encoded size for a video shown at `display` pixels: long side at most 1280, the same
    /// shape, never larger than the source, both sides even (H.264 needs it).
    static func outputSize(display: CGSize) -> CGSize {
        let w = abs(display.width), h = abs(display.height)
        guard w > 0, h > 0 else { return CGSize(width: 2, height: 2) }
        let scale = min(1, maxSide / max(w, h))
        func even(_ v: CGFloat) -> CGFloat { max(2, (v * scale / 2).rounded() * 2) }
        return CGSize(width: even(w), height: even(h))
    }

    static func frameRate(source: Float) -> Int32 {
        guard source.isFinite, source > 0 else { return Int32(maxFPS) }
        return Int32(min(maxFPS, source.rounded()))
    }

    /// "0:42", "12:05", "1:02:03". Seconds are cut, not rounded, like a player's clock.
    static func clock(_ seconds: Double?) -> String {
        guard let seconds, seconds.isFinite, seconds >= 0 else { return "0:00" }
        let total = Int(seconds)
        let h = total / 3600, m = total / 60 % 60, s = total % 60
        return h > 0 ? String(format: "%d:%02d:%02d", h, m, s) : String(format: "%d:%02d", m, s)
    }

    /// "Videos can be up to 2 minutes. Trim it and try again.", in seconds when the limit isn't
    /// a whole number of minutes (or is one minute).
    static func tooLongText(maxSeconds: Double, lang: String = L10n.language) -> String {
        let secs = Int(maxSeconds.rounded())
        if secs >= 120, secs % 60 == 0 { return L10n.text("videoTooLongMinutes", ["n": String(secs / 60)], lang: lang) }
        return L10n.text("videoTooLongSeconds", ["n": String(secs)], lang: lang)
    }
}

/// Where picked and compressed videos wait. Nothing here outlives a launch: pending messages are
/// kept in memory only, so the folder is emptied when the chat starts.
enum VideoFiles {
    static var directory: URL {
        FileManager.default.temporaryDirectory.appendingPathComponent("hailbell-video", isDirectory: true)
    }

    static func newURL(ext: String) -> URL {
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        return directory.appendingPathComponent("\(UUID().uuidString).\(ext.isEmpty ? "mov" : ext)")
    }

    static func remove(_ url: URL?) {
        if let url { try? FileManager.default.removeItem(at: url) }
    }

    static func clear() { try? FileManager.default.removeItem(at: directory) }
}

/// A video from the photo picker, copied out of the picker's folder (which it deletes on return).
struct PickedMovie: Transferable {
    let url: URL

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(contentType: .movie) { SentTransferredFile($0.url) } importing: { received in
            let dest = VideoFiles.newURL(ext: received.file.pathExtension)
            try FileManager.default.copyItem(at: received.file, to: dest)
            return PickedMovie(url: dest)
        }
    }
}

struct VideoError: LocalizedError {
    let message: String
    var errorDescription: String? { message }
}

/// Re-encodes a picked video the way the server expects: H.264 at most 1280 px on the long side and
/// 30 fps, at the bitrate `VideoMath` picks, with AAC audio at 64 kbps, the `moov` box at the front,
/// and the rotation applied to the pixels so a portrait recording stays portrait everywhere.
///
/// It reads with AVAssetReader through a video composition (which turns, scales and re-times each
/// frame) and writes with AVAssetWriter. Cancelling the task stops both and deletes the output.
enum VideoCompressor {
    /// How long the picked video is, to refuse one over the limit before spending time on it.
    static func duration(of url: URL) async throws -> Double {
        let d = try await AVURLAsset(url: url).load(.duration)
        return d.seconds.isFinite ? d.seconds : 0
    }

    static func compress(_ input: URL, progress: @escaping @Sendable (Double) -> Void = { _ in }) async throws -> PreparedVideo {
        let asset = AVURLAsset(url: input)
        let duration = try await asset.load(.duration).seconds
        guard let track = try await asset.loadTracks(withMediaType: .video).first else {
            throw VideoError(message: L10n.text("videoFailed"))
        }
        let (natural, transform, sourceFPS) = try await track.load(.naturalSize, .preferredTransform, .nominalFrameRate)
        let turned = CGRect(origin: .zero, size: natural).applying(transform)
        let display = CGSize(width: abs(turned.width), height: abs(turned.height))
        let out = VideoMath.outputSize(display: display)
        let fps = VideoMath.frameRate(source: sourceFPS)

        // Turn, move back to the origin, then scale to the output size.
        let fit = transform
            .concatenating(CGAffineTransform(translationX: -turned.minX, y: -turned.minY))
            .concatenating(CGAffineTransform(scaleX: out.width / max(display.width, 1), y: out.height / max(display.height, 1)))
        let layer = AVMutableVideoCompositionLayerInstruction(assetTrack: track)
        layer.setTransform(fit, at: .zero)
        let instruction = AVMutableVideoCompositionInstruction()
        instruction.timeRange = CMTimeRange(start: .zero, duration: CMTime(seconds: max(duration, 0.1), preferredTimescale: 600))
        instruction.layerInstructions = [layer]
        let composition = AVMutableVideoComposition()
        composition.renderSize = out
        composition.frameDuration = CMTime(value: 1, timescale: fps)
        composition.instructions = [instruction]

        let reader = try AVAssetReader(asset: asset)
        let videoOut = AVAssetReaderVideoCompositionOutput(videoTracks: [track], videoSettings: [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
        ])
        videoOut.videoComposition = composition
        videoOut.alwaysCopiesSampleData = false
        guard reader.canAdd(videoOut) else { throw VideoError(message: L10n.text("videoFailed")) }
        reader.add(videoOut)

        let output = VideoFiles.newURL(ext: "mp4")
        let writer = try AVAssetWriter(outputURL: output, fileType: .mp4)
        writer.shouldOptimizeForNetworkUse = true
        let videoIn = AVAssetWriterInput(mediaType: .video, outputSettings: [
            AVVideoCodecKey: AVVideoCodecType.h264,
            AVVideoWidthKey: Int(out.width),
            AVVideoHeightKey: Int(out.height),
            AVVideoCompressionPropertiesKey: [
                AVVideoAverageBitRateKey: VideoMath.videoBitrate(duration: duration),
                AVVideoProfileLevelKey: AVVideoProfileLevelH264HighAutoLevel,
                AVVideoExpectedSourceFrameRateKey: Int(fps),
                AVVideoMaxKeyFrameIntervalKey: Int(fps) * 2,
            ] as [String: Any],
        ])
        videoIn.expectsMediaDataInRealTime = false
        guard writer.canAdd(videoIn) else { throw VideoError(message: L10n.text("videoFailed")) }
        writer.add(videoIn)

        // Audio is kept when the recording has it: decoded to PCM, then AAC at 64 kbps.
        var audioPair: (AVAssetReaderTrackOutput, AVAssetWriterInput)?
        if let audio = try await asset.loadTracks(withMediaType: .audio).first {
            let formats = try await audio.load(.formatDescriptions)
            let sourceChannels = formats.first.flatMap { CMAudioFormatDescriptionGetStreamBasicDescription($0)?.pointee.mChannelsPerFrame } ?? 1
            let channels = Int(min(max(sourceChannels, 1), 2))
            let pcm = AVAssetReaderTrackOutput(track: audio, outputSettings: [
                AVFormatIDKey: kAudioFormatLinearPCM,
                AVSampleRateKey: 44_100,
                AVNumberOfChannelsKey: channels,
                AVLinearPCMBitDepthKey: 16,
                AVLinearPCMIsFloatKey: false,
                AVLinearPCMIsBigEndianKey: false,
                AVLinearPCMIsNonInterleaved: false,
            ])
            let aac = AVAssetWriterInput(mediaType: .audio, outputSettings: [
                AVFormatIDKey: kAudioFormatMPEG4AAC,
                AVSampleRateKey: 44_100,
                AVNumberOfChannelsKey: channels,
                AVEncoderBitRateKey: VideoMath.audioBitrate,
            ])
            aac.expectsMediaDataInRealTime = false
            if reader.canAdd(pcm), writer.canAdd(aac) {
                reader.add(pcm)
                writer.add(aac)
                audioPair = (pcm, aac)
            }
        }

        let job = Job(reader: reader, writer: writer)
        do {
            try await withTaskCancellationHandler {
                guard writer.startWriting(), reader.startReading() else {
                    throw writer.error ?? reader.error ?? VideoError(message: L10n.text("videoFailed"))
                }
                writer.startSession(atSourceTime: .zero)
                await withTaskGroup(of: Void.self) { group in
                    group.addTask { await job.pump(videoOut, into: videoIn, label: "video") { time in
                        if duration > 0 { progress(min(1, time.seconds / duration)) }
                    } }
                    if let (pcm, aac) = audioPair {
                        group.addTask { await job.pump(pcm, into: aac, label: "audio") { _ in } }
                    }
                }
                try Task.checkCancellation()
                if reader.status == .failed { throw reader.error ?? VideoError(message: L10n.text("videoFailed")) }
                // A screen recording stores a still stretch as its last frame held to the end, so
                // the frames stop before the recording does. Ending the session at the source's
                // length keeps that last frame on screen; without it a 19 s recording that sat
                // still for its last 5 s arrived as a 14 s video.
                if duration.isFinite, duration > 0 {
                    writer.endSession(atSourceTime: CMTime(seconds: duration, preferredTimescale: 600))
                }
                await writer.finishWriting()
                if writer.status != .completed { throw writer.error ?? VideoError(message: L10n.text("videoFailed")) }
            } onCancel: {
                job.cancel()
            }
        } catch {
            job.cancel()
            VideoFiles.remove(output)
            throw error is CancellationError ? error : (error as? VideoError ?? VideoError(message: L10n.text("videoFailed")))
        }

        let size = (try? FileManager.default.attributesOfItem(atPath: output.path)[.size] as? Int) ?? 0
        let poster = await VideoPoster.make(AVURLAsset(url: output))
        progress(1)
        return PreparedVideo(url: output, width: Int(out.width), height: Int(out.height),
                             duration: (duration * 10).rounded() / 10, size: size, poster: poster)
    }

    /// Holds the reader and writer so a cancel from any thread can stop them.
    private final class Job: @unchecked Sendable {
        let reader: AVAssetReader
        let writer: AVAssetWriter

        init(reader: AVAssetReader, writer: AVAssetWriter) {
            self.reader = reader
            self.writer = writer
        }

        func cancel() {
            if reader.status == .reading { reader.cancelReading() }
            if writer.status == .writing { writer.cancelWriting() }
        }

        /// Copies samples from one output to one input until the source ends, then marks the input
        /// finished. Returns when it is done.
        func pump(_ output: AVAssetReaderOutput, into input: AVAssetWriterInput, label: String, onTime: @escaping (CMTime) -> Void) async {
            let queue = DispatchQueue(label: "hailbell.video.\(label)")
            // Both are only touched on `queue` from here on.
            final class Pair: @unchecked Sendable {
                let output: AVAssetReaderOutput, input: AVAssetWriterInput
                init(_ output: AVAssetReaderOutput, _ input: AVAssetWriterInput) { self.output = output; self.input = input }
            }
            let pair = Pair(output, input)
            await withCheckedContinuation { (done: CheckedContinuation<Void, Never>) in
                var finished = false
                input.requestMediaDataWhenReady(on: queue) { [self] in
                    let output = pair.output, input = pair.input
                    guard !finished else { return }
                    while input.isReadyForMoreMediaData {
                        guard reader.status == .reading, writer.status == .writing,
                              let sample = output.copyNextSampleBuffer() else {
                            finished = true
                            input.markAsFinished()
                            done.resume()
                            return
                        }
                        onTime(CMSampleBufferGetPresentationTimeStamp(sample))
                        if !input.append(sample) {
                            finished = true
                            input.markAsFinished()
                            done.resume()
                            return
                        }
                    }
                }
            }
        }
    }
}

/// The first frame of a video, for its tile: from the local file for the customer's own upload, or
/// from the server for one in the chat (the file endpoint answers range requests, so only the start
/// of the file is fetched). Kept in memory for the session.
enum VideoPoster {
    private static let cache = NSCache<NSURL, UIImage>()

    static func cached(_ url: URL) -> UIImage? { cache.object(forKey: url as NSURL) }

    static func load(_ url: URL) async -> UIImage? {
        if let hit = cached(url) { return hit }
        guard let image = await make(AVURLAsset(url: url)) else { return nil }
        cache.setObject(image, forKey: url as NSURL)
        return image
    }

    static func make(_ asset: AVAsset) async -> UIImage? {
        let generator = AVAssetImageGenerator(asset: asset)
        generator.appliesPreferredTrackTransform = true
        generator.maximumSize = CGSize(width: 640, height: 640)
        generator.requestedTimeToleranceAfter = CMTime(seconds: 1, preferredTimescale: 600)
        guard let cg = try? await generator.image(at: .zero).image else { return nil }
        return UIImage(cgImage: cg)
    }
}
