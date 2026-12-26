package com.liveerase.app.media

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import com.liveerase.app.engine.WatermarkInpainter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Coordinates loading, detecting, processing, and exporting Live Photos, GIFs,
 * Animated WebP, MP4 short clips, and static images.
 */
object MediaRepository {

    suspend fun loadMedia(context: Context, uri: Uri): LoadedMedia = withContext(Dispatchers.IO) {
        val workDir = File(context.cacheDir, "work_${System.currentTimeMillis()}").apply { mkdirs() }
        val displayName = queryDisplayName(context, uri) ?: "media_${System.currentTimeMillis()}"
        val mimeType = context.contentResolver.getType(uri) ?: ""
        val sourceFile = File(workDir, "source_file")

        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(sourceFile).use { output -> input.copyTo(output) }
        } ?: error("无法读取所选文件")

        // 1. Check Android Motion Photo (实况图)
        val extractedMotion = MotionPhotoCodec.extract(sourceFile, workDir)
        if (extractedMotion != null) {
            val videoInfo = VideoCodec.probeVideo(extractedMotion.mp4VideoFile)
            val previewFrames = VideoCodec.extractPreviewFrames(extractedMotion.mp4VideoFile, maxFrames = 24)
            val coverBmp = decodeUprightBitmap(extractedMotion.stillJpegFile)
            val frames = if (previewFrames.isNotEmpty()) {
                previewFrames.map { it.bitmap }
            } else if (coverBmp != null) {
                listOf(coverBmp)
            } else {
                error("无法解码实况图画面")
            }
            val delays = if (previewFrames.isNotEmpty()) {
                previewFrames.map { it.delayMs }
            } else {
                listOf(100)
            }
            if (coverBmp != null && previewFrames.isNotEmpty()) coverBmp.recycle()

            return@withContext LoadedMedia(
                sourceUri = uri,
                displayName = displayName,
                mediaType = MediaType.LIVE_PHOTO,
                width = videoInfo.displayWidth,
                height = videoInfo.displayHeight,
                durationMs = videoInfo.durationMs,
                frameCount = ((videoInfo.durationMs / 1000.0) * videoInfo.frameRate).toInt().coerceAtLeast(frames.size),
                previewFrames = frames,
                previewDelaysMs = delays,
                sourceFile = sourceFile,
                stillCoverFile = extractedMotion.stillJpegFile,
                videoFile = extractedMotion.mp4VideoFile,
                motionMetadata = extractedMotion.metadata
            )
        }

        // 2. Check GIF
        if (GifCodec.isGif(sourceFile) || mimeType.equals("image/gif", ignoreCase = true)) {
            val decoded = GifCodec.decodeFrames(sourceFile)
            require(decoded.isNotEmpty()) { "无法解析 GIF 帧数据" }
            val first = decoded.first().bitmap
            return@withContext LoadedMedia(
                sourceUri = uri,
                displayName = displayName,
                mediaType = MediaType.GIF,
                width = first.width,
                height = first.height,
                durationMs = decoded.sumOf { it.delayMs.toLong() },
                frameCount = decoded.size,
                previewFrames = decoded.map { it.bitmap },
                previewDelaysMs = decoded.map { it.delayMs },
                sourceFile = sourceFile
            )
        }

        // 3. Check Animated WebP
        if (WebpFrameDecoder.isAnimatedWebp(sourceFile)) {
            val decoded = WebpFrameDecoder.decodeFrames(sourceFile)
            require(decoded.isNotEmpty()) { "无法解析 WebP 动图" }
            val first = decoded.first().bitmap
            return@withContext LoadedMedia(
                sourceUri = uri,
                displayName = displayName,
                mediaType = MediaType.ANIMATED_WEBP,
                width = first.width,
                height = first.height,
                durationMs = decoded.sumOf { it.delayMs.toLong() },
                frameCount = decoded.size,
                previewFrames = decoded.map { it.bitmap },
                previewDelaysMs = decoded.map { it.delayMs },
                sourceFile = sourceFile
            )
        }

        // 4. Check MP4 / Video
        if (mimeType.startsWith("video/") || displayName.endsWith(".mp4", ignoreCase = true)) {
            val info = VideoCodec.probeVideo(sourceFile)
            val preview = VideoCodec.extractPreviewFrames(sourceFile, maxFrames = 24)
            require(preview.isNotEmpty()) { "无法读取视频帧" }
            return@withContext LoadedMedia(
                sourceUri = uri,
                displayName = displayName,
                mediaType = MediaType.MP4_VIDEO,
                width = info.displayWidth,
                height = info.displayHeight,
                durationMs = info.durationMs,
                frameCount = ((info.durationMs / 1000.0) * info.frameRate).toInt().coerceAtLeast(preview.size),
                previewFrames = preview.map { it.bitmap },
                previewDelaysMs = preview.map { it.delayMs },
                sourceFile = sourceFile,
                videoFile = sourceFile
            )
        }

        // 5. Fallback: Static image
        val staticBmp = decodeUprightBitmap(sourceFile) ?: error("不支持的文件格式")
        LoadedMedia(
            sourceUri = uri,
            displayName = displayName,
            mediaType = MediaType.STATIC_IMAGE,
            width = staticBmp.width,
            height = staticBmp.height,
            durationMs = 0L,
            frameCount = 1,
            previewFrames = listOf(staticBmp),
            previewDelaysMs = listOf(100),
            sourceFile = sourceFile,
            stillCoverFile = sourceFile
        )
    }

    suspend fun processAndExport(
        context: Context,
        media: LoadedMedia,
        maskSpec: WatermarkMaskSpec,
        mode: InpaintMode,
        radiusPx: Float,
        exportFormat: ExportFormat,
        onProgress: (ProcessingProgress) -> Unit
    ): ExportResult = withContext(Dispatchers.IO) {
        val workDir = File(context.cacheDir, "export_${System.currentTimeMillis()}").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

        val (tempOutputFile, fileName) = when {
            media.mediaType == MediaType.LIVE_PHOTO && exportFormat == ExportFormat.LIVE_PHOTO_JPG -> {
                val outFile = File(workDir, "MVIMG_$stamp.jpg")
                processLivePhotoToLiveJpg(media, maskSpec, mode, radiusPx, workDir, outFile, onProgress)
                outFile to "MVIMG_$stamp.jpg"
            }

            media.mediaType == MediaType.LIVE_PHOTO && exportFormat == ExportFormat.MP4 -> {
                val outFile = File(workDir, "LiveErase_$stamp.mp4")
                val srcVideo = media.videoFile ?: error("未找到实况图视频流")
                VideoCodec.processVideo(
                    inputVideo = srcVideo,
                    outputVideo = outFile,
                    frameProcessor = { bmp -> WatermarkInpainter.inpaint(bmp, maskSpec, mode, radiusPx) },
                    onProgress = { cur, tot ->
                        onProgress(ProcessingProgress("正在逐帧修复动态画面 ($cur/$tot)", cur, tot))
                    }
                )
                outFile to "LiveErase_$stamp.mp4"
            }

            media.mediaType == MediaType.LIVE_PHOTO && exportFormat == ExportFormat.GIF -> {
                val outFile = File(workDir, "LiveErase_$stamp.gif")
                val srcVideo = media.videoFile ?: error("未找到实况图视频流")
                exportVideoAsGif(srcVideo, maskSpec, mode, radiusPx, outFile, onProgress)
                outFile to "LiveErase_$stamp.gif"
            }

            (media.mediaType == MediaType.GIF || media.mediaType == MediaType.ANIMATED_WEBP) &&
                exportFormat == ExportFormat.GIF -> {
                val outFile = File(workDir, "LiveErase_$stamp.gif")
                processAnimatedFramesToGif(media, maskSpec, mode, radiusPx, outFile, onProgress)
                outFile to "LiveErase_$stamp.gif"
            }

            (media.mediaType == MediaType.GIF || media.mediaType == MediaType.ANIMATED_WEBP) &&
                exportFormat == ExportFormat.MP4 -> {
                val outFile = File(workDir, "LiveErase_$stamp.mp4")
                processAnimatedFramesToMp4(media, maskSpec, mode, radiusPx, outFile, onProgress)
                outFile to "LiveErase_$stamp.mp4"
            }

            media.mediaType == MediaType.MP4_VIDEO && exportFormat == ExportFormat.MP4 -> {
                val outFile = File(workDir, "LiveErase_$stamp.mp4")
                VideoCodec.processVideo(
                    inputVideo = media.sourceFile,
                    outputVideo = outFile,
                    frameProcessor = { bmp -> WatermarkInpainter.inpaint(bmp, maskSpec, mode, radiusPx) },
                    onProgress = { cur, tot ->
                        onProgress(ProcessingProgress("正在逐帧修复视频 ($cur/$tot)", cur, tot))
                    }
                )
                outFile to "LiveErase_$stamp.mp4"
            }

            media.mediaType == MediaType.MP4_VIDEO && exportFormat == ExportFormat.GIF -> {
                val outFile = File(workDir, "LiveErase_$stamp.gif")
                exportVideoAsGif(media.sourceFile, maskSpec, mode, radiusPx, outFile, onProgress)
                outFile to "LiveErase_$stamp.gif"
            }

            else -> {
                val outFile = File(workDir, "LiveErase_$stamp.jpg")
                onProgress(ProcessingProgress("正在修复图片...", 30, 100))
                val bmp = decodeUprightBitmap(media.sourceFile) ?: error("无法读取图片")
                val repaired = WatermarkInpainter.inpaint(bmp, maskSpec, mode, radiusPx)
                bmp.recycle()
                FileOutputStream(outFile).use { fos ->
                    repaired.compress(Bitmap.CompressFormat.JPEG, 95, fos)
                }
                repaired.recycle()
                onProgress(ProcessingProgress("修复完成", 100, 100))
                outFile to "LiveErase_$stamp.jpg"
            }
        }

        onProgress(ProcessingProgress("正在保存到手机相册...", 98, 100))
        val savedUri = saveToMediaStore(context, tempOutputFile, fileName, exportFormat)
        val fileSize = tempOutputFile.length()
        onProgress(ProcessingProgress("导出成功", 100, 100))

        ExportResult(
            outputUri = savedUri,
            displayName = fileName,
            format = exportFormat,
            fileSizeBytes = fileSize
        )
    }

    private fun processLivePhotoToLiveJpg(
        media: LoadedMedia,
        maskSpec: WatermarkMaskSpec,
        mode: InpaintMode,
        radiusPx: Float,
        workDir: File,
        outputFile: File,
        onProgress: (ProcessingProgress) -> Unit
    ) {
        val coverFile = media.stillCoverFile ?: error("未找到实况图封面")
        val videoFile = media.videoFile ?: error("未找到实况图视频流")

        // Step 1: Inpaint the high-resolution still cover image
        onProgress(ProcessingProgress("正在修复实况图封面...", 5, 100))
        val coverBmp = decodeUprightBitmap(coverFile) ?: error("无法解码实况图封面")
        val repairedCover = WatermarkInpainter.inpaint(coverBmp, maskSpec, mode, radiusPx)
        coverBmp.recycle()

        val jpegBytes = ByteArrayOutputStream().use { baos ->
            repairedCover.compress(Bitmap.CompressFormat.JPEG, 95, baos)
            baos.toByteArray()
        }
        repairedCover.recycle()

        // Step 2: Inpaint every frame of the embedded MP4 video (preserving audio)
        val repairedMp4 = File(workDir, "repaired_motion.mp4")
        VideoCodec.processVideo(
            inputVideo = videoFile,
            outputVideo = repairedMp4,
            frameProcessor = { bmp -> WatermarkInpainter.inpaint(bmp, maskSpec, mode, radiusPx) },
            onProgress = { cur, tot ->
                val pct = 10 + ((cur.toFloat() / tot.coerceAtLeast(1)) * 80).toInt()
                onProgress(ProcessingProgress("正在逐帧修复实况视频 ($cur/$tot)", pct, 100))
            }
        )

        // Step 3: Re-mux into a standard Android Motion Photo with dual v1+v2 XMP metadata
        onProgress(ProcessingProgress("正在写入实况图 XMP 元数据...", 94, 100))
        val tsUs = media.motionMetadata?.presentationTimestampUs ?: 0L
        MotionPhotoCodec.write(
            stillJpegBytes = jpegBytes,
            mp4File = repairedMp4,
            presentationTimestampUs = tsUs,
            outputFile = outputFile
        )
    }

    private fun processAnimatedFramesToGif(
        media: LoadedMedia,
        maskSpec: WatermarkMaskSpec,
        mode: InpaintMode,
        radiusPx: Float,
        outputFile: File,
        onProgress: (ProcessingProgress) -> Unit
    ) {
        val total = media.previewFrames.size
        val processedFrames = ArrayList<Bitmap>(total)
        for (i in media.previewFrames.indices) {
            onProgress(ProcessingProgress("正在逐帧修复动图 (${i + 1}/$total)", i + 1, total * 2))
            val repaired = WatermarkInpainter.inpaint(media.previewFrames[i], maskSpec, mode, radiusPx)
            processedFrames.add(repaired)
        }
        try {
            GifCodec.encode(
                frames = processedFrames,
                delaysMs = media.previewDelaysMs,
                outputFile = outputFile
            ) { cur, tot ->
                onProgress(ProcessingProgress("正在编码 GIF ($cur/$tot)", total + cur, total * 2))
            }
        } finally {
            processedFrames.forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    private fun processAnimatedFramesToMp4(
        media: LoadedMedia,
        maskSpec: WatermarkMaskSpec,
        mode: InpaintMode,
        radiusPx: Float,
        outputFile: File,
        onProgress: (ProcessingProgress) -> Unit
    ) {
        val total = media.previewFrames.size
        val processedFrames = ArrayList<Bitmap>(total)
        for (i in media.previewFrames.indices) {
            onProgress(ProcessingProgress("正在逐帧修复动图 (${i + 1}/$total)", i + 1, total * 2))
            processedFrames.add(WatermarkInpainter.inpaint(media.previewFrames[i], maskSpec, mode, radiusPx))
        }
        try {
            VideoCodec.encodeBitmapsToMp4(
                frames = processedFrames,
                delaysMs = media.previewDelaysMs,
                outputVideo = outputFile
            ) { cur, tot ->
                onProgress(ProcessingProgress("正在封装 MP4 ($cur/$tot)", total + cur, total * 2))
            }
        } finally {
            processedFrames.forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    private fun exportVideoAsGif(
        videoFile: File,
        maskSpec: WatermarkMaskSpec,
        mode: InpaintMode,
        radiusPx: Float,
        outputFile: File,
        onProgress: (ProcessingProgress) -> Unit
    ) {
        onProgress(ProcessingProgress("正在采样视频帧...", 5, 100))
        val sampled = VideoCodec.extractPreviewFrames(videoFile, maxFrames = 36)
        require(sampled.isNotEmpty()) { "无法采样视频帧" }
        val repairedFrames = ArrayList<Bitmap>(sampled.size)
        val delays = sampled.map { it.delayMs }
        try {
            for (i in sampled.indices) {
                val pct = 10 + ((i + 1) * 45 / sampled.size)
                onProgress(ProcessingProgress("正在修复帧 (${i + 1}/${sampled.size})", pct, 100))
                val src = sampled[i].bitmap
                // Limit GIF width to 640px for fast encoding and reasonable file size
                val scaled = scaleDownIfNeeded(src, maxSide = 640)
                val repaired = WatermarkInpainter.inpaint(scaled, maskSpec, mode, radiusPx)
                if (scaled !== src) scaled.recycle()
                src.recycle()
                repairedFrames.add(repaired)
            }
            GifCodec.encode(repairedFrames, delays, outputFile) { cur, tot ->
                val pct = 55 + (cur * 40 / tot.coerceAtLeast(1))
                onProgress(ProcessingProgress("正在生成 GIF ($cur/$tot)", pct, 100))
            }
        } finally {
            repairedFrames.forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    private fun saveToMediaStore(
        context: Context,
        sourceFile: File,
        displayName: String,
        format: ExportFormat
    ): Uri {
        val isVideo = format == ExportFormat.MP4
        val collection = if (isVideo) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, format.mimeType)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val dir = if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$dir/LiveErase")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values) ?: error("无法写入系统相册")
        resolver.openOutputStream(uri)?.use { out ->
            FileInputStream(sourceFile).use { input -> input.copyTo(out) }
        } ?: error("无法打开相册输出流")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        }
        return uri
    }

    private fun decodeUprightBitmap(file: File): Bitmap? {
        val raw = BitmapFactory.decodeFile(file.absolutePath) ?: return null
        val orientation = try {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } catch (_: Throwable) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val degrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (degrees == 0f) return raw
        val matrix = Matrix().apply { postRotate(degrees) }
        val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
        raw.recycle()
        return rotated
    }

    private fun scaleDownIfNeeded(bmp: Bitmap, maxSide: Int): Bitmap {
        val maxDim = maxOf(bmp.width, bmp.height)
        if (maxDim <= maxSide) return bmp
        val scale = maxSide.toFloat() / maxDim.toFloat()
        return Bitmap.createScaledBitmap(
            bmp,
            (bmp.width * scale).toInt().coerceAtLeast(2),
            (bmp.height * scale).toInt().coerceAtLeast(2),
            true
        )
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
    }
}
