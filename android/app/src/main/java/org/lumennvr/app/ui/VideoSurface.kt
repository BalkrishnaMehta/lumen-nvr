package org.lumennvr.app.ui

import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.exoplayer.ExoPlayer

/**
 * Renders a player into a TextureView that fills the whole area given to it.
 * A TextureView stretches the picture to its bounds, so tiles have no black bars.
 * TextureView (not SurfaceView) lets many tiles share the screen and supports snapshots.
 */
@Composable
fun VideoSurface(player: ExoPlayer, modifier: Modifier = Modifier, onTexture: (TextureView?) -> Unit = {}) {
    AndroidView(
        factory = { context -> TextureView(context) },
        update = { view ->
            player.setVideoTextureView(view)
            onTexture(view)
        },
        onRelease = { view ->
            player.clearVideoTextureView(view)
            onTexture(null)
        },
        modifier = modifier,
    )
}
