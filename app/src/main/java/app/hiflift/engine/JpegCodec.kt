package app.hiflift.engine

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * The parts of a baseline JPEG encoder: quantisation tables, the 8x8 transform and Huffman coding.
 *
 * Android's own JPEG writer always halves the colour resolution in both directions, at every quality
 * setting. This one keeps full colour resolution and takes unrounded input.
 */
internal object Jpeg {
    val ZIGZAG = intArrayOf(
        0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5, 12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6, 7, 14, 21, 28,
        35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51, 58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63,
    )
    private val LUMA = intArrayOf(
        16, 11, 10, 16, 24, 40, 51, 61, 12, 12, 14, 19, 26, 58, 60, 55, 14, 13, 16, 24, 40, 57, 69, 56, 14, 17, 22, 29, 51, 87, 80, 62,
        18, 22, 37, 56, 68, 109, 103, 77, 24, 35, 55, 64, 81, 104, 113, 92, 49, 64, 78, 87, 103, 121, 120, 101, 72, 92, 95, 98, 112, 100, 103, 99,
    )
    private val CHROMA = intArrayOf(
        17, 18, 24, 47, 99, 99, 99, 99, 18, 21, 26, 66, 99, 99, 99, 99, 24, 26, 56, 99, 99, 99, 99, 99, 47, 66, 99, 99, 99, 99, 99, 99,
        99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99,
    )

    /** Standard table scaled the way libjpeg does, in natural (row by row) order. */
    fun quantTable(quality: Int, chroma: Boolean): IntArray {
        val q = quality.coerceIn(1, 100)
        val scale = if (q < 50) 5000 / q else 200 - q * 2
        val base = if (chroma) CHROMA else LUMA
        return IntArray(64) { ((base[it] * scale + 50) / 100).coerceIn(1, 255) }
    }

    /** AAN scale factors: the fast transform leaves them out and quantisation puts them back. */
    private val AAN = DoubleArray(8) { if (it == 0) 1.0 else cos(it * PI / 16) * sqrt(2.0) }

    fun forwardScale(q: IntArray) = FloatArray(64) { (1.0 / (q[it] * AAN[it / 8] * AAN[it % 8] * 8)).toFloat() }
    fun inverseScale(q: IntArray) = FloatArray(64) { (q[it] * AAN[it / 8] * AAN[it % 8] / 8).toFloat() }

    fun forward(d: FloatArray) {
        for (i in 0 until 8) forward1(d, i * 8, 1)
        for (i in 0 until 8) forward1(d, i, 8)
    }

    private fun forward1(d: FloatArray, o: Int, s: Int) {
        val t0 = d[o] + d[o + 7 * s]; val t7 = d[o] - d[o + 7 * s]
        val t1 = d[o + s] + d[o + 6 * s]; val t6 = d[o + s] - d[o + 6 * s]
        val t2 = d[o + 2 * s] + d[o + 5 * s]; val t5 = d[o + 2 * s] - d[o + 5 * s]
        val t3 = d[o + 3 * s] + d[o + 4 * s]; val t4 = d[o + 3 * s] - d[o + 4 * s]
        val a0 = t0 + t3; val a3 = t0 - t3; val a1 = t1 + t2; val a2 = t1 - t2
        d[o] = a0 + a1; d[o + 4 * s] = a0 - a1
        val z1 = (a2 + a3) * 0.70710678f
        d[o + 2 * s] = a3 + z1; d[o + 6 * s] = a3 - z1
        val b0 = t4 + t5; val b1 = t5 + t6; val b2 = t6 + t7
        val z5 = (b0 - b2) * 0.38268343f
        val z2 = 0.5411961f * b0 + z5
        val z4 = 1.306563f * b2 + z5
        val z3 = b1 * 0.70710678f
        val z11 = t7 + z3; val z13 = t7 - z3
        d[o + 5 * s] = z13 + z2; d[o + 3 * s] = z13 - z2
        d[o + s] = z11 + z4; d[o + 7 * s] = z11 - z4
    }

    fun inverse(d: FloatArray) {
        for (i in 0 until 8) inverse1(d, i, 8)
        for (i in 0 until 8) inverse1(d, i * 8, 1)
    }

    private fun inverse1(d: FloatArray, o: Int, s: Int) {
        val a0 = d[o] + d[o + 4 * s]; val a1 = d[o] - d[o + 4 * s]
        val a3 = d[o + 2 * s] + d[o + 6 * s]; val a2 = (d[o + 2 * s] - d[o + 6 * s]) * 1.4142135f - a3
        val e0 = a0 + a3; val e3 = a0 - a3; val e1 = a1 + a2; val e2 = a1 - a2
        val z13 = d[o + 5 * s] + d[o + 3 * s]; val z10 = d[o + 5 * s] - d[o + 3 * s]
        val z11 = d[o + s] + d[o + 7 * s]; val z12 = d[o + s] - d[o + 7 * s]
        val o7 = z11 + z13
        val t11 = (z11 - z13) * 1.4142135f
        val z5 = (z10 + z12) * 1.847759f
        val t10 = z5 - z12 * 1.0823922f
        val t12 = z5 - z10 * 2.613126f
        val o6 = t12 - o7; val o5 = t11 - o6; val o4 = t10 - o5
        d[o] = e0 + o7; d[o + 7 * s] = e0 - o7
        d[o + s] = e1 + o6; d[o + 6 * s] = e1 - o6
        d[o + 2 * s] = e2 + o5; d[o + 5 * s] = e2 - o5
        d[o + 3 * s] = e3 + o4; d[o + 4 * s] = e3 - o4
    }

    fun bits(v: Int): Int = 32 - Integer.numberOfLeadingZeros(if (v < 0) -v else v)
}

/** How often each Huffman symbol occurs in a sample of the image. */
internal class SymbolCounts {
    val dc = IntArray(257)
    val ac = IntArray(257)

    init {
        // Every symbol a baseline file can contain needs a code, including those the sample missed.
        for (s in 0..11) dc[s] = 1
        ac[0] = 1; ac[0xF0] = 1
        for (run in 0..15) for (size in 1..10) ac[(run shl 4) or size] = 1
    }

    fun merge(o: SymbolCounts) {
        for (i in 0..256) { dc[i] += o.dc[i]; ac[i] += o.ac[i] }
    }
}

/** A Huffman table limited to 16-bit codes, built as described in annex K.2 of the JPEG standard. */
internal class HuffmanTable(counts: IntArray) {
    /** Number of codes of each length, 1 to 16. */
    val lengths = IntArray(17)
    val symbols: ByteArray
    val code = IntArray(256)
    val size = IntArray(256)

    init {
        val freq = LongArray(257) { counts[it].toLong() }
        freq[256] = 1 // reserves the all-ones code, which the format forbids
        val codeSize = IntArray(257)
        val others = IntArray(257) { -1 }
        while (true) {
            var c1 = -1; var c2 = -1
            for (i in 0..256) if (freq[i] > 0 && (c1 < 0 || freq[i] <= freq[c1])) c1 = i
            for (i in 0..256) if (freq[i] > 0 && i != c1 && (c2 < 0 || freq[i] <= freq[c2])) c2 = i
            if (c2 < 0) break
            freq[c1] += freq[c2]; freq[c2] = 0
            var c = c1
            codeSize[c]++
            while (others[c] >= 0) { c = others[c]; codeSize[c]++ }
            others[c] = c2
            c = c2
            codeSize[c]++
            while (others[c] >= 0) { c = others[c]; codeSize[c]++ }
        }
        val bits = IntArray(258)
        for (i in 0..256) if (codeSize[i] > 0) bits[codeSize[i]]++
        for (i in 257 downTo 17) while (bits[i] > 0) {
            var j = i - 2
            while (bits[j] == 0) j--
            bits[i] -= 2; bits[i - 1]++; bits[j + 1] += 2; bits[j]--
        }
        var last = 16
        while (bits[last] == 0) last--
        bits[last]--
        for (i in 1..16) lengths[i] = bits[i]
        val order = ArrayList<Int>()
        for (len in 1..257) for (s in 0..255) if (codeSize[s] == len) order += s
        symbols = ByteArray(order.size) { order[it].toByte() }
        var c = 0; var k = 0
        for (len in 1..16) {
            repeat(lengths[len]) { code[order[k]] = c++; size[order[k]] = len; k++ }
            c = c shl 1
        }
    }
}

/** Entropy-coded bits with JPEG byte stuffing. */
internal class BitSink(initial: Int) {
    var data = ByteArray(initial); private set
    var length = 0; private set
    private var acc = 0L
    private var held = 0

    fun put(value: Int, n: Int) {
        acc = (acc shl n) or (value.toLong() and ((1L shl n) - 1))
        held += n
        while (held >= 8) {
            held -= 8
            byte((acc ushr held).toInt() and 0xFF)
        }
    }

    private fun byte(b: Int) {
        if (length + 2 > data.size) data = data.copyOf(data.size * 2)
        data[length++] = b.toByte()
        if (b == 0xFF) data[length++] = 0
    }

    /** Pads with ones to a whole byte. */
    fun finish() { if (held > 0) put(0x7F, 8 - held) }
}

/**
 * Transforms, quantises and codes the blocks of one plane. Not thread-safe: each worker has its own.
 */
internal class PlaneCoder(quant: IntArray) {
    private val fwd = Jpeg.forwardScale(quant)
    private val inv = Jpeg.inverseScale(quant)
    private val q = IntArray(64)
    private var prevDc = 0

    fun restart() { prevDc = 0 }

    /** Transforms [block] (samples minus 128) in place and keeps the quantised result. */
    fun transform(block: FloatArray) {
        Jpeg.forward(block)
        for (i in 0 until 64) {
            val v = block[i] * fwd[i]
            q[i] = (if (v >= 0) v + 0.5f else v - 0.5f).toInt().coerceIn(if (i == 0) -2047 else -1023, if (i == 0) 2047 else 1023)
        }
    }

    /** What a decoder will see for the block last transformed, minus 128 and not yet rounded. */
    fun decoded(into: FloatArray) {
        for (i in 0 until 64) into[i] = q[i] * inv[i]
        Jpeg.inverse(into)
    }

    fun count(c: SymbolCounts) {
        val d = q[0] - prevDc; prevDc = q[0]
        c.dc[Jpeg.bits(d)]++
        walk { run, v -> c.ac[(run shl 4) or (if (v == 0) 0 else Jpeg.bits(v))]++ }
    }

    fun write(out: BitSink, dc: HuffmanTable, ac: HuffmanTable) {
        val d = q[0] - prevDc; prevDc = q[0]
        val n = Jpeg.bits(d)
        out.put(dc.code[n], dc.size[n])
        if (n > 0) out.put(if (d < 0) d - 1 else d, n)
        walk { run, v ->
            val size = if (v == 0) 0 else Jpeg.bits(v)
            val s = (run shl 4) or size
            out.put(ac.code[s], ac.size[s])
            if (size > 0) out.put(if (v < 0) v - 1 else v, size)
        }
    }

    /** Calls [emit] with (run, value) for each AC symbol; value 0 means ZRL (run 15) or end of block (run 0). */
    private inline fun walk(emit: (Int, Int) -> Unit) {
        var run = 0
        for (k in 1..63) {
            val v = q[Jpeg.ZIGZAG[k]]
            if (v == 0) { run++; continue }
            while (run > 15) { emit(15, 0); run -= 16 }
            emit(run, v)
            run = 0
        }
        if (run > 0) emit(0, 0)
    }
}
