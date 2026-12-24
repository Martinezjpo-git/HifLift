package app.hiflift.engine

import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/** Side of the square HEVC tiles in the output grid. */
internal const val HEIC_TILE = 512

internal class EncodedGrid(
    val width: Int,
    val height: Int,
    val rows: Int,
    val cols: Int,
    val vps: ByteArray,
    val sps: ByteArray,
    val pps: ByteArray,
    /** One length-prefixed HEVC access unit per tile, row by row. */
    val tiles: List<ByteArray>,
)

/**
 * Spec-compliant MIAF / HEIC & ISO/IEC 21496-1 Ultra HDR HEIC grid writer.
 */
internal object HeifGridWriter {
    fun writeSingle(
        grid: EncodedGrid,
        nclx: Nclx,
        bitDepth: Int,
        exifTiff: ByteArray?,
    ): ByteArray {
        val tileCount = grid.tiles.size
        val gridId = tileCount + 1
        val exifId = if (exifTiff != null) tileCount + 2 else -1

        val ftyp = box("ftyp", ascii("heic") + u32(0) + ascii("mif1") + ascii("heic") + ascii("miaf"))
        val hvcc = buildHvccBox(grid.vps, grid.sps, grid.pps, bitDepth)
        val ispeTile = fullBox("ispe", 0, 0, u32(HEIC_TILE.toLong()) + u32(HEIC_TILE.toLong()))
        val ispeFull = fullBox("ispe", 0, 0, u32(grid.width.toLong()) + u32(grid.height.toLong()))
        val colr = nclxBox(nclx)
        val pixi = fullBox("pixi", 0, 0, byteArrayOf(3, bitDepth.toByte(), bitDepth.toByte(), bitDepth.toByte()))

        // 1=hvcC, 2=ispeTile, 3=ispeFull, 4=colr, 5=pixi
        val ipco = box("ipco", hvcc + ispeTile + ispeFull + colr + pixi)
        val ipmaOut = ByteArrayOutputStream()
        ipmaOut.write(u32((tileCount + 1).toLong()))
        for (id in 1..tileCount) {
            ipmaOut.write(u16(id)); ipmaOut.write(3)
            ipmaOut.write(0x80 or 1); ipmaOut.write(2); ipmaOut.write(5)
        }
        ipmaOut.write(u16(gridId)); ipmaOut.write(3)
        ipmaOut.write(3); ipmaOut.write(4); ipmaOut.write(5)
        val iprp = box("iprp", ipco + fullBox("ipma", 0, 0, ipmaOut.toByteArray()))

        val hdlr = fullBox("hdlr", 0, 0, u32(0) + ascii("pict") + ByteArray(12) + byteArrayOf(0))
        val pitm = fullBox("pitm", 0, 0, u16(gridId))

        val itemCount = tileCount + 1 + if (exifId > 0) 1 else 0
        val iinfOut = ByteArrayOutputStream()
        iinfOut.write(u16(itemCount))
        for (id in 1..tileCount) iinfOut.write(fullBox("infe", 2, 1, u16(id) + u16(0) + ascii("hvc1") + byteArrayOf(0)))
        iinfOut.write(fullBox("infe", 2, 0, u16(gridId) + u16(0) + ascii("grid") + byteArrayOf(0)))
        if (exifId > 0) iinfOut.write(fullBox("infe", 2, 0, u16(exifId) + u16(0) + ascii("Exif") + byteArrayOf(0)))
        val iinf = fullBox("iinf", 0, 0, iinfOut.toByteArray())

        val irefOut = ByteArrayOutputStream()
        irefOut.write(dimgBox(gridId, 1..tileCount))
        if (exifId > 0) irefOut.write(box("cdsc", u16(exifId) + u16(1) + u16(gridId)))
        val iref = fullBox("iref", 0, 0, irefOut.toByteArray())

        val gridDesc = gridDescriptor(grid.rows, grid.cols, grid.width, grid.height)
        val idat = box("idat", gridDesc)
        val exifPayload = exifTiff?.let { u32(0) + it }

        fun buildMeta(mdatOff: Long): ByteArray {
            val ilocOut = ByteArrayOutputStream()
            ilocOut.write(0x44); ilocOut.write(0x00); ilocOut.write(u16(itemCount))
            var cur = mdatOff
            for (i in 0 until tileCount) {
                val len = grid.tiles[i].size.toLong()
                ilocOut.write(ilocEntry(i + 1, 0, cur, len))
                cur += len
            }
            ilocOut.write(ilocEntry(gridId, 1, 0, gridDesc.size.toLong()))
            if (exifId > 0 && exifPayload != null) {
                ilocOut.write(ilocEntry(exifId, 0, cur, exifPayload.size.toLong()))
            }
            return fullBox("meta", 0, 0, hdlr + pitm + iinf + iref + iprp + idat + fullBox("iloc", 1, 0, ilocOut.toByteArray()))
        }

        val mdatOff = (ftyp.size + buildMeta(0L).size + 8).toLong()
        val meta = buildMeta(mdatOff)
        val mdatSize = grid.tiles.sumOf { it.size } + (exifPayload?.size ?: 0)
        val out = ByteArrayOutputStream(ftyp.size + meta.size + 8 + mdatSize)
        out.write(ftyp); out.write(meta); out.write(u32((mdatSize + 8).toLong())); out.write(ascii("mdat"))
        for (t in grid.tiles) out.write(t)
        if (exifPayload != null) out.write(exifPayload)
        return out.toByteArray()
    }

    /**
     * Writes an ISO/IEC 21496-1 Ultra HDR HEIC ('tmap' + 'altr' + Apple 'auxC' hdrgainmap)
     * with hardware-encoded 8-bit SDR base grid + hardware-encoded 8-bit gainmap grid.
     */
    fun writeUltraHdr(
        base: EncodedGrid,
        baseNclx: Nclx,
        gainmap: EncodedGrid,
        gainmapMeta: GainMeta,
        exifTiff: ByteArray?,
    ): ByteArray {
        val baseTileStart = 1
        val baseTileEnd = base.tiles.size
        val baseGridId = baseTileEnd + 1

        val gmTileStart = baseGridId + 1
        val gmTileEnd = gmTileStart + gainmap.tiles.size - 1
        val gmGridId = gmTileEnd + 1

        val tmapId = gmGridId + 1
        val exifId = if (exifTiff != null) tmapId + 1 else -1
        val itemCount = if (exifId > 0) exifId else tmapId

        val ftyp = box(
            "ftyp",
            ascii("heic") + u32(0) + ascii("mif1") + ascii("heic") + ascii("miaf") + ascii("tmap")
        )

        // Properties (1-based):
        // 1 = base hvcC
        // 2 = ispeTile (512x512)
        // 3 = ispeBase (base.w x base.h)
        // 4 = colrBase (Display-P3 / sRGB nclx)
        // 5 = pixi8 (8-8-8)
        // 6 = gm hvcC
        // 7 = ispeGm (gm.w x gm.h)
        // 8 = auxC (Apple hdrgainmap URN — for Samsung SimbaDecoderHeif & Apple compatibility)
        // 9 = colrGm (unspecified full-range)
        val hvccBase = buildHvccBox(base.vps, base.sps, base.pps, 8)
        val ispeTile = fullBox("ispe", 0, 0, u32(HEIC_TILE.toLong()) + u32(HEIC_TILE.toLong()))
        val ispeBase = fullBox("ispe", 0, 0, u32(base.width.toLong()) + u32(base.height.toLong()))
        val colrBase = nclxBox(baseNclx)
        val pixi8 = fullBox("pixi", 0, 0, byteArrayOf(3, 8, 8, 8))
        val hvccGm = buildHvccBox(gainmap.vps, gainmap.sps, gainmap.pps, 8)
        val ispeGm = fullBox("ispe", 0, 0, u32(gainmap.width.toLong()) + u32(gainmap.height.toLong()))
        val auxC = fullBox("auxC", 0, 0, ascii("urn:com:apple:photo:2020:aux:hdrgainmap") + byteArrayOf(0))
        val colrGm = nclxBox(Nclx(2, 2, 2, true))

        val ipco = box("ipco", hvccBase + ispeTile + ispeBase + colrBase + pixi8 + hvccGm + ispeGm + auxC + colrGm)

        val ipmaEntries = base.tiles.size + 1 + gainmap.tiles.size + 1 + 1 // tiles + baseGrid + gmTiles + gmGrid + tmap
        val ipmaOut = ByteArrayOutputStream()
        ipmaOut.write(u32(ipmaEntries.toLong()))
        for (id in baseTileStart..baseTileEnd) {
            ipmaOut.write(u16(id)); ipmaOut.write(3)
            ipmaOut.write(0x80 or 1); ipmaOut.write(2); ipmaOut.write(5)
        }
        // baseGrid: ispeBase(3), colrBase(4), pixi8(5)
        ipmaOut.write(u16(baseGridId)); ipmaOut.write(3)
        ipmaOut.write(3); ipmaOut.write(4); ipmaOut.write(5)

        for (id in gmTileStart..gmTileEnd) {
            ipmaOut.write(u16(id)); ipmaOut.write(3)
            ipmaOut.write(0x80 or 6); ipmaOut.write(2); ipmaOut.write(5)
        }
        // gmGrid: ispeGm(7), auxC(8, essential), colrGm(9), pixi8(5)
        ipmaOut.write(u16(gmGridId)); ipmaOut.write(4)
        ipmaOut.write(7); ipmaOut.write(0x80 or 8); ipmaOut.write(9); ipmaOut.write(5)

        // tmap: ispeBase(3), colrBase(4), pixi8(5)
        ipmaOut.write(u16(tmapId)); ipmaOut.write(3)
        ipmaOut.write(3); ipmaOut.write(4); ipmaOut.write(5)

        val iprp = box("iprp", ipco + fullBox("ipma", 0, 0, ipmaOut.toByteArray()))
        val hdlr = fullBox("hdlr", 0, 0, u32(0) + ascii("pict") + ByteArray(12) + byteArrayOf(0))
        // Primary item is baseGrid (SDR fallback for legacy viewers); 'altr' group promotes tmapId for HDR viewers!
        val pitm = fullBox("pitm", 0, 0, u16(baseGridId))

        val iinfOut = ByteArrayOutputStream()
        iinfOut.write(u16(itemCount))
        for (id in baseTileStart..baseTileEnd) iinfOut.write(fullBox("infe", 2, 1, u16(id) + u16(0) + ascii("hvc1") + byteArrayOf(0)))
        iinfOut.write(fullBox("infe", 2, 0, u16(baseGridId) + u16(0) + ascii("grid") + byteArrayOf(0)))
        for (id in gmTileStart..gmTileEnd) iinfOut.write(fullBox("infe", 2, 1, u16(id) + u16(0) + ascii("hvc1") + byteArrayOf(0)))
        iinfOut.write(fullBox("infe", 2, 1, u16(gmGridId) + u16(0) + ascii("grid") + byteArrayOf(0)))
        iinfOut.write(fullBox("infe", 2, 0, u16(tmapId) + u16(0) + ascii("tmap") + byteArrayOf(0)))
        if (exifId > 0) iinfOut.write(fullBox("infe", 2, 0, u16(exifId) + u16(0) + ascii("Exif") + byteArrayOf(0)))
        val iinf = fullBox("iinf", 0, 0, iinfOut.toByteArray())

        val irefOut = ByteArrayOutputStream()
        irefOut.write(dimgBox(baseGridId, baseTileStart..baseTileEnd))
        irefOut.write(dimgBox(gmGridId, gmTileStart..gmTileEnd))
        // tmap dimg MUST reference [baseGridId, gmGridId] in exact order per ISO/IEC 21496-1
        irefOut.write(box("dimg", u16(tmapId) + u16(2) + u16(baseGridId) + u16(gmGridId)))
        // auxl: gainmap -> baseGrid (for Samsung/Apple compatibility)
        irefOut.write(box("auxl", u16(gmGridId) + u16(1) + u16(baseGridId)))
        if (exifId > 0) irefOut.write(box("cdsc", u16(exifId) + u16(1) + u16(baseGridId)))
        val iref = fullBox("iref", 0, 0, irefOut.toByteArray())

        // grpl -> altr: [tmapId, baseGridId] so ISO 21496-1 HDR viewers choose tmapId
        val altr = fullBox(
            "altr", 0, 0,
            u32(1) + u32(2) + u32(tmapId.toLong()) + u32(baseGridId.toLong())
        )
        val grpl = box("grpl", altr)

        // idat contains: baseGridDesc + gmGridDesc + tmapPayload
        val baseGridDesc = gridDescriptor(base.rows, base.cols, base.width, base.height)
        val gmGridDesc = gridDescriptor(gainmap.rows, gainmap.cols, gainmap.width, gainmap.height)
        val tmapPayload = buildIso21496TmapPayload(gainmapMeta)
        val idat = box("idat", baseGridDesc + gmGridDesc + tmapPayload)

        val exifPayload = exifTiff?.let { u32(0) + it }

        fun buildMeta(mdatOff: Long): ByteArray {
            val ilocOut = ByteArrayOutputStream()
            ilocOut.write(0x44); ilocOut.write(0x00); ilocOut.write(u16(itemCount))
            var cur = mdatOff
            for (i in 0 until base.tiles.size) {
                val len = base.tiles[i].size.toLong()
                ilocOut.write(ilocEntry(baseTileStart + i, 0, cur, len))
                cur += len
            }
            ilocOut.write(ilocEntry(baseGridId, 1, 0, baseGridDesc.size.toLong()))

            for (i in 0 until gainmap.tiles.size) {
                val len = gainmap.tiles[i].size.toLong()
                ilocOut.write(ilocEntry(gmTileStart + i, 0, cur, len))
                cur += len
            }
            ilocOut.write(ilocEntry(gmGridId, 1, baseGridDesc.size.toLong(), gmGridDesc.size.toLong()))
            ilocOut.write(ilocEntry(tmapId, 1, (baseGridDesc.size + gmGridDesc.size).toLong(), tmapPayload.size.toLong()))

            if (exifId > 0 && exifPayload != null) {
                ilocOut.write(ilocEntry(exifId, 0, cur, exifPayload.size.toLong()))
            }
            return fullBox(
                "meta", 0, 0,
                hdlr + pitm + iinf + iref + iprp + grpl + idat + fullBox("iloc", 1, 0, ilocOut.toByteArray())
            )
        }

        val mdatOff = (ftyp.size + buildMeta(0L).size + 8).toLong()
        val meta = buildMeta(mdatOff)
        val mdatSize = base.tiles.sumOf { it.size } + gainmap.tiles.sumOf { it.size } + (exifPayload?.size ?: 0)
        val out = ByteArrayOutputStream(ftyp.size + meta.size + 8 + mdatSize)
        out.write(ftyp); out.write(meta); out.write(u32((mdatSize + 8).toLong())); out.write(ascii("mdat"))
        for (t in base.tiles) out.write(t)
        for (t in gainmap.tiles) out.write(t)
        if (exifPayload != null) out.write(exifPayload)
        return out.toByteArray()
    }

    /** ISO/IEC 21496-1 GainMapMetadata binary payload (version 0, single-channel, base colour space). */
    private fun buildIso21496TmapPayload(gm: GainMeta): ByteArray {
        val scale = 1_000_000
        fun frac(v: Float): ByteArray = s32((v * scale).roundToInt()) + u32(scale.toLong())
        fun ufrac(v: Float): ByteArray = u32((v * scale).roundToInt().coerceAtLeast(0).toLong()) + u32(scale.toLong())

        // The base is the SDR rendition (headroom 0). Ratios run from 1 to the peak, so min is log2(1) = 0.
        val maxLog = ColorMath.log2(gm.peak.coerceAtLeast(1.01f))

        val out = ByteArrayOutputStream()
        out.write(0) // version = 0
        out.write(u16(0)) // minimum_version = 0
        out.write(u16(0)) // writer_version = 0
        out.write(0x40) // is_multichannel = 0 (bit 7), use_base_colour_space = 1 (bit 6)
        out.write(ufrac(0f))
        out.write(ufrac(ColorMath.log2(gm.headroom.coerceAtLeast(1.01f))))
        // Channel 0
        out.write(frac(0f))
        out.write(frac(maxLog))
        out.write(ufrac(1f)) // gamma
        out.write(frac(0f)) // base offset
        out.write(frac(0f)) // alternate offset
        return out.toByteArray()
    }

    private fun gridDescriptor(rows: Int, cols: Int, w: Int, h: Int): ByteArray =
        if (w <= 65535 && h <= 65535) {
            byteArrayOf(0, 0, (rows - 1).toByte(), (cols - 1).toByte()) + u16(w) + u16(h)
        } else {
            byteArrayOf(0, 1, (rows - 1).toByte(), (cols - 1).toByte()) + u32(w.toLong()) + u32(h.toLong())
        }

    private fun dimgBox(fromId: Int, toIds: IntRange): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(u16(fromId))
        out.write(u16(toIds.count()))
        for (id in toIds) out.write(u16(id))
        return box("dimg", out.toByteArray())
    }

    private fun ilocEntry(itemId: Int, method: Int, offset: Long, length: Long): ByteArray =
        u16(itemId) + u16(method) + u16(0) + u16(1) + u32(offset) + u32(length)

    private fun nclxBox(nclx: Nclx): ByteArray = box(
        "colr",
        ascii("nclx") + u16(nclx.primaries) + u16(nclx.transfer) + u16(nclx.matrix) +
            byteArrayOf(if (nclx.fullRange) 0x80.toByte() else 0)
    )

    private fun buildHvccBox(vps: ByteArray, sps: ByteArray, pps: ByteArray, bitDepth: Int): ByteArray {
        val spsRbsp = ebspToRbsp(sps)
        val ptl = if (spsRbsp.size >= 15) {
            spsRbsp.copyOfRange(3, 15)
        } else {
            byteArrayOf(
                if (bitDepth > 8) 2 else 1,
                if (bitDepth > 8) 0x20 else 0x60, 0, 0, 0,
                0xB0.toByte(), 0, 0, 0, 0, 0,
                93,
            )
        }
        val out = ByteArrayOutputStream()
        out.write(1)
        out.write(ptl)
        out.write(u16(0xF000))
        out.write(0xFC)
        out.write(0xFC or 1)
        out.write(0xF8 or ((bitDepth - 8) and 7))
        out.write(0xF8 or ((bitDepth - 8) and 7))
        out.write(u16(0))
        out.write(0x0F)
        out.write(3)
        fun writeArray(nalType: Int, nal: ByteArray) {
            out.write(0x80 or (nalType and 0x3F))
            out.write(u16(1))
            out.write(u16(nal.size))
            out.write(nal)
        }
        writeArray(32, vps)
        writeArray(33, sps)
        writeArray(34, pps)
        return box("hvcC", out.toByteArray())
    }

    private fun ebspToRbsp(nal: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(nal.size)
        var zeros = 0
        for (b in nal) {
            val v = b.toInt() and 0xFF
            if (zeros == 2 && v == 3) { zeros = 0; continue }
            out.write(v)
            zeros = if (v == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    private fun ascii(s: String) = s.toByteArray(Charsets.ISO_8859_1)
    private fun u16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())
    private fun u32(v: Long) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun s32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun box(type: String, payload: ByteArray) = u32((payload.size + 8).toLong()) + ascii(type) + payload
    private fun fullBox(type: String, v: Int, flags: Int, payload: ByteArray) =
        box(type, byteArrayOf(v.toByte(), (flags ushr 16).toByte(), (flags ushr 8).toByte(), flags.toByte()) + payload)
}
