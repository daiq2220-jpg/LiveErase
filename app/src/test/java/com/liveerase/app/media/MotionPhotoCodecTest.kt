package com.liveerase.app.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MotionPhotoCodecTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createDummyJpeg(): ByteArray {
        val body = ByteArray(2048) { (it % 251).toByte() }
        val result = ByteArray(2 + body.size + 2)
        result[0] = 0xFF.toByte()
        result[1] = 0xD8.toByte()
        System.arraycopy(body, 0, result, 2, body.size)
        result[result.size - 2] = 0xFF.toByte()
        result[result.size - 1] = 0xD9.toByte()
        return result
    }

    private fun createDummyHeic(size: Int = 2048): ByteArray {
        val heic = ByteArray(size) { 0x22 }
        heic[0] = 0x00; heic[1] = 0x00; heic[2] = 0x00; heic[3] = 24
        heic[4] = 'f'.code.toByte(); heic[5] = 't'.code.toByte()
        heic[6] = 'y'.code.toByte(); heic[7] = 'p'.code.toByte()
        heic[8] = 'h'.code.toByte(); heic[9] = 'e'.code.toByte()
        heic[10] = 'i'.code.toByte(); heic[11] = 'c'.code.toByte()
        return heic
    }

    private fun createDummyMp4(size: Int = 4096): ByteArray {
        val mp4 = ByteArray(size) { 0x11 }
        mp4[0] = 0x00; mp4[1] = 0x00; mp4[2] = 0x00; mp4[3] = 24
        mp4[4] = 'f'.code.toByte(); mp4[5] = 't'.code.toByte()
        mp4[6] = 'y'.code.toByte(); mp4[7] = 'p'.code.toByte()
        mp4[8] = 'm'.code.toByte(); mp4[9] = 'p'.code.toByte()
        mp4[10] = '4'.code.toByte(); mp4[11] = '2'.code.toByte()
        return mp4
    }

    @Test
    fun writeAndExtractRoundTrip_preservesEmbeddedMp4AndMetadata() {
        val stillBytes = createDummyJpeg()
        val mp4Bytes = createDummyMp4(4096)
        val mp4File = tempFolder.newFile("input.mp4").apply { writeBytes(mp4Bytes) }
        val motionFile = tempFolder.newFile("MVIMG_test.jpg")

        MotionPhotoCodec.write(
            stillJpegBytes = stillBytes,
            mp4File = mp4File,
            presentationTimestampUs = 1_250_000L,
            outputFile = motionFile
        )

        val detected = MotionPhotoCodec.detect(motionFile)
        assertNotNull("Motion Photo should be detected", detected)
        assertEquals(mp4Bytes.size.toLong(), detected!!.mp4Length)
        assertEquals(1_250_000L, detected.presentationTimestampUs)
        assertEquals(2, detected.version)

        val extractDir = tempFolder.newFolder("extracted")
        val extracted = MotionPhotoCodec.extract(motionFile, extractDir)
        assertNotNull(extracted)
        assertArrayEquals(mp4Bytes, extracted!!.mp4VideoFile.readBytes())
        assertEquals(0xFF.toByte(), extracted.stillJpegFile.readBytes()[0])
        assertEquals(0xD8.toByte(), extracted.stillJpegFile.readBytes()[1])
    }

    @Test
    fun detect_fallsBackToFtypScanWhenXmpIsAbsent() {
        val jpeg = createDummyJpeg()
        val mp4 = createDummyMp4(2048)
        val combined = File(tempFolder.root, "oem_motion.jpg")
        combined.writeBytes(jpeg + mp4)

        val detected = MotionPhotoCodec.detect(combined)
        assertNotNull("Should detect embedded MP4 via ftyp scan", detected)
        assertEquals(jpeg.size.toLong(), detected!!.mp4StartOffset)
        assertEquals(mp4.size.toLong(), detected.mp4Length)
    }

    @Test
    fun detect_supportsHeicContainerWithEmbeddedMp4() {
        val heic = createDummyHeic(2048)
        val mp4 = createDummyMp4(3072)
        val combined = File(tempFolder.root, "vivo_heic_live.heic")
        combined.writeBytes(heic + mp4)

        val detected = MotionPhotoCodec.detect(combined)
        assertNotNull("Should skip HEIC header ftyp and locate embedded video ftyp", detected)
        assertEquals(heic.size.toLong(), detected!!.mp4StartOffset)
        assertEquals(mp4.size.toLong(), detected.mp4Length)
    }

    @Test
    fun detect_returnsNullForPlainJpeg() {
        val plain = tempFolder.newFile("plain.jpg").apply { writeBytes(createDummyJpeg()) }
        assertNull(MotionPhotoCodec.detect(plain))
    }
}
