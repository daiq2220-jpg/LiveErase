import Foundation
import UIKit
import Photos
import ImageIO
import UniformTypeIdentifiers

/// Unified iOS Media Loader & Frame-by-Frame Watermark Removal Pipeline.
enum MediaProcessor {

    static func loadFromPHAsset(_ asset: PHAsset) async throws -> LoadedMedia {
        let workDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("work_\(Int(Date().timeIntervalSince1970 * 1000))")
        let resources = PHAssetResource.assetResources(for: asset)
        let displayName = resources.first?.originalFilename ?? "LivePhoto"

        let (photoURL, videoURL) = try await AppleLivePhotoCodec.extractOriginalResources(from: asset, workDir: workDir)

        // 1. Native Apple Live Photo
        if (asset.mediaSubtypes.contains(.photoLive)), let vidURL = videoURL {
            let probe = try await GifVideoCodec.probeVideo(url: vidURL)
            let previews = try await GifVideoCodec.extractPreviewFrames(url: vidURL, maxFrames: 24)
            let frames = previews.isEmpty ? [UIImage(contentsOfFile: photoURL.path)].compactMap { $0 } : previews.map(\.image)
            let delays = previews.isEmpty ? [100] : previews.map(\.delayMs)

            return LoadedMedia(
                displayName: displayName,
                mediaType: .livePhoto,
                width: probe.displayWidth,
                height: probe.displayHeight,
                durationMs: probe.durationMs,
                frameCount: max(frames.count, Int((Double(probe.durationMs) / 1000.0) * Double(probe.frameRate))),
                previewFrames: frames,
                previewDelaysMs: delays,
                coverImageURL: photoURL,
                videoURL: vidURL,
                sourceFileURL: photoURL
            )
        }

        // 2. GIF inside Photos library
        if GifVideoCodec.isGifFile(url: photoURL) {
            return try loadFromFileURL(photoURL, displayNameOverride: displayName)
        }

        // 3. Video inside Photos library
        if asset.mediaType == .video {
            return try await loadVideoFromURL(photoURL, displayName: displayName)
        }

        // 4. Static image
        guard let img = UIImage(contentsOfFile: photoURL.path),
              let cg = PatchMatchInpainter.normalizedCGImage(from: img) else {
            throw AppleLivePhotoError.imageEncodeFailed
        }
        return LoadedMedia(
            displayName: displayName,
            mediaType: .staticImage,
            width: cg.width,
            height: cg.height,
            durationMs: 0,
            frameCount: 1,
            previewFrames: [UIImage(cgImage: cg)],
            previewDelaysMs: [100],
            coverImageURL: photoURL,
            videoURL: nil,
            sourceFileURL: photoURL
        )
    }

    static func loadFromFileURL(_ sourceURL: URL, displayNameOverride: String? = nil) throws -> LoadedMedia {
        let accessed = sourceURL.startAccessingSecurityScopedResource()
        defer { if accessed { sourceURL.stopAccessingSecurityScopedResource() } }

        let workDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("file_\(Int(Date().timeIntervalSince1970 * 1000))")
        try FileManager.default.createDirectory(at: workDir, withIntermediateDirectories: true)
        let localURL = workDir.appendingPathComponent(sourceURL.lastPathComponent)
        try FileManager.default.copyItem(at: sourceURL, to: localURL)
        let name = displayNameOverride ?? sourceURL.lastPathComponent

        if GifVideoCodec.isGifFile(url: localURL) {
            let decoded = GifVideoCodec.decodeGifFrames(url: localURL)
            guard let first = decoded.first else { throw AppleLivePhotoError.imageEncodeFailed }
            let w = first.image.cgImage?.width ?? Int(first.image.size.width)
            let h = first.image.cgImage?.height ?? Int(first.image.size.height)
            return LoadedMedia(
                displayName: name,
                mediaType: .gif,
                width: w,
                height: h,
                durationMs: decoded.reduce(0) { $0 + $1.delayMs },
                frameCount: decoded.count,
                previewFrames: decoded.map(\.image),
                previewDelaysMs: decoded.map(\.delayMs),
                coverImageURL: nil,
                videoURL: nil,
                sourceFileURL: localURL
            )
        }

        guard let img = UIImage(contentsOfFile: localURL.path),
              let cg = PatchMatchInpainter.normalizedCGImage(from: img) else {
            throw AppleLivePhotoError.imageEncodeFailed
        }
        return LoadedMedia(
            displayName: name,
            mediaType: .staticImage,
            width: cg.width,
            height: cg.height,
            durationMs: 0,
            frameCount: 1,
            previewFrames: [UIImage(cgImage: cg)],
            previewDelaysMs: [100],
            coverImageURL: localURL,
            videoURL: nil,
            sourceFileURL: localURL
        )
    }

    static func loadVideoFromURL(_ url: URL, displayName: String) async throws -> LoadedMedia {
        let probe = try await GifVideoCodec.probeVideo(url: url)
        let previews = try await GifVideoCodec.extractPreviewFrames(url: url, maxFrames: 24)
        guard !previews.isEmpty else { throw AppleLivePhotoError.videoEncodeFailed }
        return LoadedMedia(
            displayName: displayName,
            mediaType: .video,
            width: probe.displayWidth,
            height: probe.displayHeight,
            durationMs: probe.durationMs,
            frameCount: max(previews.count, Int((Double(probe.durationMs) / 1000.0) * Double(probe.frameRate))),
            previewFrames: previews.map(\.image),
            previewDelaysMs: previews.map(\.delayMs),
            coverImageURL: nil,
            videoURL: url,
            sourceFileURL: url
        )
    }

    // MARK: - Export Pipeline

    static func processAndExport(
        media: LoadedMedia,
        maskSpec: WatermarkMaskSpec,
        mode: InpaintMode,
        edgeRadiusPx: Float,
        exportFormat: ExportFormat,
        onProgress: @escaping @Sendable (ProcessingProgress) -> Void
    ) async throws -> ExportResult {
        let outDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("export_\(Int(Date().timeIntervalSince1970 * 1000))")
        try FileManager.default.createDirectory(at: outDir, withIntermediateDirectories: true)

        switch exportFormat {
        case .appleLivePhoto:
            let assetId = UUID().uuidString
            onProgress(ProcessingProgress(stage: "正在无损修复实况高清封面...", fraction: 0.06))

            // 1. Inpaint high-res cover image (or extract first frame if converting Video -> Live Photo)
            let baseCoverCG: CGImage
            if let coverURL = media.coverImageURL,
               let uiImg = UIImage(contentsOfFile: coverURL.path),
               let cg = PatchMatchInpainter.normalizedCGImage(from: uiImg) {
                baseCoverCG = cg
            } else if let firstPreview = media.previewFrames.first,
                      let cg = PatchMatchInpainter.normalizedCGImage(from: firstPreview) {
                baseCoverCG = cg
            } else {
                throw AppleLivePhotoError.imageEncodeFailed
            }

            let repairedCoverCG = PatchMatchInpainter.inpaint(
                cgImage: baseCoverCG,
                maskSpec: maskSpec,
                mode: mode,
                edgeRadiusPx: edgeRadiusPx
            )
            let pairedPhotoURL = try AppleLivePhotoCodec.writeLivePhotoCoverImage(
                repairedCGImage: repairedCoverCG,
                originalCoverURL: media.coverImageURL,
                outputDir: outDir,
                assetIdentifier: assetId
            )

            // 2. Inpaint every frame of the paired .mov video at camera-grade bitrate
            guard let srcVideoURL = media.videoURL else {
                throw AppleLivePhotoError.missingPairedResources
            }
            let pairedMovURL = outDir.appendingPathComponent("LiveErase_paired.mov")
            try await GifVideoCodec.processVideo(
                inputURL: srcVideoURL,
                outputURL: pairedMovURL,
                livePhotoAssetIdentifier: assetId,
                frameProcessor: { frameCG in
                    PatchMatchInpainter.inpaint(
                        cgImage: frameCG,
                        maskSpec: maskSpec,
                        mode: mode,
                        edgeRadiusPx: edgeRadiusPx
                    )
                },
                onProgress: { cur, tot in
                    let frac = 0.10 + (Double(cur) / Double(max(1, tot))) * 0.80
                    onProgress(ProcessingProgress(stage: "正在逐帧修复实况动态视频 (\(cur)/\(tot))", fraction: frac))
                }
            )

            // 3. Save paired Live Photo directly into iPhone Photos library
            onProgress(ProcessingProgress(stage: "正在写入苹果系统相册 (保留 LIVE 实况标签)...", fraction: 0.95))
            try await AppleLivePhotoCodec.savePairedLivePhotoToLibrary(photoURL: pairedPhotoURL, pairedMovURL: pairedMovURL)
            onProgress(ProcessingProgress(stage: "已完成", fraction: 1.0))

            return ExportResult(
                format: .appleLivePhoto,
                summary: "已作为原生实况照片 (Live Photo) 保存至苹果「照片」App，长按即可高清播放。",
                exportedFileURL: pairedPhotoURL
            )

        case .gif:
            let sourceFrames: [UIImage]
            let delays: [Int]
            if media.mediaType == .gif {
                sourceFrames = media.previewFrames
                delays = media.previewDelaysMs
            } else if let vidURL = media.videoURL {
                onProgress(ProcessingProgress(stage: "正在采样动态帧...", fraction: 0.05))
                let sampled = try await GifVideoCodec.extractPreviewFrames(url: vidURL, maxFrames: 36)
                sourceFrames = sampled.map(\.image)
                delays = sampled.map(\.delayMs)
            } else {
                sourceFrames = media.previewFrames
                delays = media.previewDelaysMs
            }

            var repairedCGs: [CGImage] = []
            repairedCGs.reserveCapacity(sourceFrames.count)
            for (idx, img) in sourceFrames.enumerated() {
                guard let cg = PatchMatchInpainter.normalizedCGImage(from: img) else { continue }
                let frac = Double(idx + 1) / Double(max(1, sourceFrames.count * 2))
                onProgress(ProcessingProgress(stage: "正在逐帧修复动图 (\(idx + 1)/\(sourceFrames.count))", fraction: frac))
                repairedCGs.append(
                    PatchMatchInpainter.inpaint(cgImage: cg, maskSpec: maskSpec, mode: mode, edgeRadiusPx: edgeRadiusPx)
                )
            }

            let outGifURL = outDir.appendingPathComponent("LiveErase.gif")
            try GifVideoCodec.encodeGif(frames: repairedCGs, delaysMs: delays, outputURL: outGifURL) { cur, tot in
                let frac = 0.5 + (Double(cur) / Double(max(1, tot))) * 0.44
                onProgress(ProcessingProgress(stage: "正在编码高清 GIF (\(cur)/\(tot))", fraction: frac))
            }

            onProgress(ProcessingProgress(stage: "正在保存 GIF 到系统相册...", fraction: 0.97))
            try await AppleLivePhotoCodec.saveSingleImageToLibrary(imageURL: outGifURL)
            onProgress(ProcessingProgress(stage: "已完成", fraction: 1.0))

            return ExportResult(
                format: .gif,
                summary: "高清循环 GIF 动图已保存至苹果「照片」App，也可点击下方直接分享文件。",
                exportedFileURL: outGifURL
            )

        case .mp4Video:
            let outMp4URL = outDir.appendingPathComponent("LiveErase.mp4")
            if let vidURL = media.videoURL {
                try await GifVideoCodec.processVideo(
                    inputURL: vidURL,
                    outputURL: outMp4URL,
                    livePhotoAssetIdentifier: nil,
                    frameProcessor: { frameCG in
                        PatchMatchInpainter.inpaint(cgImage: frameCG, maskSpec: maskSpec, mode: mode, edgeRadiusPx: edgeRadiusPx)
                    },
                    onProgress: { cur, tot in
                        let frac = Double(cur) / Double(max(1, tot)) * 0.93
                        onProgress(ProcessingProgress(stage: "正在逐帧修复高清视频 (\(cur)/\(tot))", fraction: frac))
                    }
                )
            } else {
                var repairedCGs: [CGImage] = []
                for (idx, img) in media.previewFrames.enumerated() {
                    guard let cg = PatchMatchInpainter.normalizedCGImage(from: img) else { continue }
                    let frac = Double(idx + 1) / Double(max(1, media.previewFrames.count * 2))
                    onProgress(ProcessingProgress(stage: "正在修复帧 (\(idx + 1)/\(media.previewFrames.count))", fraction: frac))
                    repairedCGs.append(
                        PatchMatchInpainter.inpaint(cgImage: cg, maskSpec: maskSpec, mode: mode, edgeRadiusPx: edgeRadiusPx)
                    )
                }
                try await GifVideoCodec.encodeFramesToMp4(frames: repairedCGs, delaysMs: media.previewDelaysMs, outputURL: outMp4URL) { cur, tot in
                    let frac = 0.5 + (Double(cur) / Double(max(1, tot))) * 0.44
                    onProgress(ProcessingProgress(stage: "正在封装 MP4 (\(cur)/\(tot))", fraction: frac))
                }
            }

            onProgress(ProcessingProgress(stage: "正在保存视频到系统相册...", fraction: 0.97))
            try await AppleLivePhotoCodec.saveVideoToLibrary(videoURL: outMp4URL)
            onProgress(ProcessingProgress(stage: "已完成", fraction: 1.0))

            return ExportResult(
                format: .mp4Video,
                summary: "高清无水印视频已保存至苹果「照片」App。",
                exportedFileURL: outMp4URL
            )

        case .heicPhoto:
            onProgress(ProcessingProgress(stage: "正在高清修复图片...", fraction: 0.35))
            guard let first = media.previewFrames.first,
                  let cg = PatchMatchInpainter.normalizedCGImage(from: first) else {
                throw AppleLivePhotoError.imageEncodeFailed
            }
            let repaired = PatchMatchInpainter.inpaint(cgImage: cg, maskSpec: maskSpec, mode: mode, edgeRadiusPx: edgeRadiusPx)
            let outJpg = outDir.appendingPathComponent("LiveErase.jpg")
            guard let dest = CGImageDestinationCreateWithURL(outJpg as CFURL, UTType.jpeg.identifier as CFString, 1, nil) else {
                throw AppleLivePhotoError.imageEncodeFailed
            }
            let opts: [String: Any] = [kCGImageDestinationLossyCompressionQuality as String: 0.96]
            CGImageDestinationAddImage(dest, repaired, opts as CFDictionary)
            guard CGImageDestinationFinalize(dest) else { throw AppleLivePhotoError.imageEncodeFailed }

            onProgress(ProcessingProgress(stage: "正在保存至系统相册...", fraction: 0.95))
            try await AppleLivePhotoCodec.saveSingleImageToLibrary(imageURL: outJpg)
            onProgress(ProcessingProgress(stage: "已完成", fraction: 1.0))

            return ExportResult(
                format: .heicPhoto,
                summary: "高清图片已保存至苹果「照片」App。",
                exportedFileURL: outJpg
            )
        }
    }
}
