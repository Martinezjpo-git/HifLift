package app.hiflift.engine

import android.graphics.ColorSpace
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.SystemClock
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.min

/**
 * HEVC 4:2:0 HEIC grid encoder on top of the device's hardware encoder
 * (c2.qti.hevc.encoder.cq on a Galaxy S24 Ultra).
 *
 * Tiles are prepared on all cores a few steps ahead of the encoder, and the gain map is encoded alongside
 * the base image. Output is a plain HEIC, or an ISO/IEC 21496-1 Ultra HDR HEIC when a gain map is given.
 */
object HardwareHeicEncoder {
    /** Give up on a codec that has not accepted or returned a buffer for this long. */
    private const val STALL_TIMEOUT_MS = 15_000L

    private data class CodecPick(val name: String, val supportsCq: Boolean)

    private val tenBitCodec: CodecPick? by lazy { findBestHevcEncoder(tenBit = true) }
    private val eightBitCodec: CodecPick? by lazy { findBestHevcEncoder(tenBit = false) }

    /** Quality that matched the size of the last photo. The next photo of a batch usually needs about the same. */
    @Volatile private var lastMatch = 0

    fun isAvailable(tenBit: Boolean = false): Boolean = (if (tenBit) tenBitCodec else eightBitCodec) != null

    private fun findBestHevcEncoder(tenBit: Boolean): CodecPick? {
        val wantProfile = if (tenBit) MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
        else MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
        val wantColor = if (tenBit) MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010
        else MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
        var fallback: CodecPick? = null
        for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (!info.isEncoder || !info.isHardwareAccelerated) continue
            if (MediaFormat.MIMETYPE_VIDEO_HEVC !in info.supportedTypes) continue
            val caps = runCatching { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC) }.getOrNull() ?: continue
            if (caps.profileLevels.none { it.profile == wantProfile } || caps.colorFormats.none { it == wantColor }) continue
            val cq = caps.encoderCapabilities?.isBitrateModeSupported(
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ
            ) == true
            val pick = CodecPick(info.name, cq)
            if (cq) return pick
            if (fallback == null) fallback = pick
        }
        return fallback
    }

    /** With [targetBytes] the file is brought to about that size, and [quality] is only where the search starts. */
    internal suspend fun encodeHeic(
        pixels: PixelImage,
        nclx: Nclx,
        gain: GainPixels?,
        gainMeta: GainMeta?,
        exifTiff: ByteArray?,
        quality: Int,
        tenBit: Boolean = false,
        targetBytes: Long? = null,
    ): ByteArray = coroutineScope {
        val gainGrid = if (gain != null && !tenBit) {
            async(Dispatchers.Default) {
                encodeGrid(gain.width, gain.height, min(quality, 90), tenBit = false, nclx = Nclx(2, 2, 2, true)) { x, y, out ->
                    YuvTiler.fillGain(gain, x, y, out)
                }
            }
        } else null
        val tiler = YuvTiler(pixels, nclx, tenBit)
        suspend fun baseAt(q: Int, only: IntArray? = null) =
            encodeGrid(pixels.width, pixels.height, q, tenBit, nclx, only, tiler::fill)
        val firstQuality = if (targetBytes != null && lastMatch > 0) lastMatch else quality
        var base = baseAt(firstQuality)
        if (targetBytes != null) {
            val other = (gainGrid?.await()?.tiles?.sumOf { it.size.toLong() } ?: 0L) + (exifTiff?.size ?: 0)
            val budget = (targetBytes - other).coerceAtLeast(targetBytes / 2)
            val sizes = base.tiles.map { it.size }
            var used = firstQuality
            if (!SizeMatch.fits(sizes.sumOf { it.toLong() }, budget, firstQuality)) {
                val sample = SizeMatch.sampleTiles(sizes.size)
                used = SizeMatch.choose(firstQuality, sizes, budget, sample) { q ->
                    baseAt(q, sample).tiles.sumOf { it.size.toLong() }
                }
                if (used != firstQuality) base = baseAt(used)
            }
            lastMatch = used
        }
        if (gainGrid != null) {
            HeifGridWriter.writeUltraHdr(base, nclx, gainGrid.await(), gainMeta!!, exifTiff)
        } else {
            HeifGridWriter.writeSingle(base, nclx, if (tenBit) 10 else 8, exifTiff)
        }
    }

    private suspend fun encodeGrid(
        w: Int,
        h: Int,
        quality: Int,
        tenBit: Boolean,
        nclx: Nclx,
        /** Encode just these tiles, to measure their size. */
        only: IntArray? = null,
        fillTile: (x0: Int, y0: Int, out: ByteArray) -> Unit,
    ): EncodedGrid = coroutineScope {
        val pick = (if (tenBit) tenBitCodec else eightBitCodec)
            ?: throw UnsupportedOperationException("No hardware ${if (tenBit) "10-bit" else "8-bit"} HEVC encoder")
        val cols = (w + HEIC_TILE - 1) / HEIC_TILE
        val rows = (h + HEIC_TILE - 1) / HEIC_TILE
        val total = only?.size ?: (cols * rows)
        val tileBytes = HEIC_TILE * HEIC_TILE * 3 / (if (tenBit) 1 else 2)
        val lookahead = (Runtime.getRuntime().availableProcessors() * 2).coerceIn(4, 16)

        val ready = ArrayDeque<Deferred<ByteArray>>()
        val spare = ConcurrentLinkedQueue<ByteArray>()
        val sink = NalSink(total)
        val info = MediaCodec.BufferInfo()
        val codec = MediaCodec.createByCodecName(pick.name)
        try {
            configureAndStart(codec, pick, quality, tenBit, nclx)
            var started = 0
            var queued = 0
            var eosSent = false
            var done = false
            var lastProgress = SystemClock.elapsedRealtime()
            while (!done) {
                ensureActive()
                while (started < total && ready.size < lookahead) {
                    val next = started++
                    val idx = only?.get(next) ?: next
                    ready.addLast(async(Dispatchers.Default) {
                        val buf = spare.poll() ?: ByteArray(tileBytes)
                        fillTile((idx % cols) * HEIC_TILE, (idx / cols) * HEIC_TILE, buf)
                        buf
                    })
                }
                var progressed = false
                if (!eosSent) {
                    val inIdx = codec.dequeueInputBuffer(2_000)
                    if (inIdx >= 0) {
                        if (queued < total) {
                            val data = ready.removeFirst().await()
                            codec.getInputBuffer(inIdx)!!.apply { clear(); put(data) }
                            codec.queueInputBuffer(inIdx, 0, data.size, queued * 33_333L, 0)
                            spare.offer(data)
                            queued++
                        } else {
                            codec.queueInputBuffer(inIdx, 0, 0, queued * 33_333L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosSent = true
                        }
                        progressed = true
                    }
                }
                val before = sink.tiles.size
                done = drain(codec, info, sink, timeoutUs = if (eosSent) 5_000 else 0)
                val now = SystemClock.elapsedRealtime()
                if (progressed || sink.tiles.size > before) lastProgress = now
                check(now - lastProgress < STALL_TIMEOUT_MS) { "Hardware HEVC encoder stopped responding" }
            }
            check(sink.tiles.size == total) { "Expected $total tiles, got ${sink.tiles.size}" }
            EncodedGrid(
                width = w, height = h, rows = rows, cols = cols,
                vps = checkNotNull(sink.vps) { "Encoder sent no VPS" },
                sps = checkNotNull(sink.sps) { "Encoder sent no SPS" },
                pps = checkNotNull(sink.pps) { "Encoder sent no PPS" },
                tiles = sink.tiles,
            )
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }

    private fun configureAndStart(codec: MediaCodec, pick: CodecPick, quality: Int, tenBit: Boolean, nclx: Nclx) {
        fun format(fullSpeed: Boolean) =
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, HEIC_TILE, HEIC_TILE).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    if (tenBit) MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010
                    else MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
                )
                setInteger(
                    MediaFormat.KEY_PROFILE,
                    if (tenBit) MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                    else MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                )
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 0)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                if (fullSpeed) {
                    // Not a live stream: let the encoder run as fast as it can.
                    setInteger(MediaFormat.KEY_PRIORITY, 1)
                    setInteger(MediaFormat.KEY_OPERATING_RATE, 1000)
                }
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
                setInteger(
                    MediaFormat.KEY_COLOR_STANDARD,
                    if (nclx.primaries == 9) MediaFormat.COLOR_STANDARD_BT2020 else MediaFormat.COLOR_STANDARD_BT709
                )
                setInteger(
                    MediaFormat.KEY_COLOR_TRANSFER,
                    when (nclx.transfer) {
                        18 -> MediaFormat.COLOR_TRANSFER_HLG
                        16 -> MediaFormat.COLOR_TRANSFER_ST2084
                        else -> MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                    }
                )
                if (pick.supportsCq) {
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ)
                    setInteger(MediaFormat.KEY_QUALITY, quality.coerceIn(50, 100))
                } else {
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                    setInteger(MediaFormat.KEY_BIT_RATE, 6_000_000 + (quality.coerceIn(50, 100) - 50) * 320_000)
                }
            }
        try {
            codec.configure(format(fullSpeed = true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (_: Exception) {
            // Some encoders reject the speed hints.
            codec.reset()
            codec.configure(format(fullSpeed = false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        codec.start()
    }

    private class NalSink(expected: Int) {
        val tiles = ArrayList<ByteArray>(expected)
        var vps: ByteArray? = null
        var sps: ByteArray? = null
        var pps: ByteArray? = null
    }

    /** Moves finished tiles into [sink]. Returns true once the encoder reports end of stream. */
    private fun drain(codec: MediaCodec, info: MediaCodec.BufferInfo, sink: NalSink, timeoutUs: Long): Boolean {
        var wait = timeoutUs
        while (true) {
            val idx = codec.dequeueOutputBuffer(info, wait)
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
            if (idx < 0) return false
            wait = 0
            if (info.size > 0) {
                val buf = codec.getOutputBuffer(idx)!!
                buf.position(info.offset)
                buf.limit(info.offset + info.size)
                val chunk = ByteArray(info.size)
                buf.get(chunk)
                val tile = ByteArrayOutputStream(chunk.size + 8)
                for (nal in splitAnnexB(chunk)) {
                    when ((nal[0].toInt() ushr 1) and 0x3F) {
                        32 -> if (sink.vps == null) sink.vps = nal
                        33 -> if (sink.sps == null) sink.sps = nal
                        34 -> if (sink.pps == null) sink.pps = nal
                        else -> {
                            tile.write(nal.size ushr 24); tile.write(nal.size ushr 16)
                            tile.write(nal.size ushr 8); tile.write(nal.size)
                            tile.write(nal, 0, nal.size)
                        }
                    }
                }
                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                if (!isConfig && tile.size() > 0) sink.tiles += tile.toByteArray()
            }
            codec.releaseOutputBuffer(idx, false)
            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return true
        }
    }

    internal fun nclxFor(cs: ColorSpace?): Nclx = when (cs) {
        ColorSpace.get(ColorSpace.Named.BT2020_HLG) -> Nclx(9, 18, 9, true)
        ColorSpace.get(ColorSpace.Named.BT2020_PQ) -> Nclx(9, 16, 9, true)
        ColorSpace.get(ColorSpace.Named.DISPLAY_P3) -> Nclx(12, 13, 1, true)
        else -> Nclx(1, 13, 1, true)
    }
}
