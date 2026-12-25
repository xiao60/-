package com.example.photolistxw

import android.graphics.Bitmap
import android.graphics.Color

/**
 * 轻量纯 Kotlin 二维码生成器（无第三方依赖）。
 * 支持 ISO/IEC 18004 Byte 模式、容错级别 L、版本 1~6（最多 134 字节 UTF-8），
 * 足够编码局域网地址如 http://192.168.1.100:8080/?pin=123456。
 */
object QrCode {

    private class VersionSpec(
        val version: Int,
        val dataBytesPerBlock: Int,
        val ecBytesPerBlock: Int,
        val blocks: Int,
        val alignCoords: IntArray,
    ) {
        val totalDataBytes: Int get() = dataBytesPerBlock * blocks
        val size: Int get() = 17 + (version * 4)
    }

    // ISO/IEC 18004 EC Level L (01), Versions 1..6
    private val SPECS = arrayOf(
        VersionSpec(1, 19, 7, 1, intArrayOf()),
        VersionSpec(2, 34, 10, 1, intArrayOf(6, 18)),
        VersionSpec(3, 55, 15, 1, intArrayOf(6, 22)),
        VersionSpec(4, 80, 20, 1, intArrayOf(6, 26)),
        VersionSpec(5, 108, 26, 1, intArrayOf(6, 30)),
        VersionSpec(6, 68, 18, 2, intArrayOf(6, 34)),
    )

    private val GF_EXP = IntArray(512)
    private val GF_LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            GF_EXP[i] = x
            GF_LOG[x] = i
            x = x shl 1
            if ((x and 0x100) != 0) x = x xor 0x11D
        }
        for (i in 255 until 512) GF_EXP[i] = GF_EXP[i - 255]
    }

    /** 把文本编码为白底黑码的 Bitmap（含 4 模块静默区），超出容量返回 null */
    fun toBitmap(text: String, pixelSize: Int = 512): Bitmap? {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val spec = SPECS.firstOrNull { bytes.size <= it.totalDataBytes - 2 } ?: return null
        val matrix = encode(bytes, spec)
        val n = matrix.size
        val quiet = 4
        val totalModules = n + quiet * 2
        val scale = (pixelSize / totalModules).coerceAtLeast(1)
        val imgSize = totalModules * scale
        val pixels = IntArray(imgSize * imgSize) { Color.WHITE }

        for (r in 0 until n) {
            for (c in 0 until n) {
                if (matrix[r][c]) {
                    val y0 = (r + quiet) * scale
                    val x0 = (c + quiet) * scale
                    for (dy in 0 until scale) {
                        val rowOffset = (y0 + dy) * imgSize + x0
                        for (dx in 0 until scale) {
                            pixels[rowOffset + dx] = Color.BLACK
                        }
                    }
                }
            }
        }
        return Bitmap.createBitmap(pixels, imgSize, imgSize, Bitmap.Config.ARGB_8888)
    }

    private fun encode(payload: ByteArray, spec: VersionSpec): Array<BooleanArray> {
        val codewords = buildCodewords(payload, spec)
        val size = spec.size
        val isFunc = Array(size) { BooleanArray(size) }
        val base = Array(size) { BooleanArray(size) }

        drawFinderAndSeparators(base, isFunc, 0, 0)
        drawFinderAndSeparators(base, isFunc, 0, size - 7)
        drawFinderAndSeparators(base, isFunc, size - 7, 0)
        drawTimingPatterns(base, isFunc)
        drawAlignmentPatterns(base, isFunc, spec.alignCoords)
        reserveFormatAreas(isFunc, size)
        // Dark module
        base[size - 8][8] = true
        isFunc[size - 8][8] = true

        placeDataBits(base, isFunc, codewords)

        var bestMask = 0
        var bestScore = Int.MAX_VALUE
        var bestMatrix: Array<BooleanArray>? = null

        for (mask in 0 until 8) {
            val candidate = Array(size) { r -> base[r].clone() }
            applyMask(candidate, isFunc, mask)
            drawFormatBits(candidate, mask)
            val score = penaltyScore(candidate)
            if (score < bestScore) {
                bestScore = score
                bestMask = mask
                bestMatrix = candidate
            }
        }
        if (bestMatrix == null) {
            applyMask(base, isFunc, bestMask)
            drawFormatBits(base, bestMask)
            return base
        }
        return bestMatrix
    }

    private fun buildCodewords(payload: ByteArray, spec: VersionSpec): IntArray {
        val totalData = spec.totalDataBytes
        val bits = ArrayList<Int>(totalData * 8)

        fun appendBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) bits.add((value ushr i) and 1)
        }

        appendBits(0b0100, 4)            // Byte mode
        appendBits(payload.size, 8)      // V1-V6 length indicator is 8 bits
        for (b in payload) appendBits(b.toInt() and 0xFF, 8)

        val capacityBits = totalData * 8
        val terminator = minOf(4, capacityBits - bits.size)
        repeat(terminator) { bits.add(0) }
        while (bits.size % 8 != 0) bits.add(0)

        val dataBytes = IntArray(totalData)
        val rawCount = bits.size / 8
        for (i in 0 until rawCount) {
            var v = 0
            for (j in 0 until 8) v = (v shl 1) or bits[i * 8 + j]
            dataBytes[i] = v
        }
        var pad = 0xEC
        for (i in rawCount until totalData) {
            dataBytes[i] = pad
            pad = if (pad == 0xEC) 0x11 else 0xEC
        }

        val gen = rsGenerator(spec.ecBytesPerBlock)
        val dataBlocks = Array(spec.blocks) { b ->
            dataBytes.copyOfRange(b * spec.dataBytesPerBlock, (b + 1) * spec.dataBytesPerBlock)
        }
        val ecBlocks = Array(spec.blocks) { b -> rsRemainder(dataBlocks[b], gen) }

        val out = IntArray(totalData + spec.ecBytesPerBlock * spec.blocks)
        var pos = 0
        for (i in 0 until spec.dataBytesPerBlock) {
            for (b in 0 until spec.blocks) out[pos++] = dataBlocks[b][i]
        }
        for (i in 0 until spec.ecBytesPerBlock) {
            for (b in 0 until spec.blocks) out[pos++] = ecBlocks[b][i]
        }
        return out
    }

    private fun gfMul(a: Int, b: Int): Int =
        if (a == 0 || b == 0) 0 else GF_EXP[GF_LOG[a] + GF_LOG[b]]

    private fun rsGenerator(degree: Int): IntArray {
        var poly = intArrayOf(1)
        for (i in 0 until degree) {
            val next = IntArray(poly.size + 1)
            val root = GF_EXP[i]
            for (j in poly.indices) {
                next[j] = next[j] xor poly[j]
                next[j + 1] = next[j + 1] xor gfMul(poly[j], root)
            }
            poly = next
        }
        return poly
    }

    private fun rsRemainder(data: IntArray, gen: IntArray): IntArray {
        val ecLen = gen.size - 1
        val rem = IntArray(ecLen)
        for (b in data) {
            val factor = b xor rem[0]
            System.arraycopy(rem, 1, rem, 0, ecLen - 1)
            rem[ecLen - 1] = 0
            for (i in 0 until ecLen) {
                rem[i] = rem[i] xor gfMul(gen[i + 1], factor)
            }
        }
        return rem
    }

    private fun drawFinderAndSeparators(m: Array<BooleanArray>, f: Array<BooleanArray>, top: Int, left: Int) {
        val size = m.size
        for (dr in -1..7) {
            for (dc in -1..7) {
                val r = top + dr
                val c = left + dc
                if (r !in 0 until size || c !in 0 until size) continue
                f[r][c] = true
                m[r][c] = dr in 0..6 && dc in 0..6 && (
                    dr == 0 || dr == 6 || dc == 0 || dc == 6 ||
                        (dr in 2..4 && dc in 2..4)
                    )
            }
        }
    }

    private fun drawTimingPatterns(m: Array<BooleanArray>, f: Array<BooleanArray>) {
        val size = m.size
        for (i in 8 until size - 8) {
            val dark = (i % 2 == 0)
            m[6][i] = dark; f[6][i] = true
            m[i][6] = dark; f[i][6] = true
        }
    }

    private fun drawAlignmentPatterns(m: Array<BooleanArray>, f: Array<BooleanArray>, coords: IntArray) {
        for (cr in coords) {
            for (cc in coords) {
                if (f[cr][cc]) continue
                for (dr in -2..2) {
                    for (dc in -2..2) {
                        val r = cr + dr
                        val c = cc + dc
                        f[r][c] = true
                        m[r][c] = maxOf(kotlin.math.abs(dr), kotlin.math.abs(dc)) != 1
                    }
                }
            }
        }
    }

    private fun reserveFormatAreas(f: Array<BooleanArray>, size: Int) {
        for (i in 0..8) {
            if (i != 6) {
                f[8][i] = true
                f[i][8] = true
            }
        }
        for (i in 0..7) {
            f[8][size - 1 - i] = true
            if (i < 7) f[size - 1 - i][8] = true
        }
    }

    private fun placeDataBits(m: Array<BooleanArray>, f: Array<BooleanArray>, codewords: IntArray) {
        val size = m.size
        var bitIdx = 0
        val totalBits = codewords.size * 8
        var up = true
        var col = size - 1
        while (col > 0) {
            if (col == 6) col-- // skip vertical timing column
            for (i in 0 until size) {
                val r = if (up) size - 1 - i else i
                for (dx in 0..1) {
                    val c = col - dx
                    if (!f[r][c]) {
                        val dark = bitIdx < totalBits &&
                            ((codewords[bitIdx ushr 3] ushr (7 - (bitIdx and 7))) and 1) != 0
                        m[r][c] = dark
                        bitIdx++
                    }
                }
            }
            up = !up
            col -= 2
        }
    }

    private fun applyMask(m: Array<BooleanArray>, f: Array<BooleanArray>, mask: Int) {
        val size = m.size
        for (r in 0 until size) {
            for (c in 0 until size) {
                if (f[r][c]) continue
                val invert = when (mask) {
                    0 -> (r + c) % 2 == 0
                    1 -> r % 2 == 0
                    2 -> c % 3 == 0
                    3 -> (r + c) % 3 == 0
                    4 -> ((r / 2) + (c / 3)) % 2 == 0
                    5 -> (r * c) % 2 + (r * c) % 3 == 0
                    6 -> ((r * c) % 2 + (r * c) % 3) % 2 == 0
                    else -> ((r + c) % 2 + (r * c) % 3) % 2 == 0
                }
                if (invert) m[r][c] = !m[r][c]
            }
        }
    }

    private fun drawFormatBits(m: Array<BooleanArray>, mask: Int) {
        // EC Level L = 0b01
        val data = (0b01 shl 3) or mask
        var rem = data shl 10
        val poly = 0x537
        for (i in 14 downTo 10) {
            if (((rem ushr i) and 1) != 0) rem = rem xor (poly shl (i - 10))
        }
        val bits = ((data shl 10) or rem) xor 0x5412
        val size = m.size

        fun bit(pos: Int): Boolean = ((bits ushr pos) and 1) != 0

        // Copy 1: top-left
        for (i in 0..5) m[8][i] = bit(14 - i)
        m[8][7] = bit(8)
        m[8][8] = bit(7)
        m[7][8] = bit(6)
        for (i in 0..5) m[5 - i][8] = bit(5 - i)

        // Copy 2: bottom-left & top-right
        for (i in 0..6) m[size - 1 - i][8] = bit(14 - i)
        for (i in 0..7) m[8][size - 8 + i] = bit(7 - i)
    }

    private fun penaltyScore(m: Array<BooleanArray>): Int {
        val n = m.size
        var score = 0

        // Rule 1: consecutive same-color modules
        for (r in 0 until n) {
            var run = 1
            for (c in 1 until n) {
                if (m[r][c] == m[r][c - 1]) {
                    run++
                } else {
                    if (run >= 5) score += 3 + (run - 5)
                    run = 1
                }
            }
            if (run >= 5) score += 3 + (run - 5)
        }
        for (c in 0 until n) {
            var run = 1
            for (r in 1 until n) {
                if (m[r][c] == m[r - 1][c]) {
                    run++
                } else {
                    if (run >= 5) score += 3 + (run - 5)
                    run = 1
                }
            }
            if (run >= 5) score += 3 + (run - 5)
        }

        // Rule 2: 2x2 blocks
        for (r in 0 until n - 1) {
            for (c in 0 until n - 1) {
                val v = m[r][c]
                if (m[r][c + 1] == v && m[r + 1][c] == v && m[r + 1][c + 1] == v) score += 3
            }
        }

        // Rule 4: dark ratio balance
        var dark = 0
        for (r in 0 until n) for (c in 0 until n) if (m[r][c]) dark++
        val pct = (dark * 100) / (n * n)
        score += (kotlin.math.abs(pct - 50) / 5) * 10
        return score
    }
}
