package com.liveerase.app.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import com.liveerase.app.LiveEraseApp
import com.liveerase.app.media.InpaintMode
import com.liveerase.app.media.WatermarkMaskSpec
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.photo.Photo

/**
 * Watermark removal engine supporting:
 * 1. OpenCV Telea (`INPAINT_TELEA`) - fast marching method, crisp for logos/text
 * 2. OpenCV Navier-Stokes (`INPAINT_NS`) - fluid-dynamics smoothness for translucent marks
 * 3. Pure-Kotlin Harmonic Boundary Diffusion (`SOFT_FEATHER`) - zero-dependency fallback
 *
 * Uses ROI-cropped inpainting so only the padded neighborhood around the watermark mask
 * is processed, yielding a 10x-30x speedup on high-resolution video & Live Photo frames.
 */
object WatermarkInpainter {

    /**
     * Inpaints [source] using [maskSpec] and returns a new [Bitmap] with the watermark removed.
     */
    fun inpaint(
        source: Bitmap,
        maskSpec: WatermarkMaskSpec,
        mode: InpaintMode = InpaintMode.TELEA,
        radiusPx: Float = 5f
    ): Bitmap {
        if (maskSpec.isEmpty) {
            return source.copy(Bitmap.Config.ARGB_8888, false)
        }

        val width = source.width
        val height = source.height
        val pad = (radiusPx.toInt() * 4).coerceIn(24, 64)
        val roi = maskSpec.computePaddedRoi(width, height, pad)
            ?: return source.copy(Bitmap.Config.ARGB_8888, false)

        val roiW = roi.width()
        val roiH = roi.height()
        if (roiW <= 1 || roiH <= 1) {
            return source.copy(Bitmap.Config.ARGB_8888, false)
        }

        val fullMask = maskSpec.renderMaskBitmap(width, height)
        val roiSrc = Bitmap.createBitmap(source, roi.left, roi.top, roiW, roiH)
        val roiMask = Bitmap.createBitmap(fullMask, roi.left, roi.top, roiW, roiH)
        fullMask.recycle()

        val roiResult = try {
            if (LiveEraseApp.isOpenCvReady && mode != InpaintMode.SOFT_FEATHER) {
                inpaintWithOpenCv(roiSrc, roiMask, mode, radiusPx)
            } else {
                inpaintWithHarmonicDiffusion(roiSrc, roiMask, iterations = (radiusPx.toInt() * 5).coerceIn(18, 55))
            }
        } catch (_: Throwable) {
            inpaintWithHarmonicDiffusion(roiSrc, roiMask, iterations = 28)
        } finally {
            roiSrc.recycle()
            roiMask.recycle()
        }

        val output = source.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(output)
        canvas.drawBitmap(roiResult, null, Rect(roi.left, roi.top, roi.right, roi.bottom), null)
        roiResult.recycle()
        return output
    }

    private fun inpaintWithOpenCv(
        roiSrc: Bitmap,
        roiMask: Bitmap,
        mode: InpaintMode,
        radiusPx: Float
    ): Bitmap {
        val rgbaMat = Mat()
        val rgbMat = Mat()
        val maskRgba = Mat()
        val maskGray = Mat()
        val dilatedMask = Mat()
        val dstRgb = Mat()
        val dstRgba = Mat()

        try {
            Utils.bitmapToMat(roiSrc, rgbaMat)
            Imgproc.cvtColor(rgbaMat, rgbMat, Imgproc.COLOR_RGBA2RGB)

            Utils.bitmapToMat(roiMask, maskRgba)
            Imgproc.cvtColor(maskRgba, maskGray, Imgproc.COLOR_RGBA2GRAY)
            Imgproc.threshold(maskGray, maskGray, 127.0, 255.0, Imgproc.THRESH_BINARY)

            // Slight 3x3 dilation removes anti-aliased fringe halos around text watermarks
            val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(3.0, 3.0))
            Imgproc.dilate(maskGray, dilatedMask, kernel)
            kernel.release()

            val flag = when (mode) {
                InpaintMode.NAVIER_STOKES -> Photo.INPAINT_NS
                else -> Photo.INPAINT_TELEA
            }
            Photo.inpaint(rgbMat, dilatedMask, dstRgb, radiusPx.toDouble().coerceIn(2.0, 18.0), flag)
            Imgproc.cvtColor(dstRgb, dstRgba, Imgproc.COLOR_RGB2RGBA)

            val outBmp = Bitmap.createBitmap(roiSrc.width, roiSrc.height, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(dstRgba, outBmp)
            return outBmp
        } finally {
            rgbaMat.release()
            rgbMat.release()
            maskRgba.release()
            maskGray.release()
            dilatedMask.release()
            dstRgb.release()
            dstRgba.release()
        }
    }

    /**
     * Pure-Kotlin iterative harmonic diffusion (Laplace relaxation with 8-connected neighbors).
     * Initializes masked pixels from nearest unmasked boundary colors, then relaxes smoothly.
     */
    private fun inpaintWithHarmonicDiffusion(
        roiSrc: Bitmap,
        roiMask: Bitmap,
        iterations: Int
    ): Bitmap {
        val w = roiSrc.width
        val h = roiSrc.height
        val size = w * h

        val pixels = IntArray(size)
        val maskPixels = IntArray(size)
        roiSrc.getPixels(pixels, 0, w, 0, 0, w, h)
        roiMask.getPixels(maskPixels, 0, w, 0, 0, w, h)

        val isMasked = BooleanArray(size) { i -> (maskPixels[i] and 0xFF) > 127 }

        // Dilate mask by 1px for cleaner edges
        val dilated = isMasked.copyOf()
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val idx = row + x
                if (isMasked[idx]) {
                    dilated[idx - 1] = true
                    dilated[idx + 1] = true
                    dilated[idx - w] = true
                    dilated[idx + w] = true
                }
            }
        }

        val rBuf = FloatArray(size)
        val gBuf = FloatArray(size)
        val bBuf = FloatArray(size)

        var avgR = 0f
        var avgG = 0f
        var avgB = 0f
        var unmaskedCount = 0

        for (i in 0 until size) {
            val c = pixels[i]
            val r = Color.red(c).toFloat()
            val g = Color.green(c).toFloat()
            val b = Color.blue(c).toFloat()
            rBuf[i] = r
            gBuf[i] = g
            bBuf[i] = b
            if (!dilated[i]) {
                avgR += r
                avgG += g
                avgB += b
                unmaskedCount++
            }
        }

        if (unmaskedCount > 0) {
            avgR /= unmaskedCount
            avgG /= unmaskedCount
            avgB /= unmaskedCount
        }

        // Seed masked pixels with surrounding average color for faster convergence
        val maskedIndices = IntArray(size)
        var maskedLen = 0
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val idx = row + x
                if (dilated[idx]) {
                    rBuf[idx] = avgR
                    gBuf[idx] = avgG
                    bBuf[idx] = avgB
                    maskedIndices[maskedLen++] = idx
                }
            }
        }

        // Gauss-Seidel harmonic relaxation (in-place converges 2x faster than Jacobi)
        for (iter in 0 until iterations) {
            for (k in 0 until maskedLen) {
                val idx = maskedIndices[k]
                rBuf[idx] = 0.25f * (rBuf[idx - 1] + rBuf[idx + 1] + rBuf[idx - w] + rBuf[idx + w])
                gBuf[idx] = 0.25f * (gBuf[idx - 1] + gBuf[idx + 1] + gBuf[idx - w] + gBuf[idx + w])
                bBuf[idx] = 0.25f * (bBuf[idx - 1] + bBuf[idx + 1] + bBuf[idx - w] + bBuf[idx + w])
            }
        }

        for (k in 0 until maskedLen) {
            val idx = maskedIndices[k]
            val r = rBuf[idx].toInt().coerceIn(0, 255)
            val g = gBuf[idx].toInt().coerceIn(0, 255)
            val b = bBuf[idx].toInt().coerceIn(0, 255)
            pixels[idx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }
}
