import Foundation
import UIKit
import ImageIO
import UniformTypeIdentifiers
import AVFoundation
import CoreImage
import CoreMedia
import CoreVideo

struct DecodedIOSFrame {
    let image: UIImage
    let delayMs: Int
}

/// High-quality ImageIO GIF Decoder/Encoder & AVFoundation High-Bitrate Video Frame Processor
/// (with optional Apple Live Photo QuickTime `content.identifier` + `still-image-time` metadata).
enum GifVideoCodec {

    private static let ciContext = CIContext(options: [.useSoftwareRenderer: false])

    // MARK: - GIF Decode & Encode

    static func isGifFile(url: URL) -> Bool {
        if url.pathExtension.lowercased() == "gif" { return true }
        guard let handle = try? FileHandle(forReadingFrom: url),
              let header = try? handle.read(upToCount: 6) else { return false }
        try? handle.close()
        let sig = String(data: header, encoding: .ascii) ?? ""
        return sig == "GIF87a" || sig == "GIF89a"
    }

    static func decodeGifFrames(url: URL) -> [DecodedIOSFrame] {
        guard let src = CGImageSourceCreateWithURL(url as CFURL, nil) else { return [] }
        let count = CGImageSourceGetCount(src)
        guard count > 0 else { return [] }

        var frames: [DecodedIOSFrame] = []
        frames.reserveCapacity(count)

        for i in 0..<count {
            guard let cg = CGImageSourceCreateImageAtIndex(src, i, nil) else { continue }
            var delaySec: Double = 0.08
            if let props = CGImageSourceCopyPropertiesAtIndex(src, i, nil) as? [String: Any],
               let gifDict = props[kCGImagePropertyGIFDictionary as String] as? [String: Any] {
                if let unclamped = gifDict[kCGImagePropertyGIFUnclampedDelayTime as String] as? Double, unclamped > 0.01 {
                    delaySec = unclamped
                } else if let clamped = gifDict[kCGImagePropertyGIFDelayTime as String] as? Double, clamped > 0.01 {
                    delaySec = clamped
                }
            }
            let delayMs = max(20, Int((delaySec * 1000.0).rounded()))
            frames.append(DecodedIOSFrame(image: UIImage(cgImage: cg), delayMs: delayMs))
        }
        return frames
    }

    static func encodeGif(
        frames: [CGImage],
        delaysMs: [Int],
        outputURL: URL,
        onProgress: (Int, Int) -> Void
    ) throws {
        if FileManager.default.fileExists(atPath: outputURL.path) {
            try? FileManager.default.removeItem(at: outputURL)
        }
        guard !frames.isEmpty,
              let dest = CGImageDestinationCreateWithURL(
                outputURL as CFURL,
                UTType.gif.identifier as CFString,
                frames.count,
                nil
              ) else {
            throw AppleLivePhotoError.imageEncodeFailed
        }

        let fileProps: [String: Any] = [
            kCGImagePropertyGIFDictionary as String: [
                kCGImagePropertyGIFLoopCount as String: 0
            ]
        ]
        CGImageDestinationSetProperties(dest, fileProps as CFDictionary)

        for i in 0..<frames.count {
            let delaySec = Double(max(20, i < delaysMs.count ? delaysMs[i] : 80)) / 1000.0
            let frameProps: [String: Any] = [
                kCGImagePropertyGIFDictionary as String: [
                    kCGImagePropertyGIFDelayTime as String: delaySec,
                    kCGImagePropertyGIFUnclampedDelayTime as String: delaySec
                ]
            ]
            CGImageDestinationAddImage(dest, frames[i], frameProps as CFDictionary)
            onProgress(i + 1, frames.count)
        }

        guard CGImageDestinationFinalize(dest) else {
            throw AppleLivePhotoError.imageEncodeFailed
        }
    }

    // MARK: - Video Probing & Preview Extraction

    struct VideoProbeInfo {
        let displayWidth: Int
        let displayHeight: Int
        let durationMs: Int
        let frameRate: Float
    }

    static func probeVideo(url: URL) async throws -> VideoProbeInfo {
        let asset = AVURLAsset(url: url)
        let duration = try await asset.load(.duration)
        let durationMs = max(100, Int((CMTimeGetSeconds(duration) * 1000.0).rounded()))
        let tracks = try await asset.loadTracks(withMediaType: .video)
        guard let track = tracks.first else {
            throw AppleLivePhotoError.missingPairedResources
        }
        let natSize = try await track.load(.naturalSize)
        let transform = try await track.load(.preferredTransform)
        let nominalFps = try await track.load(.nominalFrameRate)
        let fps: Float = nominalFps > 1 ? min(Float(60), max(Float(10), nominalFps)) : Float(30)

        let transformed = natSize.applying(transform)
        let dispW = max(2, Int(abs(transformed.width).rounded()))
        let dispH = max(2, Int(abs(transformed.height).rounded()))
        return VideoProbeInfo(displayWidth: dispW, displayHeight: dispH, durationMs: durationMs, frameRate: fps)
    }

    static func extractPreviewFrames(url: URL, maxFrames: Int = 24) async throws -> [DecodedIOSFrame] {
        let asset = AVURLAsset(url: url)
        let duration = try await asset.load(.duration)
        let totalSec = max(0.1, CMTimeGetSeconds(duration))
        let count = max(1, maxFrames)
        let generator = AVAssetImageGenerator(asset: asset)
        generator.appliesPreferredTrackTransform = true
        generator.requestedTimeToleranceBefore = CMTime(value: 1, timescale: 30)
        generator.requestedTimeToleranceAfter = CMTime(value: 1, timescale: 30)

        var frames: [DecodedIOSFrame] = []
        let delayMs = max(40, min(250, Int((totalSec * 1000.0) / Double(count))))

        for i in 0..<count {
            let tSec = (Double(i) / Double(count)) * totalSec
            let cmTime = CMTime(seconds: tSec, preferredTimescale: 600)
            if let cg = try? generator.copyCGImage(at: cmTime, actualTime: nil) {
                frames.append(DecodedIOSFrame(image: UIImage(cgImage: cg), delayMs: delayMs))
            }
        }
        return frames
    }

    // MARK: - High-Bitrate Frame-by-Frame Video Processor (Supports Apple Live Photo MOV)

    /// Decodes every frame of `inputURL` upright, applies `frameProcessor`, encodes camera-grade
    /// high-bitrate `.mov` / `.mp4` to `outputURL`, copies original audio, and optionally injects
    /// Apple Live Photo `com.apple.quicktime.content.identifier` + `still-image-time` metadata.
    static func processVideo(
        inputURL: URL,
        outputURL: URL,
        livePhotoAssetIdentifier: String?,
        frameProcessor: (CGImage) -> CGImage,
        onProgress: (Int, Int) -> Void
    ) async throws {
        if FileManager.default.fileExists(atPath: outputURL.path) {
            try? FileManager.default.removeItem(at: outputURL)
        }

        let asset = AVURLAsset(url: inputURL)
        let duration = try await asset.load(.duration)
        let videoTracks = try await asset.loadTracks(withMediaType: .video)
        guard let videoTrack = videoTracks.first else {
            throw AppleLivePhotoError.missingPairedResources
        }

        let natSize = try await videoTrack.load(.naturalSize)
        let prefTransform = try await videoTrack.load(.preferredTransform)
        let nominalFps = try await videoTrack.load(.nominalFrameRate)
        let clampedFps: Float = nominalFps > 1 ? min(Float(60), max(Float(12), nominalFps)) : Float(30)
        let fps = Double(clampedFps)
        let orientation = exifOrientation(from: prefTransform)

        let transformedSize = natSize.applying(prefTransform)
        let outW = (max(2, Int(abs(transformedSize.width).rounded())) / 2) * 2
        let outH = (max(2, Int(abs(transformedSize.height).rounded())) / 2) * 2
        let estimatedTotal = max(1, Int((CMTimeGetSeconds(duration) * fps).rounded()))

        let reader = try AVAssetReader(asset: asset)
        let readerVideoOpts: [String: Any] = [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA
        ]
        let readerVideoOut = AVAssetReaderTrackOutput(track: videoTrack, outputSettings: readerVideoOpts)
        readerVideoOut.alwaysCopiesSampleData = false
        guard reader.canAdd(readerVideoOut) else { throw AppleLivePhotoError.videoEncodeFailed }
        reader.add(readerVideoOut)

        // Optional audio track (decoded to LinearPCM and encoded cleanly to 128kbps AAC so all iPhone audio formats work)
        let audioTracks = (try? await asset.loadTracks(withMediaType: .audio)) ?? []
        var readerAudioOut: AVAssetReaderTrackOutput?
        if let audioTrack = audioTracks.first {
            let pcmOpts: [String: Any] = [
                AVFormatIDKey: kAudioFormatLinearPCM,
                AVSampleRateKey: 44100,
                AVNumberOfChannelsKey: 1,
                AVLinearPCMBitDepthKey: 16,
                AVLinearPCMIsFloatKey: false,
                AVLinearPCMIsBigEndianKey: false,
                AVLinearPCMIsNonInterleaved: false
            ]
            let aOut = AVAssetReaderTrackOutput(track: audioTrack, outputSettings: pcmOpts)
            if reader.canAdd(aOut) {
                reader.add(aOut)
                readerAudioOut = aOut
            }
        }

        let fileType: AVFileType = (livePhotoAssetIdentifier != nil || outputURL.pathExtension.lowercased() == "mov") ? .mov : .mp4
        let writer = try AVAssetWriter(outputURL: outputURL, fileType: fileType)

        // 1. Apple Live Photo QuickTime content.identifier top-level metadata
        var metadataAdaptor: AVAssetWriterInputMetadataAdaptor?
        if let liveId = livePhotoAssetIdentifier {
            let idItem = AVMutableMetadataItem()
            idItem.key = NSString(string: "com.apple.quicktime.content.identifier")
            idItem.keySpace = .quickTimeMetadata
            idItem.value = NSString(string: liveId)
            idItem.dataType = kCMMetadataBaseDataType_UTF8 as String
            writer.metadata = [idItem]

            // 2. Apple Live Photo timed still-image-time metadata track
            let spec: NSDictionary = [
                kCMMetadataFormatDescriptionMetadataSpecificationKey_Identifier as NSString: "mdta/com.apple.quicktime.still-image-time" as NSString,
                kCMMetadataFormatDescriptionMetadataSpecificationKey_DataType as NSString: kCMMetadataBaseDataType_SInt8 as NSString
            ]
            var metaDesc: CMFormatDescription?
            _ = CMMetadataFormatDescriptionCreateWithMetadataSpecifications(
                allocator: kCFAllocatorDefault,
                metadataType: kCMMetadataFormatType_Boxed,
                metadataSpecifications: [spec] as CFArray,
                formatDescriptionOut: &metaDesc
            )
            let metaInput = AVAssetWriterInput(mediaType: .metadata, outputSettings: nil, sourceFormatHint: metaDesc)
            let adaptor = AVAssetWriterInputMetadataAdaptor(assetWriterInput: metaInput)
            if writer.canAdd(metaInput) {
                writer.add(metaInput)
                metadataAdaptor = adaptor
            }
        }

        // Camera-grade high bitrate (~20-32 Mbps for 1080p/1440p 30fps)
        let bitrate = min(32_000_000, max(10_000_000, Int(Double(outW * outH) * fps * 0.42)))
        let videoSettings: [String: Any] = [
            AVVideoCodecKey: AVVideoCodecType.h264,
            AVVideoWidthKey: outW,
            AVVideoHeightKey: outH,
            AVVideoCompressionPropertiesKey: [
                AVVideoAverageBitRateKey: bitrate,
                AVVideoMaxKeyFrameIntervalKey: Int(fps.rounded()),
                AVVideoProfileLevelKey: AVVideoProfileLevelH264HighAutoLevel
            ]
        ]
        let writerVideoIn = AVAssetWriterInput(mediaType: .video, outputSettings: videoSettings)
        writerVideoIn.expectsMediaDataInRealTime = false
        let pixelBufferAttrs: [String: Any] = [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
            kCVPixelBufferWidthKey as String: outW,
            kCVPixelBufferHeightKey as String: outH
        ]
        let pixelAdaptor = AVAssetWriterInputPixelBufferAdaptor(
            assetWriterInput: writerVideoIn,
            sourcePixelBufferAttributes: pixelBufferAttrs
        )
        guard writer.canAdd(writerVideoIn) else { throw AppleLivePhotoError.videoEncodeFailed }
        writer.add(writerVideoIn)

        var writerAudioIn: AVAssetWriterInput?
        if readerAudioOut != nil {
            let aacSettings: [String: Any] = [
                AVFormatIDKey: kAudioFormatMPEG4AAC,
                AVSampleRateKey: 44100,
                AVNumberOfChannelsKey: 1,
                AVEncoderBitRateKey: 128_000
            ]
            let aIn = AVAssetWriterInput(mediaType: .audio, outputSettings: aacSettings)
            aIn.expectsMediaDataInRealTime = false
            if writer.canAdd(aIn) {
                writer.add(aIn)
                writerAudioIn = aIn
            }
        }

        guard reader.startReading(), writer.startWriting() else {
            throw AppleLivePhotoError.videoEncodeFailed
        }
        writer.startSession(atSourceTime: .zero)

        if let metaAdaptor = metadataAdaptor {
            let stillItem = AVMutableMetadataItem()
            stillItem.key = NSString(string: "com.apple.quicktime.still-image-time")
            stillItem.keySpace = .quickTimeMetadata
            stillItem.value = NSNumber(value: Int8(0))
            stillItem.dataType = kCMMetadataBaseDataType_SInt8 as String
            let range = CMTimeRange(start: .zero, duration: CMTime(value: 2, timescale: 600))
            metaAdaptor.append(AVTimedMetadataGroup(items: [stillItem], timeRange: range))
            metaAdaptor.assetWriterInput.markAsFinished()
        }

        var frameIndex = 0
        var basePts: CMTime?

        while reader.status == .reading {
            if !writerVideoIn.isReadyForMoreMediaData {
                try await Task.sleep(nanoseconds: 4_000_000)
                continue
            }
            guard let sample = readerVideoOut.copyNextSampleBuffer() else {
                break
            }
            let rawPts = CMSampleBufferGetPresentationTimeStamp(sample)
            if basePts == nil { basePts = rawPts }
            let pts = CMTimeSubtract(rawPts, basePts ?? .zero)

            if let pixBuf = CMSampleBufferGetImageBuffer(sample) {
                let ciImg = CIImage(cvPixelBuffer: pixBuf).oriented(forExifOrientation: orientation)
                if let uprightCG = ciContext.createCGImage(ciImg, from: ciImg.extent) {
                    let repairedCG = frameProcessor(uprightCG)
                    if let outPool = pixelAdaptor.pixelBufferPool {
                        var dstBuf: CVPixelBuffer?
                        CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, outPool, &dstBuf)
                        if let dstBuf {
                            drawCGImage(repairedCG, into: dstBuf, width: outW, height: outH)
                            pixelAdaptor.append(dstBuf, withPresentationTime: pts)
                        }
                    }
                }
            }

            frameIndex += 1
            onProgress(min(frameIndex, estimatedTotal), estimatedTotal)
        }
        writerVideoIn.markAsFinished()

        // Pump audio samples
        if let rAudio = readerAudioOut, let wAudio = writerAudioIn {
            var audioBasePts: CMTime?
            while reader.status == .reading {
                if !wAudio.isReadyForMoreMediaData {
                    try await Task.sleep(nanoseconds: 3_000_000)
                    continue
                }
                guard let aSample = rAudio.copyNextSampleBuffer() else { break }
                if audioBasePts == nil {
                    audioBasePts = CMSampleBufferGetPresentationTimeStamp(aSample)
                }
                wAudio.append(aSample)
            }
            wAudio.markAsFinished()
        }

        await writer.finishWriting()
        if writer.status != .completed {
            throw writer.error ?? AppleLivePhotoError.videoEncodeFailed
        }
    }

    /// Encodes a sequence of `CGImage` frames (from GIF) into an H.264 `.mp4` video.
    static func encodeFramesToMp4(
        frames: [CGImage],
        delaysMs: [Int],
        outputURL: URL,
        onProgress: (Int, Int) -> Void
    ) async throws {
        if FileManager.default.fileExists(atPath: outputURL.path) {
            try? FileManager.default.removeItem(at: outputURL)
        }
        guard let first = frames.first else { throw AppleLivePhotoError.videoEncodeFailed }
        let outW = (max(2, first.width) / 2) * 2
        let outH = (max(2, first.height) / 2) * 2

        let writer = try AVAssetWriter(outputURL: outputURL, fileType: .mp4)
        let bitrate = min(20_000_000, max(5_000_000, outW * outH * 8))
        let settings: [String: Any] = [
            AVVideoCodecKey: AVVideoCodecType.h264,
            AVVideoWidthKey: outW,
            AVVideoHeightKey: outH,
            AVVideoCompressionPropertiesKey: [AVVideoAverageBitRateKey: bitrate]
        ]
        let vIn = AVAssetWriterInput(mediaType: .video, outputSettings: settings)
        vIn.expectsMediaDataInRealTime = false
        let adaptor = AVAssetWriterInputPixelBufferAdaptor(
            assetWriterInput: vIn,
            sourcePixelBufferAttributes: [
                kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
                kCVPixelBufferWidthKey as String: outW,
                kCVPixelBufferHeightKey as String: outH
            ]
        )
        guard writer.canAdd(vIn) else { throw AppleLivePhotoError.videoEncodeFailed }
        writer.add(vIn)
        guard writer.startWriting() else { throw AppleLivePhotoError.videoEncodeFailed }
        writer.startSession(atSourceTime: .zero)

        var currentMs = 0
        for i in 0..<frames.count {
            while !vIn.isReadyForMoreMediaData {
                try await Task.sleep(nanoseconds: 3_000_000)
            }
            if let pool = adaptor.pixelBufferPool {
                var dst: CVPixelBuffer?
                CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, pool, &dst)
                if let dst {
                    drawCGImage(frames[i], into: dst, width: outW, height: outH)
                    let pts = CMTime(value: CMTimeValue(currentMs), timescale: 1000)
                    adaptor.append(dst, withPresentationTime: pts)
                }
            }
            let d = i < delaysMs.count ? max(20, delaysMs[i]) : 80
            currentMs += d
            onProgress(i + 1, frames.count)
        }

        vIn.markAsFinished()
        await writer.finishWriting()
        if writer.status != .completed {
            throw writer.error ?? AppleLivePhotoError.videoEncodeFailed
        }
    }

    private static func drawCGImage(_ cgImage: CGImage, into pixelBuffer: CVPixelBuffer, width: Int, height: Int) {
        CVPixelBufferLockBaseAddress(pixelBuffer, [])
        defer { CVPixelBufferUnlockBaseAddress(pixelBuffer, []) }
        guard let base = CVPixelBufferGetBaseAddress(pixelBuffer) else { return }
        let bytesPerRow = CVPixelBufferGetBytesPerRow(pixelBuffer)
        let colorSpace = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
        // BGRA little-endian = byteOrder32Little | premultipliedFirst
        let bitmapInfo = CGImageAlphaInfo.premultipliedFirst.rawValue | CGBitmapInfo.byteOrder32Little.rawValue
        if let ctx = CGContext(
            data: base,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: bytesPerRow,
            space: colorSpace,
            bitmapInfo: bitmapInfo
        ) {
            ctx.draw(cgImage, in: CGRect(x: 0, y: 0, width: width, height: height))
        }
    }

    private static func exifOrientation(from t: CGAffineTransform) -> Int32 {
        if t.a == 0 && t.b == 1.0 && t.c == -1.0 && t.d == 0 {
            return 6 // 90 CW (Portrait upright)
        } else if t.a == 0 && t.b == -1.0 && t.c == 1.0 && t.d == 0 {
            return 8 // 90 CCW
        } else if t.a == -1.0 && t.b == 0 && t.c == 0 && t.d == -1.0 {
            return 3 // 180
        }
        return 1
    }
}
