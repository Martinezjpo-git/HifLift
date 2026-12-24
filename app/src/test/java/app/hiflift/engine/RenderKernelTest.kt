package app.hiflift.engine

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RenderKernelTest {
    private val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

    private fun image(w: Int, h: Int, layout: PixelLayout, pixel: (Int, Int) -> Int): PixelImage {
        val buf = PixelPool.acquire(w * h * 4)
        val ints = buf.view(w * h * 4).asIntBuffer()
        for (y in 0 until h) for (x in 0 until w) ints.put(y * w + x, pixel(x, y))
        return PixelImage(buf, w, h, w * 4, layout)
    }

    private fun pixels(img: PixelImage) =
        IntArray(img.width * img.height).also { img.buffer.view(img.stride * img.height).asIntBuffer().get(it) }

    private fun rgb8(r: Int, g: Int, b: Int) = (0xFF shl 24) or (b shl 16) or (g shl 8) or r

    @Test
    fun naturalLookLeavesDisplayP3PixelsUnchanged() = runBlocking {
        val src = image(97, 61, PixelLayout.RGBA_8888) { x, y -> rgb8((x * 7) and 255, (y * 5) and 255, (x * y) and 255) }
        val transfer = SourceTransfer(SourceKind.SDR, PixelLayout.RGBA_8888, identity, ColorMath::srgbEotf)
        val plan = LookPlan(transfer, SdrStyle.NATURAL, peak = 1f, makeGainmap = false, hdrBoost = false)
        val out = HdrRenderer.render(src, transfer, plan, orientation = 1, gainShift = 1)
        assertArrayEquals(pixels(src), pixels(out.base))
        assertEquals(1f, out.headroom, 0f)
    }

    @Test
    fun everyOrientationPutsPixelsWhereExifSays() = runBlocking {
        val w = 70; val h = 37 // more than one block of rows, and an odd height
        val src = image(w, h, PixelLayout.RGBA_8888) { x, y -> rgb8(x * 3, y * 6, 0) }
        val transfer = SourceTransfer(SourceKind.SDR, PixelLayout.RGBA_8888, identity, ColorMath::srgbEotf)
        val plan = LookPlan(transfer, SdrStyle.NATURAL, 1f, makeGainmap = false, hdrBoost = false)
        val original = pixels(src)
        for (o in 1..8) {
            val out = HdrRenderer.render(src, transfer, plan, o, gainShift = 1)
            val got = pixels(out.base)
            assertEquals(if (o >= 5) h else w, out.base.width)
            for (y in 0 until h) for (x in 0 until w) {
                val at = Orient.dy(o, x, y, w, h) * out.base.width + Orient.dx(o, x, y, w, h)
                assertEquals("orientation $o at $x,$y", original[y * w + x], got[at])
            }
            out.release()
        }
        // Orientation 6: the photo is turned 90 degrees clockwise, so the top-left corner ends up top-right.
        assertEquals(h - 1, Orient.dx(6, 0, 0, w, h))
        assertEquals(0, Orient.dy(6, 0, 0, w, h))
    }

    @Test
    fun boostLiftsHighlightsAndLeavesShadowsAlone() = runBlocking {
        // Left half dark, right half white. Odd size: edge cells hold fewer pixels but must encode the same gain.
        val src = image(33, 17, PixelLayout.RGBA_8888) { x, _ -> if (x < 16) rgb8(40, 40, 40) else rgb8(255, 255, 255) }
        val transfer = SourceTransfer(SourceKind.SDR, PixelLayout.RGBA_8888, identity, ColorMath::srgbEotf)
        val plan = LookPlan(transfer, SdrStyle.NATURAL, 1f, makeGainmap = true, hdrBoost = true)
        val out = HdrRenderer.render(src, transfer, plan, 1, gainShift = 1)
        val gain = out.gain
        assertNotNull(gain)
        assertEquals(17, gain!!.width)
        assertEquals(9, gain.height)
        for (y in 0 until 9) for (x in 0 until 17) {
            assertEquals("cell $x,$y", if (x < 8) 0 else 255, gain.data[y * 17 + x].toInt() and 255)
        }
        assertEquals(1.8f, out.headroom, 0f)
    }

    @Test
    fun hlgHighlightsSurviveInTheGainMap() = runBlocking {
        fun hlg(v: Int) = (3 shl 30) or (v shl 20) or (v shl 10) or v
        val src = image(64, 64, PixelLayout.RGBA_1010102) { x, _ -> if (x < 32) hlg(400) else hlg(1000) }
        val transfer = SourceTransfer(SourceKind.HLG, PixelLayout.RGBA_1010102, identity, ColorMath::srgbEotf)
        val peak = HdrRenderer.measurePeak(src, transfer)
        assertTrue("peak $peak", peak > 3f && peak < SourceTransfer.HLG_SCALE)
        val plan = LookPlan(transfer, SdrStyle.NATURAL, peak, makeGainmap = true, hdrBoost = false)
        val out = HdrRenderer.render(src, transfer, plan, 1, gainShift = 2)
        assertEquals(16, out.gain!!.width)
        assertTrue((out.gain!!.data[0].toInt() and 255) < 30)
        assertTrue((out.gain!!.data[15].toInt() and 255) > 230)
    }

    /** A brightness gain map scales all channels alike, so the base has to carry the full colour. */
    @Test
    fun vividHighlightsKeepTheirColourInHdr() = runBlocking {
        val src = image(64, 64, PixelLayout.RGBA_1010102) { x, _ ->
            if (x < 32) (3 shl 30) or (560 shl 20) or (560 shl 10) or 960 else (3 shl 30) or (960 shl 20) or (960 shl 10) or 960
        }
        val transfer = SourceTransfer(SourceKind.HLG, PixelLayout.RGBA_1010102, identity, ColorMath::srgbEotf)
        val peaks = HdrRenderer.measurePeaks(src, transfer)
        val plan = LookPlan(transfer, SdrStyle.NATURAL, peaks.luminance, true, false, peaks.channel)
        val out = HdrRenderer.render(src, transfer, plan, 1, gainShift = 2)
        val r = FloatArray(64); val g = FloatArray(64); val b = FloatArray(64)
        RowReader(transfer, src.buffer.view(src.stride * 64), src.stride, 64).read(8, r, g, b)
        val p = pixels(out.base)[8 * 64 + 8]
        val gain = Math.pow(out.gainPeak.toDouble(), (out.gain!!.data[2 * 16 + 2].toInt() and 255) / 255.0).toFloat()
        assertTrue("needs HDR", r[8] > 2f)
        assertEquals(1f, ColorMath.srgbEotf((p and 255) / 255f) * gain / r[8], 0.04f)
        assertEquals(1f, ColorMath.srgbEotf((p shr 8 and 255) / 255f) * gain / g[8], 0.04f)
    }

    @Test
    fun halfFloatsDecode() {
        assertEquals(0f, SourceTransfer.halfToFloat(0), 0f)
        assertEquals(1f, SourceTransfer.halfToFloat(0x3C00), 0f)
        assertEquals(-2f, SourceTransfer.halfToFloat(0xC000), 0f)
        assertEquals(0.5f, SourceTransfer.halfToFloat(0x3800), 0f)
        assertTrue(SourceTransfer.halfToFloat(0x7E00).isNaN())
    }

    @Test
    fun downscaleAveragesCells() = runBlocking {
        val src = image(9, 6, PixelLayout.RGBA_8888) { x, _ -> if (x % 2 == 0) rgb8(0, 0, 0) else rgb8(255, 255, 255) }
        val out = Downscale.box(src, 2)
        assertEquals(4, out.width)
        assertEquals(3, out.height)
        for (p in pixels(out)) assertEquals(512.0, (p and 0x3FF).toDouble(), 1.0)
    }

    @Test
    fun greyBecomesNeutralChromaAndEdgesRepeat() {
        val src = image(500, 10, PixelLayout.RGBA_8888) { x, y -> if (x == 499 || y == 9) rgb8(200, 200, 200) else rgb8(100, 100, 100) }
        val tile = ByteArray(HEIC_TILE * HEIC_TILE * 3 / 2)
        YuvTiler(src, Nclx(12, 13, 1, true), tenBit = false).fill(0, 0, tile)
        fun y(x: Int, y: Int) = tile[y * HEIC_TILE + x].toInt() and 255
        assertEquals(100.0, y(10, 3).toDouble(), 1.0)
        assertEquals(200.0, y(511, 3).toDouble(), 1.0)
        assertEquals(200.0, y(10, 511).toDouble(), 1.0)
        for (i in HEIC_TILE * HEIC_TILE until tile.size) assertEquals(128.0, (tile[i].toInt() and 255).toDouble(), 1.0)
    }
}
