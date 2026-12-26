package com.liveerase.app.media

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets

/**
 * Parser and Writer for Single-File Android Motion Photos (实况图 / Live Photos).
 *
 * Supports:
 * 1. Google / Android 11+ Motion Photo v2 (XMP Container:Directory + GCamera:MotionPhoto="1")
 * 2. vivo / OPPO / Xiaomi extended single-file XMP (VCamera:VMotionPhotoVersion / OLivePhotoVersion / MicroVideoOffset)
 * 3. Both JPEG (`FF D8`) and HEIC/HEIF (`ftypheic`/`ftypmif1`) primary image containers
 * 4. OEM heuristic fallback: locates ISO-BMFF video `ftyp` header (`mp41`/`mp42`/`isom`/etc.) embedded after offset 512.
 */
object MotionPhotoCodec {

    private val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(StandardCharsets.US_ASCII)
    private val FTYP_MAGIC = byteArrayOf('f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())
    private val VIDEO_FTYP_BRANDS = setOf(
        "mp41", "mp42", "isom", "iso2", "iso4", "iso5", "iso6",
        "avc1", "qt  ", "3gp4", "3gp5", "3gp6", "mmp4", "msnv", "dash", "f4v "
    )
    private val IMAGE_HEIF_BRANDS = setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1", "avif")

    data class ExtractedMotionPhoto(
        val stillJpegFile: File,
        val mp4VideoFile: File,
        val metadata: MotionPhotoMetadata
    )

    /**
     * Inspects an image file (JPEG or HEIC) to determine whether it embeds a Motion Photo MP4 stream.
     */
    fun detect(file: File): MotionPhotoMetadata? {
        if (!file.exists() || file.length() < 1024) return null
        val fileLength = file.length()

        // Read up to 512KB for XMP metadata (handles large EXIF thumbnails & vivo MakerNotes)
        val headerSize = minOf(fileLength, 524288L).toInt()
        val headerBytes = ByteArray(headerSize)
        FileInputStream(file).use { fis ->
            var offset = 0
            while (offset < headerSize) {
                val read = fis.read(headerBytes, offset, headerSize - offset)
                if (read <= 0) break
                offset += read
            }
        }

        val isJpeg = headerBytes.size >= 2 &&
            headerBytes[0] == 0xFF.toByte() &&
            headerBytes[1] == 0xD8.toByte()
        val isHeif = isHeifHeader(headerBytes)

        if (!isJpeg && !isHeif) {
            return null
        }

        val xmp = if (isJpeg) extractXmpFromJpeg(headerBytes) else extractXmpByScan(headerBytes)
        var mp4LengthFromXmp: Long? = null
        var timestampUs = 0L
        var version = 2

        if (xmp != null) {
            val isMotionV2 = xmp.contains("MotionPhoto=\"1\"") ||
                xmp.contains("MotionPhoto>1<") ||
                xmp.contains("VMotionPhotoVersion") ||
                xmp.contains("OLivePhotoVersion")

            if (isMotionV2) {
                version = 2
                mp4LengthFromXmp = parseV2VideoLength(xmp)
                timestampUs = parseLongAttr(xmp, "MotionPhotoPresentationTimestampUs") ?: 0L
            }

            if (mp4LengthFromXmp == null) {
                val microOffset = parseLongAttr(xmp, "MicroVideoOffset")
                if (microOffset != null && microOffset in 1024 until fileLength) {
                    version = 1
                    mp4LengthFromXmp = microOffset
                    timestampUs = parseLongAttr(xmp, "MicroVideoPresentationTimestampUs") ?: 0L
                }
            }
        }

        // Validate XMP offset against actual video `ftyp` signature
        if (mp4LengthFromXmp != null && mp4LengthFromXmp in 1024 until fileLength) {
            val candidateStart = fileLength - mp4LengthFromXmp
            if (hasVideoFtypAt(file, candidateStart)) {
                return MotionPhotoMetadata(
                    mp4StartOffset = candidateStart,
                    mp4Length = mp4LengthFromXmp,
                    presentationTimestampUs = timestampUs,
                    version = version
                )
            }
        }

        // Fallback: scan file for embedded video `ftyp` box (handles vivo single-file with trailing cameralbum! footer, Samsung MotionPhoto_Data, HEIC+MP4)
        val scannedStart = scanForEmbeddedVideoMp4Start(file)
        if (scannedStart != null && scannedStart in 512 until (fileLength - 512)) {
            return MotionPhotoMetadata(
                mp4StartOffset = scannedStart,
                mp4Length = fileLength - scannedStart,
                presentationTimestampUs = timestampUs,
                version = version
            )
        }

        return null
    }

    /**
     * Splits a single-file Motion Photo into a standalone still image file and an embedded MP4 file.
     */
    fun extract(sourceFile: File, workDir: File): ExtractedMotionPhoto? {
        val meta = detect(sourceFile) ?: return null
        workDir.mkdirs()

        val stillFile = File(workDir, "still_cover.jpg")
        val videoFile = File(workDir, "motion_clip.mp4")

        RandomAccessFile(sourceFile, "r").use { raf ->
            FileOutputStream(stillFile).use { fos ->
                copyRange(raf, 0L, meta.mp4StartOffset, fos)
            }
            FileOutputStream(videoFile).use { fos ->
                copyRange(raf, meta.mp4StartOffset, meta.mp4Length, fos)
            }
        }

        return ExtractedMotionPhoto(stillFile, videoFile, meta)
    }

    /**
     * Re-packages a processed still JPEG + processed MP4 into a compliant Android Motion Photo (实况图).
     * Injects Google v1 + v2 (`GCamera` + `Container:Directory`) AND `VCamera` XMP metadata.
     */
    fun write(
        stillJpegBytes: ByteArray,
        mp4File: File,
        presentationTimestampUs: Long,
        outputFile: File
    ) {
        val mp4Length = mp4File.length()
        require(stillJpegBytes.size >= 4 && stillJpegBytes[0] == 0xFF.toByte() && stillJpegBytes[1] == 0xD8.toByte()) {
            "Still image must be a valid JPEG"
        }
        require(mp4Length > 0) { "Embedded MP4 file cannot be empty" }

        val cleanedJpeg = stripExistingXmpSegments(stillJpegBytes)
        val xmpPayload = buildMultiVendorXmp(mp4Length, presentationTimestampUs)
        val xmpApp1 = buildApp1XmpSegment(xmpPayload)

        FileOutputStream(outputFile).use { fos ->
            fos.write(cleanedJpeg, 0, 2) // FF D8
            fos.write(xmpApp1)
            fos.write(cleanedJpeg, 2, cleanedJpeg.size - 2)
            FileInputStream(mp4File).use { fis ->
                val buf = ByteArray(16384)
                while (true) {
                    val read = fis.read(buf)
                    if (read <= 0) break
                    fos.write(buf, 0, read)
                }
            }
        }
    }

    private fun buildMultiVendorXmp(mp4Length: Long, timestampUs: Long): String {
        val safeTs = if (timestampUs < 0) 0L else timestampUs
        return """
            <x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="LiveErase">
              <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                <rdf:Description rdf:about=""
                    xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
                    xmlns:VCamera="http://ns.vivo.com/photos/1.0/camera/"
                    xmlns:Container="http://ns.google.com/photos/1.0/container/"
                    xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
                    GCamera:MotionPhoto="1"
                    GCamera:MotionPhotoVersion="1"
                    GCamera:MotionPhotoPresentationTimestampUs="$safeTs"
                    GCamera:MicroVideo="1"
                    GCamera:MicroVideoVersion="1"
                    GCamera:MicroVideoOffset="$mp4Length"
                    GCamera:MicroVideoPresentationTimestampUs="$safeTs"
                    VCamera:VMotionPhotoVersion="1"
                    VCamera:VMediaKitVersion="1.0.0.8">
                  <Container:Directory>
                    <rdf:Seq>
                      <rdf:li rdf:parseType="Resource">
                        <Container:Item
                            Item:Mime="image/jpeg"
                            Item:Semantic="Primary"
                            Item:Length="0"
                            Item:Padding="0"/>
                      </rdf:li>
                      <rdf:li rdf:parseType="Resource">
                        <Container:Item
                            Item:Mime="video/mp4"
                            Item:Semantic="MotionPhoto"
                            Item:Length="$mp4Length"
                            Item:Padding="0"/>
                      </rdf:li>
                    </rdf:Seq>
                  </Container:Directory>
                </rdf:Description>
              </rdf:RDF>
            </x:xmpmeta>
        """.trimIndent()
    }

    private fun buildApp1XmpSegment(xmpXml: String): ByteArray {
        val xmlBytes = xmpXml.toByteArray(StandardCharsets.UTF_8)
        val payloadLen = XMP_HEADER.size + xmlBytes.size
        val segmentLen = payloadLen + 2
        val out = ByteArrayOutputStream(segmentLen + 2)
        out.write(0xFF)
        out.write(0xE1)
        out.write((segmentLen shr 8) and 0xFF)
        out.write(segmentLen and 0xFF)
        out.write(XMP_HEADER)
        out.write(xmlBytes)
        return out.toByteArray()
    }

    private fun stripExistingXmpSegments(jpeg: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(jpeg.size)
        out.write(jpeg, 0, 2)

        var pos = 2
        while (pos + 3 < jpeg.size) {
            if (jpeg[pos] != 0xFF.toByte()) {
                out.write(jpeg, pos, jpeg.size - pos)
                break
            }
            var markerPos = pos + 1
            while (markerPos < jpeg.size && jpeg[markerPos] == 0xFF.toByte()) {
                markerPos++
            }
            if (markerPos >= jpeg.size) {
                out.write(jpeg, pos, jpeg.size - pos)
                break
            }
            val marker = jpeg[markerPos].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) {
                out.write(jpeg, pos, jpeg.size - pos)
                break
            }
            if (markerPos + 2 >= jpeg.size) {
                out.write(jpeg, pos, jpeg.size - pos)
                break
            }
            val segLen = ((jpeg[markerPos + 1].toInt() and 0xFF) shl 8) or (jpeg[markerPos + 2].toInt() and 0xFF)
            val nextPos = markerPos + 1 + segLen
            if (segLen < 2 || nextPos > jpeg.size) {
                out.write(jpeg, pos, jpeg.size - pos)
                break
            }

            val isXmpApp1 = marker == 0xE1 &&
                segLen > XMP_HEADER.size + 2 &&
                matchesAt(jpeg, markerPos + 3, XMP_HEADER)

            if (!isXmpApp1) {
                out.write(jpeg, pos, nextPos - pos)
            }
            pos = nextPos
        }
        return out.toByteArray()
    }

    private fun extractXmpFromJpeg(bytes: ByteArray): String? {
        var pos = 2
        while (pos + 4 < bytes.size) {
            if (bytes[pos] != 0xFF.toByte()) break
            var markerPos = pos + 1
            while (markerPos < bytes.size && bytes[markerPos] == 0xFF.toByte()) {
                markerPos++
            }
            if (markerPos + 2 >= bytes.size) break
            val marker = bytes[markerPos].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) break
            val segLen = ((bytes[markerPos + 1].toInt() and 0xFF) shl 8) or (bytes[markerPos + 2].toInt() and 0xFF)
            if (segLen < 2 || markerPos + 1 + segLen > bytes.size) break
            if (marker == 0xE1 && segLen > XMP_HEADER.size + 2 && matchesAt(bytes, markerPos + 3, XMP_HEADER)) {
                val start = markerPos + 3 + XMP_HEADER.size
                val len = segLen - 2 - XMP_HEADER.size
                return String(bytes, start, len, StandardCharsets.UTF_8)
            }
            pos = markerPos + 1 + segLen
        }
        return extractXmpByScan(bytes)
    }

    private fun extractXmpByScan(bytes: ByteArray): String? {
        val startTag = "<x:xmpmeta".toByteArray(StandardCharsets.UTF_8)
        val endTag = "</x:xmpmeta>".toByteArray(StandardCharsets.UTF_8)
        val startIdx = indexOfPattern(bytes, startTag, 0)
        if (startIdx < 0) return null
        val endIdx = indexOfPattern(bytes, endTag, startIdx)
        if (endIdx < 0) return null
        return String(bytes, startIdx, (endIdx + endTag.size) - startIdx, StandardCharsets.UTF_8)
    }

    private fun isHeifHeader(header: ByteArray): Boolean {
        if (header.size < 12) return false
        if (!matchesAt(header, 4, FTYP_MAGIC)) return false
        val brand = String(header, 8, 4, StandardCharsets.US_ASCII).lowercase()
        return brand in IMAGE_HEIF_BRANDS
    }

    private fun parseV2VideoLength(xmp: String): Long? {
        val liRegex = Regex("""<rdf:li\b[^>]*>(.*?)</rdf:li>|<Container:Item\b[^>]*/>""", RegexOption.DOT_MATCHES_ALL)
        for (match in liRegex.findAll(xmp)) {
            val block = match.value
            if (block.contains("video/mp4", ignoreCase = true) ||
                block.contains("video/quicktime", ignoreCase = true) ||
                block.contains("MotionPhoto")
            ) {
                val len = parseLongAttr(block, "Length")
                if (len != null && len > 0) return len
            }
        }
        return null
    }

    private fun parseLongAttr(text: String, attrName: String): Long? {
        val attrRegex = Regex("""$attrName\s*=\s*"(-?\d+)"""")
        attrRegex.find(text)?.let { return it.groupValues[1].toLongOrNull() }
        val elemRegex = Regex("""$attrName>(-?\d+)<""")
        elemRegex.find(text)?.let { return it.groupValues[1].toLongOrNull() }
        return null
    }

    private fun hasVideoFtypAt(file: File, offset: Long): Boolean {
        if (offset < 512 || offset + 12 > file.length()) return false
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset + 4)
            val buf = ByteArray(8)
            if (raf.read(buf) != 8) return false
            if (!matchesAt(buf, 0, FTYP_MAGIC)) return false
            val brand = String(buf, 4, 4, StandardCharsets.US_ASCII).lowercase()
            return brand in VIDEO_FTYP_BRANDS || brand !in IMAGE_HEIF_BRANDS
        }
    }

    /**
     * Scans the file past offset 512 for an embedded ISO-BMFF video `ftyp` box.
     */
    private fun scanForEmbeddedVideoMp4Start(file: File): Long? {
        val chunkSize = 65536
        val overlap = 24
        val buf = ByteArray(chunkSize + overlap)
        FileInputStream(file).use { fis ->
            var fileOffset = 0L
            var carry = 0
            while (true) {
                val read = fis.read(buf, carry, chunkSize)
                if (read <= 0) break
                val total = carry + read
                for (i in 4 until total - 8) {
                    val candidateBoxOffset = fileOffset + (i - 4)
                    if (candidateBoxOffset < 512L) continue
                    if (buf[i] == FTYP_MAGIC[0] &&
                        buf[i + 1] == FTYP_MAGIC[1] &&
                        buf[i + 2] == FTYP_MAGIC[2] &&
                        buf[i + 3] == FTYP_MAGIC[3]
                    ) {
                        val boxSize = ((buf[i - 4].toInt() and 0xFF) shl 24) or
                            ((buf[i - 3].toInt() and 0xFF) shl 16) or
                            ((buf[i - 2].toInt() and 0xFF) shl 8) or
                            (buf[i - 1].toInt() and 0xFF)
                        if (boxSize in 8..512) {
                            val brand = String(buf, i + 4, 4, StandardCharsets.US_ASCII).lowercase()
                            if (brand in VIDEO_FTYP_BRANDS || brand !in IMAGE_HEIF_BRANDS) {
                                return candidateBoxOffset
                            }
                        }
                    }
                }
                if (total > overlap) {
                    System.arraycopy(buf, total - overlap, buf, 0, overlap)
                    fileOffset += (total - overlap)
                    carry = overlap
                } else {
                    break
                }
            }
        }
        return null
    }

    private fun indexOfPattern(data: ByteArray, pattern: ByteArray, fromIndex: Int): Int {
        val limit = data.size - pattern.size
        var i = fromIndex.coerceAtLeast(0)
        while (i <= limit) {
            if (matchesAt(data, i, pattern)) return i
            i++
        }
        return -1
    }

    private fun copyRange(raf: RandomAccessFile, start: Long, length: Long, out: FileOutputStream) {
        raf.seek(start)
        val buffer = ByteArray(16384)
        var remaining = length
        while (remaining > 0) {
            val toRead = minOf(remaining, buffer.size.toLong()).toInt()
            val read = raf.read(buffer, 0, toRead)
            if (read <= 0) break
            out.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun matchesAt(data: ByteArray, offset: Int, pattern: ByteArray): Boolean {
        if (offset < 0 || offset + pattern.size > data.size) return false
        for (i in pattern.indices) {
            if (data[offset + i] != pattern[i]) return false
        }
        return true
    }
}
