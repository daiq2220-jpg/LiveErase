import Foundation
import UIKit
import CoreGraphics

enum MediaType: String {
    case livePhoto
    case gif
    case video
    case staticImage

    var label: String {
        switch self {
        case .livePhoto: return "苹果原生实况 Live Photo"
        case .gif: return "GIF 动图"
        case .video: return "高清视频"
        case .staticImage: return "静态图片"
        }
    }

    var badge: String {
        switch self {
        case .livePhoto: return "LIVE"
        case .gif: return "GIF"
        case .video: return "VIDEO"
        case .staticImage: return "IMAGE"
        }
    }
}

enum ExportFormat: String, CaseIterable, Identifiable {
    case appleLivePhoto
    case gif
    case mp4Video
    case heicPhoto

    var id: String { rawValue }

    var label: String {
        switch self {
        case .appleLivePhoto: return "苹果原生实况图 (Live Photo)"
        case .gif: return "GIF 循环动图"
        case .mp4Video: return "高清 MOV/MP4 视频"
        case .heicPhoto: return "高清无损照片"
        }
    }

    var hint: String {
        switch self {
        case .appleLivePhoto: return "保留 HEIC 原彩画质、动态视频与原声，系统相册长按直接播放实况"
        case .gif: return "无限循环动图，适合微信/社交平台直接发送"
        case .mp4Video: return "原相机级高码率视频并保留原声"
        case .heicPhoto: return "保存高画质去水印静态照片到系统相册"
        }
    }
}

enum InpaintMode: String, CaseIterable, Identifiable {
    case textureAdapt
    case smartText
    case smoothGradient

    var id: String { rawValue }

    var label: String {
        switch self {
        case .textureAdapt: return "环境自适应"
        case .smartText: return "智能消字"
        case .smoothGradient: return "平滑渐变"
        }
    }

    var description: String {
        switch self {
        case .textureAdapt: return "多尺度 PatchMatch 纹理合成，克隆周围真实环境机理无马赛克"
        case .smartText: return "自动识别文字/角标笔画，保留字缝原图背景并精准填充"
        case .smoothGradient: return "适合纯色天空、柔和墙面等平滑无纹理背景"
        }
    }
}

struct NormalizedRect: Identifiable, Equatable {
    let id: UUID
    var left: CGFloat
    var top: CGFloat
    var right: CGFloat
    var bottom: CGFloat

    func normalized() -> NormalizedRect {
        let l = min(max(min(left, right), 0), 1)
        let r = min(max(max(left, right), 0), 1)
        let t = min(max(min(top, bottom), 0), 1)
        let b = min(max(max(top, bottom), 0), 1)
        return NormalizedRect(id: id, left: l, top: t, right: r, bottom: b)
    }
}

struct NormalizedPoint: Equatable {
    var x: CGFloat
    var y: CGFloat
}

struct NormalizedStroke: Identifiable, Equatable {
    let id: UUID
    var points: [NormalizedPoint]
    var strokeWidthFraction: CGFloat
}

struct WatermarkMaskSpec: Equatable {
    var rects: [NormalizedRect] = []
    var strokes: [NormalizedStroke] = []

    var isEmpty: Bool {
        rects.isEmpty && strokes.isEmpty
    }

    func computePaddedRoi(width: Int, height: Int, paddingPx: Int) -> CGRect? {
        guard !isEmpty, width > 1, height > 1 else { return nil }
        let wf = CGFloat(width)
        let hf = CGFloat(height)

        var minX = CGFloat.greatestFiniteMagnitude
        var minY = CGFloat.greatestFiniteMagnitude
        var maxX = -CGFloat.greatestFiniteMagnitude
        var maxY = -CGFloat.greatestFiniteMagnitude

        for raw in rects {
            let r = raw.normalized()
            minX = min(minX, r.left * wf)
            minY = min(minY, r.top * hf)
            maxX = max(maxX, r.right * wf)
            maxY = max(maxY, r.bottom * hf)
        }

        let minDim = min(wf, hf)
        for stroke in strokes {
            let halfW = (stroke.strokeWidthFraction * minDim) / 2.0 + 2.0
            for p in stroke.points {
                let px = p.x * wf
                let py = p.y * hf
                minX = min(minX, px - halfW)
                minY = min(minY, py - halfW)
                maxX = max(maxX, px + halfW)
                maxY = max(maxY, py + halfW)
            }
        }

        if minX > maxX || minY > maxY { return nil }
        let pad = CGFloat(paddingPx)
        let left = Int(max(0, min(wf - 1, floor(minX - pad))))
        let top = Int(max(0, min(hf - 1, floor(minY - pad))))
        let right = Int(max(CGFloat(left + 1), min(wf, ceil(maxX + pad))))
        let bottom = Int(max(CGFloat(top + 1), min(hf, ceil(maxY + pad))))
        return CGRect(x: left, y: top, width: right - left, height: bottom - top)
    }

    /// Renders a boolean mask ONLY for the given `roi` sub-rectangle of a `(fullWidth x fullHeight)` canvas.
    func renderRoiMask(fullWidth: Int, fullHeight: Int, roi: CGRect) -> [Bool] {
        let rw = Int(roi.width)
        let rh = Int(roi.height)
        guard rw > 0, rh > 0 else { return [] }

        let colorSpace = CGColorSpaceCreateDeviceGray()
        var grayBytes = [UInt8](repeating: 0, count: rw * rh)
        grayBytes.withUnsafeMutableBytes { ptr in
            guard let baseAddr = ptr.baseAddress,
                  let ctx = CGContext(
                    data: baseAddr,
                    width: rw,
                    height: rh,
                    bitsPerComponent: 8,
                    bytesPerRow: rw,
                    space: colorSpace,
                    bitmapInfo: CGImageAlphaInfo.none.rawValue
                  ) else { return }

            // Flip CGContext so y=0 is top-left (matching image pixel coordinates)
            ctx.translateBy(x: 0, y: CGFloat(rh))
            ctx.scaleBy(x: 1, y: -1)
            ctx.translateBy(x: -roi.origin.x, y: -roi.origin.y)

            ctx.setFillColor(gray: 1.0, alpha: 1.0)
            ctx.setStrokeColor(gray: 1.0, alpha: 1.0)
            ctx.setLineCap(.round)
            ctx.setLineJoin(.round)

            let wf = CGFloat(fullWidth)
            let hf = CGFloat(fullHeight)

            for raw in rects {
                let r = raw.normalized()
                let rect = CGRect(
                    x: r.left * wf,
                    y: r.top * hf,
                    width: (r.right - r.left) * wf,
                    height: (r.bottom - r.top) * hf
                )
                ctx.fill(rect)
            }

            let minDim = min(wf, hf)
            for stroke in strokes {
                guard !stroke.points.isEmpty else { continue }
                let sw = max(4.0, stroke.strokeWidthFraction * minDim)
                ctx.setLineWidth(sw)
                if stroke.points.count == 1 {
                    let p = stroke.points[0]
                    ctx.fillEllipse(in: CGRect(x: p.x * wf - sw / 2, y: p.y * hf - sw / 2, width: sw, height: sw))
                } else {
                    ctx.beginPath()
                    let p0 = stroke.points[0]
                    ctx.move(to: CGPoint(x: p0.x * wf, y: p0.y * hf))
                    for i in 1..<stroke.points.count {
                        let pi = stroke.points[i]
                        ctx.addLine(to: CGPoint(x: pi.x * wf, y: pi.y * hf))
                    }
                    ctx.strokePath()
                }
            }
        }

        return grayBytes.map { $0 > 127 }
    }
}

struct LoadedMedia {
    let displayName: String
    let mediaType: MediaType
    let width: Int
    let height: Int
    let durationMs: Int
    let frameCount: Int
    let previewFrames: [UIImage]
    let previewDelaysMs: [Int]
    let coverImageURL: URL?
    let videoURL: URL?
    let sourceFileURL: URL?

    var supportedExportFormats: [ExportFormat] {
        switch mediaType {
        case .livePhoto:
            return [.appleLivePhoto, .gif, .mp4Video]
        case .gif:
            return [.gif, .mp4Video]
        case .video:
            return [.mp4Video, .appleLivePhoto, .gif]
        case .staticImage:
            return [.heicPhoto]
        }
    }
}

struct ProcessingProgress {
    let stage: String
    let fraction: Double
}

struct ExportResult {
    let format: ExportFormat
    let summary: String
    let exportedFileURL: URL?
}
