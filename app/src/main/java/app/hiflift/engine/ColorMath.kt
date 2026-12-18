package app.hiflift.engine

import android.graphics.ColorSpace
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow

/** Transfer functions and gamut matrices used by the HDR pipeline. All "relative" values: 1.0 = SDR diffuse white. */
object ColorMath {
    /** BT.2408 reference/diffuse white for HDR, in nits. */
    const val REFERENCE_WHITE_NITS = 203f

    /** HLG nominal peak (BT.2100 reference display). */
    const val HLG_PEAK_NITS = 1000f

    // --- HLG (BT.2100) ---
    private const val HLG_A = 0.17883277f
    private const val HLG_B = 0.28466892f
    private const val HLG_C = 0.55991073f

    /** HLG signal (0..1) -> normalized scene-linear light (0..1). */
    fun hlgInverseOetf(e: Float): Float =
        if (e <= 0.5f) e * e / 3f else ((exp(((e - HLG_C) / HLG_A).toDouble()).toFloat() + HLG_B) / 12f)

    // --- PQ (ST 2084) ---
    fun pqEotfNits(e: Float): Float {
        val m1 = 0.1593017578125; val m2 = 78.84375; val c1 = 0.8359375; val c2 = 18.8515625; val c3 = 18.6875
        val ep = e.toDouble().coerceIn(0.0, 1.0).pow(1 / m2)
        return (10000.0 * (max(ep - c1, 0.0) / (c2 - c3 * ep)).pow(1 / m1)).toFloat()
    }

    // --- sRGB ---
    fun srgbEotf(v: Float): Float = if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()
    fun srgbOetf(l: Float): Float = if (l <= 0.0031308f) l * 12.92f else (1.055 * l.toDouble().pow(1 / 2.4) - 0.055).toFloat()

    /** Display-P3 luminance weights (Y row of the P3-D65 -> XYZ matrix). */
    const val P3_KR = 0.2289746f
    const val P3_KG = 0.6917385f
    const val P3_KB = 0.0792869f

    /** BT.2020 luminance weights. */
    const val BT2020_KR = 0.2627f
    const val BT2020_KG = 0.6780f
    const val BT2020_KB = 0.0593f

    val DISPLAY_P3: ColorSpace.Rgb get() = ColorSpace.get(ColorSpace.Named.DISPLAY_P3) as ColorSpace.Rgb

    /** 3x3 row-major matrix converting linear RGB in [from] primaries to linear Display-P3. */
    fun matrixToP3(from: ColorSpace.Rgb): FloatArray {
        val p3 = DISPLAY_P3
        // Both transforms are to/from XYZ D50 (Android adapts with Bradford), so this is a proper gamut map.
        val toXyz = from.transform           // column-major 3x3
        val fromXyz = p3.inverseTransform    // column-major 3x3
        val out = FloatArray(9)
        for (r in 0 until 3) for (c in 0 until 3) {
            var s = 0f
            for (k in 0 until 3) s += fromXyz[k * 3 + r] * toXyz[c * 3 + k]
            out[r * 3 + c] = s
        }
        return out
    }

    fun log2(x: Float): Float = (ln(x.toDouble()) / ln(2.0)).toFloat()
}

/** How the image (or SDR base for HDR files) is tone-mapped and coloured. */
enum class SdrStyle(val label: String, val description: String) {
    NATURAL("Natural", "Faithful to Sony's camera rendering"),
    PUNCHY("Punchy", "Deeper darks, brighter highlights, richer colour"),
    VIVID("Vivid", "Bold S-curve contrast and strong colour pop"),
    BRIGHT("Bright", "Lifted exposure, soft highlights");

    /** Parameters: exposure multiplier, log-contrast (S-curve around 18% grey), shoulder knee, saturation. */
    internal val exposure: Float get() = when (this) { NATURAL -> 1.0f; PUNCHY -> 1.06f; VIVID -> 1.10f; BRIGHT -> 1.30f }
    internal val contrast: Float get() = when (this) { NATURAL -> 1.0f; PUNCHY -> 1.20f; VIVID -> 1.32f; BRIGHT -> 0.95f }
    internal val knee: Float get() = when (this) { NATURAL -> 0.65f; PUNCHY -> 0.62f; VIVID -> 0.58f; BRIGHT -> 0.50f }
    internal val saturation: Float get() = when (this) { NATURAL -> 1.0f; PUNCHY -> 1.16f; VIVID -> 1.28f; BRIGHT -> 1.05f }
}
