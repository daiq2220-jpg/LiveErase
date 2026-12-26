package com.liveerase.app.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import java.io.File

enum class MediaType(val label: String, val badge: String) {
    LIVE_PHOTO("实况图 Live Photo", "LIVE"),
    GIF("GIF 动图", "GIF"),
    ANIMATED_WEBP("WebP 动图", "WEBP"),
    MP4_VIDEO("短视频 MP4", "VIDEO"),
    STATIC_IMAGE("静态图片", "IMAGE")
}

enum class ExportFormat(val label: String, val extension: String, val mimeType: String) {
    VIVO_DUAL_LIVE("vivo/iQOO 原生实况 (双文件)", "jpg", "image/jpeg"),
    LIVE_PHOTO_JPG("通用实况图 (单文件 Live JPG)", "jpg", "image/jpeg"),
    GIF("GIF 动图", "gif", "image/gif"),
    MP4("MP4 视频", "mp4", "video/mp4")
}

enum class InpaintMode(val label: String, val description: String) {
    TEXTURE_ADAPT("环境自适应", "PatchMatch 纹理克隆，还原周围真实环境无马赛克"),
    SMART_TEXT("智能消字", "自动分离文字/Logo笔画，最大程度保留字缝原图背景"),
    NAVIER_STOKES("平滑渐变", "适合纯色天空、柔和光影等平滑背景")
}

data class MotionPhotoMetadata(
    val mp4StartOffset: Long,
    val mp4Length: Long,
    val presentationTimestampUs: Long,
    val version: Int
)

data class VivoFormatExtensions(
    val jpgTrailingBytes: ByteArray = ByteArray(0),
    val moovChildBoxes: List<ByteArray> = emptyList(),
    val topLevelExtBoxes: List<ByteArray> = emptyList(),
    val mp4TrailingBytes: ByteArray = ByteArray(0)
) {
    val hasAnyExtension: Boolean
        get() = jpgTrailingBytes.isNotEmpty() ||
            moovChildBoxes.isNotEmpty() ||
            topLevelExtBoxes.isNotEmpty() ||
            mp4TrailingBytes.isNotEmpty()
}

data class ScannedLivePhotoItem(
    val imageUri: Uri,
    val videoUri: Uri?,
    val displayName: String,
    val dateTakenMs: Long,
    val isDualFile: Boolean
)

data class LoadedMedia(
    val sourceUri: Uri,
    val displayName: String,
    val mediaType: MediaType,
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val frameCount: Int,
    val previewFrames: List<Bitmap>,
    val previewDelaysMs: List<Int>,
    val sourceFile: File,
    val stillCoverFile: File? = null,
    val videoFile: File? = null,
    val motionMetadata: MotionPhotoMetadata? = null,
    val isDualFileLivePhoto: Boolean = false,
    val vivoExtensions: VivoFormatExtensions? = null
) {
    fun supportedExportFormats(): List<ExportFormat> = when (mediaType) {
        MediaType.LIVE_PHOTO -> {
            val isVivoDevice = Build.MANUFACTURER.contains("vivo", ignoreCase = true) ||
                Build.BRAND.contains("vivo", ignoreCase = true) ||
                Build.BRAND.contains("iqoo", ignoreCase = true)
            if (isDualFileLivePhoto || isVivoDevice) {
                listOf(
                    ExportFormat.VIVO_DUAL_LIVE,
                    ExportFormat.LIVE_PHOTO_JPG,
                    ExportFormat.GIF,
                    ExportFormat.MP4
                )
            } else {
                listOf(
                    ExportFormat.LIVE_PHOTO_JPG,
                    ExportFormat.VIVO_DUAL_LIVE,
                    ExportFormat.GIF,
                    ExportFormat.MP4
                )
            }
        }
        MediaType.GIF -> listOf(ExportFormat.GIF, ExportFormat.MP4)
        MediaType.ANIMATED_WEBP -> listOf(ExportFormat.GIF, ExportFormat.MP4)
        MediaType.MP4_VIDEO -> listOf(ExportFormat.MP4, ExportFormat.GIF)
        MediaType.STATIC_IMAGE -> listOf(ExportFormat.LIVE_PHOTO_JPG)
    }
}

/**
 * Normalized rectangle in [0f, 1f] coordinates relative to the media dimensions.
 */
data class NormalizedRect(
    val id: Long,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    fun normalized(): NormalizedRect {
        val l = minOf(left, right).coerceIn(0f, 1f)
        val r = maxOf(left, right).coerceIn(0f, 1f)
        val t = minOf(top, bottom).coerceIn(0f, 1f)
        val b = maxOf(top, bottom).coerceIn(0f, 1f)
        return copy(left = l, top = t, right = r, bottom = b)
    }
}

data class NormalizedPoint(val x: Float, val y: Float)

/**
 * Freehand brush stroke in normalized [0f, 1f] coordinates.
 * [strokeWidthFraction] is relative to min(width, height).
 */
data class NormalizedStroke(
    val id: Long,
    val points: List<NormalizedPoint>,
    val strokeWidthFraction: Float
)

data class WatermarkMaskSpec(
    val rects: List<NormalizedRect> = emptyList(),
    val strokes: List<NormalizedStroke> = emptyList()
) {
    val isEmpty: Boolean
        get() = rects.isEmpty() && strokes.isEmpty()

    fun renderMaskBitmap(width: Int, height: Int): Bitmap {
        val mask = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(mask)
        canvas.drawColor(Color.BLACK)

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        for (raw in rects) {
            val r = raw.normalized()
            canvas.drawRect(
                r.left * width,
                r.top * height,
                r.right * width,
                r.bottom * height,
                fillPaint
            )
        }

        val minDim = minOf(width, height).toFloat()
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        for (stroke in strokes) {
            if (stroke.points.isEmpty()) continue
            strokePaint.strokeWidth = (stroke.strokeWidthFraction * minDim).coerceAtLeast(4f)
            if (stroke.points.size == 1) {
                val p = stroke.points.first()
                canvas.drawCircle(p.x * width, p.y * height, strokePaint.strokeWidth / 2f, fillPaint)
            } else {
                val path = Path()
                val first = stroke.points.first()
                path.moveTo(first.x * width, first.y * height)
                for (i in 1 until stroke.points.size) {
                    val p = stroke.points[i]
                    path.lineTo(p.x * width, p.y * height)
                }
                canvas.drawPath(path, strokePaint)
            }
        }
        return mask
    }

    fun computePaddedRoi(width: Int, height: Int, paddingPx: Int): Rect? {
        if (isEmpty) return null
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = Float.MIN_VALUE
        var maxY = Float.MIN_VALUE

        for (raw in rects) {
            val r = raw.normalized()
            minX = minOf(minX, r.left * width)
            minY = minOf(minY, r.top * height)
            maxX = maxOf(maxX, r.right * width)
            maxY = maxOf(maxY, r.bottom * height)
        }

        val minDim = minOf(width, height).toFloat()
        for (stroke in strokes) {
            val halfW = (stroke.strokeWidthFraction * minDim) / 2f + 2f
            for (p in stroke.points) {
                val px = p.x * width
                val py = p.y * height
                minX = minOf(minX, px - halfW)
                minY = minOf(minY, py - halfW)
                maxX = maxOf(maxX, px + halfW)
                maxY = maxOf(maxY, py + halfW)
            }
        }

        if (minX > maxX || minY > maxY) return null
        val left = (minX.toInt() - paddingPx).coerceIn(0, width - 1)
        val top = (minY.toInt() - paddingPx).coerceIn(0, height - 1)
        val right = (maxX.toInt() + paddingPx).coerceIn(left + 1, width)
        val bottom = (maxY.toInt() + paddingPx).coerceIn(top + 1, height)
        return Rect(left, top, right, bottom)
    }
}

data class ProcessingProgress(
    val stage: String,
    val current: Int = 0,
    val total: Int = 100
) {
    val fraction: Float
        get() = if (total <= 0) 0f else (current.toFloat() / total.toFloat()).coerceIn(0f, 1f)
}

data class ExportResult(
    val outputUri: Uri,
    val displayName: String,
    val format: ExportFormat,
    val fileSizeBytes: Long,
    val savedPathHint: String = "Pictures/LiveErase"
)
