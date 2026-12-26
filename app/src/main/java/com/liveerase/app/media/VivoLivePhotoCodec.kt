package com.liveerase.app.media

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlin.math.abs

/**
 * Dedicated handler for vivo / iQOO (OriginOS) Dual-File Live Photos (`IMG_xxx.jpg` + `IMG_xxx.mp4`)
 * as well as device-wide Live Photo scanning and proprietary vivo metadata preservation:
 * - Automatic companion `.mp4` / `.jpg` discovery in `MediaStore`
 * - JPEG post-EOI (`FF D9`) trailer extraction (`com.android.camera.livephoto` / `cameralbum!`)
 * - MP4 `moov/lpex` atom injection (with safe `stco`/`co64` chunk offset shifting)
 * - MP4 `uuid` (`vivoMediaExtInfo`) and trailing footer preservation with collision-free pairing ID refresh
 */
object VivoLivePhotoCodec {

    private val CONTAINER_BOX_TYPES = setOf("moov", "trak", "mdia", "minf", "stbl", "edts", "dinf")
    private val STANDARD_TOP_BOXES = setOf("ftyp", "mdat", "moov", "free", "skip", "wide", "pdin")

    // =========================================================================
    // 1. Android MediaStore Original Stream & Companion Dual-File Pairing
    // =========================================================================

    fun openOriginalInputStream(context: Context, uri: Uri): InputStream? {
        val resolver = context.contentResolver
        val resolvedMediaUri = resolveToMediaStoreUri(context, uri)
        if (resolvedMediaUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val origUri = MediaStore.setRequireOriginal(resolvedMediaUri)
                resolver.openInputStream(origUri)?.let { return it }
            } catch (_: Throwable) {
                // Fall through if ACCESS_MEDIA_LOCATION not granted
            }
        }
        return resolver.openInputStream(resolvedMediaUri ?: uri) ?: resolver.openInputStream(uri)
    }

    /**
     * Given a selected image [imageUri], searches MediaStore (and direct external storage if accessible)
     * for a companion short video (`IMG_xxx.mp4` / `.mov`) belonging to a vivo/iQOO dual-file Live Photo.
     */
    fun findCompanionVideo(context: Context, imageUri: Uri, fallbackDisplayName: String): Uri? {
        // 1. Check direct filesystem sibling if URI is externalstorage document (`primary:DCIM/Camera/IMG_xxx.jpg`)
        findDirectSiblingFile(context, imageUri, listOf(".mp4", ".MP4", ".mov", ".MOV"))?.let {
            return Uri.fromFile(it)
        }

        val imageMeta = queryMediaMeta(context, imageUri, isVideo = false, fallbackDisplayName)
        val targetBase = stripExtension(imageMeta.displayName).lowercase()
        if (targetBase.isBlank()) return null

        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DATE_TAKEN,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.BUCKET_ID
        )

        // First try fast SQL LIKE match on DISPLAY_NAME
        val selection = "${MediaStore.Video.Media.DISPLAY_NAME} LIKE ?"
        val selectionArgs = arrayOf("$targetBase.%")

        try {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                "${MediaStore.Video.Media.DATE_ADDED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val durCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol) ?: continue
                    val dur = cursor.getLong(durCol)
                    if (stripExtension(name).lowercase() == targetBase && dur in 100..10_000) {
                        val id = cursor.getLong(idCol)
                        return ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                    }
                }
            }
        } catch (_: Throwable) {
            // Ignore query errors if permission denied
        }

        // Fallback: match by same folder (BUCKET_ID) and capture timestamp within +-2.5s
        if (imageMeta.dateTakenMs > 0L) {
            val minTs = imageMeta.dateTakenMs - 2500L
            val maxTs = imageMeta.dateTakenMs + 2500L
            val tsSel = "${MediaStore.Video.Media.DATE_TAKEN} BETWEEN ? AND ? AND ${MediaStore.Video.Media.DURATION} <= 8000"
            val tsArgs = arrayOf(minTs.toString(), maxTs.toString())
            try {
                context.contentResolver.query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    tsSel,
                    tsArgs,
                    null
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                    val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_TAKEN)
                    val bucketCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.BUCKET_ID)
                    var bestId: Long? = null
                    var bestDiff = Long.MAX_VALUE
                    while (cursor.moveToNext()) {
                        val bucket = cursor.getString(bucketCol)
                        if (imageMeta.bucketId != null && bucket != null && bucket != imageMeta.bucketId) continue
                        val dt = cursor.getLong(dateCol)
                        val diff = abs(dt - imageMeta.dateTakenMs)
                        if (diff < bestDiff) {
                            bestDiff = diff
                            bestId = cursor.getLong(idCol)
                        }
                    }
                    if (bestId != null) {
                        return ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, bestId)
                    }
                }
            } catch (_: Throwable) {
            }
        }

        return null
    }

    /**
     * Reverse lookup: if the user selected the `.mp4` half of a vivo dual-file Live Photo,
     * finds the companion `.jpg`/`.heic` cover image.
     */
    fun findCompanionImage(context: Context, videoUri: Uri, fallbackDisplayName: String): Uri? {
        findDirectSiblingFile(context, videoUri, listOf(".jpg", ".JPG", ".jpeg", ".JPEG", ".heic", ".HEIC"))?.let {
            return Uri.fromFile(it)
        }

        val videoMeta = queryMediaMeta(context, videoUri, isVideo = true, fallbackDisplayName)
        if (videoMeta.durationMs > 8000L) return null // Normal long video, not a Live Photo clip
        val targetBase = stripExtension(videoMeta.displayName).lowercase()
        if (targetBase.isBlank()) return null

        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME
        )
        try {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Images.Media.DISPLAY_NAME} LIKE ?",
                arrayOf("$targetBase.%"),
                "${MediaStore.Images.Media.DATE_ADDED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol) ?: continue
                    if (stripExtension(name).lowercase() == targetBase) {
                        val id = cursor.getLong(idCol)
                        return ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return null
    }

    /**
     * Scans the phone's gallery for BOTH vivo/iQOO dual-file Live Photos (`IMG_xxx.jpg` + `IMG_xxx.mp4`)
     * AND single-file Motion Photos (`MVIMG_*`, embedded MP4 JPEGs/HEICs).
     */
    fun scanDeviceLivePhotos(context: Context, limit: Int = 60): List<ScannedLivePhotoItem> {
        val results = mutableListOf<ScannedLivePhotoItem>()
        val seenImageIds = HashSet<Long>()

        // Step 1: Index recent short videos (<= 7 seconds) by lowercase base filename
        data class ShortVideoEntry(val uri: Uri, val baseName: String, val dateTakenMs: Long)
        val shortVideosByBase = HashMap<String, ShortVideoEntry>()

        val videoProj = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DATE_TAKEN,
            MediaStore.Video.Media.DURATION
        )
        try {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                videoProj,
                "${MediaStore.Video.Media.DURATION} BETWEEN 200 AND 7000",
                null,
                "${MediaStore.Video.Media.DATE_ADDED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_TAKEN)
                var count = 0
                while (cursor.moveToNext() && count < 500) {
                    val name = cursor.getString(nameCol) ?: continue
                    val base = stripExtension(name).lowercase()
                    if (base.isNotBlank() && !shortVideosByBase.containsKey(base)) {
                        val id = cursor.getLong(idCol)
                        val dt = cursor.getLong(dateCol)
                        shortVideosByBase[base] = ShortVideoEntry(
                            uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id),
                            baseName = base,
                            dateTakenMs = dt
                        )
                    }
                    count++
                }
            }
        } catch (_: Throwable) {
        }

        // Step 2: Scan recent images and match against short videos OR single-file Motion Photos
        val imgProj = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.SIZE
        )
        try {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                imgProj,
                null,
                null,
                "${MediaStore.Images.Media.DATE_ADDED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)

                var inspectedSingleFiles = 0
                while (cursor.moveToNext() && results.size < limit) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol) ?: continue
                    val dateTaken = cursor.getLong(dateCol)
                    val size = cursor.getLong(sizeCol)
                    val base = stripExtension(name).lowercase()
                    val imgUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)

                    // Match 1: vivo/iQOO Dual-File Live Photo pair!
                    val pairedVideo = shortVideosByBase[base]
                    if (pairedVideo != null) {
                        seenImageIds.add(id)
                        results.add(
                            ScannedLivePhotoItem(
                                imageUri = imgUri,
                                videoUri = pairedVideo.uri,
                                displayName = name,
                                dateTakenMs = dateTaken,
                                isDualFile = true
                            )
                        )
                        continue
                    }

                    // Match 2: Single-file Motion Photo by naming convention or XMP header probe
                    val upper = name.uppercase()
                    val nameLooksMotion = upper.startsWith("MVIMG") || upper.contains("LIVE") || upper.contains("MOTION")
                    if (nameLooksMotion || (size >= 2_500_000L && inspectedSingleFiles < 80)) {
                        inspectedSingleFiles++
                        if (nameLooksMotion || quickProbeSingleFileMotionUri(context, imgUri)) {
                            seenImageIds.add(id)
                            results.add(
                                ScannedLivePhotoItem(
                                    imageUri = imgUri,
                                    videoUri = null,
                                    displayName = name,
                                    dateTakenMs = dateTaken,
                                    isDualFile = false
                                )
                            )
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }

        return results
    }

    private fun quickProbeSingleFileMotionUri(context: Context, uri: Uri): Boolean {
        return try {
            openOriginalInputStream(context, uri)?.use { input ->
                val buf = ByteArray(262144)
                var total = 0
                while (total < buf.size) {
                    val r = input.read(buf, total, buf.size - total)
                    if (r <= 0) break
                    total += r
                }
                if (total < 64) return false
                val text = String(buf, 0, total, StandardCharsets.ISO_8859_1)
                text.contains("MotionPhoto") ||
                    text.contains("MicroVideoOffset") ||
                    text.contains("VMotionPhotoVersion") ||
                    text.contains("OLivePhotoVersion")
            } ?: false
        } catch (_: Throwable) {
            false
        }
    }

    // =========================================================================
    // 2. Pure Binary JPEG & ISO-BMFF (MP4) Vivo Metadata Extraction & Injection
    // =========================================================================

    /**
     * Extracts proprietary vivo Live Photo trailing structures and MP4 boxes from an original
     * `.jpg` + `.mp4` pair, refreshing any shared pairing ID to a new collision-free same-length ID.
     */
    fun extractExtensions(jpgFile: File, mp4File: File): VivoFormatExtensions {
        val jpgBytes = jpgFile.readBytes()
        val eoiEnd = findJpegPrimaryEoiEnd(jpgBytes)
        var jpgTail = if (eoiEnd in 2 until jpgBytes.size) {
            jpgBytes.copyOfRange(eoiEnd, jpgBytes.size)
        } else {
            ByteArray(0)
        }

        val mp4Bytes = mp4File.readBytes()
        val moovChildren = mutableListOf<ByteArray>()
        var topExtBoxes = mutableListOf<ByteArray>()
        var pos = 0

        while (pos + 8 <= mp4Bytes.size) {
            val boxInfo = readBoxHeader(mp4Bytes, pos) ?: break
            val boxEnd = (pos.toLong() + boxInfo.size).toInt()
            if (boxInfo.size < boxInfo.headerSize || boxEnd > mp4Bytes.size || boxEnd <= pos) break

            when {
                boxInfo.type == "moov" -> {
                    var childPos = pos + boxInfo.headerSize
                    while (childPos + 8 <= boxEnd) {
                        val child = readBoxHeader(mp4Bytes, childPos) ?: break
                        val childEnd = (childPos.toLong() + child.size).toInt()
                        if (child.size < child.headerSize || childEnd > boxEnd || childEnd <= childPos) break
                        if (child.type == "lpex" || child.type == "uuid") {
                            moovChildren.add(mp4Bytes.copyOfRange(childPos, childEnd))
                        }
                        childPos = childEnd
                    }
                }
                boxInfo.type !in STANDARD_TOP_BOXES -> {
                    topExtBoxes.add(mp4Bytes.copyOfRange(pos, boxEnd))
                }
            }
            pos = boxEnd
        }

        var mp4Tail = if (pos in 8 until mp4Bytes.size) {
            mp4Bytes.copyOfRange(pos, mp4Bytes.size)
        } else {
            ByteArray(0)
        }

        // Refresh shared livephoto pairing token (preserving exact byte length!)
        val token = findLivePhotoPairingToken(jpgTail)
            ?: topExtBoxes.firstNotNullOfOrNull { findLivePhotoPairingToken(it) }
            ?: findLivePhotoPairingToken(mp4Tail)

        if (token != null && token.length >= 6) {
            val replacement = generateSameFormatToken(token)
            val oldBytes = token.toByteArray(StandardCharsets.US_ASCII)
            val newBytes = replacement.toByteArray(StandardCharsets.US_ASCII)
            if (oldBytes.size == newBytes.size) {
                jpgTail = replaceBytesInCopy(jpgTail, oldBytes, newBytes)
                mp4Tail = replaceBytesInCopy(mp4Tail, oldBytes, newBytes)
                topExtBoxes = topExtBoxes.map { replaceBytesInCopy(it, oldBytes, newBytes) }.toMutableList()
            }
        }

        return VivoFormatExtensions(
            jpgTrailingBytes = jpgTail,
            moovChildBoxes = moovChildren,
            topLevelExtBoxes = topExtBoxes,
            mp4TrailingBytes = mp4Tail
        )
    }

    /**
     * Injects extracted vivo metadata (`jpgTrailingBytes`, `moov/lpex` boxes, `uuid` boxes,
     * and `cameralbum!` footers) into the newly processed `.jpg` and `.mp4` files.
     */
    fun injectExtensionsIntoPair(
        repairedJpgFile: File,
        repairedMp4File: File,
        ext: VivoFormatExtensions
    ) {
        if (ext.jpgTrailingBytes.isNotEmpty()) {
            FileOutputStream(repairedJpgFile, true).use { fos ->
                fos.write(ext.jpgTrailingBytes)
            }
        }

        if (ext.moovChildBoxes.isEmpty() && ext.topLevelExtBoxes.isEmpty() && ext.mp4TrailingBytes.isEmpty()) {
            return
        }

        val mp4Bytes = repairedMp4File.readBytes()
        val updatedMp4 = injectMp4BoxesAndTail(
            mp4Bytes = mp4Bytes,
            extraMoovChildren = ext.moovChildBoxes,
            extraTopBoxes = ext.topLevelExtBoxes,
            trailingBytes = ext.mp4TrailingBytes
        )
        repairedMp4File.writeBytes(updatedMp4)
    }

    /**
     * Injects child boxes (such as vivo's `lpex`) into `moov`, safely adjusting `stco` / `co64`
     * chunk offsets whenever `moov` precedes `mdat`, and appends top-level `uuid` boxes + footer.
     */
    internal fun injectMp4BoxesAndTail(
        mp4Bytes: ByteArray,
        extraMoovChildren: List<ByteArray>,
        extraTopBoxes: List<ByteArray>,
        trailingBytes: ByteArray
    ): ByteArray {
        val delta = extraMoovChildren.sumOf { it.size }
        if (delta == 0) {
            val out = ByteArrayOutputStream(mp4Bytes.size + extraTopBoxes.sumOf { it.size } + trailingBytes.size)
            out.write(mp4Bytes)
            extraTopBoxes.forEach { out.write(it) }
            if (trailingBytes.isNotEmpty()) out.write(trailingBytes)
            return out.toByteArray()
        }

        var moovStart = -1
        var moovSize = -1
        var mdatStart = -1
        var pos = 0
        while (pos + 8 <= mp4Bytes.size) {
            val hdr = readBoxHeader(mp4Bytes, pos) ?: break
            val end = (pos.toLong() + hdr.size).toInt()
            if (hdr.size < hdr.headerSize || end > mp4Bytes.size || end <= pos) break
            if (hdr.type == "moov" && hdr.headerSize == 8) {
                moovStart = pos
                moovSize = hdr.size.toInt()
            } else if (hdr.type == "mdat" && mdatStart == -1) {
                mdatStart = pos
            }
            pos = end
        }

        if (moovStart < 0 || moovSize < 8) {
            val out = ByteArrayOutputStream(mp4Bytes.size + extraTopBoxes.sumOf { it.size } + trailingBytes.size)
            out.write(mp4Bytes)
            extraTopBoxes.forEach { out.write(it) }
            if (trailingBytes.isNotEmpty()) out.write(trailingBytes)
            return out.toByteArray()
        }

        val moovEnd = moovStart + moovSize
        val mutatedMoov = mp4Bytes.copyOfRange(moovStart, moovEnd)
        // Update 32-bit moov box size
        writeInt32BE(mutatedMoov, 0, moovSize + delta)

        // If moov appears BEFORE mdat, expanding moov shifts mdat forward by +delta bytes!
        if (mdatStart >= moovEnd) {
            shiftChunkOffsetsInContainer(mutatedMoov, 8, mutatedMoov.size, delta)
        }

        val out = ByteArrayOutputStream(mp4Bytes.size + delta + extraTopBoxes.sumOf { it.size } + trailingBytes.size)
        out.write(mp4Bytes, 0, moovStart)
        out.write(mutatedMoov)
        extraMoovChildren.forEach { out.write(it) }
        out.write(mp4Bytes, moovEnd, mp4Bytes.size - moovEnd)
        extraTopBoxes.forEach { out.write(it) }
        if (trailingBytes.isNotEmpty()) out.write(trailingBytes)
        return out.toByteArray()
    }

    private fun shiftChunkOffsetsInContainer(buf: ByteArray, start: Int, end: Int, delta: Int) {
        var pos = start
        while (pos + 8 <= end) {
            val hdr = readBoxHeader(buf, pos) ?: break
            val boxEnd = (pos.toLong() + hdr.size).toInt()
            if (hdr.size < hdr.headerSize || boxEnd > end || boxEnd <= pos) break

            when {
                hdr.type in CONTAINER_BOX_TYPES -> {
                    shiftChunkOffsetsInContainer(buf, pos + hdr.headerSize, boxEnd, delta)
                }
                hdr.type == "stco" && pos + 16 <= boxEnd -> {
                    val count = readInt32BE(buf, pos + 12)
                    var entryOffset = pos + 16
                    for (i in 0 until count) {
                        if (entryOffset + 4 > boxEnd) break
                        val oldVal = readInt32BE(buf, entryOffset).toLong() and 0xFFFFFFFFL
                        writeInt32BE(buf, entryOffset, (oldVal + delta).toInt())
                        entryOffset += 4
                    }
                }
                hdr.type == "co64" && pos + 16 <= boxEnd -> {
                    val count = readInt32BE(buf, pos + 12)
                    var entryOffset = pos + 16
                    for (i in 0 until count) {
                        if (entryOffset + 8 > boxEnd) break
                        val oldVal = ByteBuffer.wrap(buf, entryOffset, 8).order(ByteOrder.BIG_ENDIAN).long
                        ByteBuffer.wrap(buf, entryOffset, 8).order(ByteOrder.BIG_ENDIAN).putLong(oldVal + delta)
                        entryOffset += 8
                    }
                }
            }
            pos = boxEnd
        }
    }

    /**
     * Walks JPEG marker structure properly (skipping EXIF thumbnail EOIs!) to locate the exact
     * byte index immediately after the primary JPEG's `FF D9` EOI marker.
     */
    internal fun findJpegPrimaryEoiEnd(jpeg: ByteArray): Int {
        if (jpeg.size < 4 || jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte()) return -1
        var pos = 2
        while (pos + 1 < jpeg.size) {
            if (jpeg[pos] != 0xFF.toByte()) {
                pos++
                continue
            }
            var markerPos = pos + 1
            while (markerPos < jpeg.size && jpeg[markerPos] == 0xFF.toByte()) markerPos++
            if (markerPos >= jpeg.size) break
            val marker = jpeg[markerPos].toInt() and 0xFF

            when {
                marker == 0xD9 -> return markerPos + 1
                marker == 0x00 || marker in 0xD0..0xD8 -> {
                    pos = markerPos + 1
                }
                marker == 0xDA -> {
                    // Start Of Scan: skip SOS header, then scan entropy-coded stream for unstuffed EOI
                    if (markerPos + 2 >= jpeg.size) return -1
                    val sosLen = ((jpeg[markerPos + 1].toInt() and 0xFF) shl 8) or (jpeg[markerPos + 2].toInt() and 0xFF)
                    var scanPos = markerPos + 1 + sosLen
                    while (scanPos + 1 < jpeg.size) {
                        if (jpeg[scanPos] == 0xFF.toByte()) {
                            var next = scanPos + 1
                            while (next < jpeg.size && jpeg[next] == 0xFF.toByte()) next++
                            if (next >= jpeg.size) break
                            val code = jpeg[next].toInt() and 0xFF
                            if (code == 0xD9) {
                                return next + 1
                            } else if (code != 0x00 && code !in 0xD0..0xD7) {
                                // Another marker (e.g. DNL or multi-scan SOS)
                                pos = next - 1
                                break
                            }
                            scanPos = next + 1
                        } else {
                            scanPos++
                        }
                    }
                    if (scanPos + 1 >= jpeg.size) break
                }
                else -> {
                    if (markerPos + 2 >= jpeg.size) break
                    val segLen = ((jpeg[markerPos + 1].toInt() and 0xFF) shl 8) or (jpeg[markerPos + 2].toInt() and 0xFF)
                    if (segLen < 2) break
                    pos = markerPos + 1 + segLen
                }
            }
        }
        return -1
    }

    private fun findLivePhotoPairingToken(bytes: ByteArray): String? {
        if (bytes.isEmpty()) return null
        val text = String(bytes, StandardCharsets.ISO_8859_1)
        // Look for JSON or key=value pairing token near com.android.camera.livephoto
        val keyRegex = Regex("""com\.android\.camera\.livephoto["'=:\s]+([A-Za-z0-9_-]{6,48})""")
        keyRegex.find(text)?.let { return it.groupValues[1] }

        // Or standard 36-char UUID inside trailer
        val uuidRegex = Regex("""[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}""")
        uuidRegex.find(text)?.let { return it.value }
        return null
    }

    private fun generateSameFormatToken(oldToken: String): String {
        if (oldToken.length == 36 && oldToken.count { it == '-' } == 4) {
            val raw = UUID.randomUUID().toString()
            return if (oldToken.any { it in 'A'..'F' }) raw.uppercase() else raw
        }
        val digitsOnly = oldToken.all { it.isDigit() }
        val chars = if (digitsOnly) "0123456789" else "0123456789abcdef"
        return buildString(oldToken.length) {
            repeat(oldToken.length) {
                append(chars.random())
            }
        }
    }

    private fun replaceBytesInCopy(source: ByteArray, target: ByteArray, replacement: ByteArray): ByteArray {
        if (source.size < target.size || target.isEmpty()) return source
        val copy = source.copyOf()
        var i = 0
        while (i <= copy.size - target.size) {
            var match = true
            for (j in target.indices) {
                if (copy[i + j] != target[j]) {
                    match = false
                    break
                }
            }
            if (match) {
                System.arraycopy(replacement, 0, copy, i, replacement.size)
                i += target.size
            } else {
                i++
            }
        }
        return copy
    }

    private data class BoxHeader(val size: Long, val type: String, val headerSize: Int)

    private fun readBoxHeader(bytes: ByteArray, offset: Int): BoxHeader? {
        if (offset + 8 > bytes.size) return null
        val size32 = readInt32BE(bytes, offset).toLong() and 0xFFFFFFFFL
        val typeBytes = bytes.copyOfRange(offset + 4, offset + 8)
        if (typeBytes.any { (it.toInt() and 0xFF) !in 0x20..0x7E }) return null
        val type = String(typeBytes, StandardCharsets.US_ASCII)

        return when (size32) {
            1L -> {
                if (offset + 16 > bytes.size) return null
                val size64 = ByteBuffer.wrap(bytes, offset + 8, 8).order(ByteOrder.BIG_ENDIAN).long
                BoxHeader(size64, type, 16)
            }
            0L -> BoxHeader((bytes.size - offset).toLong(), type, 8)
            else -> BoxHeader(size32, type, 8)
        }
    }

    private fun readInt32BE(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)
    }

    private fun writeInt32BE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = ((value ushr 24) and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 3] = (value and 0xFF).toByte()
    }

    // =========================================================================
    // 3. URI & MediaStore Metadata Helpers
    // =========================================================================

    private data class MediaMeta(
        val displayName: String,
        val dateTakenMs: Long = 0L,
        val durationMs: Long = 0L,
        val bucketId: String? = null
    )

    private fun queryMediaMeta(
        context: Context,
        uri: Uri,
        isVideo: Boolean,
        fallbackName: String
    ): MediaMeta {
        val targetUri = resolveToMediaStoreUri(context, uri) ?: uri
        val cols = if (isVideo) {
            arrayOf(
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.DATE_TAKEN,
                MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.BUCKET_ID
            )
        } else {
            arrayOf(
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.DATE_TAKEN,
                MediaStore.Images.Media.BUCKET_ID
            )
        }

        try {
            context.contentResolver.query(targetUri, cols, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val name = c.getString(0) ?: fallbackName
                    val dt = c.getLong(1)
                    return if (isVideo) {
                        MediaMeta(name, dt, c.getLong(2), c.getString(3))
                    } else {
                        MediaMeta(name, dt, 0L, c.getString(2))
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return MediaMeta(fallbackName)
    }

    private fun resolveToMediaStoreUri(context: Context, uri: Uri): Uri? {
        if (uri.authority == MediaStore.AUTHORITY) return uri
        if (DocumentsContract.isDocumentUri(context, uri) &&
            uri.authority == "com.android.providers.media.documents"
        ) {
            val docId = DocumentsContract.getDocumentId(uri)
            val parts = docId.split(":")
            if (parts.size == 2) {
                val id = parts[1].toLongOrNull() ?: return null
                return when (parts[0]) {
                    "image" -> ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    "video" -> ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                    else -> null
                }
            }
        }
        return null
    }

    private fun findDirectSiblingFile(context: Context, uri: Uri, candidateExts: List<String>): File? {
        try {
            if (uri.scheme == "file") {
                val f = File(uri.path ?: return null)
                val base = stripExtension(f.name)
                val parent = f.parentFile ?: return null
                for (ext in candidateExts) {
                    val sibling = File(parent, "$base$ext")
                    if (sibling.exists() && sibling.canRead()) return sibling
                }
            } else if (DocumentsContract.isDocumentUri(context, uri) &&
                uri.authority == "com.android.externalstorage.documents"
            ) {
                val docId = DocumentsContract.getDocumentId(uri)
                if (docId.startsWith("primary:")) {
                    val rel = docId.substringAfter("primary:")
                    val f = File(Environment.getExternalStorageDirectory(), rel)
                    val base = stripExtension(f.name)
                    val parent = f.parentFile ?: return null
                    for (ext in candidateExts) {
                        val sibling = File(parent, "$base$ext")
                        if (sibling.exists() && sibling.canRead()) return sibling
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return null
    }

    private fun stripExtension(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0) fileName.substring(0, dot) else fileName
    }
}
