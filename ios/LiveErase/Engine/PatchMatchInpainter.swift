import Foundation
import UIKit
import CoreGraphics

/// High-performance Native Swift Multi-Scale Pyramidal PatchMatch Texture Synthesis Engine
/// + Smart Text-Stroke Isolation.
///
/// Compiled with `-O` optimization on ARM64, synthesizes real surrounding camera textures,
/// edges, lighting gradients, and grain without blurry mosaic artifacts.
enum PatchMatchInpainter {

    private static let patchRadius = 2 // 5x5 patches
    private static let gauss5x5: [Float] = {
        let k1d: [Float] = [1, 4, 6, 4, 1]
        var g = [Float](repeating: 0, count: 25)
        for dy in 0..<5 {
            for dx in 0..<5 {
                g[dy * 5 + dx] = k1d[dy] * k1d[dx]
            }
        }
        return g
    }()

    /// Entry point for inpainting an upright `CGImage` using `WatermarkMaskSpec`.
    static func inpaint(
        cgImage: CGImage,
        maskSpec: WatermarkMaskSpec,
        mode: InpaintMode,
        edgeRadiusPx: Float
    ) -> CGImage {
        if maskSpec.isEmpty { return cgImage }
        let width = cgImage.width
        let height = cgImage.height
        guard let rawBox = maskSpec.computePaddedRoi(width: width, height: height, paddingPx: 0) else {
            return cgImage
        }

        let maskMaxDim = Int(max(rawBox.width, rawBox.height))
        let minImgDim = min(width, height)
        let contextPad = min(360, max(Int(Float(maskMaxDim) * 0.85), max(Int(Float(minImgDim) * 0.06), 48)))

        guard let roi = maskSpec.computePaddedRoi(width: width, height: height, paddingPx: contextPad) else {
            return cgImage
        }
        let roiW = Int(roi.width)
        let roiH = Int(roi.height)
        if roiW <= 6 || roiH <= 6 { return cgImage }

        guard let roiCropped = cgImage.cropping(to: roi) else { return cgImage }
        let roiPixels = extractPackedRgb(from: roiCropped)
        var rawMask = maskSpec.renderRoiMask(fullWidth: width, fullHeight: height, roi: roi)
        if !rawMask.contains(true) { return cgImage }

        let resScale: Float = min(Float(2.5), max(Float(0.8), Float(minImgDim) / Float(900.0)))
        let dilationPx = min(6, max(2, Int((edgeRadiusPx * 0.4 * resScale).rounded())))

        if mode == .smartText {
            rawMask = refineToWatermarkStrokesOrFallback(pixels: roiPixels, boxMask: rawMask, w: roiW, h: roiH)
        }

        let effectiveMask = dilateMask(rawMask, w: roiW, h: roiH, radius: min(8, max(3, dilationPx + 2)))

        let solvedColors: [Int]
        if mode == .smoothGradient {
            solvedColors = buildOnionHarmonicGuide(pixels: roiPixels, mask: effectiveMask, w: roiW, h: roiH, relaxPasses: 90)
        } else {
            let maxSide = max(roiW, roiH)
            if maxSide > 440 {
                let scale = 420.0 / Double(maxSide)
                let sw = max(14, Int((Double(roiW) * scale).rounded()))
                let sh = max(14, Int((Double(roiH) * scale).rounded()))
                let smallSrc = downsampleRgb(roiPixels, sw: roiW, sh: roiH, dw: sw, dh: sh)
                let smallMask = downsampleMask(effectiveMask, sw: roiW, sh: roiH, dw: sw, dh: sh)
                let smallSolved = solvePyramidalPatchMatch(basePixels: smallSrc, baseMask: smallMask, baseW: sw, baseH: sh)
                solvedColors = upsampleAndInjectGrain(
                    fullSrc: roiPixels,
                    fullMask: effectiveMask,
                    smallSolved: smallSolved,
                    w: roiW,
                    h: roiH,
                    sw: sw,
                    sh: sh
                )
            } else {
                solvedColors = solvePyramidalPatchMatch(basePixels: roiPixels, baseMask: effectiveMask, baseW: roiW, baseH: roiH)
            }
        }

        // Smooth 2px boundary feathering in the clean outer ring
        let distInside = computeInteriorDistance(mask: effectiveMask, w: roiW, h: roiH)
        var finalRoiPixels = roiPixels
        for i in 0..<(roiW * roiH) {
            let d = distInside[i]
            if d <= 0 { continue }
            let synth = solvedColors[i]
            if d >= 3 {
                finalRoiPixels[i] = synth
            } else {
                let alpha: Float = (d == 1) ? 0.62 : 0.88
                let orig = roiPixels[i]
                let r = min(255, max(0, Int(Float(red(synth)) * alpha + Float(red(orig)) * (1 - alpha))))
                let g = min(255, max(0, Int(Float(green(synth)) * alpha + Float(green(orig)) * (1 - alpha))))
                let b = min(255, max(0, Int(Float(blue(synth)) * alpha + Float(blue(orig)) * (1 - alpha))))
                finalRoiPixels[i] = packRgb(r, g, b)
            }
        }

        guard let repairedRoiImage = makeCGImage(from: finalRoiPixels, width: roiW, height: roiH) else {
            return cgImage
        }

        return compositeRoi(baseImage: cgImage, roiImage: repairedRoiImage, roiRect: roi) ?? cgImage
    }

    static func normalizedCGImage(from uiImage: UIImage) -> CGImage? {
        if uiImage.imageOrientation == .up, let cg = uiImage.cgImage {
            return cg
        }
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = true
        let pixelSize = CGSize(
            width: uiImage.size.width * uiImage.scale,
            height: uiImage.size.height * uiImage.scale
        )
        let renderer = UIGraphicsImageRenderer(size: pixelSize, format: format)
        let rendered = renderer.image { _ in
            uiImage.draw(in: CGRect(origin: .zero, size: pixelSize))
        }
        return rendered.cgImage
    }

    // MARK: - Smart Text-Stroke Isolation

    private static func refineToWatermarkStrokesOrFallback(
        pixels: [Int],
        boxMask: [Bool],
        w: Int,
        h: Int
    ) -> [Bool] {
        let bgGuide = buildOnionHarmonicGuide(pixels: pixels, mask: boxMask, w: w, h: h, relaxPasses: 35)
        var boxCount = 0
        var diffs = [Float](repeating: 0, count: w * h)
        var diffSum: Float = 0

        if h > 2 && w > 2 {
            for y in 1..<(h - 1) {
                let row = y * w
                for x in 1..<(w - 1) {
                    let idx = row + x
                    if !boxMask[idx] { continue }
                    boxCount += 1

                    let c = pixels[idx]
                    let cr = red(c), cg = green(c), cb = blue(c)
                    let bg = bgGuide[idx]
                    let br = red(bg), bgG = green(bg), bb = blue(bg)

                    let dr = cr - br, dg = cg - bgG, db = cb - bb
                    let colorDiff = sqrt(Float(dr * dr + dg * dg + db * db))

                    let lumC = (cr * 77 + cg * 150 + cb * 29) >> 8
                    let lumL = luminance(pixels[idx - 1])
                    let lumR = luminance(pixels[idx + 1])
                    let lumU = luminance(pixels[idx - w])
                    let lumD = luminance(pixels[idx + w])
                    let highFreq = Float(abs(4 * lumC - lumL - lumR - lumU - lumD)) * 0.45

                    let score = colorDiff + highFreq
                    diffs[idx] = score
                    diffSum += score
                }
            }
        }

        if boxCount < 32 { return boxMask }
        let threshold: Float = min(Float(36.0), max(Float(14.0), (diffSum / Float(boxCount)) * Float(0.85)))

        var strokeMask = [Bool](repeating: false, count: w * h)
        var strokeCount = 0
        for i in 0..<(w * h) {
            if boxMask[i] && diffs[i] >= threshold {
                strokeMask[i] = true
                strokeCount += 1
            }
        }

        let ratio = Float(strokeCount) / Float(boxCount)
        if ratio < 0.02 || ratio > 0.78 {
            return boxMask
        }

        let strokeExpand = min(8, max(3, min(w, h) / 42))
        var expanded = dilateMask(strokeMask, w: w, h: h, radius: strokeExpand)
        let allowed = dilateMask(boxMask, w: w, h: h, radius: 2)
        for i in 0..<expanded.count {
            expanded[i] = expanded[i] && allowed[i]
        }
        return expanded
    }

    // MARK: - Pyramidal PatchMatch Core

    private struct PyramidLevel {
        let w: Int
        let h: Int
        var pixels: [Int]
        let mask: [Bool]
    }

    private static func solvePyramidalPatchMatch(
        basePixels: [Int],
        baseMask: [Bool],
        baseW: Int,
        baseH: Int
    ) -> [Int] {
        var levels: [PyramidLevel] = [PyramidLevel(w: baseW, h: baseH, pixels: basePixels, mask: baseMask)]

        while true {
            let prev = levels[levels.count - 1]
            let span = estimateMaskSpan(prev.mask, w: prev.w, h: prev.h)
            if min(prev.w, prev.h) <= 26 || span <= 12 || levels.count >= 5 { break }
            let nw = max(14, prev.w / 2)
            let nh = max(14, prev.h / 2)
            if nw == prev.w && nh == prev.h { break }
            let subPix = downsampleRgb(prev.pixels, sw: prev.w, sh: prev.h, dw: nw, dh: nh)
            let subMask = downsampleMask(prev.mask, sw: prev.w, sh: prev.h, dw: nw, dh: nh)
            levels.append(PyramidLevel(w: nw, h: nh, pixels: subPix, mask: subMask))
        }

        let lastIdx = levels.count - 1
        levels[lastIdx].pixels = buildOnionHarmonicGuide(
            pixels: levels[lastIdx].pixels,
            mask: levels[lastIdx].mask,
            w: levels[lastIdx].w,
            h: levels[lastIdx].h,
            relaxPasses: 45
        )

        var prevNnfX: [Int]?
        var prevNnfY: [Int]?
        var prevW = 0
        var prevH = 0

        for lvlIdx in stride(from: lastIdx, through: 0, by: -1) {
            let w = levels[lvlIdx].w
            let h = levels[lvlIdx].h
            let size = w * h
            let mask = levels[lvlIdx].mask

            let validSource = computeValidSourceCenters(mask: mask, w: w, h: h)
            var validList: [Int] = []
            validList.reserveCapacity(size / 2)
            for i in 0..<size where validSource[i] {
                validList.append(i)
            }

            if validList.isEmpty {
                levels[lvlIdx].pixels = buildOnionHarmonicGuide(pixels: levels[lvlIdx].pixels, mask: mask, w: w, h: h, relaxPasses: 50)
                continue
            }

            var nnfX = [Int](repeating: 0, count: size)
            var nnfY = [Int](repeating: 0, count: size)
            var nnfCost = [Int](repeating: Int.max, count: size)

            var rngState: UInt64 = 0x5EED1234 ^ (UInt64(w) << 16) ^ UInt64(h)
            @inline(__always) func nextRand(_ bound: Int) -> Int {
                rngState = rngState &* 6364136223846793005 &+ 1442695040888963407
                return Int((rngState >> 33) & 0x7FFFFFFF) % bound
            }

            if let pX = prevNnfX, let pY = prevNnfY, lvlIdx < lastIdx {
                let upColors = upsampleRgb(levels[lvlIdx + 1].pixels, sw: prevW, sh: prevH, dw: w, dh: h)
                for i in 0..<size where mask[i] {
                    levels[lvlIdx].pixels[i] = upColors[i]
                }

                for y in 0..<h {
                    let py = min(prevH - 1, max(0, (y * prevH) / h))
                    for x in 0..<w {
                        let idx = y * w + x
                        if !mask[idx] && validSource[idx] {
                            nnfX[idx] = x
                            nnfY[idx] = y
                            nnfCost[idx] = 0
                        } else {
                            let px = min(prevW - 1, max(0, (x * prevW) / w))
                            let pIdx = py * prevW + px
                            let cx = min(w - 1 - patchRadius, max(patchRadius, (pX[pIdx] * w) / prevW))
                            let cy = min(h - 1 - patchRadius, max(patchRadius, (pY[pIdx] * h) / prevH))
                            if validSource[cy * w + cx] {
                                nnfX[idx] = cx
                                nnfY[idx] = cy
                            } else {
                                let pick = validList[nextRand(validList.count)]
                                nnfX[idx] = pick % w
                                nnfY[idx] = pick / w
                            }
                        }
                    }
                }
            } else {
                for y in 0..<h {
                    for x in 0..<w {
                        let idx = y * w + x
                        if !mask[idx] && validSource[idx] {
                            nnfX[idx] = x
                            nnfY[idx] = y
                            nnfCost[idx] = 0
                        } else {
                            let pick = validList[nextRand(validList.count)]
                            nnfX[idx] = pick % w
                            nnfY[idx] = pick / w
                        }
                    }
                }
            }

            for y in patchRadius..<(h - patchRadius) {
                for x in patchRadius..<(w - patchRadius) {
                    let idx = y * w + x
                    if mask[idx] || !validSource[idx] {
                        nnfCost[idx] = patchDistance(levels[lvlIdx].pixels, w: w, tx: x, ty: y, sx: nnfX[idx], sy: nnfY[idx])
                    }
                }
            }

            let emSteps = (lvlIdx == lastIdx) ? 3 : 2
            let pmSweeps = (lvlIdx == 0) ? 2 : 3
            let maxSearchRad = max(w, h) / 2

            for em in 0..<emSteps {
                let curPixels = levels[lvlIdx].pixels
                for sweep in 0..<pmSweeps {
                    let reverse = (sweep & 1) == 1
                    let stepDir = reverse ? 1 : -1

                    for yi in 0..<(h - 2 * patchRadius) {
                        let y = reverse ? (h - 1 - patchRadius - yi) : (patchRadius + yi)
                        let row = y * w
                        for xi in 0..<(w - 2 * patchRadius) {
                            let x = reverse ? (w - 1 - patchRadius - xi) : (patchRadius + xi)
                            let idx = row + x
                            if !mask[idx] && validSource[idx] { continue }

                            var bestX = nnfX[idx]
                            var bestY = nnfY[idx]
                            var bestCost = nnfCost[idx]

                            // Spatial propagation X
                            let nx = x + stepDir
                            if nx >= patchRadius && nx < w - patchRadius {
                                let candX = nnfX[idx + stepDir] - stepDir
                                let candY = nnfY[idx + stepDir]
                                if candX >= patchRadius && candX < w - patchRadius && validSource[candY * w + candX] {
                                    let c = patchDistance(curPixels, w: w, tx: x, ty: y, sx: candX, sy: candY)
                                    if c < bestCost { bestCost = c; bestX = candX; bestY = candY }
                                }
                            }

                            // Spatial propagation Y
                            let ny = y + stepDir
                            if ny >= patchRadius && ny < h - patchRadius {
                                let candX = nnfX[idx + stepDir * w]
                                let candY = nnfY[idx + stepDir * w] - stepDir
                                if candY >= patchRadius && candY < h - patchRadius && validSource[candY * w + candX] {
                                    let c = patchDistance(curPixels, w: w, tx: x, ty: y, sx: candX, sy: candY)
                                    if c < bestCost { bestCost = c; bestX = candX; bestY = candY }
                                }
                            }

                            // Exponential random search
                            var rad = maxSearchRad
                            while rad >= 2 {
                                let rx = min(w - 1 - patchRadius, max(patchRadius, bestX + nextRand(2 * rad + 1) - rad))
                                let ry = min(h - 1 - patchRadius, max(patchRadius, bestY + nextRand(2 * rad + 1) - rad))
                                if validSource[ry * w + rx] {
                                    let c = patchDistance(curPixels, w: w, tx: x, ty: y, sx: rx, sy: ry)
                                    if c < bestCost { bestCost = c; bestX = rx; bestY = ry }
                                }
                                rad /= 2
                            }

                            nnfX[idx] = bestX
                            nnfY[idx] = bestY
                            nnfCost[idx] = bestCost
                        }
                    }
                }

                let isFinalFullRes = (lvlIdx == 0 && em == emSteps - 1)
                voteOverlappingPatches(
                    pixels: &levels[lvlIdx].pixels,
                    mask: mask,
                    w: w,
                    h: h,
                    nnfX: nnfX,
                    nnfY: nnfY,
                    nnfCost: nnfCost,
                    preserveSharpDetail: isFinalFullRes
                )

                if em < emSteps - 1 {
                    let updated = levels[lvlIdx].pixels
                    for y in patchRadius..<(h - patchRadius) {
                        for x in patchRadius..<(w - patchRadius) {
                            let idx = y * w + x
                            if mask[idx] {
                                nnfCost[idx] = patchDistance(updated, w: w, tx: x, ty: y, sx: nnfX[idx], sy: nnfY[idx])
                            }
                        }
                    }
                }
            }

            prevNnfX = nnfX
            prevNnfY = nnfY
            prevW = w
            prevH = h
        }

        return levels[0].pixels
    }

    @inline(__always)
    private static func patchDistance(_ pixels: [Int], w: Int, tx: Int, ty: Int, sx: Int, sy: Int) -> Int {
        var ssd = 0
        pixels.withUnsafeBufferPointer { buf in
            for dy in -patchRadius...patchRadius {
                let tRow = (ty + dy) * w + tx
                let sRow = (sy + dy) * w + sx
                for dx in -patchRadius...patchRadius {
                    let tc = buf[tRow + dx]
                    let sc = buf[sRow + dx]
                    let dr = ((tc >> 16) & 0xFF) - ((sc >> 16) & 0xFF)
                    let dg = ((tc >> 8) & 0xFF) - ((sc >> 8) & 0xFF)
                    let db = (tc & 0xFF) - (sc & 0xFF)
                    ssd += (2 * dr * dr + 4 * dg * dg + 3 * db * db)
                }
            }
        }
        let dx = tx - sx
        let dy = ty - sy
        return ssd + (dx * dx + dy * dy) * 6
    }

    private static func voteOverlappingPatches(
        pixels: inout [Int],
        mask: [Bool],
        w: Int,
        h: Int,
        nnfX: [Int],
        nnfY: [Int],
        nnfCost: [Int],
        preserveSharpDetail: Bool
    ) {
        let size = w * h
        var sumR = [Float](repeating: 0, count: size)
        var sumG = [Float](repeating: 0, count: size)
        var sumB = [Float](repeating: 0, count: size)
        var sumW = [Float](repeating: 0, count: size)
        let snapshot = pixels

        for py in patchRadius..<(h - patchRadius) {
            let pRow = py * w
            for px in patchRadius..<(w - patchRadius) {
                let pIdx = pRow + px
                let sx = nnfX[pIdx]
                let sy = nnfY[pIdx]
                if sx < patchRadius || sx >= w - patchRadius || sy < patchRadius || sy >= h - patchRadius {
                    continue
                }
                let simWeight: Float = 1.0 / (1.0 + Float(max(0, nnfCost[pIdx])) / 18000.0)
                var kIdx = 0
                for dy in -patchRadius...patchRadius {
                    let tRow = (py + dy) * w
                    let sRow = (sy + dy) * w
                    for dx in -patchRadius...patchRadius {
                        let gWeight = gauss5x5[kIdx] * simWeight
                        kIdx += 1
                        let tIdx = tRow + (px + dx)
                        if mask[tIdx] {
                            let sc = snapshot[sRow + (sx + dx)]
                            sumR[tIdx] += Float((sc >> 16) & 0xFF) * gWeight
                            sumG[tIdx] += Float((sc >> 8) & 0xFF) * gWeight
                            sumB[tIdx] += Float(sc & 0xFF) * gWeight
                            sumW[tIdx] += gWeight
                        }
                    }
                }
            }
        }

        for y in 0..<h {
            let row = y * w
            for x in 0..<w {
                let idx = row + x
                if !mask[idx] { continue }
                let weight = sumW[idx]
                if weight <= 0 { continue }

                var vr = sumR[idx] / weight
                var vg = sumG[idx] / weight
                var vb = sumB[idx] / weight

                if preserveSharpDetail && x >= patchRadius && x < w - patchRadius && y >= patchRadius && y < h - patchRadius {
                    let dc = snapshot[nnfY[idx] * w + nnfX[idx]]
                    vr = vr * 0.58 + Float((dc >> 16) & 0xFF) * 0.42
                    vg = vg * 0.58 + Float((dc >> 8) & 0xFF) * 0.42
                    vb = vb * 0.58 + Float(dc & 0xFF) * 0.42
                }

                pixels[idx] = packRgb(
                    min(255, max(0, Int(vr.rounded()))),
                    min(255, max(0, Int(vg.rounded()))),
                    min(255, max(0, Int(vb.rounded())))
                )
            }
        }
    }

    private static func upsampleAndInjectGrain(
        fullSrc: [Int],
        fullMask: [Bool],
        smallSolved: [Int],
        w: Int,
        h: Int,
        sw: Int,
        sh: Int
    ) -> [Int] {
        var up = upsampleRgb(smallSolved, sw: sw, sh: sh, dw: w, dh: h)
        var residuals: [Int] = []
        residuals.reserveCapacity(4096)

        for y in stride(from: 1, to: h - 1, by: 2) {
            let row = y * w
            for x in stride(from: 1, to: w - 1, by: 2) {
                let idx = row + x
                if !fullMask[idx] && residuals.count < 4096 {
                    let c = fullSrc[idx]
                    let blurR = (red(fullSrc[idx - 1]) + red(fullSrc[idx + 1]) + red(fullSrc[idx - w]) + red(fullSrc[idx + w])) >> 2
                    let blurG = (green(fullSrc[idx - 1]) + green(fullSrc[idx + 1]) + green(fullSrc[idx - w]) + green(fullSrc[idx + w])) >> 2
                    let blurB = (blue(fullSrc[idx - 1]) + blue(fullSrc[idx + 1]) + blue(fullSrc[idx - w]) + blue(fullSrc[idx + w])) >> 2
                    let dr = min(24, max(-24, red(c) - blurR)) + 32
                    let dg = min(24, max(-24, green(c) - blurG)) + 32
                    let db = min(24, max(-24, blue(c) - blurB)) + 32
                    residuals.append((dr << 16) | (dg << 8) | db)
                }
            }
        }

        if residuals.count > 16 {
            var hash: UInt64 = 0x13579BDF
            for i in 0..<up.count where fullMask[i] {
                hash = hash &* 2862933555777941757 &+ 3037000493
                let pick = residuals[Int((hash >> 33) & 0x7FFFFFFF) % residuals.count]
                let dr = ((pick >> 16) & 0xFF) - 32
                let dg = ((pick >> 8) & 0xFF) - 32
                let db = (pick & 0xFF) - 32
                let c = up[i]
                up[i] = packRgb(
                    min(255, max(0, red(c) + dr)),
                    min(255, max(0, green(c) + dg)),
                    min(255, max(0, blue(c) + db))
                )
            }
        }
        return up
    }

    // MARK: - Guide, Morphology & CoreGraphics Pixel Conversion

    private static func buildOnionHarmonicGuide(
        pixels: [Int],
        mask: [Bool],
        w: Int,
        h: Int,
        relaxPasses: Int
    ) -> [Int] {
        let size = w * h
        var rBuf = [Float](repeating: 0, count: size)
        var gBuf = [Float](repeating: 0, count: size)
        var bBuf = [Float](repeating: 0, count: size)
        var known = [Bool](repeating: false, count: size)
        var queue = [Int](repeating: 0, count: size)
        var qHead = 0
        var qTail = 0

        for i in 0..<size {
            let c = pixels[i]
            rBuf[i] = Float(red(c))
            gBuf[i] = Float(green(c))
            bBuf[i] = Float(blue(c))
            if !mask[i] { known[i] = true }
        }

        for y in 0..<h {
            let row = y * w
            for x in 0..<w {
                let idx = row + x
                if !known[idx] {
                    if (x > 0 && known[idx - 1]) ||
                        (x + 1 < w && known[idx + 1]) ||
                        (y > 0 && known[idx - w]) ||
                        (y + 1 < h && known[idx + w]) {
                        queue[qTail] = idx
                        qTail += 1
                    }
                }
            }
        }

        var inQueue = [Bool](repeating: false, count: size)
        for k in 0..<qTail { inQueue[queue[k]] = true }

        while qHead < qTail {
            let idx = queue[qHead]
            qHead += 1
            let x = idx % w
            let y = idx / w
            var sr: Float = 0, sg: Float = 0, sb: Float = 0
            var cnt: Float = 0
            for dy in -1...1 {
                let ny = y + dy
                if ny < 0 || ny >= h { continue }
                for dx in -1...1 {
                    if dx == 0 && dy == 0 { continue }
                    let nx = x + dx
                    if nx < 0 || nx >= w { continue }
                    let nIdx = ny * w + nx
                    if known[nIdx] {
                        sr += rBuf[nIdx]; sg += gBuf[nIdx]; sb += bBuf[nIdx]
                        cnt += 1
                    } else if !inQueue[nIdx] {
                        inQueue[nIdx] = true
                        queue[qTail] = nIdx
                        qTail += 1
                    }
                }
            }
            if cnt > 0 {
                rBuf[idx] = sr / cnt; gBuf[idx] = sg / cnt; bBuf[idx] = sb / cnt
            }
            known[idx] = true
        }

        if h > 2 && w > 2 {
            for _ in 0..<relaxPasses {
                for y in 1..<(h - 1) {
                    let row = y * w
                    for x in 1..<(w - 1) {
                        let idx = row + x
                        if !mask[idx] { continue }
                        rBuf[idx] = 0.25 * (rBuf[idx - 1] + rBuf[idx + 1] + rBuf[idx - w] + rBuf[idx + w])
                        gBuf[idx] = 0.25 * (gBuf[idx - 1] + gBuf[idx + 1] + gBuf[idx - w] + gBuf[idx + w])
                        bBuf[idx] = 0.25 * (bBuf[idx - 1] + bBuf[idx + 1] + bBuf[idx - w] + bBuf[idx + w])
                    }
                }
            }
        }

        var out = pixels
        for i in 0..<size where mask[i] {
            out[i] = packRgb(
                min(255, max(0, Int(rBuf[i].rounded()))),
                min(255, max(0, Int(gBuf[i].rounded()))),
                min(255, max(0, Int(bBuf[i].rounded())))
            )
        }
        return out
    }

    private static func computeValidSourceCenters(mask: [Bool], w: Int, h: Int) -> [Bool] {
        var valid = [Bool](repeating: false, count: w * h)
        guard h > 2 * patchRadius && w > 2 * patchRadius else { return valid }
        for y in patchRadius..<(h - patchRadius) {
            for x in patchRadius..<(w - patchRadius) {
                var clean = true
                outer: for dy in -patchRadius...patchRadius {
                    let row = (y + dy) * w + x
                    for dx in -patchRadius...patchRadius {
                        if mask[row + dx] { clean = false; break outer }
                    }
                }
                if clean { valid[y * w + x] = true }
            }
        }
        return valid
    }

    private static func dilateMask(_ mask: [Bool], w: Int, h: Int, radius: Int) -> [Bool] {
        var cur = mask
        for _ in 0..<radius {
            var next = cur
            for y in 0..<h {
                let row = y * w
                for x in 0..<w {
                    let idx = row + x
                    if !cur[idx] { continue }
                    if x > 0 { next[idx - 1] = true }
                    if x + 1 < w { next[idx + 1] = true }
                    if y > 0 { next[idx - w] = true }
                    if y + 1 < h { next[idx + w] = true }
                }
            }
            cur = next
        }
        return cur
    }

    private static func computeInteriorDistance(mask: [Bool], w: Int, h: Int) -> [Int] {
        let size = w * h
        var dist = [Int](repeating: 0, count: size)
        var queue = [Int](repeating: 0, count: size)
        var head = 0
        var tail = 0

        for y in 0..<h {
            let row = y * w
            for x in 0..<w {
                let idx = row + x
                if !mask[idx] {
                    dist[idx] = 0
                } else if x == 0 || x == w - 1 || y == 0 || y == h - 1 ||
                    !mask[idx - 1] || !mask[idx + 1] || !mask[idx - w] || !mask[idx + w] {
                    dist[idx] = 1
                    queue[tail] = idx
                    tail += 1
                } else {
                    dist[idx] = -1
                }
            }
        }

        while head < tail {
            let idx = queue[head]
            head += 1
            let x = idx % w
            let y = idx / w
            let nd = dist[idx] + 1
            if x > 0 && dist[idx - 1] == -1 { dist[idx - 1] = nd; queue[tail] = idx - 1; tail += 1 }
            if x + 1 < w && dist[idx + 1] == -1 { dist[idx + 1] = nd; queue[tail] = idx + 1; tail += 1 }
            if y > 0 && dist[idx - w] == -1 { dist[idx - w] = nd; queue[tail] = idx - w; tail += 1 }
            if y + 1 < h && dist[idx + w] == -1 { dist[idx + w] = nd; queue[tail] = idx + w; tail += 1 }
        }
        return dist
    }

    private static func estimateMaskSpan(_ mask: [Bool], w: Int, h: Int) -> Int {
        var minX = w, maxX = -1, minY = h, maxY = -1
        for y in 0..<h {
            let row = y * w
            for x in 0..<w where mask[row + x] {
                if x < minX { minX = x }
                if x > maxX { maxX = x }
                if y < minY { minY = y }
                if y > maxY { maxY = y }
            }
        }
        if maxX < minX { return 0 }
        return min(maxX - minX + 1, maxY - minY + 1)
    }

    private static func downsampleRgb(_ src: [Int], sw: Int, sh: Int, dw: Int, dh: Int) -> [Int] {
        var dst = [Int](repeating: 0, count: dw * dh)
        for y in 0..<dh {
            let sy0 = (y * sh) / dh
            let sy1 = min(sh, max(sy0 + 1, ((y + 1) * sh) / dh))
            for x in 0..<dw {
                let sx0 = (x * sw) / dw
                let sx1 = min(sw, max(sx0 + 1, ((x + 1) * sw) / dw))
                var sr = 0, sg = 0, sb = 0, cnt = 0
                for sy in sy0..<sy1 {
                    let row = sy * sw
                    for sx in sx0..<sx1 {
                        let c = src[row + sx]
                        sr += red(c); sg += green(c); sb += blue(c)
                        cnt += 1
                    }
                }
                dst[y * dw + x] = packRgb(sr / cnt, sg / cnt, sb / cnt)
            }
        }
        return dst
    }

    private static func downsampleMask(_ mask: [Bool], sw: Int, sh: Int, dw: Int, dh: Int) -> [Bool] {
        var dst = [Bool](repeating: false, count: dw * dh)
        for y in 0..<dh {
            let sy = min(sh - 1, max(0, (y * sh + sh / 2) / dh))
            for x in 0..<dw {
                let sx = min(sw - 1, max(0, (x * sw + sw / 2) / dw))
                dst[y * dw + x] = mask[sy * sw + sx]
            }
        }
        return dst
    }

    private static func upsampleRgb(_ src: [Int], sw: Int, sh: Int, dw: Int, dh: Int) -> [Int] {
        var dst = [Int](repeating: 0, count: dw * dh)
        for y in 0..<dh {
            let fy = min(Float(sh - 1), max(0, (Float(y) + 0.5) * Float(sh) / Float(dh) - 0.5))
            let y0 = Int(fy)
            let y1 = min(sh - 1, y0 + 1)
            let wy = fy - Float(y0)
            for x in 0..<dw {
                let fx = min(Float(sw - 1), max(0, (Float(x) + 0.5) * Float(sw) / Float(dw) - 0.5))
                let x0 = Int(fx)
                let x1 = min(sw - 1, x0 + 1)
                let wx = fx - Float(x0)

                let c00 = src[y0 * sw + x0]
                let c10 = src[y0 * sw + x1]
                let c01 = src[y1 * sw + x0]
                let c11 = src[y1 * sw + x1]

                let w00 = (1 - wx) * (1 - wy)
                let w10 = wx * (1 - wy)
                let w01 = (1 - wx) * wy
                let w11 = wx * wy

                let r = Int((Float(red(c00)) * w00 + Float(red(c10)) * w10 + Float(red(c01)) * w01 + Float(red(c11)) * w11).rounded())
                let g = Int((Float(green(c00)) * w00 + Float(green(c10)) * w10 + Float(green(c01)) * w01 + Float(green(c11)) * w11).rounded())
                let b = Int((Float(blue(c00)) * w00 + Float(blue(c10)) * w10 + Float(blue(c01)) * w01 + Float(blue(c11)) * w11).rounded())
                dst[y * dw + x] = packRgb(min(255, max(0, r)), min(255, max(0, g)), min(255, max(0, b)))
            }
        }
        return dst
    }

    private static func extractPackedRgb(from cgImage: CGImage) -> [Int] {
        let w = cgImage.width
        let h = cgImage.height
        var rawBytes = [UInt8](repeating: 0, count: w * h * 4)
        let colorSpace = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
        let bitmapInfo = CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue

        rawBytes.withUnsafeMutableBytes { ptr in
            if let base = ptr.baseAddress,
               let ctx = CGContext(
                data: base,
                width: w,
                height: h,
                bitsPerComponent: 8,
                bytesPerRow: w * 4,
                space: colorSpace,
                bitmapInfo: bitmapInfo
               ) {
                ctx.draw(cgImage, in: CGRect(x: 0, y: 0, width: w, height: h))
            }
        }

        var packed = [Int](repeating: 0, count: w * h)
        for i in 0..<(w * h) {
            let off = i * 4
            packed[i] = packRgb(Int(rawBytes[off]), Int(rawBytes[off + 1]), Int(rawBytes[off + 2]))
        }
        return packed
    }

    private static func makeCGImage(from packed: [Int], width: Int, height: Int) -> CGImage? {
        var rawBytes = [UInt8](repeating: 255, count: width * height * 4)
        for i in 0..<(width * height) {
            let c = packed[i]
            let off = i * 4
            rawBytes[off] = UInt8(red(c))
            rawBytes[off + 1] = UInt8(green(c))
            rawBytes[off + 2] = UInt8(blue(c))
            rawBytes[off + 3] = 255
        }

        let colorSpace = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
        let bitmapInfo = CGBitmapInfo(rawValue: CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue)
        guard let provider = CGDataProvider(data: Data(rawBytes) as CFData) else { return nil }
        return CGImage(
            width: width,
            height: height,
            bitsPerComponent: 8,
            bitsPerPixel: 32,
            bytesPerRow: width * 4,
            space: colorSpace,
            bitmapInfo: bitmapInfo,
            provider: provider,
            decode: nil,
            shouldInterpolate: true,
            intent: .defaultIntent
        )
    }

    private static func compositeRoi(baseImage: CGImage, roiImage: CGImage, roiRect: CGRect) -> CGImage? {
        let w = baseImage.width
        let h = baseImage.height
        let colorSpace = baseImage.colorSpace ?? CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
        let bitmapInfo = CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue

        guard let ctx = CGContext(
            data: nil,
            width: w,
            height: h,
            bitsPerComponent: 8,
            bytesPerRow: w * 4,
            space: colorSpace,
            bitmapInfo: bitmapInfo
        ) else { return nil }

        ctx.draw(baseImage, in: CGRect(x: 0, y: 0, width: w, height: h))
        // CoreGraphics origin is bottom-left; convert top-left roiRect to bottom-left coordinates
        let cgRoiRect = CGRect(
            x: roiRect.origin.x,
            y: CGFloat(h) - roiRect.origin.y - roiRect.height,
            width: roiRect.width,
            height: roiRect.height
        )
        ctx.draw(roiImage, in: cgRoiRect)
        return ctx.makeImage()
    }

    @inline(__always) private static func packRgb(_ r: Int, _ g: Int, _ b: Int) -> Int {
        (0xFF << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF)
    }
    @inline(__always) private static func red(_ c: Int) -> Int { (c >> 16) & 0xFF }
    @inline(__always) private static func green(_ c: Int) -> Int { (c >> 8) & 0xFF }
    @inline(__always) private static func blue(_ c: Int) -> Int { c & 0xFF }
    @inline(__always) private static func luminance(_ c: Int) -> Int {
        (red(c) * 77 + green(c) * 150 + blue(c) * 29) >> 8
    }
}
