package org.lumennvr.app.media

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RenderersFactory
import org.lumennvr.app.data.Clip
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Records an RTSP feed to MP4 without re-encoding. A second RTSP session runs through an
 * ExoPlayer whose renderers pass encoded samples to [MediaMuxer] instead of decoders.
 */
@OptIn(UnstableApi::class)
class Recording(
    private val context: Context,
    private val url: String,
    private val forceTcp: Boolean,
    val cameraName: String,
    includeAudio: Boolean,
    sizeHint: Pair<Int, Int>?,
    private val onFailure: (String) -> Unit,
) {
    val startedAt = System.currentTimeMillis()
    private val output = MediaOutput.create(context, "video/mp4", Environment.DIRECTORY_MOVIES,
        "lumen-${safe(cameraName)}-${stamp()}.mp4")
    private val sink = MuxerSink(output.descriptor, includeAudio, sizeHint)
    private val player: ExoPlayer

    init {
        val factory = RenderersFactory { _, _, _, _, _ ->
            buildList<Renderer> {
                add(SampleTapRenderer(C.TRACK_TYPE_VIDEO, sink))
                if (includeAudio) add(SampleTapRenderer(C.TRACK_TYPE_AUDIO, sink))
            }.toTypedArray()
        }
        player = ExoPlayer.Builder(context, factory).build()
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) = onFailure(Players.describe(error))
        })
        player.setMediaSource(Players.rtspSource(url, forceTcp))
        player.playWhenReady = true
        player.prepare()
    }

    /** Stops and finalizes the file. Returns the saved clip, or null when nothing was captured. */
    fun stop(): Clip? {
        player.release() // Blocks until the playback thread stops delivering samples.
        val wrote = sink.finish()
        return if (wrote) {
            output.publish()
            Clip(output.uri.toString(), output.displayName, cameraName, startedAt, System.currentTimeMillis() - startedAt)
        } else {
            output.discard()
            null
        }
    }

    private companion object {
        fun safe(name: String) = name.replace(Regex("[^A-Za-z0-9_-]+"), "_").take(40)
        fun stamp(): String = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
    }
}

/** A gallery file. Android 10+ uses MediaStore; older versions use the app's own media folder. */
class MediaOutput private constructor(
    private val context: Context,
    val uri: Uri,
    val displayName: String,
    val descriptor: ParcelFileDescriptor,
    private val pending: Boolean,
) {
    fun publish() {
        runCatching { descriptor.close() }
        if (pending) {
            context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        }
    }

    fun discard() {
        runCatching { descriptor.close() }
        if (uri.scheme == "file") File(uri.path!!).delete() else context.contentResolver.delete(uri, null, null)
    }

    companion object {
        fun create(context: Context, mime: String, directory: String, name: String): MediaOutput {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val collection = if (directory == Environment.DIRECTORY_MOVIES) {
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "$directory/Lumen NVR")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(collection, values)
                    ?: error("Could not create $name in the gallery")
                val fd = context.contentResolver.openFileDescriptor(uri, "rw")
                    ?: error("Could not open $name")
                return MediaOutput(context, uri, name, fd, pending = true)
            }
            val folder = File(context.getExternalFilesDir(directory) ?: context.filesDir, "Lumen NVR").apply { mkdirs() }
            val file = File(folder, name)
            val fd = ParcelFileDescriptor.open(
                file,
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_READ_WRITE,
            )
            return MediaOutput(context, Uri.fromFile(file), name, fd, pending = false)
        }
    }
}

/** Reads samples from the media source and hands them to the muxer, never decoding them. */
@OptIn(UnstableApi::class)
private class SampleTapRenderer(private val type: Int, private val sink: MuxerSink) : BaseRenderer(type) {
    private val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
    private var ended = false

    override fun getName() = "SampleTap-$type"

    override fun supportsFormat(format: Format): Int {
        val matches = MimeTypes.getTrackType(format.sampleMimeType) == type
        return RendererCapabilities.create(if (matches) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_TYPE)
    }

    override fun onEnabled(joining: Boolean, mayRenderStartOfStream: Boolean) {
        if (type == C.TRACK_TYPE_AUDIO) sink.audioEnabled = true
    }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        // Drain everything that has arrived; RTSP is live so samples arrive in real time.
        repeat(256) {
            buffer.clear()
            when (readSource(formatHolder, buffer, 0)) {
                C.RESULT_FORMAT_READ -> formatHolder.format?.let { sink.onFormat(type, it) }
                C.RESULT_BUFFER_READ -> {
                    if (buffer.isEndOfStream) {
                        ended = true
                        return
                    }
                    buffer.flip()
                    buffer.data?.let { sink.onSample(type, it, buffer.timeUs, buffer.isKeyFrame) }
                }
                else -> return
            }
        }
    }

    override fun isReady() = true
    override fun isEnded() = ended
}

private class Sample(val type: Int, val data: ByteArray, val timeUs: Long, val key: Boolean)

/** Starts the MP4 once the first keyframe and, when expected, the audio format are known. */
@OptIn(UnstableApi::class)
private class MuxerSink(
    private val descriptor: ParcelFileDescriptor,
    private val audioWanted: Boolean,
    private val sizeHint: Pair<Int, Int>?,
) {
    @Volatile var audioEnabled = false
    private var videoFormat: Format? = null
    private var audioFormat: Format? = null
    private var muxer: MediaMuxer? = null
    private var videoTrack = -1
    private var audioTrack = -1
    private var baseUs = 0L
    private var keySeenAt = 0L
    private val lastUs = LongArray(2) { -1 }
    private val pending = ArrayDeque<Sample>()
    private var finished = false
    private var written = 0

    @Synchronized
    fun onFormat(type: Int, format: Format) {
        if (type == C.TRACK_TYPE_VIDEO && videoFormat == null) videoFormat = format
        if (type == C.TRACK_TYPE_AUDIO && audioFormat == null) audioFormat = format
    }

    @Synchronized
    fun onSample(type: Int, data: ByteBuffer, timeUs: Long, key: Boolean) {
        if (finished) return
        if (muxer != null) {
            write(type, data, timeUs, key)
            return
        }
        if (pending.none { it.type == C.TRACK_TYPE_VIDEO }) {
            // Wait for a video keyframe; drop anything before it.
            if (type != C.TRACK_TYPE_VIDEO || !key) return
            keySeenAt = SystemClock.elapsedRealtime()
        }
        pending.addLast(Sample(type, ByteArray(data.remaining()).also { data.get(it) }, timeUs, key))
        while (pending.size > 2000) pending.removeFirst()
        tryStart()
    }

    private fun tryStart() {
        val video = videoFormat ?: return
        val waitForAudio = audioWanted && audioEnabled && audioFormat == null &&
            SystemClock.elapsedRealtime() - keySeenAt < 1500
        if (waitForAudio) return
        val first = pending.firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.key } ?: return
        val videoMedia = videoMediaFormat(video, first.data) ?: return
        val out = MediaMuxer(descriptor.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        videoTrack = out.addTrack(videoMedia)
        if (audioWanted) audioFormat?.let { audioMediaFormat(it) }?.let { audioTrack = out.addTrack(it) }
        out.start()
        muxer = out
        baseUs = first.timeUs
        while (pending.isNotEmpty()) {
            val sample = pending.removeFirst()
            write(sample.type, ByteBuffer.wrap(sample.data), sample.timeUs, sample.key)
        }
    }

    private fun write(type: Int, data: ByteBuffer, timeUs: Long, key: Boolean) {
        val out = muxer ?: return
        val track = if (type == C.TRACK_TYPE_VIDEO) videoTrack else audioTrack
        if (track < 0) return
        val pts = timeUs - baseUs
        val slot = if (type == C.TRACK_TYPE_VIDEO) 0 else 1
        if (pts < 0 || pts <= lastUs[slot]) return
        lastUs[slot] = pts
        val info = MediaCodec.BufferInfo().apply {
            set(data.position(), data.remaining(), pts, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        }
        runCatching { out.writeSampleData(track, data, info) }.onSuccess { written++ }
    }

    /** Returns true when the file holds at least one sample. */
    @Synchronized
    fun finish(): Boolean {
        finished = true
        val out = muxer ?: return false
        return runCatching { out.stop(); out.release(); written > 0 }.getOrDefault(false)
    }

    private fun videoMediaFormat(format: Format, keyframe: ByteArray): MediaFormat? {
        val mime = format.sampleMimeType ?: return null
        val width = format.width.takeIf { it > 0 } ?: sizeHint?.first ?: 1920
        val height = format.height.takeIf { it > 0 } ?: sizeHint?.second ?: 1080
        val media = MediaFormat.createVideoFormat(mime, width, height)
        val init = format.initializationData
        when (mime) {
            MimeTypes.VIDEO_H264 -> {
                val (sps, pps) = if (init.size >= 2) init[0] to init[1] else {
                    val nals = AnnexB.units(keyframe)
                    (nals.firstOrNull { AnnexB.h264Type(it) == 7 } ?: return null) to
                        (nals.firstOrNull { AnnexB.h264Type(it) == 8 } ?: return null)
                }
                media.setByteBuffer("csd-0", ByteBuffer.wrap(AnnexB.withStartCode(sps)))
                media.setByteBuffer("csd-1", ByteBuffer.wrap(AnnexB.withStartCode(pps)))
            }
            MimeTypes.VIDEO_H265 -> {
                val units = if (init.size >= 3) init else {
                    val nals = AnnexB.units(keyframe)
                    listOf(32, 33, 34).map { type -> nals.firstOrNull { AnnexB.h265Type(it) == type } ?: return null }
                }
                val joined = units.fold(ByteArray(0)) { acc, unit -> acc + AnnexB.withStartCode(unit) }
                media.setByteBuffer("csd-0", ByteBuffer.wrap(joined))
            }
            else -> return null
        }
        return media
    }

    private fun audioMediaFormat(format: Format): MediaFormat? {
        if (format.sampleMimeType != MimeTypes.AUDIO_AAC || format.initializationData.isEmpty()) return null
        if (format.sampleRate <= 0 || format.channelCount <= 0) return null
        return MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, format.sampleRate, format.channelCount).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(format.initializationData[0]))
        }
    }
}

/** Annex-B NAL unit helpers for pulling parameter sets out of in-band keyframes. */
object AnnexB {
    private val START = byteArrayOf(0, 0, 0, 1)

    fun units(data: ByteArray): List<ByteArray> {
        val starts = mutableListOf<Pair<Int, Int>>() // (start code index, payload index)
        var i = 0
        while (i + 3 <= data.size) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                if (data[i + 2] == 1.toByte()) { starts += i to i + 3; i += 3; continue }
                if (i + 4 <= data.size && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                    starts += i to i + 4; i += 4; continue
                }
            }
            i++
        }
        return starts.mapIndexed { index, (_, payload) ->
            val end = starts.getOrNull(index + 1)?.first ?: data.size
            data.copyOfRange(payload, end)
        }.filter { it.isNotEmpty() }
    }

    fun h264Type(unit: ByteArray) = unit[0].toInt() and 0x1f
    fun h265Type(unit: ByteArray) = (unit[0].toInt() shr 1) and 0x3f

    fun withStartCode(unit: ByteArray): ByteArray {
        val hasStart = unit.size >= 4 && unit[0] == 0.toByte() && unit[1] == 0.toByte() &&
            (unit[2] == 1.toByte() || (unit[2] == 0.toByte() && unit[3] == 1.toByte()))
        return if (hasStart) unit else START + unit
    }
}
