import Foundation
import UIKit
import Photos
import ImageIO
import UniformTypeIdentifiers
import AVFoundation
import CoreMedia

struct ScannedIOSLivePhoto: Identifiable {
    let id: String
    let asset: PHAsset
    let creationDate: Date?
    let pixelWidth: Int
    let pixelHeight: Int
}

enum AppleLivePhotoError: LocalizedError {
    case permissionDenied
    case missingPairedResources
    case imageEncodeFailed
    case videoEncodeFailed
    case saveToPhotosFailed(String)

    var errorDescription: String? {
        switch self {
        case .permissionDenied:
            return "请在系统「设置 → 隐私与安全性 → 照片」中允许「灵动去印」完全访问照片。"
        case .missingPairedResources:
            return "未找到该实况照片的原图或动态视频轨道（请确认 iCloud 原图已可下载）。"
        case .imageEncodeFailed:
            return "写入苹果实况封面图 MakerApple 元数据失败。"
        case .videoEncodeFailed:
            return "编码苹果实况 QuickTime 动态视频失败。"
        case .saveToPhotosFailed(let msg):
            return "保存到苹果相册失败：\(msg)"
        }
    }
}

/// Handles reading native Apple Live Photos (`PHAsset` photo + paired `.mov` resources) at 100%
/// original camera quality, injecting `MakerApple["17"]` + QuickTime `content.identifier` +
/// `still-image-time` metadata, and saving genuine playable Live Photos back into iOS Photos.
enum AppleLivePhotoCodec {

    static func requestPhotoPermission() async -> Bool {
        let current = PHPhotoLibrary.authorizationStatus(for: .readWrite)
        if current == .authorized || current == .limited {
            return true
        }
        let status = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
        return status == .authorized || status == .limited
    }

    static func scanLivePhotosInLibrary(limit: Int = 90) async throws -> [ScannedIOSLivePhoto] {
        guard await requestPhotoPermission() else {
            throw AppleLivePhotoError.permissionDenied
        }

        let opts = PHFetchOptions()
        opts.predicate = NSPredicate(format: "(mediaSubtype & %d) != 0", PHAssetMediaSubtype.photoLive.rawValue)
        opts.sortDescriptors = [NSSortDescriptor(key: "creationDate", ascending: false)]
        opts.fetchLimit = limit

        let result = PHAsset.fetchAssets(with: .image, options: opts)
        var items: [ScannedIOSLivePhoto] = []
        items.reserveCapacity(result.count)

        result.enumerateObjects { asset, _, _ in
            items.append(
                ScannedIOSLivePhoto(
                    id: asset.localIdentifier,
                    asset: asset,
                    creationDate: asset.creationDate,
                    pixelWidth: asset.pixelWidth,
                    pixelHeight: asset.pixelHeight
                )
            )
        }
        return items
    }

    /// Extracts the untouched original still photo file and paired `.mov` video file of a `PHAsset`.
    static func extractOriginalResources(from asset: PHAsset, workDir: URL) async throws -> (photoURL: URL, videoURL: URL?) {
        try FileManager.default.createDirectory(at: workDir, withIntermediateDirectories: true)
        let resources = PHAssetResource.assetResources(for: asset)

        // If asset is a plain video
        if asset.mediaType == .video {
            guard let vidRes = resources.first(where: { $0.type == .fullSizeVideo }) ??
                resources.first(where: { $0.type == .video }) else {
                throw AppleLivePhotoError.missingPairedResources
            }
            let ext = (vidRes.originalFilename as NSString).pathExtension
            let outVid = workDir.appendingPathComponent("source_video.\(ext.isEmpty ? "mov" : ext)")
            try await writeAssetResource(vidRes, to: outVid)
            return (outVid, outVid)
        }

        let photoRes = resources.first(where: { $0.type == .fullSizePhoto }) ??
            resources.first(where: { $0.type == .photo })
        let pairedVidRes = resources.first(where: { $0.type == .fullSizePairedVideo }) ??
            resources.first(where: { $0.type == .pairedVideo })

        guard let photoRes else {
            throw AppleLivePhotoError.missingPairedResources
        }

        let photoExt = (photoRes.originalFilename as NSString).pathExtension
        let photoURL = workDir.appendingPathComponent("orig_cover.\(photoExt.isEmpty ? "heic" : photoExt)")
        try await writeAssetResource(photoRes, to: photoURL)

        var videoURL: URL?
        if let pairedVidRes {
            let vidExt = (pairedVidRes.originalFilename as NSString).pathExtension
            let vURL = workDir.appendingPathComponent("orig_paired.\(vidExt.isEmpty ? "mov" : vidExt)")
            try await writeAssetResource(pairedVidRes, to: vURL)
            videoURL = vURL
        }

        return (photoURL, videoURL)
    }

    private static func writeAssetResource(_ resource: PHAssetResource, to destURL: URL) async throws {
        if FileManager.default.fileExists(atPath: destURL.path) {
            try? FileManager.default.removeItem(at: destURL)
        }
        let opts = PHAssetResourceRequestOptions()
        opts.isNetworkAccessAllowed = true

        try await withCheckedThrowingContinuation { (cont: CheckedContinuation<Void, Error>) in
            PHAssetResourceManager.default().writeData(for: resource, toFile: destURL, options: opts) { error in
                if let error {
                    cont.resume(throwing: error)
                } else {
                    cont.resume(returning: ())
                }
            }
        }
    }

    /// Writes a high-resolution cover image (HEIC preferred on iOS 15.1+, JPEG fallback) containing
    /// original EXIF properties + Apple MakerNote `["17": assetIdentifier]` for Live Photo pairing.
    static func writeLivePhotoCoverImage(
        repairedCGImage: CGImage,
        originalCoverURL: URL?,
        outputDir: URL,
        assetIdentifier: String
    ) throws -> URL {
        var metadata: [String: Any] = [:]
        if let origURL = originalCoverURL,
           let src = CGImageSourceCreateWithURL(origURL as CFURL, nil),
           let props = CGImageSourceCopyPropertiesAtIndex(src, 0, nil) as? [String: Any] {
            metadata = props
        }

        // Repaired CGImage is already oriented upright
        metadata[kCGImagePropertyOrientation as String] = 1
        metadata[kCGImageDestinationLossyCompressionQuality as String] = 0.96

        var makerApple = (metadata[kCGImagePropertyMakerAppleDictionary as String] as? [String: Any]) ?? [:]
        makerApple["17"] = assetIdentifier
        metadata[kCGImagePropertyMakerAppleDictionary as String] = makerApple

        let heicURL = outputDir.appendingPathComponent("LiveErase_\(UUID().uuidString.prefix(8)).heic")
        if let heicDest = CGImageDestinationCreateWithURL(heicURL as CFURL, UTType.heic.identifier as CFString, 1, nil) {
            CGImageDestinationAddImage(heicDest, repairedCGImage, metadata as CFDictionary)
            if CGImageDestinationFinalize(heicDest) {
                return heicURL
            }
        }

        let jpgURL = outputDir.appendingPathComponent("LiveErase_\(UUID().uuidString.prefix(8)).jpg")
        guard let jpgDest = CGImageDestinationCreateWithURL(jpgURL as CFURL, UTType.jpeg.identifier as CFString, 1, nil) else {
            throw AppleLivePhotoError.imageEncodeFailed
        }
        CGImageDestinationAddImage(jpgDest, repairedCGImage, metadata as CFDictionary)
        guard CGImageDestinationFinalize(jpgDest) else {
            throw AppleLivePhotoError.imageEncodeFailed
        }
        return jpgURL
    }

    /// Saves paired cover image + `.mov` video into the iPhone's native Photos library as a genuine Live Photo.
    static func savePairedLivePhotoToLibrary(photoURL: URL, pairedMovURL: URL) async throws {
        guard await requestPhotoPermission() else {
            throw AppleLivePhotoError.permissionDenied
        }
        try await withCheckedThrowingContinuation { (cont: CheckedContinuation<Void, Error>) in
            PHPhotoLibrary.shared().performChanges({
                let req = PHAssetCreationRequest.forAsset()
                let photoOpts = PHAssetResourceCreationOptions()
                photoOpts.shouldMoveFile = false
                req.addResource(with: .photo, fileURL: photoURL, options: photoOpts)

                let videoOpts = PHAssetResourceCreationOptions()
                videoOpts.shouldMoveFile = false
                req.addResource(with: .pairedVideo, fileURL: pairedMovURL, options: videoOpts)
            }, completionHandler: { success, error in
                if success {
                    cont.resume(returning: ())
                } else {
                    cont.resume(throwing: AppleLivePhotoError.saveToPhotosFailed(error?.localizedDescription ?? "未知错误"))
                }
            })
        }
    }

    static func saveSingleImageToLibrary(imageURL: URL) async throws {
        guard await requestPhotoPermission() else {
            throw AppleLivePhotoError.permissionDenied
        }
        try await withCheckedThrowingContinuation { (cont: CheckedContinuation<Void, Error>) in
            PHPhotoLibrary.shared().performChanges({
                _ = PHAssetChangeRequest.creationRequestForAssetFromImage(atFileURL: imageURL)
            }, completionHandler: { success, error in
                if success {
                    cont.resume(returning: ())
                } else {
                    cont.resume(throwing: AppleLivePhotoError.saveToPhotosFailed(error?.localizedDescription ?? "未知错误"))
                }
            })
        }
    }

    static func saveVideoToLibrary(videoURL: URL) async throws {
        guard await requestPhotoPermission() else {
            throw AppleLivePhotoError.permissionDenied
        }
        try await withCheckedThrowingContinuation { (cont: CheckedContinuation<Void, Error>) in
            PHPhotoLibrary.shared().performChanges({
                _ = PHAssetChangeRequest.creationRequestForAssetFromVideo(atFileURL: videoURL)
            }, completionHandler: { success, error in
                if success {
                    cont.resume(returning: ())
                } else {
                    cont.resume(throwing: AppleLivePhotoError.saveToPhotosFailed(error?.localizedDescription ?? "未知错误"))
                }
            })
        }
    }
}
