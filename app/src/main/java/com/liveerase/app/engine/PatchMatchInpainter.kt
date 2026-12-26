package com.liveerase.app.engine

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Multi-Scale Pyramidal PatchMatch Texture Synthesis Engine (Content-Aware Fill)
 * + Smart Watermark Stroke Isolation.
 *
 * Unlike PDE diffusion (OpenCV Telea/NS) which blurs across masked boxes and leaves an obvious
 * flat/mosaic smudge, Pyramidal PatchMatch searches the surrounding real image environment
 * from coarse to fine pyramid scales and reconstructs the erased area using overlapping 5x5
 * authentic texture patches (preserving surface texture, edges, lighting gradients, and camera grain).
 */
object PatchMatchInpainter {

    private const val PATCH_RADIUS = 2 // 5x5 patches
    private const val PATCH_SIDE = 2 * PATCH_RADIUS + 1

    // 5x5 separable Gaussian spatial weights (1, 4, 6, 4, 1) outer product
    private val GAUSS_5X5 = IntArray(25).apply {
        val k1d = intArrayOf(1, 4, 6, 4, 1)
        for (dy in 0..4) {
            for (dx in 0..4) {
                this[dy * 5 + dx] = k1d[dy] * k1d[dx]
            }
        }
    }

    /**
     * Runs content-aware texture synthesis on [roiSrc] where non-zero pixels in [roiMask]
     * indicate the region to erase.
     *
     * When [isolateTextStrokes] is true (`SMART_TEXT` mode), first detects high-contrast /
     * color-deviating watermark strokes inside the mask box so clean background pixels
     * between characters remain untouched and serve as close-range texture anchors.
     */
    fun inpaintRoi(
        roiSrc: Bitmap,
        roiMask: Bitmap,
        isolateTextStrokes: Boolean,
        dilationPx: Int
    ): Bitmap {
        val w = roiSrc.width
        val h = roiSrc.height
        val size = w * h
        if (w < 8 || h < 8) return roiSrc.copy(Bitmap.Config.ARGB_8888, false)

        val srcPixels = IntArray(size)
        val maskPixels = IntArray(size)
        roiSrc.getPixels(srcPixels, 0, w, 0, 0, w, h)
        roiMask.getPixels(maskPixels, 0, w, 0, 0, w, h)

        var rawMask = BooleanArray(size) { i -> (maskPixels[i] and 0xFF) > 127 }
        if (!rawMask.any { it }) {
            return roiSrc.copy(Bitmap.Config.ARGB_8888, false)
        }

        // Optional Smart Text-Stroke Isolation: keep clean background inside loose finger boxes!
        if (isolateTextStrokes) {
            rawMask = refineToWatermarkStrokesOrFallback(srcPixels, rawMask, w, h)
        }

        // Dilate mask to cover anti-aliased fringes + 2px outer feather margin in clean background
        val effectiveMask = dilateMask(rawMask, w, h, radius = (dilationPx + 2).coerceIn(3, 8))

        // If very large ROI (e.g. 12MP cover photo), cap working PatchMatch resolution to ~420px
        // and transfer synthesized texture + high-frequency grain cleanly, keeping runtime < 50ms.
        val maxSide = max(w, h)
        val workResultColors: IntArray = if (maxSide > 440) {
            val scale = 420f / maxSide.toFloat()
            val sw = (w * scale).roundToInt().coerceAtLeast(12)
            val sh = (h * scale).roundToInt().coerceAtLeast(12)
            val smallSrc = downsampleArgb(srcPixels, w, h, sw, sh)
            val smallMask = downsampleMask(effectiveMask, w, h, sw, sh)
            val smallSolved = solvePyramidalPatchMatch(smallSrc, smallMask, sw, sh)
            upsampleAndInjectGrain(srcPixels, effectiveMask, smallSolved, w, h, sw, sh)
        } else {
            solvePyramidalPatchMatch(srcPixels, effectiveMask, w, h)
        }

        // Soft 2.5px perimeter feathering for invisible transition into original image
        val distInside = computeInteriorDistance(effectiveMask, w, h)
        val finalPixels = srcPixels.copyOf()
        for (i in 0 until size) {
            val d = distInside[i]
            if (d <= 0) continue
            val synth = workResultColors[i]
            if (d >= 3) {
                finalPixels[i] = synth
            } else {
                // Smooth transition across the 2px outer dilation halo
                val alpha = if (d == 1) 0.62f else 0.88f
                val orig = srcPixels[i]
                val r = (red(synth) * alpha + red(orig) * (1f - alpha)).toInt().coerceIn(0, 255)
                val g = (green(synth) * alpha + green(orig) * (1f - alpha)).toInt().coerceIn(0, 255)
                val b = (blue(synth) * alpha + blue(orig) * (1f - alpha)).toInt().coerceIn(0, 255)
                finalPixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(finalPixels, 0, w, 0, 0, w, h)
        return out
    }

    /**
     * Isolates watermark strokes (bright/dark text, logos, drop shadows, high-gradient edges)
     * inside [boxMask] by comparing against a smooth boundary-interpolated background model.
     * Falls back to full [boxMask] if detected strokes are too sparse (<2.5%) or fill the box (>78%).
     */
    internal fun refineToWatermarkStrokesOrFallback(
        pixels: IntArray,
        boxMask: BooleanArray,
        w: Int,
        h: Int
    ): BooleanArray {
        val bgGuide = buildOnionHarmonicGuide(pixels, boxMask, w, h, relaxPasses = 35)
        var boxCount = 0
        val diffs = FloatArray(w * h)
        var diffSum = 0f

        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val idx = row + x
                if (!boxMask[idx]) continue
                boxCount++

                val c = pixels[idx]
                val cr = red(c)
                val cg = green(c)
                val cb = blue(c)

                val bg = bgGuide[idx]
                val br = red(bg)
                val bgG = green(bg)
                val bb = blue(bg)

                // Color deviation from surrounding smooth background
                val colorDiff = sqrt(
                    ((cr - br) * (cr - br) + (cg - bgG) * (cg - bgG) + (cb - bb) * (cb - bb)).toFloat()
                )

                // Local high-frequency stroke contrast (Laplacian magnitude)
                val lumC = (cr * 77 + cg * 150 + cb * 29) shr 8
                val lumL = luminance(pixels[idx - 1])
                val lumR = luminance(pixels[idx + 1])
                val lumU = luminance(pixels[idx - w])
                val lumD = luminance(pixels[idx + w])
                val highFreq = abs(4 * lumC - lumL - lumR - lumU - lumD) * 0.45f

                val score = colorDiff + highFreq
                diffs[idx] = score
                diffSum += score
            }
        }

        if (boxCount < 32) return boxMask
        val meanScore = diffSum / boxCount
        // Adaptive threshold: catches both high-contrast logos and translucent text watermarks
        val threshold = (meanScore * 0.85f).coerceIn(14f, 36f)

        val strokeMask = BooleanArray(w * h)
        var strokeCount = 0
        for (i in strokeMask.indices) {
            if (boxMask[i] && diffs[i] >= threshold) {
                strokeMask[i] = true
                strokeCount++
            }
        }

        val ratio = strokeCount.toFloat() / boxCount.toFloat()
        if (ratio < 0.02f || ratio > 0.78f) {
            // Solid sticker or extremely faint mark -> inpaint whole box
            return boxMask
        }

        // Morphological dilation (radius proportional to ROI) merges character strokes & halos
        val strokeExpand = (min(w, h) / 42).coerceIn(3, 8)
        val expanded = dilateMask(strokeMask, w, h, radius = strokeExpand)
        // Restrict strictly to original user selection (+2px margin)
        val allowed = dilateMask(boxMask, w, h, radius = 2)
        for (i in expanded.indices) {
            expanded[i] = expanded[i] && allowed[i]
        }
        return expanded
    }

    // =========================================================================
    // Multi-Scale Pyramidal PatchMatch Core
    // =========================================================================

    private class PyramidLevel(
        val w: Int,
        val h: Int,
        val pixels: IntArray,
        val mask: BooleanArray
    )

    internal fun solvePyramidalPatchMatch(
        basePixels: IntArray,
        baseMask: BooleanArray,
        baseW: Int,
        baseH: Int
    ): IntArray {
        // Build coarse-to-fine image + mask pyramid until masked span <= ~14px or ROI <= 28px
        val levels = ArrayList<PyramidLevel>(5)
        levels.add(PyramidLevel(baseW, baseH, basePixels.copyOf(), baseMask))

        while (true) {
            val prev = levels.last()
            val maskSpan = estimateMaskSpan(prev.mask, prev.w, prev.h)
            if (min(prev.w, prev.h) <= 26 || maskSpan <= 12 || levels.size >= 5) break
            val nw = (prev.w / 2).coerceAtLeast(14)
            val nh = (prev.h / 2).coerceAtLeast(14)
            if (nw == prev.w && nh == prev.h) break
            val subPix = downsampleArgb(prev.pixels, prev.w, prev.h, nw, nh)
            val subMask = downsampleMask(prev.mask, prev.w, prev.h, nw, nh)
            levels.add(PyramidLevel(nw, nh, subPix, subMask))
        }

        // Seed coarsest level with smooth boundary-guided onion-peel + harmonic structure
        val coarsest = levels.last()
        val initGuide = buildOnionHarmonicGuide(coarsest.pixels, coarsest.mask, coarsest.w, coarsest.h, relaxPasses = 45)
        System.arraycopy(initGuide, 0, coarsest.pixels, 0, initGuide.size)

        var prevNnfX: IntArray? = null
        var prevNnfY: IntArray? = null
        var prevW = 0
        var prevH = 0

        // Coarse-to-fine synthesis
        for (lvlIdx in levels.indices.reversed()) {
            val lvl = levels[lvlIdx]
            val w = lvl.w
            val h = lvl.h
            val size = w * h

            val validSource = computeValidSourceCenters(lvl.mask, w, h)
            val validList = buildValidIndexList(validSource)

            // Fallback to harmonic guide if virtually no unmasked 5x5 patches exist in ROI
            if (validList.isEmpty()) {
                val fallback = buildOnionHarmonicGuide(lvl.pixels, lvl.mask, w, h, relaxPasses = 50)
                System.arraycopy(fallback, 0, lvl.pixels, 0, size)
                continue
            }

            val nnfX = IntArray(size)
            val nnfY = IntArray(size)
            val nnfCost = IntArray(size) { Int.MAX_VALUE }

            // Deterministic RNG for temporal stability across Live Photo / GIF video frames
            var rngState = 0x5EED1234L xor (w.toLong() shl 16) xor h.toLong()
            fun nextRandInt(bound: Int): Int {
                rngState = rngState * 6364136223846793005L + 1442695040888963407L
                val v = ((rngState ushr 33).toInt() and 0x7FFFFFFF)
                return v % bound
            }

            // Initialize NNF (upsample from coarser level if available, else nearest/random valid source)
            if (prevNnfX != null && prevNnfY != null && lvlIdx < levels.lastIndex) {
                // Upsample synthesized colors into masked region as initial structural guide
                val upColors = upsampleArgb(levels[lvlIdx + 1].pixels, prevW, prevH, w, h)
                for (i in 0 until size) {
                    if (lvl.mask[i]) lvl.pixels[i] = upColors[i]
                }

                for (y in 0 until h) {
                    val py = ((y * prevH) / h).coerceIn(0, prevH - 1)
                    for (x in 0 until w) {
                        val idx = y * w + x
                        if (!lvl.mask[idx] && validSource[idx]) {
                            nnfX[idx] = x
                            nnfY[idx] = y
                            nnfCost[idx] = 0
                        } else {
                            val px = ((x * prevW) / w).coerceIn(0, prevW - 1)
                            val pIdx = py * prevW + px
                            val candX = ((prevNnfX[pIdx] * w) / prevW).coerceIn(PATCH_RADIUS, w - 1 - PATCH_RADIUS)
                            val candY = ((prevNnfY[pIdx] * h) / prevH).coerceIn(PATCH_RADIUS, h - 1 - PATCH_RADIUS)
                            if (validSource[candY * w + candX]) {
                                nnfX[idx] = candX
                                nnfY[idx] = candY
                            } else {
                                val pick = validList[nextRandInt(validList.size)]
                                nnfX[idx] = pick % w
                                nnfY[idx] = pick / w
                            }
                        }
                    }
                }
            } else {
                for (y in 0 until h) {
                    for (x in 0 until w) {
                        val idx = y * w + x
                        if (!lvl.mask[idx] && validSource[idx]) {
                            nnfX[idx] = x
                            nnfY[idx] = y
                            nnfCost[idx] = 0
                        } else {
                            val pick = validList[nextRandInt(validList.size)]
                            nnfX[idx] = pick % w
                            nnfY[idx] = pick / w
                        }
                    }
                }
            }

            // Evaluate initial NNF patch costs
            for (y in PATCH_RADIUS until h - PATCH_RADIUS) {
                for (x in PATCH_RADIUS until w - PATCH_RADIUS) {
                    val idx = y * w + x
                    if (lvl.mask[idx] || !validSource[idx]) {
                        nnfCost[idx] = patchDistance(lvl.pixels, w, x, y, nnfX[idx], nnfY[idx])
                    }
                }
            }

            // EM iterations: alternate NNF PatchMatch search and overlapping patch voting
            val emSteps = when {
                lvlIdx == levels.lastIndex -> 3
                lvlIdx == 0 -> 2
                else -> 2
            }
            val pmSweeps = if (lvlIdx == 0) 2 else 3
            val maxSearchRad = max(w, h) / 2

            for (em in 0 until emSteps) {
                for (sweep in 0 until pmSweeps) {
                    val reverse = (sweep and 1) == 1
                    val yRange = if (reverse) (h - 1 - PATCH_RADIUS downTo PATCH_RADIUS) else (PATCH_RADIUS until h - PATCH_RADIUS)
                    val xRange = if (reverse) (w - 1 - PATCH_RADIUS downTo PATCH_RADIUS) else (PATCH_RADIUS until w - PATCH_RADIUS)
                    val stepDir = if (reverse) 1 else -1

                    for (y in yRange) {
                        val row = y * w
                        for (x in xRange) {
                            val idx = row + x
                            if (!lvl.mask[idx] && validSource[idx]) continue

                            var bestX = nnfX[idx]
                            var bestY = nnfY[idx]
                            var bestCost = nnfCost[idx]

                            // 1. Coherent spatial propagation from horizontal neighbor
                            val nxIdx = idx + stepDir
                            if (x + stepDir in PATCH_RADIUS until (w - PATCH_RADIUS)) {
                                val candX = nnfX[nxIdx] - stepDir
                                val candY = nnfY[nxIdx]
                                if (candX in PATCH_RADIUS until (w - PATCH_RADIUS) && validSource[candY * w + candX]) {
                                    val c = patchDistance(lvl.pixels, w, x, y, candX, candY)
                                    if (c < bestCost) {
                                        bestCost = c
                                        bestX = candX
                                        bestY = candY
                                    }
                                }
                            }

                            // 2. Coherent spatial propagation from vertical neighbor
                            val nyIdx = idx + stepDir * w
                            if (y + stepDir in PATCH_RADIUS until (h - PATCH_RADIUS)) {
                                val candX = nnfX[nyIdx]
                                val candY = nnfY[nyIdx] - stepDir
                                if (candY in PATCH_RADIUS until (h - PATCH_RADIUS) && validSource[candY * w + candX]) {
                                    val c = patchDistance(lvl.pixels, w, x, y, candX, candY)
                                    if (c < bestCost) {
                                        bestCost = c
                                        bestX = candX
                                        bestY = candY
                                    }
                                }
                            }

                            // 3. Exponential random neighborhood search around current best match
                            var rad = maxSearchRad
                            while (rad >= 2) {
                                val rx = (bestX + nextRandInt(2 * rad + 1) - rad)
                                    .coerceIn(PATCH_RADIUS, w - 1 - PATCH_RADIUS)
                                val ry = (bestY + nextRandInt(2 * rad + 1) - rad)
                                    .coerceIn(PATCH_RADIUS, h - 1 - PATCH_RADIUS)
                                if (validSource[ry * w + rx]) {
                                    val c = patchDistance(lvl.pixels, w, x, y, rx, ry)
                                    if (c < bestCost) {
                                        bestCost = c
                                        bestX = rx
                                        bestY = ry
                                    }
                                }
                                rad /= 2
                            }

                            nnfX[idx] = bestX
                            nnfY[idx] = bestY
                            nnfCost[idx] = bestCost
                        }
                    }
                }

                // Reconstruct masked pixels via similarity-weighted overlapping 5x5 patch voting
                val isFinalFullResPass = (lvlIdx == 0 && em == emSteps - 1)
                voteOverlappingPatches(
                    pixels = lvl.pixels,
                    mask = lvl.mask,
                    w = w,
                    h = h,
                    nnfX = nnfX,
                    nnfY = nnfY,
                    nnfCost = nnfCost,
                    preserveSharpDetail = isFinalFullResPass
                )

                // Refresh NNF costs after updating pixel estimates
                if (em < emSteps - 1) {
                    for (y in PATCH_RADIUS until h - PATCH_RADIUS) {
                        for (x in PATCH_RADIUS until w - PATCH_RADIUS) {
                            val idx = y * w + x
                            if (lvl.mask[idx]) {
                                nnfCost[idx] = patchDistance(lvl.pixels, w, x, y, nnfX[idx], nnfY[idx])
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

        return levels.first().pixels
    }

    /**
     * Perceptually weighted 5x5 RGB SSD + gentle spatial locality bias (keeps local lighting/gradients natural).
     */
    private fun patchDistance(
        pixels: IntArray,
        w: Int,
        tx: Int,
        ty: Int,
        sx: Int,
        sy: Int
    ): Int {
        var ssd = 0
        for (dy in -PATCH_RADIUS..PATCH_RADIUS) {
            val tRow = (ty + dy) * w + tx
            val sRow = (sy + dy) * w + sx
            for (dx in -PATCH_RADIUS..PATCH_RADIUS) {
                val tc = pixels[tRow + dx]
                val sc = pixels[sRow + dx]
                val dr = ((tc ushr 16) and 0xFF) - ((sc ushr 16) and 0xFF)
                val dg = ((tc ushr 8) and 0xFF) - ((sc ushr 8) and 0xFF)
                val db = (tc and 0xFF) - (sc and 0xFF)
                ssd += (2 * dr * dr + 4 * dg * dg + 3 * db * db)
            }
        }
        // Gentle spatial locality bias so nearby background textures with matching lighting win ties
        val distX = tx - sx
        val distY = ty - sy
        val localityBias = (distX * distX + distY * distY) * 6
        return ssd + localityBias
    }

    /**
     * Reconstructs masked pixels by aggregating overlapping 5x5 matched source patches.
     * At the final full-resolution pass ([preserveSharpDetail] = true), blends high-similarity
     * voting with the direct center NNF texture pixel so camera sensor grain & crisp micro-edges
     * are preserved without blur.
     */
    private fun voteOverlappingPatches(
        pixels: IntArray,
        mask: BooleanArray,
        w: Int,
        h: Int,
        nnfX: IntArray,
        nnfY: IntArray,
        nnfCost: IntArray,
        preserveSharpDetail: Boolean
    ) {
        val size = w * h
        val sumR = FloatArray(size)
        val sumG = FloatArray(size)
        val sumB = FloatArray(size)
        val sumW = FloatArray(size)

        val snapshot = pixels.copyOf()

        for (py in PATCH_RADIUS until h - PATCH_RADIUS) {
            val pRow = py * w
            for (px in PATCH_RADIUS until w - PATCH_RADIUS) {
                val pIdx = pRow + px
                val sx = nnfX[pIdx]
                val sy = nnfY[pIdx]
                if (sx !in PATCH_RADIUS until (w - PATCH_RADIUS) ||
                    sy !in PATCH_RADIUS until (h - PATCH_RADIUS)
                ) continue

                // Higher weight for well-matched patches
                val simWeight = 1f / (1f + (nnfCost[pIdx].coerceAtLeast(0) / 18000f))

                var kIdx = 0
                for (dy in -PATCH_RADIUS..PATCH_RADIUS) {
                    val ty = py + dy
                    val tRow = ty * w
                    val sRow = (sy + dy) * w
                    for (dx in -PATCH_RADIUS..PATCH_RADIUS) {
                        val gWeight = GAUSS_5X5[kIdx++] * simWeight
                        val tIdx = tRow + (px + dx)
                        if (mask[tIdx]) {
                            val sc = snapshot[sRow + (sx + dx)]
                            sumR[tIdx] += ((sc ushr 16) and 0xFF) * gWeight
                            sumG[tIdx] += ((sc ushr 8) and 0xFF) * gWeight
                            sumB[tIdx] += (sc and 0xFF) * gWeight
                            sumW[tIdx] += gWeight
                        }
                    }
                }
            }
        }

        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                if (!mask[idx]) continue
                val weight = sumW[idx]
                if (weight <= 0f) continue

                var vr = sumR[idx] / weight
                var vg = sumG[idx] / weight
                var vb = sumB[idx] / weight

                if (preserveSharpDetail &&
                    x in PATCH_RADIUS until (w - PATCH_RADIUS) &&
                    y in PATCH_RADIUS until (h - PATCH_RADIUS)
                ) {
                    // Inject authentic high-frequency grain/detail from the pixel's direct NNF source
                    val directColor = snapshot[nnfY[idx] * w + nnfX[idx]]
                    val dr = ((directColor ushr 16) and 0xFF).toFloat()
                    val dg = ((directColor ushr 8) and 0xFF).toFloat()
                    val db = (directColor and 0xFF).toFloat()
                    vr = vr * 0.58f + dr * 0.42f
                    vg = vg * 0.58f + dg * 0.42f
                    vb = vb * 0.58f + db * 0.42f
                }

                val ir = vr.roundToInt().coerceIn(0, 255)
                val ig = vg.roundToInt().coerceIn(0, 255)
                val ib = vb.roundToInt().coerceIn(0, 255)
                pixels[idx] = (0xFF shl 24) or (ir shl 16) or (ig shl 8) or ib
            }
        }
    }

    /**
     * When processing very large 12MP still cover ROIs (> 440px), upsamples the PatchMatch
     * structure/texture and injects authentic high-frequency camera grain sampled from
     * unmasked full-resolution surrounding texture so the cover matches 12MP sharpness.
     */
    private fun upsampleAndInjectGrain(
        fullSrc: IntArray,
        fullMask: BooleanArray,
        smallSolved: IntArray,
        w: Int,
        h: Int,
        sw: Int,
        sh: Int
    ): IntArray {
        val up = upsampleArgb(smallSolved, sw, sh, w, h)

        // Extract high-frequency residual ring from unmasked full-res surroundings
        val unmaskedResiduals = IntArray(4096)
        var resCount = 0
        for (y in 1 until h - 1 step 2) {
            val row = y * w
            for (x in 1 until w - 1 step 2) {
                val idx = row + x
                if (!fullMask[idx] && resCount < unmaskedResiduals.size) {
                    val c = fullSrc[idx]
                    val blurR = (red(fullSrc[idx - 1]) + red(fullSrc[idx + 1]) +
                        red(fullSrc[idx - w]) + red(fullSrc[idx + w])) shr 2
                    val blurG = (green(fullSrc[idx - 1]) + green(fullSrc[idx + 1]) +
                        green(fullSrc[idx - w]) + green(fullSrc[idx + w])) shr 2
                    val blurB = (blue(fullSrc[idx - 1]) + blue(fullSrc[idx + 1]) +
                        blue(fullSrc[idx - w]) + blue(fullSrc[idx + w])) shr 2
                    val dr = (red(c) - blurR).coerceIn(-24, 24) + 32
                    val dg = (green(c) - blurG).coerceIn(-24, 24) + 32
                    val db = (blue(c) - blurB).coerceIn(-24, 24) + 32
                    unmaskedResiduals[resCount++] = (dr shl 16) or (dg shl 8) or db
                }
            }
        }

        if (resCount > 16) {
            var hash = 0x13579BDFL
            for (i in up.indices) {
                if (!fullMask[i]) continue
                hash = hash * 2862933555777941757L + 3037000493L
                val pick = unmaskedResiduals[((hash ushr 33).toInt() and 0x7FFFFFFF) % resCount]
                val dr = ((pick ushr 16) and 0xFF) - 32
                val dg = ((pick ushr 8) and 0xFF) - 32
                val db = (pick and 0xFF) - 32
                val c = up[i]
                val r = (red(c) + dr).coerceIn(0, 255)
                val g = (green(c) + dg).coerceIn(0, 255)
                val b = (blue(c) + db).coerceIn(0, 255)
                up[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return up
    }

    // =========================================================================
    // Boundary Initialization, Morphology & Resampling Helpers
    // =========================================================================

    /**
     * Onion-peel inward BFS color propagation followed by Gauss-Seidel harmonic relaxation.
     * Provides an accurate coarse directional color guide (e.g. horizon/gradient continuation).
     */
    private fun buildOnionHarmonicGuide(
        pixels: IntArray,
        mask: BooleanArray,
        w: Int,
        h: Int,
        relaxPasses: Int
    ): IntArray {
        val size = w * h
        val rBuf = FloatArray(size)
        val gBuf = FloatArray(size)
        val bBuf = FloatArray(size)
        val known = BooleanArray(size)
        val queue = IntArray(size)
        var qHead = 0
        var qTail = 0

        for (i in 0 until size) {
            val c = pixels[i]
            rBuf[i] = red(c).toFloat()
            gBuf[i] = green(c).toFloat()
            bBuf[i] = blue(c).toFloat()
            if (!mask[i]) {
                known[i] = true
            }
        }

        // Enqueue masked pixels adjacent to known boundary
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                if (!known[idx]) {
                    if ((x > 0 && known[idx - 1]) ||
                        (x + 1 < w && known[idx + 1]) ||
                        (y > 0 && known[idx - w]) ||
                        (y + 1 < h && known[idx + w])
                    ) {
                        queue[qTail++] = idx
                    }
                }
            }
        }

        val inQueue = BooleanArray(size)
        for (k in 0 until qTail) inQueue[queue[k]] = true

        // Peel inward layer by layer averaging already-known 8-neighbors
        while (qHead < qTail) {
            val idx = queue[qHead++]
            val x = idx % w
            val y = idx / w
            var sr = 0f
            var sg = 0f
            var sb = 0f
            var cnt = 0
            for (dy in -1..1) {
                val ny = y + dy
                if (ny !in 0 until h) continue
                for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = x + dx
                    if (nx !in 0 until w) continue
                    val nIdx = ny * w + nx
                    if (known[nIdx]) {
                        sr += rBuf[nIdx]
                        sg += gBuf[nIdx]
                        sb += bBuf[nIdx]
                        cnt++
                    } else if (!inQueue[nIdx]) {
                        inQueue[nIdx] = true
                        queue[qTail++] = nIdx
                    }
                }
            }
            if (cnt > 0) {
                rBuf[idx] = sr / cnt
                gBuf[idx] = sg / cnt
                bBuf[idx] = sb / cnt
            }
            known[idx] = true
        }

        // Smooth interior via harmonic relaxation
        for (iter in 0 until relaxPasses) {
            for (y in 1 until h - 1) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val idx = row + x
                    if (!mask[idx]) continue
                    rBuf[idx] = 0.25f * (rBuf[idx - 1] + rBuf[idx + 1] + rBuf[idx - w] + rBuf[idx + w])
                    gBuf[idx] = 0.25f * (gBuf[idx - 1] + gBuf[idx + 1] + gBuf[idx - w] + gBuf[idx + w])
                    bBuf[idx] = 0.25f * (bBuf[idx - 1] + bBuf[idx + 1] + bBuf[idx - w] + bBuf[idx + w])
                }
            }
        }

        val out = pixels.copyOf()
        for (i in 0 until size) {
            if (mask[i]) {
                val ir = rBuf[i].roundToInt().coerceIn(0, 255)
                val ig = gBuf[i].roundToInt().coerceIn(0, 255)
                val ib = bBuf[i].roundToInt().coerceIn(0, 255)
                out[i] = (0xFF shl 24) or (ir shl 16) or (ig shl 8) or ib
            }
        }
        return out
    }

    private fun computeValidSourceCenters(mask: BooleanArray, w: Int, h: Int): BooleanArray {
        val valid = BooleanArray(w * h)
        for (y in PATCH_RADIUS until h - PATCH_RADIUS) {
            for (x in PATCH_RADIUS until w - PATCH_RADIUS) {
                var clean = true
                outer@ for (dy in -PATCH_RADIUS..PATCH_RADIUS) {
                    val row = (y + dy) * w + x
                    for (dx in -PATCH_RADIUS..PATCH_RADIUS) {
                        if (mask[row + dx]) {
                            clean = false
                            break@outer
                        }
                    }
                }
                if (clean) valid[y * w + x] = true
            }
        }
        return valid
    }

    private fun buildValidIndexList(valid: BooleanArray): IntArray {
        var count = 0
        for (v in valid) if (v) count++
        val list = IntArray(count)
        var k = 0
        for (i in valid.indices) if (valid[i]) list[k++] = i
        return list
    }

    private fun dilateMask(mask: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray {
        var cur = mask.copyOf()
        repeat(radius) {
            val next = cur.copyOf()
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    val idx = row + x
                    if (!cur[idx]) continue
                    if (x > 0) next[idx - 1] = true
                    if (x + 1 < w) next[idx + 1] = true
                    if (y > 0) next[idx - w] = true
                    if (y + 1 < h) next[idx + w] = true
                }
            }
            cur = next
        }
        return cur
    }

    private fun computeInteriorDistance(mask: BooleanArray, w: Int, h: Int): IntArray {
        val size = w * h
        val dist = IntArray(size)
        val queue = IntArray(size)
        var head = 0
        var tail = 0

        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                if (!mask[idx]) {
                    dist[idx] = 0
                } else if (x == 0 || x == w - 1 || y == 0 || y == h - 1 ||
                    !mask[idx - 1] || !mask[idx + 1] || !mask[idx - w] || !mask[idx + w]
                ) {
                    dist[idx] = 1
                    queue[tail++] = idx
                } else {
                    dist[idx] = -1
                }
            }
        }

        while (head < tail) {
            val idx = queue[head++]
            val x = idx % w
            val y = idx / w
            val nd = dist[idx] + 1
            if (x > 0 && dist[idx - 1] == -1) { dist[idx - 1] = nd; queue[tail++] = idx - 1 }
            if (x + 1 < w && dist[idx + 1] == -1) { dist[idx + 1] = nd; queue[tail++] = idx + 1 }
            if (y > 0 && dist[idx - w] == -1) { dist[idx - w] = nd; queue[tail++] = idx - w }
            if (y + 1 < h && dist[idx + w] == -1) { dist[idx + w] = nd; queue[tail++] = idx + w }
        }
        return dist
    }

    private fun estimateMaskSpan(mask: BooleanArray, w: Int, h: Int): Int {
        var minX = w
        var maxX = -1
        var minY = h
        var maxY = -1
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                if (mask[row + x]) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX < minX) return 0
        return min(maxX - minX + 1, maxY - minY + 1)
    }

    private fun downsampleArgb(src: IntArray, sw: Int, sh: Int, dw: Int, dh: Int): IntArray {
        val dst = IntArray(dw * dh)
        for (y in 0 until dh) {
            val sy0 = (y * sh) / dh
            val sy1 = (((y + 1) * sh) / dh).coerceAtLeast(sy0 + 1).coerceAtMost(sh)
            for (x in 0 until dw) {
                val sx0 = (x * sw) / dw
                val sx1 = (((x + 1) * sw) / dw).coerceAtLeast(sx0 + 1).coerceAtMost(sw)
                var sr = 0
                var sg = 0
                var sb = 0
                var cnt = 0
                for (sy in sy0 until sy1) {
                    val row = sy * sw
                    for (sx in sx0 until sx1) {
                        val c = src[row + sx]
                        sr += (c ushr 16) and 0xFF
                        sg += (c ushr 8) and 0xFF
                        sb += c and 0xFF
                        cnt++
                    }
                }
                dst[y * dw + x] = (0xFF shl 24) or ((sr / cnt) shl 16) or ((sg / cnt) shl 8) or (sb / cnt)
            }
        }
        return dst
    }

    private fun downsampleMask(mask: BooleanArray, sw: Int, sh: Int, dw: Int, dh: Int): BooleanArray {
        val dst = BooleanArray(dw * dh)
        for (y in 0 until dh) {
            val sy = ((y * sh + sh / 2) / dh).coerceIn(0, sh - 1)
            for (x in 0 until dw) {
                val sx = ((x * sw + sw / 2) / dw).coerceIn(0, sw - 1)
                dst[y * dw + x] = mask[sy * sw + sx]
            }
        }
        return dst
    }

    private fun upsampleArgb(src: IntArray, sw: Int, sh: Int, dw: Int, dh: Int): IntArray {
        val dst = IntArray(dw * dh)
        for (y in 0 until dh) {
            val fy = ((y + 0.5f) * sh / dh - 0.5f).coerceIn(0f, (sh - 1).toFloat())
            val y0 = fy.toInt()
            val y1 = (y0 + 1).coerceAtMost(sh - 1)
            val wy = fy - y0
            for (x in 0 until dw) {
                val fx = ((x + 0.5f) * sw / dw - 0.5f).coerceIn(0f, (sw - 1).toFloat())
                val x0 = fx.toInt()
                val x1 = (x0 + 1).coerceAtMost(sw - 1)
                val wx = fx - x0

                val c00 = src[y0 * sw + x0]
                val c10 = src[y0 * sw + x1]
                val c01 = src[y1 * sw + x0]
                val c11 = src[y1 * sw + x1]

                val w00 = (1f - wx) * (1f - wy)
                val w10 = wx * (1f - wy)
                val w01 = (1f - wx) * wy
                val w11 = wx * wy

                val r = (((c00 ushr 16) and 0xFF) * w00 + ((c10 ushr 16) and 0xFF) * w10 +
                    ((c01 ushr 16) and 0xFF) * w01 + ((c11 ushr 16) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
                val g = (((c00 ushr 8) and 0xFF) * w00 + ((c10 ushr 8) and 0xFF) * w10 +
                    ((c01 ushr 8) and 0xFF) * w01 + ((c11 ushr 8) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
                val b = ((c00 and 0xFF) * w00 + (c10 and 0xFF) * w10 +
                    (c01 and 0xFF) * w01 + (c11 and 0xFF) * w11).roundToInt().coerceIn(0, 255)

                dst[y * dw + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return dst
    }

    private fun luminance(argb: Int): Int {
        val r = red(argb)
        val g = green(argb)
        val b = blue(argb)
        return (r * 77 + g * 150 + b * 29) shr 8
    }

    private fun red(argb: Int): Int = (argb ushr 16) and 0xFF
    private fun green(argb: Int): Int = (argb ushr 8) and 0xFF
    private fun blue(argb: Int): Int = argb and 0xFF
}
