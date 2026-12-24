package app.hiflift.engine

import java.nio.ByteBuffer
import java.nio.IntBuffer
import java.nio.ShortBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** How the source pixels are encoded, resolved from the decoded Bitmap's colour space and the file's nclx box. */
enum class SourceKind { HLG, PQ, SDR }

/** Everything about the source that does not depend on the chosen look. Build once per decoded image. */
internal class SourceTransfer(
    val kind: SourceKind,
    val layout: PixelLayout,
    /** Row-major 3x3, linear source primaries to linear Display-P3. */
    val toP3: FloatArray,
    private val sdrEotf: (Float) -> Float,
) {
    /** The same colour maths for a copy of the image stored in another [layout]. */
    fun withLayout(layout: PixelLayout) = SourceTransfer(kind, layout, toP3, sdrEotf)

    /** Code value to linear light. Relative to SDR white for PQ and SDR, scene-linear for HLG. */
    val lut: FloatArray

    init {
        val levels = when (layout) {
            PixelLayout.RGBA_1010102 -> 1024
            PixelLayout.RGBA_F16 -> 65536
            PixelLayout.RGBA_8888 -> 256
        }
        val whiteSdr = if (kind == SourceKind.SDR) sdrEotf(1f) else 1f
        lut = FloatArray(levels) { code ->
            val v = if (layout == PixelLayout.RGBA_F16) halfToFloat(code) else code / (levels - 1f)
            if (v.isNaN()) 0f else when (kind) {
                SourceKind.HLG -> ColorMath.hlgInverseOetf(v.coerceIn(0f, 1f))
                SourceKind.PQ -> ColorMath.pqEotfNits(v) / ColorMath.REFERENCE_WHITE_NITS
                SourceKind.SDR -> if (v < 0f) 0f else if (v <= 1f) sdrEotf(v) else whiteSdr * v
            }
        }
    }

    val nominalPeak: Float = when (kind) {
        SourceKind.HLG -> HLG_SCALE
        SourceKind.PQ -> 10000f / ColorMath.REFERENCE_WHITE_NITS
        SourceKind.SDR -> 1f
    }

    companion object {
        const val HLG_SCALE = ColorMath.HLG_PEAK_NITS / ColorMath.REFERENCE_WHITE_NITS
        const val OOTF_N = 4096

        /** HLG OOTF (gamma 1.2 at 1000 nit) over scene luminance, sqrt-spaced. */
        val OOTF: FloatArray by lazy {
            FloatArray(OOTF_N) { i ->
                val ys = (i / (OOTF_N - 1f)).let { it * it }
                HLG_SCALE * ys.toDouble().pow(0.2).toFloat()
            }
        }

        fun halfToFloat(bits: Int): Float {
            val sign = if (bits and 0x8000 != 0) -1f else 1f
            val exp = (bits ushr 10) and 0x1F
            val man = bits and 0x3FF
            return when (exp) {
                0 -> sign * man * (1f / 16777216f)
                31 -> if (man == 0) sign * Float.POSITIVE_INFINITY else Float.NaN
                else -> sign * Float.fromBits(((exp + 112) shl 23) or (man shl 13))
            }
        }
    }
}

/** Reads rows of packed pixels and turns them into planar linear Display-P3. One instance per thread. */
internal class RowReader(private val t: SourceTransfer, view: ByteBuffer, private val strideBytes: Int, private val width: Int) {
    private val ints: IntBuffer? = if (t.layout != PixelLayout.RGBA_F16) view.asIntBuffer() else null
    private val shorts: ShortBuffer? = if (t.layout == PixelLayout.RGBA_F16) view.asShortBuffer() else null
    private val iRow = IntArray(if (ints != null) width else 0)
    private val sRow = ShortArray(if (shorts != null) width * 4 else 0)

    /** Fills [r], [g], [b] with [count] pixels of row [y], taking every [step]th pixel. */
    fun read(y: Int, r: FloatArray, g: FloatArray, b: FloatArray, step: Int = 1): Int {
        val lut = t.lut
        var n = 0
        when (t.layout) {
            PixelLayout.RGBA_1010102 -> {
                val row = iRow
                ints!!.position(y * (strideBytes ushr 2)); ints.get(row, 0, width)
                var x = 0
                while (x < width) {
                    val v = row[x]
                    r[n] = lut[v and 0x3FF]; g[n] = lut[(v ushr 10) and 0x3FF]; b[n] = lut[(v ushr 20) and 0x3FF]
                    n++; x += step
                }
            }
            PixelLayout.RGBA_8888 -> {
                val row = iRow
                ints!!.position(y * (strideBytes ushr 2)); ints.get(row, 0, width)
                var x = 0
                while (x < width) {
                    val v = row[x]
                    r[n] = lut[v and 0xFF]; g[n] = lut[(v ushr 8) and 0xFF]; b[n] = lut[(v ushr 16) and 0xFF]
                    n++; x += step
                }
            }
            PixelLayout.RGBA_F16 -> {
                val row = sRow
                shorts!!.position(y * (strideBytes ushr 1)); shorts.get(row, 0, width * 4)
                var o = 0
                val end = width * 4
                val inc = step * 4
                while (o < end) {
                    r[n] = lut[row[o].toInt() and 0xFFFF]
                    g[n] = lut[row[o + 1].toInt() and 0xFFFF]
                    b[n] = lut[row[o + 2].toInt() and 0xFFFF]
                    n++; o += inc
                }
            }
        }
        if (t.kind == SourceKind.HLG) applyOotf(r, g, b, n)
        toP3(r, g, b, n)
        return n
    }

    /** Reads [count] neighbouring pixels of row [y] starting at column [x0]. */
    fun readSpan(y: Int, x0: Int, count: Int, r: FloatArray, g: FloatArray, b: FloatArray) {
        val lut = t.lut
        if (t.layout == PixelLayout.RGBA_F16) {
            val row = sRow
            shorts!!.position(y * (strideBytes ushr 1) + x0 * 4); shorts.get(row, 0, count * 4)
            for (i in 0 until count) {
                r[i] = lut[row[i * 4].toInt() and 0xFFFF]
                g[i] = lut[row[i * 4 + 1].toInt() and 0xFFFF]
                b[i] = lut[row[i * 4 + 2].toInt() and 0xFFFF]
            }
        } else {
            val row = iRow
            val shift = if (t.layout == PixelLayout.RGBA_1010102) 10 else 8
            val mask = (1 shl shift) - 1
            ints!!.position(y * (strideBytes ushr 2) + x0); ints.get(row, 0, count)
            for (i in 0 until count) {
                val v = row[i]
                r[i] = lut[v and mask]; g[i] = lut[(v ushr shift) and mask]; b[i] = lut[(v ushr (2 * shift)) and mask]
            }
        }
        if (t.kind == SourceKind.HLG) applyOotf(r, g, b, count)
        toP3(r, g, b, count)
    }

    private fun applyOotf(r: FloatArray, g: FloatArray, b: FloatArray, n: Int) {
        val ootf = SourceTransfer.OOTF
        val last = SourceTransfer.OOTF_N - 1
        for (i in 0 until n) {
            // Inputs are 0..1 and the weights add up to 1, so only rounding can leave the range.
            val ys = min(ColorMath.BT2020_KR * r[i] + ColorMath.BT2020_KG * g[i] + ColorMath.BT2020_KB * b[i], 1f)
            val f = ootf[(sqrt(ys) * last).toInt()]
            r[i] *= f; g[i] *= f; b[i] *= f
        }
    }

    private fun toP3(r: FloatArray, g: FloatArray, b: FloatArray, n: Int) {
        val m = t.toP3
        val m0 = m[0]; val m1 = m[1]; val m2 = m[2]
        val m3 = m[3]; val m4 = m[4]; val m5 = m[5]
        val m6 = m[6]; val m7 = m[7]; val m8 = m[8]
        for (i in 0 until n) {
            val x = r[i]; val y = g[i]; val z = b[i]
            r[i] = max(0f, m0 * x + m1 * y + m2 * z)
            g[i] = max(0f, m3 * x + m4 * y + m5 * z)
            b[i] = max(0f, m6 * x + m7 * y + m8 * z)
        }
    }
}

/** Luminance histogram used to find a robust highlight peak without sorting samples. */
internal class PeakHistogram(private val nominalPeak: Float) {
    val bins = IntArray(BINS)
    /** The same for the strongest of the three channels, which runs past [nominalPeak] for vivid colours. */
    val channelBins = IntArray(BINS)
    var total = 0

    fun add(r: FloatArray, g: FloatArray, b: FloatArray, n: Int) {
        val k = (BINS - 1) / sqrt(nominalPeak)
        val kc = (BINS - 1) / sqrt(nominalPeak * CHANNEL_RANGE)
        for (i in 0 until n) {
            val y = ColorMath.P3_KR * r[i] + ColorMath.P3_KG * g[i] + ColorMath.P3_KB * b[i]
            bins[min((sqrt(y) * k).toInt(), BINS - 1)]++
            channelBins[min((sqrt(max(r[i], max(g[i], b[i]))) * kc).toInt(), BINS - 1)]++
        }
        total += n
    }

    fun merge(o: PeakHistogram) {
        for (i in bins.indices) { bins[i] += o.bins[i]; channelBins[i] += o.channelBins[i] }
        total += o.total
    }

    /** Luminance below which [q] of the samples fall, clamped to 1..nominalPeak. */
    fun percentile(q: Float): Float = percentile(bins, q, nominalPeak)

    fun channelPercentile(q: Float): Float = percentile(channelBins, q, nominalPeak * CHANNEL_RANGE)

    private fun percentile(bins: IntArray, q: Float, top: Float): Float {
        if (total == 0) return 1f
        val target = min(total - 1, (total * q).toInt())
        var seen = 0
        for (i in bins.indices) {
            seen += bins[i]
            if (seen > target) {
                val s = (i + 0.5f) / (BINS - 1)
                return (s * s * top).coerceIn(1f, top)
            }
        }
        return top
    }

    private companion object {
        const val BINS = 32768
        const val CHANNEL_RANGE = 1.5f
    }
}

/** Tone curve, saturation and gain-map settings for one look at one measured peak. */
internal class LookPlan(
    private val transfer: SourceTransfer,
    val style: SdrStyle,
    /** Measured highlight peak relative to SDR white. 1 for SDR sources. */
    val peak: Float,
    makeGainmap: Boolean,
    hdrBoost: Boolean,
    /** The same peak for the strongest single channel. Vivid highlights need this much gain. */
    channelPeak: Float = peak,
    /** False when the gain map stores each colour separately and the SDR base can fade highlights to white. */
    brightnessMap: Boolean = true,
) {
    val syntheticBoost = transfer.kind == SourceKind.SDR && makeGainmap && hdrBoost
    val boostPeak = when (style) {
        SdrStyle.NATURAL -> 1.8f
        SdrStyle.PUNCHY -> 2.15f
        SdrStyle.VIVID -> 2.5f
        SdrStyle.BRIGHT -> 2.0f
    }
    val effectivePeak = if (syntheticBoost) boostPeak else peak
    val isHdr = makeGainmap && (peak > 1.05f || syntheticBoost)

    /**
     * Bright, vivid pixels do not fit in the SDR base at their brightness. With a gain map they are stored
     * darker at full saturation, and the gain map lifts them back, so HDR keeps the colour. Without one they
     * fade towards white, which keeps the brightness instead.
     */
    private val keepColour = isHdr && !syntheticBoost && brightnessMap

    /** Largest ratio the brightness gain map can hold. */
    val gainPeak = if (keepColour) max(peak, channelPeak) else effectivePeak

    private val exposure = style.exposure
    private val sat = style.saturation

    /** True when the tone curve is a straight line, so luminance passes through unchanged. */
    val identityTone = peak == 1f && exposure == 1f && style.contrast == 1f

    /** HDR luminance (0..peak, sqrt-spaced) to SDR luminance (0..1). */
    private val tone: FloatArray = run {
        val knee = style.knee
        val lMax = contrastFn(peak * exposure)
        FloatArray(TONE_N) { i ->
            val yh = (i / (TONE_N - 1f)).let { it * it } * peak
            val x = contrastFn(yh * exposure)
            if (lMax <= 1f) min(x, 1f) else if (x <= knee) x else {
                val u = (x - knee) / (1 - knee); val uMax = (lMax - knee) / (1 - knee)
                val v = u * (1 + u / (uMax * uMax)) / (1 + u)
                knee + (1 - knee) * min(v, 1f)
            }
        }
    }

    private fun contrastFn(x: Float) =
        if (x <= 0f) 0f else 0.18f * (x / 0.18f).toDouble().pow(style.contrast.toDouble()).toFloat()

    /** Gain ratio (1..effectivePeak, linear) to its 8-bit log2 encoding. */
    private val gainCode: ByteArray? = if (!isHdr) null else {
        val maxLog = ColorMath.log2(gainPeak)
        ByteArray(GAIN_N) { i ->
            val ratio = 1f + (gainPeak - 1f) * i / (GAIN_N - 1f)
            (ColorMath.log2(ratio) / maxLog * 255f).roundToInt().coerceIn(0, 255).toByte()
        }
    }
    private val gainScale = if (gainPeak > 1f) (GAIN_N - 1) / (gainPeak - 1f) else 0f

    /**
     * Renders [n] linear P3 pixels to packed RGBA_8888 at [out]`[outPos]`. When [sumH] is given, adds each
     * pixel's HDR and SDR luminance to the gain-map cell it belongs to.
     */
    fun renderRow(
        rs: FloatArray, gs: FloatArray, bs: FloatArray, n: Int,
        out: IntArray, outPos: Int,
        sumH: FloatArray?, sumS: FloatArray?, gainShift: Int,
    ) {
        val oetf = OETF
        val scale = (OETF_N - 1).toFloat()
        val tone = tone
        val toneLast = TONE_N - 1
        val invPeak = 1f / peak
        val sat = sat
        val identity = identityTone && sat == 1f
        val keepColour = keepColour
        for (x in 0 until n) {
            var r = rs[x]; var g = gs[x]; var b = bs[x]
            val yh = ColorMath.P3_KR * r + ColorMath.P3_KG * g + ColorMath.P3_KB * b
            var ys = 0f
            if (yh > 1e-7f) {
                if (identity && yh <= 1f) {
                    ys = yh
                } else {
                    val ti = sqrt(min(yh * invPeak, 1f)) * toneLast
                    val i0 = ti.toInt()
                    ys = if (i0 >= toneLast) tone[toneLast] else {
                        val a = tone[i0]
                        a + (tone[i0 + 1] - a) * (ti - i0)
                    }
                    val s = ys / yh
                    r *= s; g *= s; b *= s
                    if (sat != 1f) { r = ys + (r - ys) * sat; g = ys + (g - ys) * sat; b = ys + (b - ys) * sat }
                }
                var mx = max(r, max(g, b)); val mn = min(r, min(g, b))
                if (keepColour && mx > 1f) {
                    val k = 1f / mx
                    r *= k; g *= k; b *= k; ys *= k
                    mx = 1f
                }
                // Hue-preserving gamut fit toward the achromatic axis.
                if (mx > 1f || mn < 0f) {
                    var k = 1f
                    if (mx > 1f) k = min(k, (1f - ys) / (mx - ys))
                    if (mn < 0f) k = min(k, ys / (ys - mn))
                    r = ys + (r - ys) * k; g = ys + (g - ys) * k; b = ys + (b - ys) * k
                    r = min(max(r, 0f), 1f); g = min(max(g, 0f), 1f); b = min(max(b, 0f), 1f)
                }
            } else { r = 0f; g = 0f; b = 0f }
            // RGBA_8888 memory order is R,G,B,A, so as a little-endian int A<<24|B<<16|G<<8|R.
            out[outPos + x] = (0xFF shl 24) or
                ((oetf[(b * scale).toInt()].toInt() and 0xFF) shl 16) or
                ((oetf[(g * scale).toInt()].toInt() and 0xFF) shl 8) or
                (oetf[(r * scale).toInt()].toInt() and 0xFF)
            if (sumH != null) {
                val c = x shr gainShift
                sumH[c] += yh; sumS!![c] += ys
            }
        }
    }

    /** Styled HDR luminance for the full-colour gain map: the look's contrast without the SDR shoulder. */
    private val hdrTone: FloatArray? = if (transfer.kind == SourceKind.SDR || (exposure == 1f && style.contrast == 1f)) null else {
        val top = transfer.nominalPeak
        val white = contrastFn(exposure)
        FloatArray(TONE_N) { i ->
            val y = (i / (TONE_N - 1f)).let { it * it } * top
            // Above SDR white the look eases back, so the brightest light stays as bright as it was shot.
            if (y <= 1f) contrastFn(y * exposure)
            else (white * (top / white).toDouble().pow(ColorMath.log2(y) / ColorMath.log2(top).toDouble())).toFloat()
        }
    }

    /**
     * Splits [n] linear P3 pixels into the SDR base and the HDR picture the gain map should restore, both
     * linear. Results replace the inputs: the base in [rs], [gs], [bs] and the target in [tr], [tg], [tb].
     */
    fun split(rs: FloatArray, gs: FloatArray, bs: FloatArray, tr: FloatArray, tg: FloatArray, tb: FloatArray, n: Int) {
        val toneLast = TONE_N - 1
        val invPeak = 1f / peak
        val invNominal = 1f / transfer.nominalPeak
        val hdrSource = transfer.kind != SourceKind.SDR
        val lift = hdrTone
        for (x in 0 until n) {
            var r = rs[x]; var g = gs[x]; var b = bs[x]
            val yh = ColorMath.P3_KR * r + ColorMath.P3_KG * g + ColorMath.P3_KB * b
            if (yh <= 1e-7f) {
                rs[x] = 0f; gs[x] = 0f; bs[x] = 0f; tr[x] = 0f; tg[x] = 0f; tb[x] = 0f
                continue
            }
            if (hdrSource) {
                if (lift == null && sat == 1f) { tr[x] = r; tg[x] = g; tb[x] = b } else {
                    val y2 = if (lift == null) yh else interpolate(lift, sqrt(min(yh * invNominal, 1f)) * toneLast)
                    val k = y2 / yh * sat
                    val d = y2 * (1f - sat)
                    tr[x] = max(0f, r * k + d); tg[x] = max(0f, g * k + d); tb[x] = max(0f, b * k + d)
                }
            }
            val ys: Float
            if (identityTone && yh <= 1f) ys = yh else {
                ys = interpolate(tone, sqrt(min(yh * invPeak, 1f)) * toneLast)
                val s = ys / yh
                r *= s; g *= s; b *= s
            }
            if (sat != 1f) { r = ys + (r - ys) * sat; g = ys + (g - ys) * sat; b = ys + (b - ys) * sat }
            val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
            if (mx > 1f || mn < 0f) {
                var k = 1f
                if (mx > 1f) k = min(k, (1f - ys) / (mx - ys))
                if (mn < 0f) k = min(k, ys / (ys - mn))
                r = min(max(ys + (r - ys) * k, 0f), 1f)
                g = min(max(ys + (g - ys) * k, 0f), 1f)
                b = min(max(ys + (b - ys) * k, 0f), 1f)
            }
            rs[x] = r; gs[x] = g; bs[x] = b
            if (!hdrSource) {
                val k = if (syntheticBoost) boostAt(ys) else 1f
                tr[x] = r * k; tg[x] = g * k; tb[x] = b * k
            }
        }
    }

    private fun interpolate(lut: FloatArray, at: Float): Float {
        val i = at.toInt()
        if (i >= TONE_N - 1) return lut[TONE_N - 1]
        val a = lut[i]
        return a + (lut[i + 1] - a) * (at - i)
    }

    /** HDR boost for SDR photos: shadows and midtones stay at 1, highlights above 0.35 ramp smoothly up. */
    private fun boostAt(ys: Float): Float {
        val t = ((ys - 0.35f) / 0.65f).coerceIn(0f, 1f)
        return 1f + (boostPeak - 1f) * t * t
    }

    /** Encodes one gain-map cell from the summed luminances of its [count] pixels. */
    fun gainOf(sumH: Float, sumS: Float, count: Int): Byte {
        val ratio = if (syntheticBoost) {
            boostAt(sumS / count)
        } else {
            if (sumS > 1e-6f) (sumH / sumS).coerceIn(1f, gainPeak) else 1f
        }
        return gainCode!![((ratio - 1f) * gainScale + 0.5f).toInt()]
    }

    companion object {
        private const val TONE_N = 8192
        private const val OETF_N = 16384
        private const val GAIN_N = 16384
        private val OETF: ByteArray by lazy {
            ByteArray(OETF_N) { i ->
                (ColorMath.srgbOetf(i / (OETF_N - 1f)) * 255f).roundToInt().coerceIn(0, 255).toByte()
            }
        }
    }
}

/** Maps source pixels to their place after an EXIF orientation is baked in. */
internal object Orient {
    fun swapsAxes(orientation: Int) = orientation in 5..8

    /** Destination column of source (x, y) for a [w] x [h] source. */
    fun dx(o: Int, x: Int, y: Int, w: Int, h: Int): Int = when (o) {
        2, 3 -> w - 1 - x
        5, 8 -> y
        6, 7 -> h - 1 - y
        else -> x
    }

    /** Destination row of source (x, y) for a [w] x [h] source. */
    fun dy(o: Int, x: Int, y: Int, w: Int, h: Int): Int = when (o) {
        3, 4 -> h - 1 - y
        5, 6 -> x
        7, 8 -> w - 1 - x
        else -> y
    }
}
