package app.hiflift.engine

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.Gainmap
import android.util.Half
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** How the source pixels are encoded, resolved from the decoded Bitmap's colour space and the file's nclx box. */
enum class SourceKind { HLG, PQ, SDR }

class RenderResult(
    /** 8-bit Display-P3 SDR base. Has a [Gainmap] attached when [isHdr]. */
    val base: Bitmap,
    val isHdr: Boolean,
    /** HDR headroom (peak / SDR white), 1.0 for SDR. */
    val headroom: Float,
    val sourceKind: SourceKind,
)

/**
 * Turns a decoded HIF bitmap into an Ultra HDR image: an SDR base rendered with the chosen
 * [SdrStyle] plus a single-channel gain map that restores the original HLG highlights on HDR screens.
 * Orientation is baked into the pixels (EXIF orientation should then be written as 1).
 */
object HdrRenderer {

    fun classify(src: Bitmap, nclx: Nclx?): Pair<SourceKind, ColorSpace.Rgb> {
        val cs = src.colorSpace as? ColorSpace.Rgb
        val hlg = ColorSpace.get(ColorSpace.Named.BT2020_HLG)
        val pq = ColorSpace.get(ColorSpace.Named.BT2020_PQ)
        val bt2020 = ColorSpace.get(ColorSpace.Named.BT2020) as ColorSpace.Rgb
        return when {
            cs == hlg -> SourceKind.HLG to bt2020
            cs == pq -> SourceKind.PQ to bt2020
            // Decoder left the bitmap untagged/sRGB but the file says HLG/PQ: trust the file.
            (cs == null || cs == ColorSpace.get(ColorSpace.Named.SRGB)) && nclx?.isHlg == true -> SourceKind.HLG to bt2020
            (cs == null || cs == ColorSpace.get(ColorSpace.Named.SRGB)) && nclx?.isPq == true -> SourceKind.PQ to bt2020
            else -> SourceKind.SDR to (cs ?: ColorSpace.get(ColorSpace.Named.SRGB) as ColorSpace.Rgb)
        }
    }

    suspend fun render(
        src: Bitmap,
        nclx: Nclx?,
        style: SdrStyle,
        orientation: Int,
        makeGainmap: Boolean,
        hdrBoost: Boolean = false,
    ): RenderResult = withContext(Dispatchers.Default) {
        val (kind, primaries) = classify(src, nclx)
        val w = src.width; val h = src.height
        val config = src.config
        val stride = src.rowBytes
        val srcBuf = ByteBuffer.allocateDirect(stride * h).order(ByteOrder.nativeOrder())
        src.copyPixelsToBuffer(srcBuf)
        srcBuf.rewind()

        // ---- Code value -> linear LUT (relative to SDR white for PQ/SDR, scene-linear for HLG) ----
        val levels = when (config) {
            Bitmap.Config.RGBA_1010102 -> 1024
            Bitmap.Config.RGBA_F16 -> 65536
            Bitmap.Config.ARGB_8888 -> 256
            else -> throw IllegalArgumentException("Unsupported decoded bitmap config $config")
        }
        val eotf = primaries.eotf
        val lut = FloatArray(levels) { code ->
            val v = when (config) {
                Bitmap.Config.RGBA_F16 -> Half.toFloat(code.toShort())
                else -> code / (levels - 1f)
            }
            if (v.isNaN()) 0f else when (kind) {
                SourceKind.HLG -> ColorMath.hlgInverseOetf(v.coerceIn(0f, 1f))
                SourceKind.PQ -> ColorMath.pqEotfNits(v) / ColorMath.REFERENCE_WHITE_NITS
                SourceKind.SDR -> if (v <= 1f && v >= 0f) eotf.applyAsDouble(v.toDouble()).toFloat()
                else (if (v < 0) 0f else eotf.applyAsDouble(1.0).toFloat() * v) // extended range: keep linear-ish
            }
        }
        // HLG OOTF (gamma 1.2 @ 1000 nit) LUT over scene luminance, sqrt-spaced.
        val ootfN = 4096
        val hlgScale = ColorMath.HLG_PEAK_NITS / ColorMath.REFERENCE_WHITE_NITS
        val ootf = FloatArray(ootfN) { i -> val ys = (i / (ootfN - 1f)).let { it * it }; hlgScale * ys.toDouble().pow(0.2).toFloat() }

        val m = ColorMath.matrixToP3(primaries)

        // Reads pixel i into out[0..2] as linear Display-P3 relative to SDR white.
        val intView = srcBuf.asIntBuffer()
        val shortView = srcBuf.asShortBuffer()
        fun readPixel(x: Int, y: Int, out: FloatArray) {
            var r: Float; var g: Float; var b: Float
            when (config) {
                Bitmap.Config.RGBA_1010102 -> {
                    val v = intView.get(y * (stride / 4) + x)
                    r = lut[v and 0x3FF]; g = lut[(v shr 10) and 0x3FF]; b = lut[(v shr 20) and 0x3FF]
                }
                Bitmap.Config.RGBA_F16 -> {
                    val o = y * (stride / 2) + x * 4
                    r = lut[shortView.get(o).toInt() and 0xFFFF]; g = lut[shortView.get(o + 1).toInt() and 0xFFFF]; b = lut[shortView.get(o + 2).toInt() and 0xFFFF]
                }
                else -> {
                    val o = y * stride + x * 4
                    r = lut[srcBuf.get(o).toInt() and 0xFF]; g = lut[srcBuf.get(o + 1).toInt() and 0xFF]; b = lut[srcBuf.get(o + 2).toInt() and 0xFF]
                }
            }
            if (kind == SourceKind.HLG) {
                val ys = (ColorMath.BT2020_KR * r + ColorMath.BT2020_KG * g + ColorMath.BT2020_KB * b).coerceIn(0f, 1f)
                val f = ootf[(sqrt(ys) * (ootfN - 1)).toInt()]
                r *= f; g *= f; b *= f
            }
            out[0] = max(0f, m[0] * r + m[1] * g + m[2] * b)
            out[1] = max(0f, m[3] * r + m[4] * g + m[5] * b)
            out[2] = max(0f, m[6] * r + m[7] * g + m[8] * b)
        }

        // ---- Pass 1: robust peak (99.9th percentile of luminance on a subsample) ----
        val nominalPeak = when (kind) {
            SourceKind.HLG -> hlgScale
            SourceKind.PQ -> 10000f / ColorMath.REFERENCE_WHITE_NITS
            SourceKind.SDR -> 1f
        }
        val peak = if (kind == SourceKind.SDR) 1f else {
            val step = max(1, minOf(w, h) / 600)
            val samples = FloatArray(((w + step - 1) / step) * ((h + step - 1) / step))
            var n = 0
            val px = FloatArray(3)
            var y = 0
            while (y < h) { var x = 0
                while (x < w) { readPixel(x, y, px); samples[n++] = ColorMath.P3_KR * px[0] + ColorMath.P3_KG * px[1] + ColorMath.P3_KB * px[2]; x += step }
                y += step }
            samples.sort(0, n)
            samples[min(n - 1, (n * 0.999f).toInt())].coerceIn(1f, nominalPeak)
        }
        val syntheticBoost = kind == SourceKind.SDR && makeGainmap && hdrBoost
        val boostPeak = when (style) {
            SdrStyle.NATURAL -> 1.8f
            SdrStyle.PUNCHY -> 2.15f
            SdrStyle.VIVID -> 2.5f
            SdrStyle.BRIGHT -> 2.0f
        }
        val effectivePeak = if (syntheticBoost) boostPeak else peak
        val isHdr = makeGainmap && (peak > 1.05f || syntheticBoost)

        // ---- Tone curve LUT: HDR luminance (0..peak, sqrt-spaced) -> SDR luminance (0..1) ----
        val toneN = 8192
        val exposure = style.exposure; val contrast = style.contrast; val knee = style.knee
        fun contrastFn(x: Float) = if (x <= 0f) 0f else 0.18f * (x / 0.18f).toDouble().pow(contrast.toDouble()).toFloat()
        val lMax = contrastFn(peak * exposure)
        val tone = FloatArray(toneN) { i ->
            val yh = (i / (toneN - 1f)).let { it * it } * peak
            val x = contrastFn(yh * exposure)
            if (lMax <= 1f) min(x, 1f) else if (x <= knee) x else {
                val u = (x - knee) / (1 - knee); val uMax = (lMax - knee) / (1 - knee)
                val v = u * (1 + u / (uMax * uMax)) / (1 + u)
                knee + (1 - knee) * min(v, 1f)
            }
        }
        val oetfN = 16384
        val oetf = IntArray(oetfN) { i -> (ColorMath.srgbOetf(i / (oetfN - 1f)) * 255f).roundToInt().coerceIn(0, 255) }
        val sat = style.saturation

        // ---- Output geometry (orientation baked in) ----
        val swap = orientation in 5..8
        val ow = if (swap) h else w; val oh = if (swap) w else h
        val gw = (w + 1) / 2; val gh = (h + 1) / 2
        val ogw = if (swap) gh else gw; val ogh = if (swap) gw else gh

        val base = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888, false, ColorMath.DISPLAY_P3)
        val outStride = base.rowBytes / 4
        val outBuf = ByteBuffer.allocateDirect(base.rowBytes * oh).order(ByteOrder.nativeOrder())
        val outInts = outBuf.asIntBuffer()

        val gain = if (isHdr) Bitmap.createBitmap(ogw, ogh, Bitmap.Config.ALPHA_8) else null
        val gStride = gain?.rowBytes ?: 0
        val gBuf = gain?.let { ByteBuffer.allocateDirect(it.rowBytes * ogh) }
        val maxLog = if (isHdr) ColorMath.log2(effectivePeak) else 1f

        /** Linear destination index of source (x, y) after applying EXIF [orientation]. */
        fun destIndex(x: Int, y: Int, sw: Int, sh: Int, stride: Int): Int = when (orientation) {
            2 -> y * stride + (sw - 1 - x)
            3 -> (sh - 1 - y) * stride + (sw - 1 - x)
            4 -> (sh - 1 - y) * stride + x
            5 -> x * stride + y
            6 -> x * stride + (sh - 1 - y)
            7 -> (sw - 1 - x) * stride + (sh - 1 - y)
            8 -> (sw - 1 - x) * stride + y
            else -> y * stride + x
        }

        // ---- Pass 2: parallel bands of row pairs ----
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
        val pairsTotal = (h + 1) / 2
        val pairsPerBand = (pairsTotal + threads - 1) / threads
        coroutineScope {
            (0 until threads).map { t ->
                async {
                    val px = FloatArray(3)
                    val sumH = FloatArray(gw); val sumS = FloatArray(gw)
                    val p0 = t * pairsPerBand; val p1 = min(pairsTotal, p0 + pairsPerBand)
                    for (pair in p0 until p1) {
                        if (isHdr) { sumH.fill(0f); sumS.fill(0f) }
                        for (y in pair * 2 until min(h, pair * 2 + 2)) {
                            for (x in 0 until w) {
                                readPixel(x, y, px)
                                var r = px[0]; var g = px[1]; var b = px[2]
                                val yh = ColorMath.P3_KR * r + ColorMath.P3_KG * g + ColorMath.P3_KB * b
                                val ys: Float
                                if (yh > 1e-7f) {
                                    val ti = sqrt(min(yh / peak, 1f)) * (toneN - 1)
                                    val i0 = ti.toInt(); val fr = ti - i0
                                    ys = if (i0 >= toneN - 1) tone[toneN - 1] else tone[i0] + (tone[i0 + 1] - tone[i0]) * fr
                                    val s = ys / yh
                                    r *= s; g *= s; b *= s
                                    if (sat != 1f) { r = ys + (r - ys) * sat; g = ys + (g - ys) * sat; b = ys + (b - ys) * sat }
                                    // Hue-preserving gamut fit toward the achromatic axis.
                                    val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
                                    var k = 1f
                                    if (mx > 1f) k = min(k, (1f - ys) / (mx - ys))
                                    if (mn < 0f) k = min(k, ys / (ys - mn))
                                    if (k < 1f) { r = ys + (r - ys) * k; g = ys + (g - ys) * k; b = ys + (b - ys) * k }
                                } else { ys = 0f; r = 0f; g = 0f; b = 0f }
                                val ri = oetf[(r.coerceIn(0f, 1f) * (oetfN - 1)).toInt()]
                                val gi = oetf[(g.coerceIn(0f, 1f) * (oetfN - 1)).toInt()]
                                val bi = oetf[(b.coerceIn(0f, 1f) * (oetfN - 1)).toInt()]
                                // ARGB_8888 memory order is R,G,B,A -> little-endian int A<<24|B<<16|G<<8|R
                                outInts.put(destIndex(x, y, w, h, outStride),
                                    (0xFF shl 24) or (bi shl 16) or (gi shl 8) or ri)
                                if (isHdr) { sumH[x shr 1] += yh; sumS[x shr 1] += ys }
                            }
                        }
                        if (isHdr) {
                            for (gx in 0 until gw) {
                                val ratio = if (syntheticBoost) {
                                    // Smooth highlight-only lift: shadows/midtones stay anchored (1.0),
                                    // bright highlights (> 0.35 linear) ramp up smoothly into HDR headroom.
                                    val yAvg = (sumS[gx] * 0.25f).coerceIn(0f, 1f)
                                    val t = ((yAvg - 0.35f) / 0.65f).coerceIn(0f, 1f)
                                    1f + (boostPeak - 1f) * t * t
                                } else {
                                    val sh = sumH[gx]; val ss = sumS[gx]
                                    if (ss > 1e-6f) (sh / ss).coerceIn(1f, peak) else 1f
                                }
                                val q = (ColorMath.log2(ratio) / maxLog * 255f).roundToInt().coerceIn(0, 255)
                                gBuf!!.put(destIndex(gx, pair, gw, gh, gStride), q.toByte())
                            }
                        }
                    }
                }
            }.awaitAll()
        }

        outBuf.rewind(); base.copyPixelsFromBuffer(outBuf)
        if (gain != null && gBuf != null) {
            gBuf.rewind(); gain.copyPixelsFromBuffer(gBuf)
            val gm = Gainmap(gain)
            gm.setRatioMin(1f, 1f, 1f)
            gm.setRatioMax(effectivePeak, effectivePeak, effectivePeak)
            gm.setGamma(1f, 1f, 1f)
            gm.setEpsilonSdr(0f, 0f, 0f)
            gm.setEpsilonHdr(0f, 0f, 0f)
            gm.minDisplayRatioForHdrTransition = 1f
            gm.displayRatioForFullHdr = effectivePeak
            base.gainmap = gm
        }
        RenderResult(base, isHdr, if (isHdr) effectivePeak else 1f, kind)
    }
}
