package com.liveerase.app.media

import android.graphics.Bitmap
import com.bumptech.glide.gifdecoder.GifDecoder
import com.bumptech.glide.gifdecoder.GifHeaderParser
import com.bumptech.glide.gifdecoder.StandardGifDecoder
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import kotlin.math.abs

data class DecodedFrame(
    val bitmap: Bitmap,
    val delayMs: Int
)

/**
 * Decodes animated GIFs via Glide's StandardGifDecoder and encodes animated GIF89a
 * using a self-contained NeuQuant + LZW encoder.
 */
object GifCodec {

    private class SimpleBitmapProvider : GifDecoder.BitmapProvider {
        override fun obtain(width: Int, height: Int, config: Bitmap.Config): Bitmap =
            Bitmap.createBitmap(width, height, config)

        override fun release(bitmap: Bitmap) {
            if (!bitmap.isRecycled) bitmap.recycle()
        }

        override fun obtainByteArray(size: Int): ByteArray = ByteArray(size)
        override fun release(bytes: ByteArray) = Unit
        override fun obtainIntArray(size: Int): IntArray = IntArray(size)
        override fun release(array: IntArray) = Unit
    }

    fun isGif(file: File): Boolean {
        if (!file.exists() || file.length() < 6) return false
        val header = ByteArray(6)
        file.inputStream().use { if (it.read(header) < 6) return false }
        val sig = String(header, Charsets.US_ASCII)
        return sig == "GIF87a" || sig == "GIF89a"
    }

    fun decodeFrames(file: File): List<DecodedFrame> {
        val bytes = file.readBytes()
        val header = GifHeaderParser().setData(bytes).parseHeader()
        val decoder = StandardGifDecoder(SimpleBitmapProvider())
        decoder.setData(header, bytes)

        val count = decoder.frameCount
        if (count <= 0) return emptyList()

        val frames = ArrayList<DecodedFrame>(count)
        for (i in 0 until count) {
            decoder.advance()
            val frameBmp = decoder.nextFrame ?: continue
            val copy = frameBmp.copy(Bitmap.Config.ARGB_8888, false)
            val delay = decoder.getDelay(i).let { if (it <= 10) 80 else it }
            frames.add(DecodedFrame(copy, delay))
        }
        decoder.clear()
        return frames
    }

    fun encode(
        frames: List<Bitmap>,
        delaysMs: List<Int>,
        outputFile: File,
        qualitySampleFactor: Int = 10,
        onProgress: (Int, Int) -> Unit = { _, _ -> }
    ) {
        require(frames.isNotEmpty()) { "Cannot encode an empty GIF" }
        BufferedOutputStream(FileOutputStream(outputFile), 32768).use { out ->
            val encoder = AnimatedGifEncoder(out)
            encoder.setRepeat(0) // infinite loop
            encoder.setQuality(qualitySampleFactor)
            encoder.start()
            for (i in frames.indices) {
                val delay = delaysMs.getOrElse(i) { 80 }.coerceAtLeast(20)
                encoder.setDelay(delay)
                encoder.addFrame(frames[i])
                onProgress(i + 1, frames.size)
            }
            encoder.finish()
        }
    }
}

/**
 * Pure-Kotlin GIF89a encoder with NeuQuant 256-color quantization and LZW compression.
 */
private class AnimatedGifEncoder(private val out: OutputStream) {
    private var width = 0
    private var height = 0
    private var delayCs = 8 // hundredths of a second
    private var repeat = 0
    private var sample = 10
    private var firstFrame = true
    private var started = false

    private lateinit var pixels: ByteArray
    private lateinit var indexedPixels: ByteArray
    private lateinit var colorTab: ByteArray
    private val usedEntry = BooleanArray(256)
    private var colorDepth = 8
    private var palSize = 7

    fun setDelay(ms: Int) {
        delayCs = (ms / 10).coerceAtLeast(2)
    }

    fun setRepeat(iter: Int) {
        repeat = iter
    }

    fun setQuality(quality: Int) {
        sample = quality.coerceIn(1, 30)
    }

    fun start() {
        writeString("GIF89a")
        started = true
    }

    fun addFrame(bitmap: Bitmap) {
        if (!started) start()
        if (firstFrame) {
            width = bitmap.width
            height = bitmap.height
        }
        val frameBmp = if (bitmap.width == width && bitmap.height == height) {
            bitmap
        } else {
            Bitmap.createScaledBitmap(bitmap, width, height, true)
        }
        extractRgbPixels(frameBmp)
        if (frameBmp !== bitmap) frameBmp.recycle()

        analyzePixels()
        if (firstFrame) {
            writeLSD()
            writePalette()
            if (repeat >= 0) writeNetscapeExt()
        }
        writeGraphicCtrlExt()
        writeImageDesc()
        if (!firstFrame) writePalette()
        writePixels()
        firstFrame = false
    }

    fun finish() {
        if (!started) return
        out.write(0x3B) // GIF trailer
        out.flush()
        started = false
    }

    private fun extractRgbPixels(bitmap: Bitmap) {
        val intPixels = IntArray(width * height)
        bitmap.getPixels(intPixels, 0, width, 0, 0, width, height)
        pixels = ByteArray(intPixels.size * 3)
        var p = 0
        for (c in intPixels) {
            // NeuQuant expects BGR order
            pixels[p++] = (c and 0xFF).toByte()
            pixels[p++] = ((c shr 8) and 0xFF).toByte()
            pixels[p++] = ((c shr 16) and 0xFF).toByte()
        }
    }

    private fun analyzePixels() {
        val len = pixels.size
        val nPix = len / 3
        indexedPixels = ByteArray(nPix)
        val nq = NeuQuant(pixels, len, sample)
        colorTab = nq.process()
        // Convert BGR palette back to RGB for GIF output
        var i = 0
        while (i < colorTab.size) {
            val temp = colorTab[i]
            colorTab[i] = colorTab[i + 2]
            colorTab[i + 2] = temp
            usedEntry[i / 3] = false
            i += 3
        }
        var k = 0
        for (j in 0 until nPix) {
            val b = pixels[k++].toInt() and 0xFF
            val g = pixels[k++].toInt() and 0xFF
            val r = pixels[k++].toInt() and 0xFF
            val index = nq.map(b, g, r)
            usedEntry[index] = true
            indexedPixels[j] = index.toByte()
        }
        colorDepth = 8
        palSize = 7
    }

    private fun writeLSD() {
        writeShort(width)
        writeShort(height)
        out.write(0x80 or 0x70 or 0x00 or palSize)
        out.write(0)
        out.write(0)
    }

    private fun writePalette() {
        out.write(colorTab, 0, colorTab.size)
        val n = 3 * 256 - colorTab.size
        for (i in 0 until n) out.write(0)
    }

    private fun writeNetscapeExt() {
        out.write(0x21)
        out.write(0xFF)
        out.write(11)
        writeString("NETSCAPE2.0")
        out.write(3)
        out.write(1)
        writeShort(repeat)
        out.write(0)
    }

    private fun writeGraphicCtrlExt() {
        out.write(0x21)
        out.write(0xF9)
        out.write(4)
        out.write(0) // no transparency, no disposal
        writeShort(delayCs)
        out.write(0)
        out.write(0)
    }

    private fun writeImageDesc() {
        out.write(0x2C)
        writeShort(0)
        writeShort(0)
        writeShort(width)
        writeShort(height)
        if (firstFrame) {
            out.write(0)
        } else {
            out.write(0x80 or palSize)
        }
    }

    private fun writePixels() {
        LZWEncoder(width, height, indexedPixels, colorDepth).encode(out)
    }

    private fun writeShort(value: Int) {
        out.write(value and 0xFF)
        out.write((value shr 8) and 0xFF)
    }

    private fun writeString(s: String) {
        for (c in s) out.write(c.code)
    }
}

/**
 * NeuQuant Neural-Net Quantization Algorithm (Anthony Dekker).
 */
private class NeuQuant(
    private val thePicture: ByteArray,
    private val lengthCount: Int,
    private val sampleFac: Int
) {
    private val netSize = 256
    private val prime1 = 499
    private val prime2 = 491
    private val prime3 = 487
    private val prime4 = 503
    private val minPictureBytes = 3 * prime4
    private val maxNetPos = netSize - 1
    private val netBiasShift = 4
    private val nCycles = 100
    private val intBiasShift = 16
    private val intBias = 1 shl intBiasShift
    private val gammaShift = 10
    private val betaShift = 10
    private val beta = intBias shr betaShift
    private val betaGamma = intBias shl (gammaShift - betaShift)
    private val initRad = netSize shr 3
    private val radiusBiasShift = 6
    private val radiusBias = 1 shl radiusBiasShift
    private val initRadius = initRad * radiusBias
    private val radiusDec = 30
    private val alphaBiasShift = 10
    private val initAlpha = 1 shl alphaBiasShift
    private val radBiasShift = 8
    private val radBias = 1 shl radBiasShift
    private val alphaRadBShift = alphaBiasShift + radBiasShift
    private val alphaRadBias = 1 shl alphaRadBShift

    private val network = Array(netSize) { IntArray(4) }
    private val netIndex = IntArray(256)
    private val bias = IntArray(netSize)
    private val freq = IntArray(netSize)
    private val radPower = IntArray(initRad)

    init {
        for (i in 0 until netSize) {
            val p = network[i]
            val v = (i shl (netBiasShift + 8)) / netSize
            p[0] = v
            p[1] = v
            p[2] = v
            freq[i] = intBias / netSize
            bias[i] = 0
        }
    }

    fun process(): ByteArray {
        learn()
        unbiasNet()
        inxBuild()
        return colorMap()
    }

    private fun colorMap(): ByteArray {
        val map = ByteArray(3 * netSize)
        val index = IntArray(netSize)
        for (i in 0 until netSize) index[network[i][3]] = i
        var k = 0
        for (i in 0 until netSize) {
            val j = index[i]
            map[k++] = network[j][0].toByte()
            map[k++] = network[j][1].toByte()
            map[k++] = network[j][2].toByte()
        }
        return map
    }

    private fun inxBuild() {
        var previousCol = 0
        var startPos = 0
        for (i in 0 until netSize) {
            val p = network[i]
            var smallPos = i
            var smallVal = p[1]
            for (j in i + 1 until netSize) {
                val q = network[j]
                if (q[1] < smallVal) {
                    smallPos = j
                    smallVal = q[1]
                }
            }
            val q = network[smallPos]
            if (i != smallPos) {
                for (c in 0..3) {
                    val tmp = q[c]
                    q[c] = p[c]
                    p[c] = tmp
                }
            }
            if (smallVal != previousCol) {
                netIndex[previousCol] = (startPos + i) shr 1
                for (j in previousCol + 1 until smallVal) netIndex[j] = i
                previousCol = smallVal
                startPos = i
            }
        }
        netIndex[previousCol] = (startPos + maxNetPos) shr 1
        for (j in previousCol + 1 until 256) netIndex[j] = maxNetPos
    }

    private fun learn() {
        val effectiveSample = if (lengthCount < minPictureBytes) 1 else sampleFac
        val alphaDec = 30 + ((effectiveSample - 1) / 3)
        var pix = 0
        val samplePixels = lengthCount / (3 * effectiveSample)
        var delta = (samplePixels / nCycles).coerceAtLeast(1)
        var alpha = initAlpha
        var radius = initRadius

        var rad = radius shr radiusBiasShift
        if (rad <= 1) rad = 0
        for (i in 0 until rad) {
            radPower[i] = alpha * (((rad * rad - i * i) * radBias) / (rad * rad))
        }

        val step = when {
            lengthCount < minPictureBytes -> 3
            lengthCount % prime1 != 0 -> 3 * prime1
            lengthCount % prime2 != 0 -> 3 * prime2
            lengthCount % prime3 != 0 -> 3 * prime3
            else -> 3 * prime4
        }

        var i = 0
        while (i < samplePixels) {
            val b = (thePicture[pix].toInt() and 0xFF) shl netBiasShift
            val g = (thePicture[pix + 1].toInt() and 0xFF) shl netBiasShift
            val r = (thePicture[pix + 2].toInt() and 0xFF) shl netBiasShift
            val j = contest(b, g, r)
            alterSingle(alpha, j, b, g, r)
            if (rad != 0) alterNeigh(rad, j, b, g, r)

            pix += step
            if (pix >= lengthCount) pix -= lengthCount

            i++
            if (i % delta == 0) {
                alpha -= alpha / alphaDec
                radius -= radius / radiusDec
                rad = radius shr radiusBiasShift
                if (rad <= 1) rad = 0
                for (k in 0 until rad) {
                    radPower[k] = alpha * (((rad * rad - k * k) * radBias) / (rad * rad))
                }
            }
        }
    }

    fun map(b: Int, g: Int, r: Int): Int {
        var bestD = 1000
        var best = -1
        var i = netIndex[g]
        var j = i - 1

        while (i < netSize || j >= 0) {
            if (i < netSize) {
                val p = network[i]
                var dist = p[1] - g
                if (dist >= bestD) {
                    i = netSize
                } else {
                    i++
                    if (dist < 0) dist = -dist
                    var a = p[0] - b
                    if (a < 0) a = -a
                    dist += a
                    if (dist < bestD) {
                        a = p[2] - r
                        if (a < 0) a = -a
                        dist += a
                        if (dist < bestD) {
                            bestD = dist
                            best = p[3]
                        }
                    }
                }
            }
            if (j >= 0) {
                val p = network[j]
                var dist = g - p[1]
                if (dist >= bestD) {
                    j = -1
                } else {
                    j--
                    if (dist < 0) dist = -dist
                    var a = p[0] - b
                    if (a < 0) a = -a
                    dist += a
                    if (dist < bestD) {
                        a = p[2] - r
                        if (a < 0) a = -a
                        dist += a
                        if (dist < bestD) {
                            bestD = dist
                            best = p[3]
                        }
                    }
                }
            }
        }
        return best.coerceAtLeast(0)
    }

    private fun unbiasNet() {
        for (i in 0 until netSize) {
            network[i][0] = network[i][0] shr netBiasShift
            network[i][1] = network[i][1] shr netBiasShift
            network[i][2] = network[i][2] shr netBiasShift
            network[i][3] = i
        }
    }

    private fun alterNeigh(rad: Int, i: Int, b: Int, g: Int, r: Int) {
        val lo = (i - rad).coerceAtLeast(-1)
        val hi = (i + rad).coerceAtMost(netSize)
        var j = i + 1
        var k = i - 1
        var m = 1
        while (j < hi || k > lo) {
            val a = radPower[m++]
            if (j < hi) {
                val p = network[j++]
                p[0] -= (a * (p[0] - b)) / alphaRadBias
                p[1] -= (a * (p[1] - g)) / alphaRadBias
                p[2] -= (a * (p[2] - r)) / alphaRadBias
            }
            if (k > lo) {
                val p = network[k--]
                p[0] -= (a * (p[0] - b)) / alphaRadBias
                p[1] -= (a * (p[1] - g)) / alphaRadBias
                p[2] -= (a * (p[2] - r)) / alphaRadBias
            }
        }
    }

    private fun alterSingle(alpha: Int, i: Int, b: Int, g: Int, r: Int) {
        val n = network[i]
        n[0] -= (alpha * (n[0] - b)) / initAlpha
        n[1] -= (alpha * (n[1] - g)) / initAlpha
        n[2] -= (alpha * (n[2] - r)) / initAlpha
    }

    private fun contest(b: Int, g: Int, r: Int): Int {
        var bestD = Int.MAX_VALUE
        var bestBiasD = bestD
        var bestPos = -1
        var bestBiasPos = bestPos

        for (i in 0 until netSize) {
            val n = network[i]
            val dist = abs(n[0] - b) + abs(n[1] - g) + abs(n[2] - r)
            if (dist < bestD) {
                bestD = dist
                bestPos = i
            }
            val biasDist = dist - (bias[i] shr (intBiasShift - netBiasShift))
            if (biasDist < bestBiasD) {
                bestBiasD = biasDist
                bestBiasPos = i
            }
            val betaFreq = freq[i] shr betaShift
            freq[i] -= betaFreq
            bias[i] += betaFreq shl gammaShift
        }
        freq[bestPos] += beta
        bias[bestPos] -= betaGamma
        return bestBiasPos
    }
}

/**
 * Standard GIF LZW compression encoder.
 */
private class LZWEncoder(
    private val imgW: Int,
    private val imgH: Int,
    private val pixAry: ByteArray,
    colorDepth: Int
) {
    private val initCodeSize = colorDepth.coerceAtLeast(2)
    private var remaining = 0
    private var curPixel = 0

    private val bits = 12
    private val hSize = 5003
    private var nBits = 0
    private var maxBits = bits
    private var maxCode = 0
    private val maxMaxCode = 1 shl bits
    private val htab = IntArray(hSize)
    private val codetab = IntArray(hSize)
    private var freeEnt = 0
    private var clearFlg = false
    private var gInitBits = 0
    private var clearCode = 0
    private var eofCode = 0
    private var curAccum = 0
    private var curBits = 0
    private val masks = intArrayOf(
        0x0000, 0x0001, 0x0003, 0x0007, 0x000F, 0x001F, 0x003F, 0x007F, 0x00FF,
        0x01FF, 0x03FF, 0x07FF, 0x0FFF, 0x1FFF, 0x3FFF, 0x7FFF, 0xFFFF
    )
    private var aCount = 0
    private val accum = ByteArray(256)

    fun encode(os: OutputStream) {
        os.write(initCodeSize)
        remaining = imgW * imgH
        curPixel = 0
        compress(initCodeSize + 1, os)
        os.write(0)
    }

    private fun charOut(c: Byte, outs: OutputStream) {
        accum[aCount++] = c
        if (aCount >= 254) flushChar(outs)
    }

    private fun clBlock(outs: OutputStream) {
        clHash(hSize)
        freeEnt = clearCode + 2
        clearFlg = true
        output(clearCode, outs)
    }

    private fun clHash(hsize: Int) {
        for (i in 0 until hsize) htab[i] = -1
    }

    private fun compress(initBits: Int, outs: OutputStream) {
        gInitBits = initBits
        clearFlg = false
        nBits = gInitBits
        maxCode = (1 shl nBits) - 1
        clearCode = 1 shl (initBits - 1)
        eofCode = clearCode + 1
        freeEnt = clearCode + 2
        aCount = 0

        var ent = nextPixel()
        var hshift = 0
        var fcode = hSize
        while (fcode < 65536) {
            hshift++
            fcode *= 2
        }
        hshift = 8 - hshift
        clHash(hSize)
        output(clearCode, outs)

        outer@ while (true) {
            val c = nextPixel()
            if (c == -1) break
            fcode = (c shl maxBits) + ent
            var i = (c shl hshift) xor ent
            if (htab[i] == fcode) {
                ent = codetab[i]
                continue
            } else if (htab[i] >= 0) {
                var disp = hSize - i
                if (i == 0) disp = 1
                do {
                    i -= disp
                    if (i < 0) i += hSize
                    if (htab[i] == fcode) {
                        ent = codetab[i]
                        continue@outer
                    }
                } while (htab[i] >= 0)
            }
            output(ent, outs)
            ent = c
            if (freeEnt < maxMaxCode) {
                codetab[i] = freeEnt++
                htab[i] = fcode
            } else {
                clBlock(outs)
            }
        }
        output(ent, outs)
        output(eofCode, outs)
    }

    private fun flushChar(outs: OutputStream) {
        if (aCount > 0) {
            outs.write(aCount)
            outs.write(accum, 0, aCount)
            aCount = 0
        }
    }

    private fun nextPixel(): Int {
        if (remaining == 0) return -1
        remaining--
        return pixAry[curPixel++].toInt() and 0xFF
    }

    private fun output(code: Int, outs: OutputStream) {
        curAccum = curAccum and masks[curBits]
        curAccum = if (curBits > 0) curAccum or (code shl curBits) else code
        curBits += nBits
        while (curBits >= 8) {
            charOut((curAccum and 0xFF).toByte(), outs)
            curAccum = curAccum shr 8
            curBits -= 8
        }
        if (freeEnt > maxCode || clearFlg) {
            if (clearFlg) {
                nBits = gInitBits
                maxCode = (1 shl nBits) - 1
                clearFlg = false
            } else {
                nBits++
                maxCode = if (nBits == maxBits) maxMaxCode else (1 shl nBits) - 1
            }
        }
        if (code == eofCode) {
            while (curBits > 0) {
                charOut((curAccum and 0xFF).toByte(), outs)
                curAccum = curAccum shr 8
                curBits -= 8
            }
            flushChar(outs)
        }
    }
}
