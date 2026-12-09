package org.lumennvr.app.media

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.extractor.ExtractorsFactory

@OptIn(UnstableApi::class)
object Players {
    /**
     * A player tuned for live camera feeds: small buffers for low latency and
     * decoder fallback so a grid can use software decoders when hardware ones run out.
     */
    fun live(context: Context): ExoPlayer {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(1_000, 4_000, 250, 500)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val renderers = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
        return ExoPlayer.Builder(context, renderers)
            .setLoadControl(loadControl)
            // RTSP shutdown can wait on a blocked socket read; don't stall the UI for 500 ms per tile.
            .setReleaseTimeoutMs(150)
            .build()
            .apply {
                volume = 0f
                videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT
            }
    }

    /** Local clips play through a normal player, which supports every speed. */
    fun local(context: Context): ExoPlayer = ExoPlayer.Builder(context).build()

    /** [scale] above 1 asks a Dahua recorder to stream its archive faster (RTSP `Scale`). */
    fun rtspSource(uri: String, forceTcp: Boolean, scale: Float = 1f): MediaSource {
        val factory = RtspMediaSource.Factory()
            .setForceUseRtpTcp(forceTcp || scale > 1f)
            .setTimeoutMs(8_000)
        if (scale > 1f) factory.setSocketFactory(ScaleSocketFactory(scale))
        return factory.createMediaSource(MediaItem.fromUri(Uri.parse(uri)))
    }

    /**
     * A player for archive downloads played faster than real time: a deep buffer so a
     * 4× run doesn't drain it faster than the recorder can send.
     */
    fun download(context: Context): ExoPlayer {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(30_000, 120_000, 2_000, 4_000)
            .setTargetBufferBytes(96 shl 20)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val renderers = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
        return ExoPlayer.Builder(context, renderers)
            .setLoadControl(loadControl)
            .setReleaseTimeoutMs(300)
            .build()
            .apply { videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT }
    }

    /** Dahua `.dav` download through digest auth, demuxed by [DhavExtractor]. */
    fun davSource(urls: List<String>, username: String, password: String, onStart: (Int) -> Unit): MediaSource =
        ProgressiveMediaSource.Factory(
            DigestHttpDataSource.Factory(urls, username, password),
            ExtractorsFactory { arrayOf(DhavExtractor(onStart)) },
        )
            .setContinueLoadingCheckIntervalBytes(256 * 1024)
            .createMediaSource(MediaItem.fromUri(Uri.parse(urls.first())))

    fun localSource(context: Context, uri: String): MediaSource =
        ProgressiveMediaSource.Factory(DefaultDataSource.Factory(context))
            .createMediaSource(MediaItem.fromUri(Uri.parse(uri)))

    /** Short, user-facing description of a playback failure. */
    fun describe(error: PlaybackException): String {
        val cause = generateSequence(error as Throwable) { it.cause }.map { it.message.orEmpty() }.joinToString(" ")
        return when {
            "401" in cause || "Unauthorized" in cause -> "Sign-in rejected"
            error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED ->
                "No free video decoder. Use fewer tiles or SD."
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
                error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ->
                "This device cannot decode the stream. Try SD."
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                "Camera unreachable"
            else -> error.errorCodeName.removePrefix("ERROR_CODE_").replace('_', ' ').lowercase()
                .replaceFirstChar { it.uppercase() }
        }
    }
}
