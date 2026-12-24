package app.hiflift.engine

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.sin

class MaxQualityJpegTest {
    private val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

    private fun hlgPhoto(w: Int, h: Int): PixelImage {
        val buf = PixelPool.acquire(w * h * 4)
        val ints = buf.view(w * h * 4).asIntBuffer()
        for (y in 0 until h) for (x in 0 until w) {
            val r = 1023 * x / w; val g = 700 * y / h; val b = if (x > w / 2) 60 else 500
            ints.put(y * w + x, (3 shl 30) or (b shl 20) or (g shl 10) or r)
        }
        return PixelImage(buf, w, h, w * 4, PixelLayout.RGBA_1010102)
    }

    private fun encode(orientation: Int = 1, colour: Boolean = true, exif: ByteArray? = null): ByteArray = runBlocking {
        val src = hlgPhoto(203, 77)
        val transfer = SourceTransfer(SourceKind.HLG, PixelLayout.RGBA_1010102, identity, ColorMath::srgbEotf)
        val plan = LookPlan(transfer, SdrStyle.NATURAL, HdrRenderer.measurePeak(src, transfer), makeGainmap = true, hdrBoost = false)
        MaxQualityJpeg.encode(src, transfer, plan, orientation, 98, colour, exif)
    }

    /** Marker segments up to the start of scan, as (marker, payload start, payload size). */
    private fun segments(d: ByteArray, from: Int = 0): List<Triple<Int, Int, Int>> {
        val out = ArrayList<Triple<Int, Int, Int>>()
        var p = from + 2
        while (true) {
            assertEquals(0xFF, d[p].toInt() and 255)
            val marker = d[p + 1].toInt() and 255
            val len = ((d[p + 2].toInt() and 255) shl 8) or (d[p + 3].toInt() and 255)
            out += Triple(marker, p + 4, len - 2)
            if (marker == 0xDA) return out
            p += 2 + len
        }
    }

    @Test
    fun fileLayoutPointsAtTheGainMap() {
        val d = encode()
        val text = String(d, Charsets.ISO_8859_1)
        val mpf = segments(d).first { it.first == 0xE2 && text.startsWith("MPF", it.second) }.second + 4
        val b = ByteBuffer.wrap(d)
        val primarySize = b.getInt(mpf + 50 + 4)
        val gainSize = b.getInt(mpf + 66 + 4)
        val gainAt = mpf + b.getInt(mpf + 66 + 8)
        assertEquals(primarySize, gainAt)
        assertEquals(d.size, gainAt + gainSize)
        assertEquals(0xFFD8.toShort(), b.getShort(gainAt))
        assertEquals(0xFFD9.toShort(), b.getShort(gainAt - 2))
        assertEquals(0xFFD9.toShort(), b.getShort(d.size - 2))
        assertTrue(text.contains("Item:Length=\"$gainSize\""))
        // Same size as the photo, three channels, no colour subsampling in either image.
        for (at in listOf(0, gainAt)) {
            val sof = segments(d, at).first { it.first == 0xC0 }.second
            assertEquals(77, b.getShort(sof + 1).toInt())
            assertEquals(203, b.getShort(sof + 3).toInt())
            assertEquals(3, d[sof + 5].toInt())
            for (c in 0..2) assertEquals(0x11, d[sof + 7 + c * 3].toInt())
        }
    }

    @Test
    fun rotatedPhotosSwapTheirSides() {
        val d = encode(orientation = 6, colour = false)
        val sof = segments(d).first { it.first == 0xC0 }.second
        assertEquals(203, ByteBuffer.wrap(d).getShort(sof + 1).toInt())
        assertEquals(77, ByteBuffer.wrap(d).getShort(sof + 3).toInt())
    }

    @Test
    fun transformComesBackClosely() {
        val coder = PlaneCoder(Jpeg.quantTable(98, chroma = false))
        val original = FloatArray(64) { 90f * sin(it * 0.37f) + (it % 7) * 3f - 9f }
        val block = original.copyOf()
        coder.transform(block)
        coder.decoded(block)
        for (i in 0 until 64) assertTrue("sample $i: ${original[i]} ${block[i]}", abs(original[i] - block[i]) < 3f)
    }

    @Test
    fun looksKeepTheBrightestLightAsShot() {
        val transfer = SourceTransfer(SourceKind.HLG, PixelLayout.RGBA_1010102, identity, ColorMath::srgbEotf)
        for (style in SdrStyle.entries) {
            val plan = LookPlan(transfer, style, SourceTransfer.HLG_SCALE, makeGainmap = true, hdrBoost = false)
            val levels = FloatArray(400) { SourceTransfer.HLG_SCALE * (it + 1) / 400 }
            val p = Array(6) { levels.copyOf() }
            plan.split(p[0], p[1], p[2], p[3], p[4], p[5], levels.size)
            assertEquals("$style", SourceTransfer.HLG_SCALE, p[3].last(), 0.02f)
            for (i in 1 until levels.size) assertTrue("$style falls at ${levels[i]}", p[3][i] >= p[3][i - 1])
        }
    }

    @Test
    fun huffmanCodesAreValid() {
        val counts = SymbolCounts()
        for (i in 0..200) counts.ac[i] += 1 shl (i % 25) // skewed enough to need the 16-bit limit
        val t = HuffmanTable(counts.ac)
        var space = 0.0
        for (len in 1..16) space += t.lengths[len] / (1 shl len).toDouble()
        assertTrue("codes overlap: $space", space < 1.0)
        assertEquals(t.symbols.size, t.lengths.sum())
        assertTrue((0..255).all { counts.ac[it] == 0 || t.size[it] in 1..16 })
    }

    @Test
    fun fastLogIsCloseEnough() {
        var v = 0.0005f
        while (v < 60f) {
            assertEquals(ColorMath.log2(v), MaxQualityJpeg.fastLog2(v), 0.0006f)
            v *= 1.013f
        }
    }

    @Test
    fun oversizedExifLosesOnlyMakerNotes() {
        // II, IFD0: Model, ExifIFD. Exif: ISO, MakerNote (70 000 bytes), DateTimeOriginal.
        val b = ByteBuffer.allocate(70_400).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        fun entry(at: Int, tag: Int, type: Int, count: Int, value: Int) {
            b.putShort(at, tag.toShort()); b.putShort(at + 2, type.toShort()); b.putInt(at + 4, count); b.putInt(at + 8, value)
        }
        b.put(0, 'I'.code.toByte()); b.put(1, 'I'.code.toByte()); b.putShort(2, 42); b.putInt(4, 8)
        b.putShort(8, 2); entry(10, 0x0110, 2, 9, 100); entry(22, 0x8769, 4, 1, 120)
        "ILCE-7CM2".forEachIndexed { i, c -> b.put(100 + i, c.code.toByte()) }
        b.putShort(120, 3); entry(122, 0x8827, 3, 1, 400); entry(134, 0x927C, 7, 70_000, 300); entry(146, 0x9003, 2, 20, 200)
        "2026:12:24 09:30:00\u0000".forEachIndexed { i, c -> b.put(200 + i, c.code.toByte()) }

        val small = Exif(b.array()).fitting(65_520)!!
        assertTrue(small.size < 400)
        val back = Exif(small)
        assertEquals("ILCE-7CM2", back.model)
        assertEquals(400L, back.iso)
        assertEquals("2026:12:24 09:30:00", back.dateTimeOriginal)
        assertArrayEquals(small, Exif(small).fitting(65_520))
        assertNull(Exif(b.array()).fitting(20))
    }
}
