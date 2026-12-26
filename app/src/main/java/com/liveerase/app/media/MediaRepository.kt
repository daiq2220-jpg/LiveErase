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
 * Coordinates loading, detecting, processing, and exporting:
 * - vivo / iQOO Dual-File Live Photos (`IMG_xxx.jpg` + `IMG_xxx.mp4`)
 * - Single-file Android Motion Photos (JPEG / HEIC + embedded MP4)
 * - GIFs, Animated WebP, MP4 short clips, and static images.
 */
object MediaRepository {

    private val EXIF_TAGS_TO_PRESERVE = listOf(
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_SOFTWARE,
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_SUBSEC_TIME,
        ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
        ExifInterface.TAG_OFFSET_TIME,
        ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
        ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
        ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_FLASH,
        ExifInterface.TAG_IMAGE_UNIQUE_ID,
        ExifInterface.TAG_USER_COMMENT
    )

    /**
     * Explicitly loads a paired Dual-File Live Photo (`imageUri` + `videoUri`),
     * e.g. from the built-in vivo/iQOO Live Photo scanner or manual dual-file picker.
     */
    suspend fun loadPairedLivePhoto(
        context: Context,
        imageUri: Uri,
        videoUri: Uri,
        displayNameOverride: String? = null
    ): LoadedMedia = withContext(Dispatchers.IO) {
        val workDir = File(context.cacheDir, "work_pair_${System.currentTimeMillis()}").apply { mkdirs() }
        val displayName = displayNameOverride
            ?: queryDisplayName(context, imageUri)
            ?: "IMG_${System.currentTimeMillis()}.jpg"

        val coverFile = File(workDir, "still_cover.jpg")
        val videoFile = File(workDir, "motion_clip.mp4")

        VivoLivePhotoCodec.openOriginalInputStream(context, imageUri)?.use { input ->
            FileOutputStream(coverFile).use { output -> input.copyTo(output) }
        } ?: error("无法读取实况图封面文件")

        VivoLivePhotoCodec.openOriginalInputStream(context, videoUri)?.use { input ->
            FileOutputStream(videoFile).use { output -> input.copyTo(output) }
        } ?: error("无法读取实况图伴生视频文件")

        buildDualFileLiveMedia(imageUri, displayName, coverFile, videoFile)
    }

    suspend fun loadMedia(context: Context, uri: Uri): LoadedMedia = withContext(Dispatchers.IO) {
        val workDir = File(context.cacheDir, "work_${System.currentTimeMillis()}").apply { mkdirs() }
        val displayName = queryDisplayName(context, uri) ?: "media_${System.currentTimeMillis()}"
        val mimeType = context.contentResolver.getType(uri) ?: ""
        val sourceFile = File(workDir, "source_file")

        VivoLivePhotoCodec.openOriginalInputStream(context, uri)?.use { input ->
            FileOutputStream(sourceFile).use { output -> input.copyTo(output) }
        } ?: error("无法读取所选文件")

        // 1. Check Single-File Android Motion Photo (Google / Xiaomi / Samsung / OPPO / vivo single-file JPEG or HEIC)
        val extractedMotion = MotionPhotoCodec.extract(sourceFile, workDir)
        if (extractedMotion != null) {
            val vivoExt = VivoLivePhotoCodec.extractExtensions(
                extractedMotion.stillJpegFile,
                extractedMotion.mp4VideoFile
            )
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
                motionMetadata = extractedMotion.metadata,
                isDualFileLivePhoto = false,
                vivoExtensions = vivoExt.takeIf { it.hasAnyExtension }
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

        // 4. Check MP4 / Video (and check if it's the video half of a vivo Dual-File Live Photo!)
        val isVideoFile = mimeType.startsWith("video/") ||
            displayName.endsWith(".mp4", ignoreCase = true) ||
            displayName.endsWith(".mov", ignoreCase = true)

        if (isVideoFile) {
            val companionImgUri = VivoLivePhotoCodec.findCompanionImage(context, uri, displayName)
            if (companionImgUri != null) {
                val coverFile = File(workDir, "companion_cover.jpg")
                val copied = VivoLivePhotoCodec.openOriginalInputStream(context, companionImgUri)?.use { input ->
                    FileOutputStream(coverFile).use { output -> input.copyTo(output) }
                    true
                } ?: false
                if (copied && coverFile.length() > 512) {
                    return@withContext buildDualFileLiveMedia(companionImgUri, displayName, coverFile, sourceFile)
                }
            }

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

        // 5. Image selected -> Check vivo / iQOO Dual-File Live Photo (`IMG_xxx.jpg` + `IMG_xxx.mp4`)!
        val companionVideoUri = VivoLivePhotoCodec.findCompanionVideo(context, uri, displayName)
        if (companionVideoUri != null) {
            val companionVideoFile = File(workDir, "companion_motion.mp4")
            val copied = VivoLivePhotoCodec.openOriginalInputStream(context, companionVideoUri)?.use { input ->
                FileOutputStream(companionVideoFile).use { output -> input.copyTo(output) }
                true
            } ?: false
            if (copied && companionVideoFile.length() > 1024) {
                return@withContext buildDualFileLiveMedia(uri, displayName, sourceFile, companionVideoFile)
            }
        }

        // 6. Fallback: Plain static image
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

    private fun buildDualFileLiveMedia(
        primaryUri: Uri,
        displayName: String,
        coverFile: File,
        videoFile: File
    ): LoadedMedia {
        val vivoExt = VivoLivePhotoCodec.extractExtensions(coverFile, videoFile)
        val videoInfo = VideoCodec.probeVideo(videoFile)
        val previewFrames = VideoCodec.extractPreviewFrames(videoFile, maxFrames = 24)
        val coverBmp = decodeUprightBitmap(coverFile)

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

        return LoadedMedia(
            sourceUri = primaryUri,
            displayName = displayName,
            mediaType = MediaType.LIVE_PHOTO,
            width = videoInfo.displayWidth,
            height = videoInfo.displayHeight,
            durationMs = videoInfo.durationMs,
            frameCount = ((videoInfo.durationMs / 1000.0) * videoInfo.frameRate).toInt().coerceAtLeast(frames.size),
            previewFrames = frames,
            previewDelaysMs = delays,
            sourceFile = coverFile,
            stillCoverFile = coverFile,
            videoFile = videoFile,
            motionMetadata = null,
            isDualFileLivePhoto = true,
            vivoExtensions = vivoExt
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

        // Special branch: vivo / iQOO Dual-File Live Photo Native Export (`DCIM/Camera/IMG_xxx.jpg` + `IMG_xxx.mp4`)
        if (media.mediaType == MediaType.LIVE_PHOTO && exportFormat == ExportFormat.VIVO_DUAL_LIVE) {
            return@withContext exportVivoDualFileLivePhoto(
                context = context,
                media = media,
                maskSpec = maskSpec,
                mode = mode,
                radiusPx = radiusPx,
                workDir = workDir,
                stamp = stamp,
                onProgress = onProgress
            )
        }

        val (tempOutputFile, fileName, relativeDir) = when {
            media.mediaType == MediaType.LIVE_PHOTO && exportFormat == ExportFormat.LIVE_PHOTO_JPG -> {
                val outFile = File(workDir, "MVIMG_$stamp.jpg")
                processLivePhotoToSingleLiveJpg(media, maskSpec, mode, radiusPx, workDir, outFile, onProgress)
                Triple(outFile, "MVIMG_$stamp.jpg", "${Environment.DIRECTORY_DCIM}/Camera")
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
                Triple(outFile, "LiveErase_$stamp.mp4", "${Environment.DIRECTORY_MOVIES}/LiveErase")
            }

            media.mediaType == MediaType.LIVE_PHOTO && exportFormat == ExportFormat.GIF -> {
                val outFile = File(workDir, "LiveErase_$stamp.gif")
                val srcVideo = media.videoFile ?: error("未找到实况图视频流")
                exportVideoAsGif(srcVideo, maskSpec, mode, radiusPx, outFile, onProgress)
                Triple(outFile, "LiveErase_$stamp.gif", "${Environment.DIRECTORY_PICTURES}/LiveErase")
            }

            (media.mediaType == MediaType.GIF || media.mediaType == MediaType.ANIMATED_WEBP) &&
                exportFormat == ExportFormat.GIF -> {
                val outFile = File(workDir, "LiveErase_$stamp.gif")
                processAnimatedFramesToGif(media, maskSpec, mode, radiusPx, outFile, onProgress)
                Triple(outFile, "LiveErase_$stamp.gif", "${Environment.DIRECTORY_PICTURES}/LiveErase")
            }

            (media.mediaType == MediaType.GIF || media.mediaType == MediaType.ANIMATED_WEBP) &&
                exportFormat == ExportFormat.MP4 -> {
                val outFile = File(workDir, "LiveErase_$stamp.mp4")
                processAnimatedFramesToMp4(media, maskSpec, mode, radiusPx, outFile, onProgress)
                Triple(outFile, "LiveErase_$stamp.mp4", "${Environment.DIRECTORY_MOVIES}/LiveErase")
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
                Triple(outFile, "LiveErase_$stamp.mp4", "${Environment.DIRECTORY_MOVIES}/LiveErase")
            }

            media.mediaType == MediaType.MP4_VIDEO && exportFormat == ExportFormat.GIF -> {
                val outFile = File(workDir, "LiveErase_$stamp.gif")
                exportVideoAsGif(media.sourceFile, maskSpec, mode, radiusPx, outFile, onProgress)
                Triple(outFile, "LiveErase_$stamp.gif", "${Environment.DIRECTORY_PICTURES}/LiveErase")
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
                copyExifMetadata(media.sourceFile, outFile)
                onProgress(ProcessingProgress("修复完成", 100, 100))
                Triple(outFile, "LiveErase_$stamp.jpg", "${Environment.DIRECTORY_PICTURES}/LiveErase")
            }
        }

        onProgress(ProcessingProgress("正在保存到手机相册...", 98, 100))
        val isVideo = exportFormat == ExportFormat.MP4
        val savedUri = saveFileToMediaStore(
            context = context,
            sourceFile = tempOutputFile,
            displayName = fileName,
            mimeType = exportFormat.mimeType,
            isVideo = isVideo,
            relativeDir = relativeDir
        )
        val fileSize = tempOutputFile.length()
        onProgress(ProcessingProgress("导出成功", 100, 100))

        ExportResult(
            outputUri = savedUri,
            displayName = fileName,
            format = exportFormat,
            fileSizeBytes = fileSize,
            savedPathHint = relativeDir
        )
    }

    /**
     * Exports a repaired vivo/iQOO Dual-File Live Photo (`IMG_<stamp>.jpg` + `IMG_<stamp>.mp4`)
     * directly into `DCIM/Camera` with preserved EXIF, `lpex` box, `vivoMediaExtInfo` UUID box,
     * and refreshed `com.android.camera.livephoto` pairing trailer so OriginOS Gallery plays it natively.
     */
    private fun exportVivoDualFileLivePhoto(
        context: Context,
        media: LoadedMedia,
        maskSpec: WatermarkMaskSpec,
        mode: InpaintMode,
        radiusPx: Float,
        workDir: File,
        stamp: String,
        onProgress: (ProcessingProgress) -> Unit
    ): ExportResult {
        val coverFile = media.stillCoverFile ?: error("未找到实况图封面")
        val videoFile = media.videoFile ?: error("未找到实况图视频流")

        val baseName = "IMG_$stamp"
        val outJpgFile = File(workDir, "$baseName.jpg")
        val outMp4File = File(workDir, "$baseName.mp4")

        // 1. Repair cover image + preserve camera EXIF
        onProgress(ProcessingProgress("正在修复 vivo 实况封面...", 5, 100))
        val coverBmp = decodeUprightBitmap(coverFile) ?: error("无法解码实况图封面")
        val repairedCover = WatermarkInpainter.inpaint(coverBmp, maskSpec, mode, radiusPx)
        coverBmp.recycle()

        FileOutputStream(outJpgFile).use { fos ->
            repairedCover.compress(Bitmap.CompressFormat.JPEG, 96, fos)
        }
        repairedCover.recycle()
        copyExifMetadata(coverFile, outJpgFile)

        // 2. Repair every frame of companion MP4 video (preserving audio)
        VideoCodec.processVideo(
            inputVideo = videoFile,
            outputVideo = outMp4File,
            frameProcessor = { bmp -> WatermarkInpainter.inpaint(bmp, maskSpec, mode, radiusPx) },
            onProgress = { cur, tot ->
                val pct = 10 + ((cur.toFloat() / tot.coerceAtLeast(1)) * 78).toInt()
                onProgress(ProcessingProgress("正在逐帧修复实况视频 ($cur/$tot)", pct, 100))
            }
        )

        // 3. Re-inject vivo `lpex` atom, `vivoMediaExtInfo` UUID box, and refreshed pairing footer
        onProgress(ProcessingProgress("正在写入 vivo 实况配对元数据...", 92, 100))
        media.vivoExtensions?.let { ext ->
            VivoLivePhotoCodec.injectExtensionsIntoPair(outJpgFile, outMp4File, ext)
        }

        // 4. Save both files with identical base name into DCIM/Camera
        onProgress(ProcessingProgress("正在写入系统相册 DCIM/Camera...", 96, 100))
        val dcimCamera = "${Environment.DIRECTORY_DCIM}/Camera"
        saveFileToMediaStore(
            context = context,
            sourceFile = outMp4File,
            displayName = "$baseName.mp4",
            mimeType = "video/mp4",
            isVideo = true,
            relativeDir = dcimCamera
        )
        val savedImgUri = saveFileToMediaStore(
            context = context,
            sourceFile = outJpgFile,
            displayName = "$baseName.jpg",
            mimeType = "image/jpeg",
            isVideo = false,
            relativeDir = dcimCamera
        )

        onProgress(ProcessingProgress("导出成功", 100, 100))
        return ExportResult(
            outputUri = savedImgUri,
            displayName = "$baseName.jpg (+ .mp4)",
            format = ExportFormat.VIVO_DUAL_LIVE,
            fileSizeBytes = outJpgFile.length() + outMp4File.length(),
            savedPathHint = "DCIM/Camera (系统相机相册)"
        )
    }

    private fun processLivePhotoToSingleLiveJpg(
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

        onProgress(ProcessingProgress("正在修复实况图封面...", 5, 100))
        val coverBmp = decodeUprightBitmap(coverFile) ?: error("无法解码实况图封面")
        val repairedCover = WatermarkInpainter.inpaint(coverBmp, maskSpec, mode, radiusPx)
        coverBmp.recycle()

        val tempCoverJpg = File(workDir, "repaired_cover_clean.jpg")
        FileOutputStream(tempCoverJpg).use { fos ->
            repairedCover.compress(Bitmap.CompressFormat.JPEG, 95, fos)
        }
        repairedCover.recycle()
        copyExifMetadata(coverFile, tempCoverJpg)
        val jpegBytes = tempCoverJpg.readBytes()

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

        // Preserve vivo MP4 boxes inside embedded MP4 if present
        media.vivoExtensions?.let { ext ->
            if (ext.moovChildBoxes.isNotEmpty() || ext.topLevelExtBoxes.isNotEmpty()) {
                VivoLivePhotoCodec.injectExtensionsIntoPair(
                    repairedJpgFile = File(workDir, "dummy_unused.jpg"),
                    repairedMp4File = repairedMp4,
                    ext = ext.copy(jpgTrailingBytes = ByteArray(0))
                )
            }
        }

        onProgress(ProcessingProgress("正在写入多品牌兼容实况图 XMP...", 94, 100))
        val tsUs = media.motionMetadata?.presentationTimestampUs ?: 0L
        MotionPhotoCodec.write(
            stillJpegBytes = jpegBytes,
            mp4File = repairedMp4,
            presentationTimestampUs = tsUs,
            outputFile = outputFile
        )
    }

    private fun copyExifMetadata(sourceImageFile: File, destJpegFile: File) {
        try {
            val srcExif = ExifInterface(sourceImageFile.absolutePath)
            val dstExif = ExifInterface(destJpegFile.absolutePath)
            for (tag in EXIF_TAGS_TO_PRESERVE) {
                val value = srcExif.getAttribute(tag)
                if (value != null) {
                    dstExif.setAttribute(tag, value)
                }
            }
            // Repaired bitmap is already rotated upright
            dstExif.setAttribute(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL.toString()
            )
            dstExif.saveAttributes()
        } catch (_: Throwable) {
            // Non-fatal if source was HEIC or stripped EXIF
        }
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

    private fun saveFileToMediaStore(
        context: Context,
        sourceFile: File,
        displayName: String,
        mimeType: String,
        isVideo: Boolean,
        relativeDir: String
    ): Uri {
        val collection = if (isVideo) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }

        val nowMs = System.currentTimeMillis()
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.DATE_TAKEN, nowMs)
            put(MediaStore.MediaColumns.DATE_ADDED, nowMs / 1000L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir)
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
