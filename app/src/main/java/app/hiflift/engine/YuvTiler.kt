package app.hiflift.engine

import java.nio.IntBuffer
import kotlin.math.min

/**
 * Cuts packed RGB pixels into 4:2:0 encoder tiles (NV12, or P010 for 10-bit).
 * [fill] keeps no shared state, so tiles can be prepared from several threads.
 */
internal class YuvTiler(private val src: PixelImage, nclx: Nclx, private val tenBit: Boolean) {
    private val srcShift = if (src.layout == PixelLayout.RGBA_1010102) 10 else 8
    private val srcMask = (1 shl srcShift) - 1
    private val strideInts = src.stride / 4

    /** Source code value to the encoder's bit depth. */
    private val depth: IntArray

    private val yr: Int; private val yg: Int; private val yb: Int
    private val ur: Int; private val ug: Int
    private val vg: Int; private val vb: Int

    init {
        require(src.layout != PixelLayout.RGBA_F16) { "Half-float pixels need rendering before encoding" }
        depth = IntArray(srcMask + 1) { v ->
            when {
                srcShift == 10 && !tenBit -> min((v + 2) shr 2, 255)
                srcShift == 8 && tenBit -> (v shl 2) or (v shr 6)
                else -> v
            }
        }
        val (kr, kb) = when (nclx.matrix) {
            9 -> 0.2627f to 0.0593f
            5, 6 -> 0.299f to 0.114f
            else -> 0.2126f to 0.0722f
        }
        val kg = 1f - kr - kb
        yr = (kr * 65536f).toInt(); yg = (kg * 65536f).toInt(); yb = (kb * 65536f).toInt()
        val invB = 0.5f / (1f - kb)
        val invR = 0.5f / (1f - kr)
        ur = (-kr * invB * 65536f).toInt(); ug = (-kg * invB * 65536f).toInt()
        vg = (-kg * invR * 65536f).toInt(); vb = (-kb * invR * 65536f).toInt()
    }

    /** Fills [out] with the tile whose top-left corner is ([x0], [y0]), repeating the last row and column. */
    fun fill(x0: Int, y0: Int, out: ByteArray) {
        val n = HEIC_TILE
        val ints = src.buffer.view(src.stride * src.height).asIntBuffer()
        val row0 = IntArray(n)
        val row1 = IntArray(n)
        val max = if (tenBit) 1023 else 255
        val mid = if (tenBit) 512 else 128
        val bytes = if (tenBit) 2 else 1
        val uvBase = n * n * bytes
        val lastY = src.height - 1
        val d = depth
        val sh = srcShift; val mask = srcMask
        var ty = 0
        while (ty < n) {
            readRow(ints, x0, min(y0 + ty, lastY), row0)
            readRow(ints, x0, min(y0 + ty + 1, lastY), row1)
            var o0 = ty * n * bytes
            var o1 = o0 + n * bytes
            var ouv = uvBase + (ty ushr 1) * n * bytes
            var tx = 0
            while (tx < n) {
                val p00 = row0[tx]; val p01 = row0[tx + 1]; val p10 = row1[tx]; val p11 = row1[tx + 1]
                val r00 = d[p00 and mask]; val g00 = d[(p00 ushr sh) and mask]; val b00 = d[(p00 ushr (2 * sh)) and mask]
                val r01 = d[p01 and mask]; val g01 = d[(p01 ushr sh) and mask]; val b01 = d[(p01 ushr (2 * sh)) and mask]
                val r10 = d[p10 and mask]; val g10 = d[(p10 ushr sh) and mask]; val b10 = d[(p10 ushr (2 * sh)) and mask]
                val r11 = d[p11 and mask]; val g11 = d[(p11 ushr sh) and mask]; val b11 = d[(p11 ushr (2 * sh)) and mask]
                val y00 = min((yr * r00 + yg * g00 + yb * b00 + 32768) shr 16, max)
                val y01 = min((yr * r01 + yg * g01 + yb * b01 + 32768) shr 16, max)
                val y10 = min((yr * r10 + yg * g10 + yb * b10 + 32768) shr 16, max)
                val y11 = min((yr * r11 + yg * g11 + yb * b11 + 32768) shr 16, max)
                val r = (r00 + r01 + r10 + r11 + 2) shr 2
                val g = (g00 + g01 + g10 + g11 + 2) shr 2
                val b = (b00 + b01 + b10 + b11 + 2) shr 2
                val u = (mid + ((ur * r + ug * g + 32768 * b + 32768) shr 16)).coerceIn(0, max)
                val v = (mid + ((32768 * r + vg * g + vb * b + 32768) shr 16)).coerceIn(0, max)
                if (tenBit) {
                    put10(out, o0, y00); put10(out, o0 + 2, y01)
                    put10(out, o1, y10); put10(out, o1 + 2, y11)
                    put10(out, ouv, u); put10(out, ouv + 2, v)
                    o0 += 4; o1 += 4; ouv += 4
                } else {
                    out[o0] = y00.toByte(); out[o0 + 1] = y01.toByte()
                    out[o1] = y10.toByte(); out[o1 + 1] = y11.toByte()
                    out[ouv] = u.toByte(); out[ouv + 1] = v.toByte()
                    o0 += 2; o1 += 2; ouv += 2
                }
                tx += 2
            }
            ty += 2
        }
    }

    private fun readRow(ints: IntBuffer, x0: Int, y: Int, into: IntArray) {
        val have = min(HEIC_TILE, src.width - x0)
        ints.position(y * strideInts + x0)
        ints.get(into, 0, have)
        if (have < HEIC_TILE) into.fill(into[have - 1], have, HEIC_TILE)
    }

    /** P010 keeps its 10 bits in the high end of a little-endian 16-bit word. */
    private fun put10(out: ByteArray, pos: Int, v: Int) {
        val s = v shl 6
        out[pos] = s.toByte()
        out[pos + 1] = (s ushr 8).toByte()
    }

    companion object {
        /** NV12 tile holding a single-channel gain map in luma, with neutral chroma. */
        fun fillGain(gain: GainPixels, x0: Int, y0: Int, out: ByteArray) {
            val n = HEIC_TILE
            out.fill(128.toByte(), n * n, n * n * 3 / 2)
            val have = min(n, gain.width - x0)
            for (ty in 0 until n) {
                val from = min(y0 + ty, gain.height - 1) * gain.width
                val to = ty * n
                System.arraycopy(gain.data, from + x0, out, to, have)
                if (have < n) out.fill(gain.data[from + gain.width - 1], to + have, to + n)
            }
        }
    }
}

/** Splits an Annex B byte stream into NAL units without their start codes. */
internal fun splitAnnexB(data: ByteArray): List<ByteArray> {
    val out = ArrayList<ByteArray>(4)
    val n = data.size
    var start = -1
    var i = 0
    while (i + 2 < n) {
        val c = data[i + 2].toInt()
        if (c > 1 || c < 0) { i += 3; continue } // no start code can include this byte
        if (c == 1 && data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
            if (start >= 0) {
                val end = if (i > start && data[i - 1].toInt() == 0) i - 1 else i // four-byte start code
                if (end > start) out += data.copyOfRange(start, end)
            }
            start = i + 3
            i += 3
        } else {
            i++
        }
    }
    if (start in 0 until n) out += data.copyOfRange(start, n)
    return out
}
