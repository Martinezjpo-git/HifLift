package app.hiflift.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class ContainerTest {
    private fun grid(w: Int, h: Int, fill: Int): EncodedGrid {
        val cols = (w + 511) / 512; val rows = (h + 511) / 512
        val sps = ByteArray(24) { it.toByte() }
        return EncodedGrid(w, h, rows, cols, byteArrayOf(64, 1), sps, byteArrayOf(68, 1), List(rows * cols) { ByteArray(20 + it) { fill.toByte() } })
    }

    @Test
    fun ultraHdrFileReadsBack() {
        val exif = byteArrayOf('I'.code.toByte(), 'I'.code.toByte(), 42, 0, 8, 0, 0, 0, 0, 0)
        val bytes = HeifGridWriter.writeUltraHdr(grid(7008, 4672, 1), Nclx(12, 13, 1, true), grid(1752, 1168, 2), GainMeta(4f), exif)
        val heif = HeifFile.open(ArraySource(bytes))
        assertEquals("grid", heif.items[heif.primaryId]?.type)
        assertEquals(7008 to 4672, heif.dimensions())
        assertEquals(12, heif.nclx()?.primaries)
        assertArrayEquals(exif, heif.exifTiff())
        // Every tile must still be where the index says: 14 x 10 base tiles, then the gain map's 4 x 3.
        val tiles = heif.items.values.filter { it.type == "hvc1" }
        assertEquals(140 + 12, tiles.size)
        assertArrayEquals(ByteArray(20 + 139) { 1 }, heif.itemData(tiles[139].id))
        assertArrayEquals(ByteArray(20) { 2 }, heif.itemData(tiles[140].id))
        assertNotNull(heif.items.values.firstOrNull { it.type == "tmap" })
    }

    @Test
    fun splitsStartCodesOfBothLengths() {
        val stream = byteArrayOf(0, 0, 0, 1, 64, 9, 0, 0, 1, 66, 0, 5, 0, 0, 0, 1, 38, -1, 0, 0, 3, 7)
        val nals = splitAnnexB(stream)
        assertEquals(3, nals.size)
        assertArrayEquals(byteArrayOf(64, 9), nals[0])
        assertArrayEquals(byteArrayOf(66, 0, 5), nals[1])
        assertArrayEquals(byteArrayOf(38, -1, 0, 0, 3, 7), nals[2])
    }

    @Test
    fun headCacheServesSmallReadsFromOneTrip() {
        val data = ByteArray(1000) { it.toByte() }
        var trips = 0
        val inner = object : ByteSource {
            override val size = 1000L
            override fun read(pos: Long, len: Int): ByteArray { trips++; return data.copyOfRange(pos.toInt(), pos.toInt() + len) }
        }
        val src = HeadCachedSource(inner, headBytes = 100)
        assertArrayEquals(data.copyOfRange(10, 30), src.read(10, 20))
        assertArrayEquals(data.copyOfRange(0, 100), src.read(0, 100))
        assertEquals(1, trips)
        assertArrayEquals(data.copyOfRange(90, 110), src.read(90, 20))
        assertEquals(2, trips)
    }

    @Test
    fun outputSizeNeverEnlarges() {
        assertEquals(7008 to 4672, OutputSize.FULL.fit(7008, 4672))
        assertEquals(2048 to 1365, OutputSize.SHARE.fit(7008, 4672))
        assertEquals(1365 to 2048, OutputSize.SHARE.fit(4672, 7008))
        assertEquals(1200 to 800, OutputSize.LARGE.fit(1200, 800))
    }
}
