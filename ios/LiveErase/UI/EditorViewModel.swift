import Foundation
import SwiftUI
import Photos
import PhotosUI
import UniformTypeIdentifiers

enum MaskTool {
    case rect
    case brush
}

@MainActor
final class EditorViewModel: ObservableObject {

    @Published var media: LoadedMedia?
    @Published var isLoadingMedia = false
    @Published var isScanningLivePhotos = false
    @Published var showLivePhotoPicker = false
    @Published var scannedLivePhotos: [ScannedIOSLivePhoto] = []

    @Published var activeTool: MaskTool = .rect
    @Published var brushWidthFraction: CGFloat = 0.045
    @Published var maskSpec = WatermarkMaskSpec()
    @Published var inpaintMode: InpaintMode = .textureAdapt
    @Published var edgeRadiusPx: Float = 6.0

    @Published var currentFrameIndex = 0
    @Published var isPlaying = false
    @Published var showPreviewRepaired = false
    @Published var previewRepairedImage: UIImage?
    @Published var isGeneratingPreview = false

    @Published var selectedExportFormat: ExportFormat = .appleLivePhoto
    @Published var processingProgress: ProcessingProgress?
    @Published var exportResult: ExportResult?
    @Published var errorMessage: String?

    private var undoStack: [WatermarkMaskSpec] = []
    private var playbackTask: Task<Void, Never>?

    // MARK: - Media Loading

    func scanDeviceLivePhotos() {
        isScanningLivePhotos = true
        showLivePhotoPicker = true
        errorMessage = nil

        Task {
            do {
                let items = try await AppleLivePhotoCodec.scanLivePhotosInLibrary()
                self.scannedLivePhotos = items
                self.isScanningLivePhotos = false
            } catch {
                self.isScanningLivePhotos = false
                self.showLivePhotoPicker = false
                self.errorMessage = error.localizedDescription
            }
        }
    }

    func selectScannedLivePhoto(_ item: ScannedIOSLivePhoto) {
        showLivePhotoPicker = false
        loadPHAsset(item.asset)
    }

    func handlePHPickerResult(_ result: PHPickerResult) {
        if let localId = result.assetIdentifier {
            let fetched = PHAsset.fetchAssets(withLocalIdentifiers: [localId], options: nil)
            if let asset = fetched.firstObject {
                loadPHAsset(asset)
                return
            }
        }

        // Fallback when Photo Library access is limited without assetIdentifier
        isLoadingMedia = true
        errorMessage = nil
        let provider = result.itemProvider
        provider.loadFileRepresentation(forTypeIdentifier: UTType.item.identifier) { [weak self] url, err in
            guard let url else {
                Task { @MainActor in
                    self?.isLoadingMedia = false
                    self?.errorMessage = err?.localizedDescription ?? "无法读取所选媒体"
                }
                return
            }
            let tempCopy = FileManager.default.temporaryDirectory
                .appendingPathComponent("pick_\(UUID().uuidString)_\(url.lastPathComponent)")
            try? FileManager.default.copyItem(at: url, to: tempCopy)
            Task { @MainActor in
                self?.loadFileURL(tempCopy)
            }
        }
    }

    func loadPHAsset(_ asset: PHAsset) {
        stopPlayback()
        isLoadingMedia = true
        errorMessage = nil
        exportResult = nil
        showPreviewRepaired = false
        previewRepairedImage = nil

        Task {
            do {
                let loaded = try await Task.detached(priority: .userInitiated) {
                    try await MediaProcessor.loadFromPHAsset(asset)
                }.value
                applyLoadedMedia(loaded)
            } catch {
                isLoadingMedia = false
                errorMessage = error.localizedDescription
            }
        }
    }

    func loadFileURL(_ url: URL) {
        stopPlayback()
        isLoadingMedia = true
        errorMessage = nil
        exportResult = nil
        showPreviewRepaired = false
        previewRepairedImage = nil

        Task {
            do {
                let ext = url.pathExtension.lowercased()
                let isVideo = ["mp4", "mov", "m4v"].contains(ext)
                let loaded: LoadedMedia
                if isVideo {
                    loaded = try await MediaProcessor.loadVideoFromURL(url, displayName: url.lastPathComponent)
                } else {
                    loaded = try await Task.detached(priority: .userInitiated) {
                        try MediaProcessor.loadFromFileURL(url)
                    }.value
                }
                applyLoadedMedia(loaded)
            } catch {
                isLoadingMedia = false
                errorMessage = error.localizedDescription
            }
        }
    }

    private func applyLoadedMedia(_ loaded: LoadedMedia) {
        undoStack.removeAll()
        media = loaded
        maskSpec = WatermarkMaskSpec()
        currentFrameIndex = 0
        selectedExportFormat = loaded.supportedExportFormats.first ?? .appleLivePhoto
        isLoadingMedia = false
    }

    func closeMedia() {
        stopPlayback()
        undoStack.removeAll()
        media = nil
        maskSpec = WatermarkMaskSpec()
        previewRepairedImage = nil
        showPreviewRepaired = false
        exportResult = nil
    }

    // MARK: - Mask Editing

    func addRect(left: CGFloat, top: CGFloat, right: CGFloat, bottom: CGFloat) {
        let norm = NormalizedRect(id: UUID(), left: left, top: top, right: right, bottom: bottom).normalized()
        guard (norm.right - norm.left) >= 0.01, (norm.bottom - norm.top) >= 0.01 else { return }
        pushUndo()
        maskSpec.rects.append(norm)
        showPreviewRepaired = false
    }

    func addStroke(points: [NormalizedPoint]) {
        guard !points.isEmpty else { return }
        pushUndo()
        maskSpec.strokes.append(
            NormalizedStroke(id: UUID(), points: points, strokeWidthFraction: brushWidthFraction)
        )
        showPreviewRepaired = false
    }

    func undo() {
        guard let prev = undoStack.popLast() else { return }
        maskSpec = prev
        showPreviewRepaired = false
    }

    func clearMask() {
        guard !maskSpec.isEmpty else { return }
        pushUndo()
        maskSpec = WatermarkMaskSpec()
        showPreviewRepaired = false
    }

    func setMode(_ mode: InpaintMode) {
        inpaintMode = mode
        if showPreviewRepaired {
            refreshSingleFramePreview()
        }
    }

    private func pushUndo() {
        undoStack.append(maskSpec)
        if undoStack.count > 25 {
            undoStack.removeFirst()
        }
    }

    // MARK: - Playback & Single-Frame Instant Preview

    func seekFrame(_ index: Int) {
        guard let media else { return }
        currentFrameIndex = min(max(0, index), max(0, media.previewFrames.count - 1))
        showPreviewRepaired = false
    }

    func togglePlayback() {
        if isPlaying {
            stopPlayback()
        } else {
            startPlayback()
        }
    }

    private func startPlayback() {
        guard let media, media.previewFrames.count > 1 else { return }
        isPlaying = true
        showPreviewRepaired = false
        playbackTask?.cancel()
        playbackTask = Task {
            while !Task.isCancelled {
                guard let m = self.media, !m.previewFrames.isEmpty else { break }
                let idx = self.currentFrameIndex
                let waitMs = idx < m.previewDelaysMs.count ? m.previewDelaysMs[idx] : 80
                let clampedNs = UInt64(min(300, max(30, waitMs))) * 1_000_000
                try? await Task.sleep(nanoseconds: clampedNs)
                if Task.isCancelled { break }
                self.currentFrameIndex = (idx + 1) % m.previewFrames.count
            }
        }
    }

    func stopPlayback() {
        playbackTask?.cancel()
        playbackTask = nil
        isPlaying = false
    }

    func toggleSingleFramePreview() {
        if showPreviewRepaired {
            showPreviewRepaired = false
            return
        }
        if maskSpec.isEmpty {
            errorMessage = "请先在画面上框选或涂抹需要去除的水印区域"
            return
        }
        stopPlayback()
        refreshSingleFramePreview()
    }

    private func refreshSingleFramePreview() {
        guard let media, currentFrameIndex < media.previewFrames.count else { return }
        let frameImg = media.previewFrames[currentFrameIndex]
        let spec = maskSpec
        let mode = inpaintMode
        let rad = edgeRadiusPx
        isGeneratingPreview = true

        Task {
            let repaired = await Task.detached(priority: .userInitiated) { () -> UIImage? in
                guard let cg = PatchMatchInpainter.normalizedCGImage(from: frameImg) else { return nil }
                let outCG = PatchMatchInpainter.inpaint(cgImage: cg, maskSpec: spec, mode: mode, edgeRadiusPx: rad)
                return UIImage(cgImage: outCG)
            }.value

            self.isGeneratingPreview = false
            if let repaired {
                self.previewRepairedImage = repaired
                self.showPreviewRepaired = true
            }
        }
    }

    // MARK: - Full Export

    func startExport() {
        guard let media else { return }
        if maskSpec.isEmpty {
            errorMessage = "请先框选或涂抹需要去除的水印区域"
            return
        }
        stopPlayback()
        processingProgress = ProcessingProgress(stage: "准备处理...", fraction: 0.02)

        let spec = maskSpec
        let mode = inpaintMode
        let rad = edgeRadiusPx
        let fmt = selectedExportFormat

        Task {
            do {
                let res = try await Task.detached(priority: .userInitiated) {
                    try await MediaProcessor.processAndExport(
                        media: media,
                        maskSpec: spec,
                        mode: mode,
                        edgeRadiusPx: rad,
                        exportFormat: fmt,
                        onProgress: { prog in
                            Task { @MainActor in
                                self.processingProgress = prog
                            }
                        }
                    )
                }.value
                self.processingProgress = nil
                self.exportResult = res
            } catch {
                self.processingProgress = nil
                self.errorMessage = "导出失败：\(error.localizedDescription)"
            }
        }
    }
}
