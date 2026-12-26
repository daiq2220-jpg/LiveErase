package com.liveerase.app.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

class VivoLivePhotoCodecTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun box(type: String, payload: ByteArray): ByteArray {
        val total = 8 + payload.size
        val out = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
        out.putInt(total)
        out.put(type.toByteArray(StandardCharsets.US_ASCII))
        out.put(payload)
        return out.array()
    }

    private fun buildValidJpegWithApp1ThumbnailAndTail(tail: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        // SOI
        out.write(0xFF); out.write(0xD8)
        // APP1 segment containing an embedded FF D9 (simulating EXIF thumbnail EOI!)
        val app1Payload = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0x00, 0x00, 0xFF.toByte(), 0xD9.toByte())
        val app1Len = app1Payload.size + 2
        out.write(0xFF); out.write(0xE1)
        out.write((app1Len shr 8) and 0xFF); out.write(app1Len and 0xFF)
        out.write(app1Payload)
        // SOS header (len = 8) + stuffed FF 00 entropy data + real EOI FF D9
        out.write(0xFF); out.write(0xDA)
        out.write(0x00); out.write(0x08)
        out.write(byteArrayOf(0x01, 0x02, 0x03, 0x00, 0x3F, 0x00))
        // Scan data with byte-stuffed 0xFF 0x00
        out.write(byteArrayOf(0x12, 0xFF.toByte(), 0x00, 0x34, 0x56))
        // True primary EOI
        out.write(0xFF); out.write(0xD9)
        // Vivo proprietary tail
        out.write(tail)
        return out.toByteArray()
    }

    @Test
    fun extractAndInject_preservesLpexShiftsStcoAndRefreshesPairingToken() {
        val origToken = "987654321012"
        val vivoTailText = """{"com.android.camera.livephoto":"$origToken","imageTime":15}cameralbum!"""
        val tailBytes = vivoTailText.toByteArray(StandardCharsets.US_ASCII)

        val origJpg = tempFolder.newFile("IMG_001.jpg").apply {
            writeBytes(buildValidJpegWithApp1ThumbnailAndTail(tailBytes))
        }

        val ftyp = box("ftyp", "mp42\u0000\u0000\u0000\u0000mp42isom".toByteArray(StandardCharsets.US_ASCII))
        val lpex = box("lpex", byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07))
        val stcoPayload = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(0) // version + flags
            putInt(1) // entry_count = 1
            putInt(120) // initial chunk offset = 120
        }.array()
        val origMoov = box("moov", box("trak", box("stbl", box("stco", stcoPayload))) + lpex)
        val mdat = box("mdat", ByteArray(32) { 0x55 })
        val uuidBox = box("uuid", "vivoMediaExtInfo:$origToken".toByteArray(StandardCharsets.US_ASCII))

        val origMp4 = tempFolder.newFile("IMG_001.mp4").apply {
            writeBytes(ftyp + origMoov + mdat + uuidBox + tailBytes)
        }

        val ext = VivoLivePhotoCodec.extractExtensions(origJpg, origMp4)
        assertEquals(1, ext.moovChildBoxes.size)
        assertEquals(lpex.size, ext.moovChildBoxes.first().size)
        assertEquals(1, ext.topLevelExtBoxes.size)
        assertEquals(tailBytes.size, ext.jpgTrailingBytes.size)
        assertEquals(tailBytes.size, ext.mp4TrailingBytes.size)

        // Token should have been refreshed to a new same-length ID in both JPG and MP4 tails
        val refreshedJpgTailStr = String(ext.jpgTrailingBytes, StandardCharsets.US_ASCII)
        val refreshedMp4TailStr = String(ext.mp4TrailingBytes, StandardCharsets.US_ASCII)
        assertTrue(!refreshedJpgTailStr.contains(origToken))
        assertEquals(refreshedJpgTailStr, refreshedMp4TailStr)

        // Now inject into a newly muxed MP4 where moov is BEFORE mdat (without lpex yet)
        val cleanJpg = tempFolder.newFile("IMG_out.jpg").apply {
            writeBytes(buildValidJpegWithApp1ThumbnailAndTail(ByteArray(0)))
        }
        val cleanMoov = box("moov", box("trak", box("stbl", box("stco", stcoPayload))))
        val cleanMp4 = tempFolder.newFile("IMG_out.mp4").apply {
            writeBytes(ftyp + cleanMoov + mdat)
        }

        VivoLivePhotoCodec.injectExtensionsIntoPair(cleanJpg, cleanMp4, ext)

        val outMp4Bytes = cleanMp4.readBytes()
        // Verify stco chunk offset shifted by +lpex.size (120 + 16 = 136) because moov was before mdat!
        val stcoIdx = String(outMp4Bytes, StandardCharsets.ISO_8859_1).indexOf("stco")
        assertTrue(stcoIdx > 0)
        val updatedChunkOffset = ByteBuffer.wrap(outMp4Bytes, stcoIdx + 12, 4).order(ByteOrder.BIG_ENDIAN).int
        assertEquals(120 + lpex.size, updatedChunkOffset)
        assertNotEquals(origMp4.readBytes().size, 0)
    }
}
