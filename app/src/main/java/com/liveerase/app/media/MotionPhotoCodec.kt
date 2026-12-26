package com.liveerase.app.media

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets

/**
 * Parser and Writer for Android Motion Photos (实况图 / Live Photos).
 *
 * Supports:
 * 1. Google / Android 11+ Motion Photo v2 (XMP Container:Directory + GCamera:MotionPhoto="1")
 * 2. Google / Xiaomi / Samsung Motion Photo v1 (XMP GCamera:MicroVideo="1" + GCamera:MicroVideoOffset)
 * 3. OEM heuristic fallback: locates ISO BMFF `ftyp` MP4 header after JPEG EOI (`0xFF 0xD9`).
 */
object MotionPhotoCodec {

    private val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(StandardCharsets.US_ASCII)
    private val FTYP_MAGIC = byteArrayOf('f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())

    data class ExtractedMotionPhoto(
        val stillJpegFile: File,
        val mp4VideoFile: File,
        val metadata: MotionPhotoMetadata
    )

    /**
     * Inspects a JPEG file to determine whether it is an Android Motion Photo (实况图).
     * Returns [MotionPhotoMetadata] if an embedded MP4 stream is found, or null otherwise.
     */
    fun detect(file: File): MotionPhotoMetadata? {
        if (!file.exists() || file.length() < 64) return null
        val fileLength = file.length()

        // Read the first 128KB for XMP metadata
        val headerSize = minOf(fileLength, 131072L).toInt()
        val headerBytes = ByteArray(headerSize)
        FileInputStream(file).use { fis ->
            var offset = 0
            while (offset < headerSize) {
                val read = fis.read(headerBytes, offset, headerSize - offset)
                if (read <= 0) break
                offset += read
            }
        }

        // Verify JPEG SOI marker (FF D8)
        if (headerBytes.size < 2 || headerBytes[0] != 0xFF.toByte() || headerBytes[1] != 0xD8.toByte()) {
            return null
        }

        val xmp = extractXmpString(headerBytes)
        var mp4LengthFromXmp: Long? = null
        var timestampUs = 0L
        var version = 2

        if (xmp != null) {
            // Try Motion Photo v2: Container:Directory -> Item:Mime="video/mp4" -> Item:Length
            val isMotionV2 = xmp.contains("MotionPhoto=\"1\"") || xmp.contains("MotionPhoto>1<")
            if (isMotionV2) {
                version = 2
                mp4LengthFromXmp = parseV2VideoLength(xmp)
                timestampUs = parseLongAttr(xmp, "MotionPhotoPresentationTimestampUs") ?: 0L
            }

            // Try Motion Photo v1: GCamera:MicroVideoOffset
            if (mp4LengthFromXmp == null) {
                val microOffset = parseLongAttr(xmp, "MicroVideoOffset")
                if (microOffset != null && microOffset > 0 && microOffset < fileLength) {
                    version = 1
                    mp4LengthFromXmp = microOffset
                    timestampUs = parseLongAttr(xmp, "MicroVideoPresentationTimestampUs") ?: 0L
                }
            }
        }

        // Validate XMP offset against actual `ftyp` signature
        if (mp4LengthFromXmp != null && mp4LengthFromXmp in 1024 until fileLength) {
            val candidateStart = fileLength - mp4LengthFromXmp
            if (hasFtypAt(file, candidateStart)) {
                return MotionPhotoMetadata(
                    mp4StartOffset = candidateStart,
                    mp4Length = mp4LengthFromXmp,
                    presentationTimestampUs = timestampUs,
                    version = version
                )
            }
        }

        // Fallback: scan for MP4 `ftyp` box after JPEG EOI (handles Samsung / Xiaomi / Xiaohongshu variants)
        val scannedStart = scanForEmbeddedMp4Start(file)
        if (scannedStart != null && scannedStart in 1024 until (fileLength - 512)) {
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
     * Splits a Motion Photo file into a standalone still JPEG file and an embedded MP4 file.
     */
    fun extract(sourceFile: File, workDir: File): ExtractedMotionPhoto? {
        val meta = detect(sourceFile) ?: return null
        workDir.mkdirs()

        val stillFile = File(workDir, "still_cover.jpg")
        val videoFile = File(workDir, "motion_clip.mp4")

        RandomAccessFile(sourceFile, "r").use { raf ->
            // Copy still JPEG portion [0 .. mp4StartOffset)
            FileOutputStream(stillFile).use { fos ->
                copyRange(raf, 0L, meta.mp4StartOffset, fos)
            }
            // Copy embedded MP4 portion [mp4StartOffset .. end)
            FileOutputStream(videoFile).use { fos ->
                copyRange(raf, meta.mp4StartOffset, meta.mp4Length, fos)
            }
        }

        return ExtractedMotionPhoto(stillFile, videoFile, meta)
    }

    /**
     * Re-packages a processed still JPEG + processed MP4 into a compliant Android Motion Photo (实况图).
     * Injects dual v1 + v2 XMP metadata so Google Photos, Xiaomi, Samsung, OPPO, vivo, Honor,
     * and Xiaohongshu recognize it natively as a Live Photo.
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
        val xmpPayload = buildDualVersionXmp(mp4Length, presentationTimestampUs)
        val xmpApp1 = buildApp1XmpSegment(xmpPayload)

        FileOutputStream(outputFile).use { fos ->
            // Write JPEG SOI (FF D8)
            fos.write(cleanedJpeg, 0, 2)
            // Write our new Motion Photo XMP APP1 segment right after SOI
            fos.write(xmpApp1)
            // Write the rest of the JPEG (including EXIF APP1, DQT, SOF, SOS, EOI)
            fos.write(cleanedJpeg, 2, cleanedJpeg.size - 2)
            // Append the processed MP4 video stream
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

    private fun buildDualVersionXmp(mp4Length: Long, timestampUs: Long): String {
        val safeTs = if (timestampUs < 0) 0L else timestampUs
        return """
            <x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="LiveErase">
              <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                <rdf:Description rdf:about=""
                    xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
                    xmlns:Container="http://ns.google.com/photos/1.0/container/"
                    xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
                    GCamera:MotionPhoto="1"
                    GCamera:MotionPhotoVersion="1"
                    GCamera:MotionPhotoPresentationTimestampUs="$safeTs"
                    GCamera:MicroVideo="1"
                    GCamera:MicroVideoVersion="1"
                    GCamera:MicroVideoOffset="$mp4Length"
                    GCamera:MicroVideoPresentationTimestampUs="$safeTs">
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
        val segmentLen = payloadLen + 2 // includes the 2 length bytes itself
        val out = ByteArrayOutputStream(segmentLen + 2)
        out.write(0xFF)
        out.write(0xE1) // APP1 marker
        out.write((segmentLen shr 8) and 0xFF)
        out.write(segmentLen and 0xFF)
        out.write(XMP_HEADER)
        out.write(xmlBytes)
        return out.toByteArray()
    }

    /**
     * Removes existing XMP APP1 segments (`http://ns.adobe.com/xap/1.0/\0`) from a JPEG
     * while preserving EXIF APP1 (`Exif\0\0`) and all image data.
     */
    private fun stripExistingXmpSegments(jpeg: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(jpeg.size)
        out.write(jpeg, 0, 2) // FF D8

        var pos = 2
        while (pos + 3 < jpeg.size) {
            if (jpeg[pos] != 0xFF.toByte()) {
                // Reached entropy-coded scan data; copy remainder verbatim
                out.write(jpeg, pos, jpeg.size - pos)
                break
            }
            val marker = jpeg[pos + 1].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) {
                // SOS or EOI: copy rest of JPEG
                out.write(jpeg, pos, jpeg.size - pos)
                break
            }
            val segLen = ((jpeg[pos + 2].toInt() and 0xFF) shl 8) or (jpeg[pos + 3].toInt() and 0xFF)
            val totalLen = 2 + segLen
            if (pos + totalLen > jpeg.size) {
                out.write(jpeg, pos, jpeg.size - pos)
                break
            }

            val isXmpApp1 = marker == 0xE1 &&
                segLen > XMP_HEADER.size + 2 &&
                matchesAt(jpeg, pos + 4, XMP_HEADER)

            if (!isXmpApp1) {
                out.write(jpeg, pos, totalLen)
            }
            pos += totalLen
        }
        return out.toByteArray()
    }

    private fun extractXmpString(bytes: ByteArray): String? {
        var pos = 2
        while (pos + 4 < bytes.size) {
            if (bytes[pos] != 0xFF.toByte()) break
            val marker = bytes[pos + 1].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) break
            val segLen = ((bytes[pos + 2].toInt() and 0xFF) shl 8) or (bytes[pos + 3].toInt() and 0xFF)
            if (segLen < 2 || pos + 2 + segLen > bytes.size) break
            if (marker == 0xE1 && segLen > XMP_HEADER.size + 2 && matchesAt(bytes, pos + 4, XMP_HEADER)) {
                val start = pos + 4 + XMP_HEADER.size
                val len = segLen - 2 - XMP_HEADER.size
                return String(bytes, start, len, StandardCharsets.UTF_8)
            }
            pos += 2 + segLen
        }
        return null
    }

    private fun parseV2VideoLength(xmp: String): Long? {
        // Match Item block containing video/mp4 or MotionPhoto and extract Item:Length
        val itemRegex = Regex("""<Container:Item[^>]*>""", RegexOption.DOT_MATCHES_ALL)
        for (match in itemRegex.findAll(xmp)) {
            val tag = match.value
            if (tag.contains("video/mp4", ignoreCase = true) || tag.contains("MotionPhoto")) {
                val len = parseLongAttr(tag, "Length")
                if (len != null && len > 0) return len
            }
        }
        // Also handle element-style XMP (<Item:Length>12345</Item:Length>)
        val videoIdx = xmp.indexOf("video/mp4", ignoreCase = true)
        if (videoIdx >= 0) {
            val sub = xmp.substring(videoIdx, minOf(xmp.length, videoIdx + 300))
            val lenMatch = Regex("""Length["=>\s]+(\d+)""").find(sub)
            if (lenMatch != null) return lenMatch.groupValues[1].toLongOrNull()
        }
        return null
    }

    private fun parseLongAttr(text: String, attrName: String): Long? {
        val attrRegex = Regex("""$attrName="(-?\d+)"""")
        attrRegex.find(text)?.let { return it.groupValues[1].toLongOrNull() }
        val elemRegex = Regex("""$attrName>(-?\d+)<""")
        elemRegex.find(text)?.let { return it.groupValues[1].toLongOrNull() }
        return null
    }

    private fun hasFtypAt(file: File, offset: Long): Boolean {
        if (offset < 0 || offset + 8 > file.length()) return false
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset + 4)
            val buf = ByteArray(4)
            if (raf.read(buf) != 4) return false
            return buf.contentEquals(FTYP_MAGIC)
        }
    }

    /**
     * Scans the file for an ISO BMFF `ftyp` box (`[4-byte box size][f][t][y][p]`).
     */
    private fun scanForEmbeddedMp4Start(file: File): Long? {
        val chunkSize = 65536
        val overlap = 16
        val buf = ByteArray(chunkSize + overlap)
        FileInputStream(file).use { fis ->
            var fileOffset = 0L
            var carry = 0
            while (true) {
                val read = fis.read(buf, carry, chunkSize)
                if (read <= 0) break
                val total = carry + read
                for (i in 4 until total - 4) {
                    if (buf[i] == FTYP_MAGIC[0] &&
                        buf[i + 1] == FTYP_MAGIC[1] &&
                        buf[i + 2] == FTYP_MAGIC[2] &&
                        buf[i + 3] == FTYP_MAGIC[3]
                    ) {
                        val boxSize = ((buf[i - 4].toInt() and 0xFF) shl 24) or
                            ((buf[i - 3].toInt() and 0xFF) shl 16) or
                            ((buf[i - 2].toInt() and 0xFF) shl 8) or
                            (buf[i - 1].toInt() and 0xFF)
                        // Valid ftyp box size is typically between 16 and 64 bytes
                        if (boxSize in 16..128) {
                            return fileOffset + (i - 4)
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
        if (offset + pattern.size > data.size) return false
        for (i in pattern.indices) {
            if (data[offset + i] != pattern[i]) return false
        }
        return true
    }
}
