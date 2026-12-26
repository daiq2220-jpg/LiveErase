package com.liveerase.app.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import com.liveerase.app.LiveEraseApp
import com.liveerase.app.media.InpaintMode
import com.liveerase.app.media.WatermarkMaskSpec
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.photo.Photo
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Adaptive Watermark Removal Engine:
 * 1. `TEXTURE_ADAPT` (Default): Multi-scale Pyramidal PatchMatch content-aware texture synthesis —
 *    clones real surrounding environment textures, edges, and camera grain without mosaic blur.
 * 2. `SMART_TEXT`: Automatically isolates text/logo strokes inside the selection box so clean
 *    background pixels between letters stay untouched, then synthesizes matching texture over strokes.
 * 3. `NAVIER_STOKES`: Resolution-scaled OpenCV Navier-Stokes fluid interpolation for smooth sky/wall gradients.
 */
object WatermarkInpainter {

    fun inpaint(
        source: Bitmap,
        maskSpec: WatermarkMaskSpec,
        mode: InpaintMode = InpaintMode.TEXTURE_ADAPT,
        radiusPx: Float = 6f
    ): Bitmap {
        if (maskSpec.isEmpty) {
            return source.copy(Bitmap.Config.ARGB_8888, false)
        }

        val width = source.width
        val height = source.height
        val rawBox = maskSpec.computePaddedRoi(width, height, paddingPx = 0)
            ?: return source.copy(Bitmap.Config.ARGB_8888, false)

        // Resolution-adaptive context ring so PatchMatch sees plenty of surrounding environment texture
        val maskMaxDim = max(rawBox.width(), rawBox.height())
        val minImgDim = min(width, height)
        val contextPad = maxOf(
            (maskMaxDim * 0.85f).roundToInt(),
            (minImgDim * 0.06f).roundToInt(),
            48
        ).coerceAtMost(360)

        val roi = maskSpec.computePaddedRoi(width, height, contextPad)
            ?: return source.copy(Bitmap.Config.ARGB_8888, false)

        val roiW = roi.width()
        val roiH = roi.height()
        if (roiW <= 4 || roiH <= 4) {
            return source.copy(Bitmap.Config.ARGB_8888, false)
        }

        val fullMask = maskSpec.renderMaskBitmap(width, height)
        val roiSrc = Bitmap.createBitmap(source, roi.left, roi.top, roiW, roiH)
        val roiMask = Bitmap.createBitmap(fullMask, roi.left, roi.top, roiW, roiH)
        fullMask.recycle()

        // Scale edge dilation gently with image resolution
        val resScale = (minImgDim / 900f).coerceIn(0.8f, 2.5f)
        val dilationPx = ((radiusPx * 0.4f) * resScale).roundToInt().coerceIn(2, 6)

        val roiResult = try {
            when (mode) {
                InpaintMode.TEXTURE_ADAPT -> {
                    PatchMatchInpainter.inpaintRoi(
                        roiSrc = roiSrc,
                        roiMask = roiMask,
                        isolateTextStrokes = false,
                        dilationPx = dilationPx
                    )
                }
                InpaintMode.SMART_TEXT -> {
                    PatchMatchInpainter.inpaintRoi(
                        roiSrc = roiSrc,
                        roiMask = roiMask,
                        isolateTextStrokes = true,
                        dilationPx = dilationPx
                    )
                }
                InpaintMode.NAVIER_STOKES -> {
                    if (LiveEraseApp.isOpenCvReady) {
                        val scaledRadius = (radiusPx * resScale).coerceIn(4f, 24f)
                        inpaintWithOpenCvNs(roiSrc, roiMask, scaledRadius, dilationPx)
                    } else {
                        PatchMatchInpainter.inpaintRoi(roiSrc, roiMask, isolateTextStrokes = false, dilationPx = dilationPx)
                    }
                }
            }
        } catch (_: Throwable) {
            PatchMatchInpainter.inpaintRoi(roiSrc, roiMask, isolateTextStrokes = false, dilationPx = 2)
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

    private fun inpaintWithOpenCvNs(
        roiSrc: Bitmap,
        roiMask: Bitmap,
        scaledRadiusPx: Float,
        dilationPx: Int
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

            val kSize = (dilationPx * 2 + 1).toDouble()
            val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(kSize, kSize))
            Imgproc.dilate(maskGray, dilatedMask, kernel)
            kernel.release()

            Photo.inpaint(rgbMat, dilatedMask, dstRgb, scaledRadiusPx.toDouble(), Photo.INPAINT_NS)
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
}
