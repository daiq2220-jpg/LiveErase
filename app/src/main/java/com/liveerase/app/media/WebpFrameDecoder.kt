package com.liveerase.app.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Paint
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure-Kotlin RIFF WebP Animated Frame Decoder.
 * Parses `VP8X`, `ANIM`, and `ANMF` chunks, reconstructs each sub-frame as a standalone
 * single-frame WebP for Android's native BitmapFactory, and composites onto the canvas
 * honoring blend and disposal flags.
 */
object WebpFrameDecoder {

    fun isAnimatedWebp(file: File): Boolean {
        if (!file.exists() || file.length() < 30) return false
        val header = ByteArray(30)
        file.inputStream().use { if (it.read(header) < 30) return false }
        val riff = String(header, 0, 4, Charsets.US_ASCII)
        val webp = String(header, 8, 4, Charsets.US_ASCII)
        val chunk = String(header, 12, 4, Charsets.US_ASCII)
        if (riff != "RIFF" || webp != "WEBP" || chunk != "VP8X") return false
        val flags = header[20].toInt() and 0xFF
        return (flags and 0x02) != 0 // Animation bit
    }

    fun decodeFrames(file: File): List<DecodedFrame> {
        val data = file.readBytes()
        if (data.size < 30) return emptyList()

        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        var canvasWidth = 0
        var canvasHeight = 0
        var bgColor = Color.TRANSPARENT

        val rawFrames = mutableListOf<AnmfFrame>()
        var pos = 12 // skip RIFF + size + WEBP

        while (pos + 8 <= data.size) {
            val fourCc = String(data, pos, 4, Charsets.US_ASCII)
            val chunkSize = bb.getInt(pos + 4)
            val payloadStart = pos + 8
            if (chunkSize < 0 || payloadStart + chunkSize > data.size) break

            when (fourCc) {
                "VP8X" -> if (chunkSize >= 10) {
                    canvasWidth = read24LE(data, payloadStart + 4) + 1
                    canvasHeight = read24LE(data, payloadStart + 7) + 1
                }
                "ANIM" -> if (chunkSize >= 6) {
                    val b = data[payloadStart].toInt() and 0xFF
                    val g = data[payloadStart + 1].toInt() and 0xFF
                    val r = data[payloadStart + 2].toInt() and 0xFF
                    val a = data[payloadStart + 3].toInt() and 0xFF
                    bgColor = Color.argb(a, r, g, b)
                }
                "ANMF" -> if (chunkSize > 16) {
                    val x = read24LE(data, payloadStart) * 2
                    val y = read24LE(data, payloadStart + 3) * 2
                    val w = read24LE(data, payloadStart + 6) + 1
                    val h = read24LE(data, payloadStart + 9) + 1
                    val duration = read24LE(data, payloadStart + 12).let { if (it <= 10) 80 else it }
                    val flags = data[payloadStart + 15].toInt() and 0xFF
                    val disposeToBg = (flags and 0x01) != 0
                    val noBlend = (flags and 0x02) != 0
                    val subPayload = data.copyOfRange(payloadStart + 16, payloadStart + chunkSize)
                    rawFrames.add(AnmfFrame(x, y, w, h, duration, disposeToBg, noBlend, subPayload))
                }
            }
            pos = payloadStart + chunkSize + (chunkSize and 1) // RIFF even-byte padding
        }

        if (rawFrames.isEmpty() || canvasWidth <= 0 || canvasHeight <= 0) {
            val fallback = BitmapFactory.decodeByteArray(data, 0, data.size) ?: return emptyList()
            return listOf(DecodedFrame(fallback, 100))
        }

        val canvasBitmap = Bitmap.createBitmap(canvasWidth, canvasHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(canvasBitmap)
        canvas.drawColor(bgColor)

        val srcPaint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC) }
        val overPaint = Paint()
        val clearPaint = Paint().apply {
            color = bgColor
            xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC)
        }

        val result = ArrayList<DecodedFrame>(rawFrames.size)
        for (frame in rawFrames) {
            val singleWebp = wrapAsSingleWebp(frame.subChunks, frame.w, frame.h)
            val decoded = BitmapFactory.decodeByteArray(singleWebp, 0, singleWebp.size)
            if (decoded != null) {
                canvas.drawBitmap(
                    decoded,
                    frame.x.toFloat(),
                    frame.y.toFloat(),
                    if (frame.noBlend) srcPaint else overPaint
                )
                decoded.recycle()
            }
            result.add(DecodedFrame(canvasBitmap.copy(Bitmap.Config.ARGB_8888, false), frame.durationMs))

            if (frame.disposeToBg) {
                canvas.drawRect(
                    frame.x.toFloat(),
                    frame.y.toFloat(),
                    (frame.x + frame.w).toFloat(),
                    (frame.y + frame.h).toFloat(),
                    clearPaint
                )
            }
        }
        canvasBitmap.recycle()
        return result
    }

    private fun wrapAsSingleWebp(subChunks: ByteArray, w: Int, h: Int): ByteArray {
        val hasAlpha = containsFourCc(subChunks, "ALPH")
        val out = ByteArrayOutputStream(subChunks.size + 32)
        if (!hasAlpha) {
            // Simple VP8 or VP8L container
            val riffSize = 4 + subChunks.size
            out.write("RIFF".toByteArray(Charsets.US_ASCII))
            writeIntLE(out, riffSize)
            out.write("WEBP".toByteArray(Charsets.US_ASCII))
            out.write(subChunks)
        } else {
            // Extended WebP with VP8X alpha flag + ALPH + VP8
            val vp8xSize = 18 // 4cc + 4 len + 10 payload
            val riffSize = 4 + vp8xSize + subChunks.size
            out.write("RIFF".toByteArray(Charsets.US_ASCII))
            writeIntLE(out, riffSize)
            out.write("WEBP".toByteArray(Charsets.US_ASCII))
            out.write("VP8X".toByteArray(Charsets.US_ASCII))
            writeIntLE(out, 10)
            out.write(0x10) // alpha flag
            out.write(0); out.write(0); out.write(0)
            write24LE(out, w - 1)
            write24LE(out, h - 1)
            out.write(subChunks)
        }
        return out.toByteArray()
    }

    private fun containsFourCc(bytes: ByteArray, fourCc: String): Boolean {
        val target = fourCc.toByteArray(Charsets.US_ASCII)
        if (bytes.size < 4) return false
        return bytes[0] == target[0] && bytes[1] == target[1] && bytes[2] == target[2] && bytes[3] == target[3]
    }

    private fun read24LE(data: ByteArray, offset: Int): Int {
        return (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16)
    }

    private fun write24LE(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value shr 8) and 0xFF)
        out.write((value shr 16) and 0xFF)
    }

    private fun writeIntLE(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value shr 8) and 0xFF)
        out.write((value shr 16) and 0xFF)
        out.write((value shr 24) and 0xFF)
    }

    private data class AnmfFrame(
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int,
        val durationMs: Int,
        val disposeToBg: Boolean,
        val noBlend: Boolean,
        val subChunks: ByteArray
    )
}
