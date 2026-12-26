import SwiftUI

struct EditorView: View {
    @ObservedObject var vm: EditorViewModel
    @State private var showExportSheet = false

    var body: some View {
        if let media = vm.media {
            VStack(spacing: 0) {
                // Top Bar
                HStack {
                    Button {
                        vm.closeMedia()
                    } label: {
                        Image(systemName: "chevron.left")
                            .font(.system(size: 18, weight: .semibold))
                            .foregroundColor(AppTheme.textPrimary)
                            .frame(width: 38, height: 38)
                            .background(AppTheme.surfaceElevated)
                            .clipShape(Circle())
                    }

                    VStack(alignment: .leading, spacing: 2) {
                        HStack(spacing: 6) {
                            let badgeColor = media.mediaType == .livePhoto ? AppTheme.liveEmerald : AppTheme.accentCyan
                            Text(media.mediaType.badge)
                                .font(.system(size: 10, weight: .bold))
                                .foregroundColor(badgeColor)
                                .padding(.horizontal, 6)
                                .padding(.vertical, 2)
                                .background(badgeColor.opacity(0.2))
                                .clipShape(RoundedRectangle(cornerRadius: 5))

                            Text(media.mediaType.label)
                                .font(.system(size: 15, weight: .semibold))
                                .foregroundColor(AppTheme.textPrimary)
                                .lineLimit(1)
                        }
                        Text("\(media.width)×\(media.height) · \(media.frameCount) 帧")
                            .font(.system(size: 12))
                            .foregroundColor(AppTheme.textSecondary)
                    }
                    .padding(.leading, 4)

                    Spacer()

                    Button {
                        showExportSheet = true
                    } label: {
                        HStack(spacing: 5) {
                            Image(systemName: "square.and.arrow.down")
                                .font(.system(size: 14, weight: .bold))
                            Text("导出")
                                .font(.system(size: 14, weight: .bold))
                        }
                        .foregroundColor(Color(red: 0.03, green: 0.18, blue: 0.28))
                        .padding(.horizontal, 16)
                        .padding(.vertical, 9)
                        .background(vm.maskSpec.isEmpty ? AppTheme.surfaceElevated : AppTheme.accentCyan)
                        .clipShape(RoundedRectangle(cornerRadius: 12))
                    }
                    .disabled(vm.maskSpec.isEmpty || vm.processingProgress != nil)
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 8)

                // Interactive Mask Canvas
                ZStack {
                    RoundedRectangle(cornerRadius: 18)
                        .fill(Color(red: 0.027, green: 0.035, blue: 0.051))

                    let activeImage: UIImage? = {
                        if vm.showPreviewRepaired, let rep = vm.previewRepairedImage {
                            return rep
                        }
                        guard vm.currentFrameIndex < media.previewFrames.count else { return nil }
                        return media.previewFrames[vm.currentFrameIndex]
                    }()

                    if let activeImage {
                        MaskCanvasView(
                            uiImage: activeImage,
                            activeTool: vm.activeTool,
                            brushWidthFraction: vm.brushWidthFraction,
                            maskSpec: vm.maskSpec,
                            isPreviewMode: vm.showPreviewRepaired,
                            onRectFinished: { l, t, r, b in vm.addRect(left: l, top: t, right: r, bottom: b) },
                            onStrokeFinished: { pts in vm.addStroke(points: pts) }
                        )
                    }

                    if vm.isGeneratingPreview {
                        HStack(spacing: 10) {
                            ProgressView().tint(AppTheme.accentCyan)
                            Text("正在生成纹理合成预览...")
                                .font(.system(size: 13))
                                .foregroundColor(AppTheme.textPrimary)
                        }
                        .padding(.horizontal, 16)
                        .padding(.vertical, 12)
                        .background(Color.black.opacity(0.75))
                        .clipShape(RoundedRectangle(cornerRadius: 12))
                    }

                    if vm.showPreviewRepaired {
                        VStack {
                            Text("单帧修复效果预览中（再点「看原图」返回编辑）")
                                .font(.system(size: 12, weight: .medium))
                                .foregroundColor(.white)
                                .padding(.horizontal, 12)
                                .padding(.vertical, 5)
                                .background(AppTheme.liveEmerald.opacity(0.92))
                                .clipShape(Capsule())
                                .padding(.top, 10)
                            Spacer()
                        }
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 6)

                // Timeline Scrubber
                if media.previewFrames.count > 1 {
                    HStack(spacing: 10) {
                        Button {
                            vm.togglePlayback()
                        } label: {
                            Image(systemName: vm.isPlaying ? "pause.fill" : "play.fill")
                                .font(.system(size: 14))
                                .foregroundColor(AppTheme.accentCyan)
                                .frame(width: 34, height: 34)
                                .background(AppTheme.surfaceElevated)
                                .clipShape(Circle())
                        }

                        Slider(
                            value: Binding(
                                get: { Double(vm.currentFrameIndex) },
                                set: { vm.seekFrame(Int($0.rounded())) }
                            ),
                            in: 0...Double(max(1, media.previewFrames.count - 1))
                        )
                        .tint(AppTheme.accentCyan)

                        Text("\(vm.currentFrameIndex + 1)/\(media.previewFrames.count)")
                            .font(.system(size: 12))
                            .foregroundColor(AppTheme.textSecondary)
                            .frame(width: 46, alignment: .trailing)
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 4)
                }

                // Bottom Control Dock
                VStack(spacing: 12) {
                    HStack {
                        dockToolButton(
                            icon: "viewfinder",
                            label: "框选",
                            selected: vm.activeTool == .rect && !vm.showPreviewRepaired
                        ) {
                            vm.activeTool = .rect
                            vm.showPreviewRepaired = false
                        }
                        Spacer()
                        dockToolButton(
                            icon: "paintbrush.pointed.fill",
                            label: "涂抹",
                            selected: vm.activeTool == .brush && !vm.showPreviewRepaired
                        ) {
                            vm.activeTool = .brush
                            vm.showPreviewRepaired = false
                        }
                        Spacer()
                        dockToolButton(
                            icon: "eye.fill",
                            label: vm.showPreviewRepaired ? "看原图" : "预览",
                            selected: vm.showPreviewRepaired
                        ) {
                            vm.toggleSingleFramePreview()
                        }
                        Spacer()
                        dockToolButton(icon: "arrow.uturn.backward", label: "撤销", selected: false) {
                            vm.undo()
                        }
                        Spacer()
                        dockToolButton(icon: "trash", label: "清空", selected: false) {
                            vm.clearMask()
                        }
                    }

                    if vm.activeTool == .brush {
                        HStack {
                            Text("画笔粗细")
                                .font(.system(size: 12))
                                .foregroundColor(AppTheme.textSecondary)
                                .frame(width: 58, alignment: .leading)
                            Slider(value: $vm.brushWidthFraction, in: 0.015...0.12)
                                .tint(AppTheme.maskRed)
                        }
                    }

                    // Repair Mode Selector
                    HStack(spacing: 8) {
                        ForEach(InpaintMode.allCases) { mode in
                            let isSel = vm.inpaintMode == mode
                            Button {
                                vm.setMode(mode)
                            } label: {
                                Text(mode.label)
                                    .font(.system(size: 12, weight: isSel ? .semibold : .regular))
                                    .foregroundColor(isSel ? AppTheme.accentCyan : AppTheme.textSecondary)
                                    .frame(maxWidth: .infinity)
                                    .padding(.vertical, 8)
                                    .background(isSel ? AppTheme.accentCyan.opacity(0.2) : AppTheme.surfaceElevated)
                                    .overlay(
                                        RoundedRectangle(cornerRadius: 10)
                                            .stroke(isSel ? AppTheme.accentCyan : Color.clear, lineWidth: 1)
                                    )
                                    .clipShape(RoundedRectangle(cornerRadius: 10))
                            }
                        }
                    }

                    // Edge Fusion Slider
                    HStack {
                        Text("边缘融合")
                            .font(.system(size: 12))
                            .foregroundColor(AppTheme.textSecondary)
                            .frame(width: 58, alignment: .leading)
                        Slider(value: $vm.edgeRadiusPx, in: 3...15)
                            .tint(AppTheme.accentCyan)
                        Text("\(Int(vm.edgeRadiusPx))px")
                            .font(.system(size: 12))
                            .foregroundColor(AppTheme.textSecondary)
                            .frame(width: 34, alignment: .trailing)
                    }
                }
                .padding(.horizontal, 16)
                .padding(.top, 14)
                .padding(.bottom, 12)
                .background(AppTheme.surfaceDark)
                .clipShape(RoundedRectangle(cornerRadius: 22))
            }
            .sheet(isPresented: $showExportSheet) {
                exportFormatSheet(media: media)
                    .presentationDetents([.medium])
                    .preferredColorScheme(.dark)
            }
            .overlay {
                if let prog = vm.processingProgress {
                    processingOverlay(prog)
                } else if let res = vm.exportResult {
                    exportSuccessOverlay(res)
                }
            }
        }
    }

    private func dockToolButton(icon: String, label: String, selected: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(spacing: 4) {
                Image(systemName: icon)
                    .font(.system(size: 18))
                Text(label)
                    .font(.system(size: 11, weight: selected ? .semibold : .regular))
            }
            .foregroundColor(selected ? AppTheme.accentCyan : AppTheme.textSecondary)
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .background(selected ? AppTheme.accentCyan.opacity(0.16) : Color.clear)
            .clipShape(RoundedRectangle(cornerRadius: 12))
        }
    }

    private func exportFormatSheet(media: LoadedMedia) -> some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("选择导出格式")
                .font(.system(size: 18, weight: .bold))
                .foregroundColor(AppTheme.textPrimary)

            ForEach(media.supportedExportFormats) { fmt in
                let isSel = vm.selectedExportFormat == fmt
                Button {
                    vm.selectedExportFormat = fmt
                } label: {
                    HStack {
                        VStack(alignment: .leading, spacing: 3) {
                            Text(fmt.label)
                                .font(.system(size: 15, weight: .semibold))
                                .foregroundColor(AppTheme.textPrimary)
                            Text(fmt.hint)
                                .font(.system(size: 12))
                                .foregroundColor(AppTheme.textSecondary)
                                .multilineTextAlignment(.leading)
                        }
                        Spacer()
                        if isSel {
                            Image(systemName: "checkmark.circle.fill")
                                .foregroundColor(AppTheme.accentCyan)
                                .font(.system(size: 20))
                        }
                    }
                    .padding(14)
                    .background(isSel ? AppTheme.accentCyan.opacity(0.15) : AppTheme.surfaceElevated)
                    .overlay(
                        RoundedRectangle(cornerRadius: 12)
                            .stroke(isSel ? AppTheme.accentCyan : Color.clear, lineWidth: 1)
                    )
                    .clipShape(RoundedRectangle(cornerRadius: 12))
                }
            }

            Spacer()

            Button {
                showExportSheet = false
                vm.startExport()
            } label: {
                Text("开始高清无痕去水印")
                    .font(.system(size: 16, weight: .bold))
                    .foregroundColor(Color(red: 0.03, green: 0.18, blue: 0.28))
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 14)
                    .background(AppTheme.accentCyan)
                    .clipShape(RoundedRectangle(cornerRadius: 14))
            }
        }
        .padding(20)
        .background(AppTheme.surfaceDark.ignoresSafeArea())
    }

    private func processingOverlay(_ prog: ProcessingProgress) -> some View {
        ZStack {
            Color.black.opacity(0.65).ignoresSafeArea()
            VStack(alignment: .leading, spacing: 14) {
                Text("正在本地高清修复中")
                    .font(.system(size: 17, weight: .bold))
                    .foregroundColor(AppTheme.textPrimary)
                Text(prog.stage)
                    .font(.system(size: 14))
                    .foregroundColor(AppTheme.textSecondary)
                ProgressView(value: min(1.0, max(0.0, prog.fraction)))
                    .tint(AppTheme.accentCyan)
                Text("\(Int((prog.fraction * 100).rounded()))%")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundColor(AppTheme.accentCyan)
            }
            .padding(22)
            .frame(maxWidth: 320)
            .background(AppTheme.surfaceDark)
            .clipShape(RoundedRectangle(cornerRadius: 18))
        }
    }

    private func exportSuccessOverlay(_ result: ExportResult) -> some View {
        ZStack {
            Color.black.opacity(0.65).ignoresSafeArea()
            VStack(spacing: 14) {
                Image(systemName: "checkmark.circle.fill")
                    .font(.system(size: 42))
                    .foregroundColor(AppTheme.liveEmerald)
                Text("已保存到苹果「照片」")
                    .font(.system(size: 18, weight: .bold))
                    .foregroundColor(AppTheme.textPrimary)
                Text(result.summary)
                    .font(.system(size: 13))
                    .foregroundColor(AppTheme.textSecondary)
                    .multilineTextAlignment(.center)

                HStack(spacing: 12) {
                    Button {
                        vm.exportResult = nil
                    } label: {
                        Text("继续编辑")
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundColor(AppTheme.textPrimary)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 11)
                            .background(AppTheme.surfaceElevated)
                            .clipShape(RoundedRectangle(cornerRadius: 12))
                    }

                    if let fileURL = result.exportedFileURL {
                        ShareLink(item: fileURL) {
                            HStack(spacing: 4) {
                                Image(systemName: "square.and.arrow.up")
                                Text("分享文件")
                            }
                            .font(.system(size: 14, weight: .bold))
                            .foregroundColor(Color(red: 0.03, green: 0.18, blue: 0.28))
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 11)
                            .background(AppTheme.accentCyan)
                            .clipShape(RoundedRectangle(cornerRadius: 12))
                        }
                    }
                }
                .padding(.top, 4)
            }
            .padding(22)
            .frame(maxWidth: 320)
            .background(AppTheme.surfaceDark)
            .clipShape(RoundedRectangle(cornerRadius: 20))
        }
    }
}

private struct MaskCanvasView: View {
    let uiImage: UIImage
    let activeTool: MaskTool
    let brushWidthFraction: CGFloat
    let maskSpec: WatermarkMaskSpec
    let isPreviewMode: Bool
    let onRectFinished: (CGFloat, CGFloat, CGFloat, CGFloat) -> Void
    let onStrokeFinished: ([NormalizedPoint]) -> Void

    @State private var dragStart: CGPoint?
    @State private var dragCurrent: CGPoint?
    @State private var activeStroke: [NormalizedPoint] = []

    var body: some View {
        GeometryReader { geo in
            let container = geo.size
            let fit = fittedRect(container: container, imageSize: uiImage.size)

            ZStack {
                Image(uiImage: uiImage)
                    .resizable()
                    .scaledToFit()
                    .frame(width: container.width, height: container.height)

                if !isPreviewMode {
                    Canvas { ctx, _ in
                        let ox = fit.origin.x
                        let oy = fit.origin.y
                        let dw = fit.size.width
                        let dh = fit.size.height
                        let minDim = min(dw, dh)

                        // Committed rectangles
                        for r in maskSpec.rects {
                            let rect = CGRect(
                                x: ox + r.left * dw,
                                y: oy + r.top * dh,
                                width: (r.right - r.left) * dw,
                                height: (r.bottom - r.top) * dh
                            )
                            ctx.fill(Path(rect), with: .color(AppTheme.maskRed.opacity(0.45)))
                            ctx.stroke(Path(rect), with: .color(AppTheme.maskRed), lineWidth: 2)
                        }

                        // Active dragging rectangle
                        if let s = dragStart, let e = dragCurrent {
                            let l = min(max(min(s.x, e.x), ox), ox + dw)
                            let t = min(max(min(s.y, e.y), oy), oy + dh)
                            let r = min(max(max(s.x, e.x), ox), ox + dw)
                            let b = min(max(max(s.y, e.y), oy), oy + dh)
                            let rect = CGRect(x: l, y: t, width: r - l, height: b - t)
                            ctx.fill(Path(rect), with: .color(AppTheme.maskRed.opacity(0.45)))
                            ctx.stroke(Path(rect), with: .color(AppTheme.accentCyan), lineWidth: 2)
                        }

                        // Committed brush strokes
                        for s in maskSpec.strokes where !s.points.isEmpty {
                            let sw = max(6, s.strokeWidthFraction * minDim)
                            drawNormalizedStroke(s.points, strokeWidth: sw, fit: fit, in: ctx)
                        }

                        // Active brush stroke
                        if !activeStroke.isEmpty {
                            let sw = max(6, brushWidthFraction * minDim)
                            drawNormalizedStroke(activeStroke, strokeWidth: sw, fit: fit, in: ctx)
                        }
                    }
                }
            }
            .contentShape(Rectangle())
            .gesture(
                DragGesture(minimumDistance: 1)
                    .onChanged { value in
                        guard !isPreviewMode else { return }
                        if activeTool == .rect {
                            if dragStart == nil { dragStart = value.startLocation }
                            dragCurrent = value.location
                        } else {
                            if activeStroke.isEmpty {
                                activeStroke.append(toNormalized(value.startLocation, fit: fit))
                            }
                            activeStroke.append(toNormalized(value.location, fit: fit))
                        }
                    }
                    .onEnded { value in
                        guard !isPreviewMode else { return }
                        if activeTool == .rect {
                            let s = dragStart ?? value.startLocation
                            let p1 = toNormalized(s, fit: fit)
                            let p2 = toNormalized(value.location, fit: fit)
                            onRectFinished(p1.x, p1.y, p2.x, p2.y)
                            dragStart = nil
                            dragCurrent = nil
                        } else {
                            if !activeStroke.isEmpty {
                                onStrokeFinished(activeStroke)
                            }
                            activeStroke.removeAll()
                        }
                    }
            )
        }
    }

    private func fittedRect(container: CGSize, imageSize: CGSize) -> CGRect {
        let cw = max(1, container.width)
        let ch = max(1, container.height)
        let iw = max(1, imageSize.width)
        let ih = max(1, imageSize.height)
        let scale = min(cw / iw, ch / ih)
        let dw = iw * scale
        let dh = ih * scale
        return CGRect(x: (cw - dw) / 2, y: (ch - dh) / 2, width: dw, height: dh)
    }

    private func toNormalized(_ pt: CGPoint, fit: CGRect) -> NormalizedPoint {
        let nx = min(1, max(0, (pt.x - fit.origin.x) / max(1, fit.width)))
        let ny = min(1, max(0, (pt.y - fit.origin.y) / max(1, fit.height)))
        return NormalizedPoint(x: nx, y: ny)
    }

    private func drawNormalizedStroke(
        _ pts: [NormalizedPoint],
        strokeWidth: CGFloat,
        fit: CGRect,
        in ctx: GraphicsContext
    ) {
        let ox = fit.origin.x, oy = fit.origin.y, dw = fit.width, dh = fit.height
        if pts.count == 1 {
            let p = pts[0]
            let c = CGRect(x: ox + p.x * dw - strokeWidth / 2, y: oy + p.y * dh - strokeWidth / 2, width: strokeWidth, height: strokeWidth)
            ctx.fill(Path(ellipseIn: c), with: .color(AppTheme.maskRed.opacity(0.55)))
        } else {
            var path = Path()
            path.move(to: CGPoint(x: ox + pts[0].x * dw, y: oy + pts[0].y * dh))
            for i in 1..<pts.count {
                path.addLine(to: CGPoint(x: ox + pts[i].x * dw, y: oy + pts[i].y * dh))
            }
            ctx.stroke(
                path,
                with: .color(AppTheme.maskRed.opacity(0.55)),
                style: StrokeStyle(lineWidth: strokeWidth, lineCap: .round, lineJoin: .round)
            )
        }
    }
}
