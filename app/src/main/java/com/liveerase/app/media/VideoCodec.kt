package com.liveerase.app.media

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.roundToInt

data class VideoInfo(
    val width: Int,
    val height: Int,
    val displayWidth: Int,
    val displayHeight: Int,
    val rotationDegrees: Int,
    val durationMs: Long,
    val frameRate: Int
)

/**
 * Hardware-accelerated Android MediaExtractor + MediaCodec + EGL Surface + MediaMuxer processor.
 *
 * Uses [EglBitmapInputSurface] with `eglPresentationTimeANDROID` so every encoded video frame
 * receives its exact 0-based microsecond presentation timestamp (maintaining smooth original
 * frame rate, camera-grade high-bitrate visual clarity, and tight audio/video synchronization).
 */
object VideoCodec {

    fun probeVideo(videoFile: File): VideoInfo {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(videoFile.absolutePath)
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 720
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 1280
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val dur = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 3000L
            val displayW = if (rot == 90 || rot == 270) h else w
            val displayH = if (rot == 90 || rot == 270) w else h

            var fps = 30
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(videoFile.absolutePath)
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                    if (mime.startsWith("video/") && fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        fps = fmt.getInteger(MediaFormat.KEY_FRAME_RATE).coerceIn(10, 60)
                        break
                    }
                }
            } finally {
                extractor.release()
            }

            return VideoInfo(w, h, displayW, displayH, rot, dur, fps)
        } finally {
            retriever.release()
        }
    }

    /**
     * Extracts evenly-spaced upright preview frames for the editor timeline scrubber.
     */
    fun extractPreviewFrames(videoFile: File, maxFrames: Int = 24): List<DecodedFrame> {
        val info = probeVideo(videoFile)
        val count = maxFrames.coerceAtLeast(1)
        val retriever = MediaMetadataRetriever()
        val frames = mutableListOf<DecodedFrame>()
        try {
            retriever.setDataSource(videoFile.absolutePath)
            val stepUs = if (count <= 1) 0L else (info.durationMs * 1000L) / count
            val delayMs = (info.durationMs / count).toInt().coerceIn(40, 250)
            for (i in 0 until count) {
                val timeUs = i * stepUs
                val bmp = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                    ?: retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                if (bmp != null) {
                    frames.add(DecodedFrame(bmp.copy(Bitmap.Config.ARGB_8888, false), delayMs))
                    bmp.recycle()
                }
            }
        } finally {
            retriever.release()
        }
        return frames
    }

    /**
     * Processes every frame of [inputVideo] through [frameProcessor], encodes high-bitrate H.264
     * MP4 to [outputVideo] with exact frame timestamps, and preserves the original audio track.
     */
    fun processVideo(
        inputVideo: File,
        outputVideo: File,
        frameProcessor: (Bitmap) -> Bitmap,
        onProgress: (Int, Int) -> Unit = { _, _ -> }
    ) {
        val info = probeVideo(inputVideo)
        val encWidth = (info.displayWidth / 2) * 2
        val encHeight = (info.displayHeight / 2) * 2
        val estimatedTotalFrames = ((info.durationMs / 1000.0) * info.frameRate).roundToInt().coerceAtLeast(1)
        val frameStepUs = (1_000_000L / info.frameRate.coerceAtLeast(15)).coerceAtLeast(10_000L)

        val extractor = MediaExtractor()
        extractor.setDataSource(inputVideo.absolutePath)

        var videoTrackIndex = -1
        var audioTrackIndex = -1
        var inputVideoFormat: MediaFormat? = null
        var inputAudioFormat: MediaFormat? = null

        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/") && videoTrackIndex == -1) {
                videoTrackIndex = i
                inputVideoFormat = fmt
            } else if (mime.startsWith("audio/") && audioTrackIndex == -1) {
                audioTrackIndex = i
                inputAudioFormat = fmt
            }
        }

        require(videoTrackIndex >= 0 && inputVideoFormat != null) { "No video track found" }

        // High-definition bitrate (~18-28 Mbps for 1080p/1440p 30fps) so Live Photo frames stay razor-sharp
        val bitrate = (encWidth * encHeight * info.frameRate * 0.40f).toInt().coerceIn(8_000_000, 28_000_000)
        val outFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encWidth, encHeight).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, info.frameRate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(outFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val eglSurface = EglBitmapInputSurface(encoder.createInputSurface(), encWidth, encHeight)
        encoder.start()

        val decoderMime = inputVideoFormat.getString(MediaFormat.KEY_MIME)!!
        inputVideoFormat.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        )
        val decoder = MediaCodec.createDecoderByType(decoderMime)
        decoder.configure(inputVideoFormat, null, null, 0)
        decoder.start()

        val muxer = MediaMuxer(outputVideo.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerVideoTrack = -1
        var muxerAudioTrack = -1
        var muxerStarted = false
        var lastMuxedVideoPtsUs = -1L

        val decInfo = MediaCodec.BufferInfo()
        val encInfo = MediaCodec.BufferInfo()

        fun drainEncoder(endOfStream: Boolean) {
            if (endOfStream) {
                encoder.signalEndOfInputStream()
            }
            while (true) {
                val outIdx = encoder.dequeueOutputBuffer(encInfo, if (endOfStream) 10_000L else 0L)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!endOfStream) break
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        muxerVideoTrack = muxer.addTrack(encoder.outputFormat)
                        if (inputAudioFormat != null) {
                            try {
                                muxerAudioTrack = muxer.addTrack(inputAudioFormat)
                            } catch (_: Throwable) {
                                muxerAudioTrack = -1
                            }
                        }
                        muxer.start()
                        muxerStarted = true
                    }
                    outIdx >= 0 -> {
                        val encodedData = encoder.getOutputBuffer(outIdx)
                        if (encodedData != null && encInfo.size > 0 && muxerStarted) {
                            if ((encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                if (encInfo.presentationTimeUs <= lastMuxedVideoPtsUs) {
                                    encInfo.presentationTimeUs = lastMuxedVideoPtsUs + 1000L
                                }
                                lastMuxedVideoPtsUs = encInfo.presentationTimeUs
                                encodedData.position(encInfo.offset)
                                encodedData.limit(encInfo.offset + encInfo.size)
                                muxer.writeSampleData(muxerVideoTrack, encodedData, encInfo)
                            }
                        }
                        encoder.releaseOutputBuffer(outIdx, false)
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }
        }

        extractor.selectTrack(videoTrackIndex)
        var inputDone = false
        var outputDone = false
        var frameCounter = 0
        var firstVideoPtsUs = -1L
        var lastSubmittedPtsUs = -1L

        try {
            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(decInfo, 10_000L)
                if (outIdx >= 0) {
                    val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    if (decInfo.size > 0) {
                        val image = decoder.getOutputImage(outIdx)
                        if (image != null) {
                            val rawBitmap = yuvImageToBitmap(image)
                            image.close()

                            val upright = rotateBitmapIfNeeded(rawBitmap, info.rotationDegrees)
                            if (upright !== rawBitmap) rawBitmap.recycle()

                            val processed = frameProcessor(upright)
                            if (processed !== upright) upright.recycle()

                            if (firstVideoPtsUs < 0L) {
                                firstVideoPtsUs = decInfo.presentationTimeUs.coerceAtLeast(0L)
                            }
                            var framePtsUs = (decInfo.presentationTimeUs - firstVideoPtsUs).coerceAtLeast(0L)
                            if (lastSubmittedPtsUs >= 0L && framePtsUs <= lastSubmittedPtsUs) {
                                framePtsUs = lastSubmittedPtsUs + frameStepUs
                            }
                            lastSubmittedPtsUs = framePtsUs

                            eglSurface.drawFrame(processed, framePtsUs)
                            processed.recycle()

                            frameCounter++
                            onProgress(frameCounter.coerceAtMost(estimatedTotalFrames), estimatedTotalFrames)
                            drainEncoder(false)
                        }
                    }
                    decoder.releaseOutputBuffer(outIdx, false)
                    if (isEos) {
                        outputDone = true
                    }
                }
            }

            drainEncoder(true)

            // Copy original audio track normalized to 0 us so A/V start in exact sync
            if (audioTrackIndex >= 0 && muxerAudioTrack >= 0 && muxerStarted) {
                copyAudioTrackNormalized(inputVideo, audioTrackIndex, muxer, muxerAudioTrack)
            }
        } finally {
            try { decoder.stop() } catch (_: Throwable) {}
            decoder.release()
            try { encoder.stop() } catch (_: Throwable) {}
            encoder.release()
            eglSurface.release()
            extractor.release()
            if (muxerStarted) {
                try { muxer.stop() } catch (_: Throwable) {}
            }
            muxer.release()
        }
    }

    /**
     * Encodes a sequence of Bitmaps (e.g., from GIF or WebP) into an H.264 MP4 video
     * honoring each frame's exact delay duration.
     */
    fun encodeBitmapsToMp4(
        frames: List<Bitmap>,
        delaysMs: List<Int>,
        outputVideo: File,
        onProgress: (Int, Int) -> Unit = { _, _ -> }
    ) {
        require(frames.isNotEmpty()) { "No frames to encode" }
        val encWidth = (frames.first().width / 2) * 2
        val encHeight = (frames.first().height / 2) * 2
        val avgDelay = delaysMs.average().takeIf { it > 0 } ?: 80.0
        val fps = (1000.0 / avgDelay).roundToInt().coerceIn(8, 30)

        val bitrate = (encWidth * encHeight * fps * 0.35f).toInt().coerceIn(4_000_000, 20_000_000)
        val outFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encWidth, encHeight).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(outFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val eglSurface = EglBitmapInputSurface(encoder.createInputSurface(), encWidth, encHeight)
        encoder.start()

        val muxer = MediaMuxer(outputVideo.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var videoTrack = -1
        var muxerStarted = false
        val encInfo = MediaCodec.BufferInfo()

        fun drain(eos: Boolean) {
            if (eos) encoder.signalEndOfInputStream()
            while (true) {
                val idx = encoder.dequeueOutputBuffer(encInfo, if (eos) 10_000L else 0L)
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!eos) break
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        videoTrack = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    idx >= 0 -> {
                        val buf = encoder.getOutputBuffer(idx)
                        if (buf != null && encInfo.size > 0 && muxerStarted) {
                            if ((encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                buf.position(encInfo.offset)
                                buf.limit(encInfo.offset + encInfo.size)
                                muxer.writeSampleData(videoTrack, buf, encInfo)
                            }
                        }
                        encoder.releaseOutputBuffer(idx, false)
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }
        }

        var cumulativePtsUs = 0L
        try {
            for (i in frames.indices) {
                eglSurface.drawFrame(frames[i], cumulativePtsUs)
                val delayUs = (delaysMs.getOrElse(i) { 80 }.coerceAtLeast(20)) * 1000L
                cumulativePtsUs += delayUs
                drain(false)
                onProgress(i + 1, frames.size)
            }
            drain(true)
        } finally {
            try { encoder.stop() } catch (_: Throwable) {}
            encoder.release()
            eglSurface.release()
            if (muxerStarted) {
                try { muxer.stop() } catch (_: Throwable) {}
            }
            muxer.release()
        }
    }

    private fun copyAudioTrackNormalized(
        inputVideo: File,
        audioTrackIndex: Int,
        muxer: MediaMuxer,
        muxerAudioTrack: Int
    ) {
        val audioExtractor = MediaExtractor()
        try {
            audioExtractor.setDataSource(inputVideo.absolutePath)
            audioExtractor.selectTrack(audioTrackIndex)
            val buf = ByteBuffer.allocate(256 * 1024)
            val info = MediaCodec.BufferInfo()
            var baseAudioPtsUs = -1L
            var lastAudioPtsUs = -1L

            while (true) {
                val size = audioExtractor.readSampleData(buf, 0)
                if (size < 0) break
                val rawPts = audioExtractor.sampleTime
                if (baseAudioPtsUs < 0L) baseAudioPtsUs = rawPts.coerceAtLeast(0L)
                var normPts = (rawPts - baseAudioPtsUs).coerceAtLeast(0L)
                if (lastAudioPtsUs >= 0L && normPts <= lastAudioPtsUs) {
                    normPts = lastAudioPtsUs + 100L
                }
                lastAudioPtsUs = normPts

                info.offset = 0
                info.size = size
                info.presentationTimeUs = normPts
                info.flags = audioExtractor.sampleFlags
                muxer.writeSampleData(muxerAudioTrack, buf, info)
                audioExtractor.advance()
            }
        } finally {
            audioExtractor.release()
        }
    }

    /**
     * Converts a `YUV_420_888` MediaCodec [Image] directly into an ARGB_8888 [Bitmap],
     * honoring `image.cropRect` (eliminating hardware macroblock padding borders on MediaTek/Qualcomm).
     */
    private fun yuvImageToBitmap(image: Image): Bitmap {
        require(image.format == ImageFormat.YUV_420_888) { "Unsupported image format: ${image.format}" }
        val crop = image.cropRect
        val cropLeft = crop.left.coerceAtLeast(0)
        val cropTop = crop.top.coerceAtLeast(0)
        val width = crop.width().coerceIn(2, image.width - cropLeft)
        val height = crop.height().coerceIn(2, image.height - cropTop)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        val uvRowStride = uPlane.rowStride
        val uvPixelStride = uPlane.pixelStride

        val argb = IntArray(width * height)
        var outIdx = 0

        for (rIdx in 0 until height) {
            val row = cropTop + rIdx
            val yRowOffset = row * yRowStride
            val uvRowOffset = (row shr 1) * uvRowStride
            for (cIdx in 0 until width) {
                val col = cropLeft + cIdx
                val y = (yBuf.get(yRowOffset + col * yPixelStride).toInt() and 0xFF) - 16
                val uvIdx = uvRowOffset + (col shr 1) * uvPixelStride
                val u = (uBuf.get(uvIdx).toInt() and 0xFF) - 128
                val v = (vBuf.get(uvIdx).toInt() and 0xFF) - 128

                val y1192 = if (y < 0) 0 else 1192 * y
                var r = (y1192 + 1634 * v) shr 10
                var g = (y1192 - 833 * v - 400 * u) shr 10
                var b = (y1192 + 2066 * u) shr 10

                if (r < 0) r = 0 else if (r > 255) r = 255
                if (g < 0) g = 0 else if (g > 255) g = 255
                if (b < 0) b = 0 else if (b > 255) b = 255

                argb[outIdx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.setPixels(argb, 0, width, 0, 0, width, height)
        return bmp
    }

    private fun rotateBitmapIfNeeded(bitmap: Bitmap, rotationDegrees: Int): Bitmap {
        if (rotationDegrees == 0) return bitmap
        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }
}
