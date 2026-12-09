package org.lumennvr.app.media

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.NalUnitUtil
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput

/**
 * One frame header of Dahua's `.dav` container ("DHAV"), as recorders serve it from
 * `loadfile.cgi` and `RPC_Loadfile`. Layout (little endian):
 *
 * ```
 *  0  "DHAV"     4  type (0xFD video key, 0xFC/0xFB video, 0xF0 audio, 0xF1 aux)
 *  5  subtype    6  channel   7  sub-frame
 *  8  frame number (u32)     12  frame length incl. header and 8-byte trailer (u32)
 * 16  packed date/time (u32) 20  millisecond clock (u16, wraps)
 * 22  extension length (u8)  23  checksum
 * ```
 * Extension descriptors follow the header, then the payload (Annex-B NAL units for video),
 * then the trailer `"dhav"` + frame length.
 */
data class DhavHeader(
    val type: Int,
    val frameLength: Int,
    val clockMs: Int,
    val extensionLength: Int,
    val packedTime: Int = 0,
) {
    /** Second of the day the frame was recorded. */
    val secondOfDay: Int get() =
        ((packedTime ushr 12) and 0x1f) * 3600 + ((packedTime ushr 6) and 0x3f) * 60 + (packedTime and 0x3f)

    /** Wall-clock time the frame was recorded, "YYYY-MM-DD HH:MM:SS". */
    val recordedAt: String get() {
        val t = packedTime
        return "%04d-%02d-%02d %02d:%02d:%02d".format(
            2000 + ((t ushr 26) and 0x3f), (t ushr 22) and 0xf, (t ushr 17) and 0x1f,
            (t ushr 12) and 0x1f, (t ushr 6) and 0x3f, t and 0x3f,
        )
    }

    val isVideo get() = type == 0xFD || type == 0xFC || type == 0xFB
    val isKeyFrame get() = type == 0xFD
    val payloadLength get() = frameLength - HEADER - extensionLength - TRAILER
    val valid get() = frameLength in (HEADER + TRAILER + extensionLength)..MAX_FRAME && payloadLength >= 0

    companion object {
        const val HEADER = 24
        const val TRAILER = 8
        const val MAX_FRAME = 16 shl 20

        fun isMagic(b: ByteArray, at: Int = 0) =
            b.size >= at + 4 && b[at] == 'D'.code.toByte() && b[at + 1] == 'H'.code.toByte() &&
                b[at + 2] == 'A'.code.toByte() && b[at + 3] == 'V'.code.toByte()

        fun parse(b: ByteArray): DhavHeader? {
            if (!isMagic(b)) return null
            return DhavHeader(
                type = b[4].toInt() and 0xff,
                frameLength = le32(b, 12),
                clockMs = le16(b, 20),
                extensionLength = b[22].toInt() and 0xff,
                packedTime = le32(b, 16),
            )
        }

        /** Codec and picture size from the extension descriptors we understand. */
        fun extension(ext: ByteArray): Triple<Int, Int, Int> {
            var codec = 0
            var width = 0
            var height = 0
            var i = 0
            while (i < ext.size) {
                val length = when (ext[i].toInt() and 0xff) {
                    0x80 -> { if (i + 3 < ext.size) { width = (ext[i + 2].toInt() and 0xff) * 8; height = (ext[i + 3].toInt() and 0xff) * 8 }; 4 }
                    0x81 -> { if (i + 2 < ext.size) codec = ext[i + 2].toInt() and 0xff; 4 }
                    0x82 -> { if (i + 7 < ext.size) { width = le16(ext, i + 4); height = le16(ext, i + 6) }; 8 }
                    0x83 -> 4
                    0x88, 0x8c -> 8
                    else -> return Triple(codec, width, height) // unknown descriptor: stop walking
                }
                i += length
            }
            return Triple(codec, width, height)
        }

        fun le16(b: ByteArray, at: Int) = (b[at].toInt() and 0xff) or ((b[at + 1].toInt() and 0xff) shl 8)
        fun le32(b: ByteArray, at: Int) = le16(b, at) or (le16(b, at + 2) shl 16)
    }
}

/** Turns the wrapping 16-bit millisecond clock into a running microsecond timeline from 0. */
class DhavClock {
    private var last = -1
    private var totalMs = 0L

    fun timeUs(clockMs: Int): Long {
        if (last >= 0) totalMs += (clockMs - last) and 0xffff
        last = clockMs
        return totalMs * 1000
    }

    fun reset() {
        last = -1
        totalMs = 0
    }
}

/**
 * Media3 extractor for Dahua `.dav` downloads. It emits the video track only; fast playback
 * has no use for audio. The stream is unseekable, so each new position is a new download.
 */
@OptIn(UnstableApi::class)
class DhavExtractor(
    /** Called once, on the loading thread, with the second of the day the first frame was recorded. */
    private val onStart: ((Int) -> Unit)? = null,
) : Extractor {
    private lateinit var output: ExtractorOutput
    private var track: TrackOutput? = null
    private val header = ByteArray(DhavHeader.HEADER)
    private val trailer = ByteArray(DhavHeader.TRAILER)
    private val payload = ParsableByteArray()
    private val clock = DhavClock()
    private var formatSent = false
    private var codec = 0
    private var width = 0
    private var height = 0

    override fun sniff(input: ExtractorInput): Boolean {
        val magic = ByteArray(4)
        return input.peekFully(magic, 0, 4, true) && DhavHeader.isMagic(magic)
    }

    override fun init(output: ExtractorOutput) {
        this.output = output
        track = output.track(0, C.TRACK_TYPE_VIDEO)
        output.endTracks()
        output.seekMap(SeekMap.Unseekable(C.TIME_UNSET))
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        // Resynchronise on "DHAV" if the stream starts mid-frame or a frame is damaged.
        if (!input.peekFully(header, 0, 4, true)) return Extractor.RESULT_END_OF_INPUT
        input.resetPeekPosition()
        if (!DhavHeader.isMagic(header)) {
            input.skipFully(1)
            return Extractor.RESULT_CONTINUE
        }
        if (!input.readFully(header, 0, DhavHeader.HEADER, true)) return Extractor.RESULT_END_OF_INPUT
        val frame = DhavHeader.parse(header)
        if (frame == null || !frame.valid) return Extractor.RESULT_CONTINUE
        val ext = ByteArray(frame.extensionLength)
        input.readFully(ext, 0, ext.size)
        payload.reset(frame.payloadLength)
        input.readFully(payload.data, 0, frame.payloadLength)
        input.readFully(trailer, 0, DhavHeader.TRAILER)
        if (!frame.isVideo) return Extractor.RESULT_CONTINUE

        val (extCodec, extWidth, extHeight) = DhavHeader.extension(ext)
        if (extCodec != 0) codec = extCodec
        if (extWidth > 0) { width = extWidth; height = extHeight }

        val out = track ?: return Extractor.RESULT_CONTINUE
        if (!formatSent) {
            if (!frame.isKeyFrame) return Extractor.RESULT_CONTINUE // start at a keyframe
            val format = buildFormat(payload.data.copyOf(frame.payloadLength)) ?: return Extractor.RESULT_CONTINUE
            out.format(format)
            formatSent = true
            DebugLog.e("LumenDav", "first keyframe recorded ${frame.recordedAt}: ${format.sampleMimeType} ${format.width}x${format.height}")
            onStart?.invoke(frame.secondOfDay)
        }
        val timeUs = clock.timeUs(frame.clockMs)
        out.sampleData(payload, frame.payloadLength)
        out.sampleMetadata(timeUs, if (frame.isKeyFrame) C.BUFFER_FLAG_KEY_FRAME else 0, frame.payloadLength, 0, null)
        return Extractor.RESULT_CONTINUE
    }

    private fun buildFormat(keyframe: ByteArray): Format? {
        val units = AnnexB.units(keyframe)
        val hevc = codec == 0x0c || units.any { AnnexB.h265Type(it) == 32 }
        val builder = Format.Builder().setMaxInputSize(maxOf(keyframe.size * 3, 2 shl 20))
        if (hevc) {
            val vps = units.firstOrNull { AnnexB.h265Type(it) == 32 } ?: return null
            val sps = units.firstOrNull { AnnexB.h265Type(it) == 33 } ?: return null
            val pps = units.firstOrNull { AnnexB.h265Type(it) == 34 } ?: return null
            if (width == 0) runCatching {
                val vpsData = NalUnitUtil.parseH265VpsNalUnit(vps, 0, vps.size)
                val spsData = NalUnitUtil.parseH265SpsNalUnit(sps, 0, sps.size, vpsData)
                width = spsData.width; height = spsData.height
            }
            builder.setSampleMimeType(MimeTypes.VIDEO_H265)
                .setInitializationData(listOf(AnnexB.withStartCode(vps) + AnnexB.withStartCode(sps) + AnnexB.withStartCode(pps)))
        } else {
            val sps = units.firstOrNull { AnnexB.h264Type(it) == 7 } ?: return null
            val pps = units.firstOrNull { AnnexB.h264Type(it) == 8 } ?: return null
            if (width == 0) runCatching {
                val spsData = NalUnitUtil.parseSpsNalUnit(sps, 0, sps.size)
                width = spsData.width; height = spsData.height
            }
            builder.setSampleMimeType(MimeTypes.VIDEO_H264)
                .setInitializationData(listOf(AnnexB.withStartCode(sps), AnnexB.withStartCode(pps)))
        }
        if (width <= 0) { width = 1920; height = 1080 }
        return builder.setWidth(width).setHeight(height).build()
    }

    override fun seek(position: Long, timeUs: Long) {
        clock.reset()
    }

    override fun release() = Unit
}
