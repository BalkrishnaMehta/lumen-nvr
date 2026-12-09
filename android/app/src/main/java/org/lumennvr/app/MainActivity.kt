package org.lumennvr.app

import android.app.UiModeManager
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.delay
import org.lumennvr.app.ui.AppViewModel
import org.lumennvr.app.ui.Background
import org.lumennvr.app.ui.DevicesScreen
import org.lumennvr.app.ui.LiveScreen
import org.lumennvr.app.ui.LocalIsTv
import org.lumennvr.app.ui.LumenTheme
import org.lumennvr.app.ui.PlaybackScreen
import org.lumennvr.app.ui.Screen
import org.lumennvr.app.ui.Surface2

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val tv = isTelevision()
        // Camera feeds are 16:9, so the app is landscape on phones, tablets and TV alike.
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        setContent {
            CompositionLocalProvider(LocalIsTv provides tv) {
                LumenTheme { App(vm, tv) }
            }
        }
    }

    private fun isTelevision(): Boolean {
        val uiMode = getSystemService(UiModeManager::class.java)?.currentModeType
        return uiMode == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    override fun onStop() {
        super.onStop()
        vm.onBackground()
    }

    override fun onStart() {
        super.onStart()
        vm.onForeground()
    }

    /** Remote-control and keyboard shortcuts that work wherever focus is. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && RemoteKeys.handle(vm, event)) return true
        return super.dispatchKeyEvent(event)
    }
}

object RemoteKeys {
    fun handle(vm: AppViewModel, event: KeyEvent): Boolean {
        val code = event.keyCode
        val first = event.repeatCount == 0
        // Screen switches available everywhere.
        when (code) {
            KeyEvent.KEYCODE_GUIDE, KeyEvent.KEYCODE_DVR, KeyEvent.KEYCODE_PROG_BLUE -> if (first) {
                if (vm.screen == Screen.Playback) vm.closePlayback() else vm.openPlayback()
                return true
            }
            KeyEvent.KEYCODE_TV, KeyEvent.KEYCODE_LAST_CHANNEL -> if (first) {
                if (vm.screen == Screen.Playback) vm.closePlayback()
                vm.screen = Screen.Live
                return true
            }
            KeyEvent.KEYCODE_SETTINGS -> if (first) {
                if (vm.screen == Screen.Playback) vm.closePlayback()
                vm.screen = Screen.Devices
                return true
            }
        }
        // Letters only act as shortcuts off the Devices screen, where they would type into fields.
        val letters = vm.screen != Screen.Devices && !event.isCtrlPressed && !event.isAltPressed
        return when (vm.screen) {
            Screen.Live -> live(vm, code, first, letters)
            Screen.Playback -> playback(vm, code, first, letters)
            Screen.Devices -> false
        }
    }

    private fun live(vm: AppViewModel, code: Int, first: Boolean, letters: Boolean): Boolean {
        when (code) {
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS ->
                if (vm.expanded) vm.select(vm.selected - 1) else vm.turnPage(-1)
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT ->
                if (vm.expanded) vm.select(vm.selected + 1) else vm.turnPage(1)
            KeyEvent.KEYCODE_MUTE -> if (first) vm.toggleMute()
            KeyEvent.KEYCODE_MEDIA_RECORD, KeyEvent.KEYCODE_PROG_RED -> if (first) vm.toggleRecording()
            KeyEvent.KEYCODE_CAMERA, KeyEvent.KEYCODE_PROG_GREEN -> if (first) vm.snapshot()
            KeyEvent.KEYCODE_PROG_YELLOW -> if (first) vm.cycleQuality()
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_ZOOM_IN, KeyEvent.KEYCODE_ZOOM_OUT -> if (first) vm.toggleExpanded()
            KeyEvent.KEYCODE_MEDIA_STOP -> if (first && vm.expanded) vm.toggleExpanded()
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND -> if (first) vm.openPlayback()
            else -> if (letters) when (code) {
                KeyEvent.KEYCODE_M -> if (first) vm.toggleMute()
                KeyEvent.KEYCODE_R -> if (first) vm.toggleRecording()
                KeyEvent.KEYCODE_S -> if (first) vm.snapshot()
                KeyEvent.KEYCODE_Q -> if (first) vm.cycleQuality()
                KeyEvent.KEYCODE_F -> if (first) vm.toggleExpanded()
                KeyEvent.KEYCODE_P -> if (first) vm.openPlayback()
                else -> return false
            } else return false
        }
        return true
    }

    private fun playback(vm: AppViewModel, code: Int, first: Boolean, letters: Boolean): Boolean {
        when (code) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> if (first) vm.togglePause()
            KeyEvent.KEYCODE_MEDIA_PLAY -> if (first && vm.paused) vm.togglePause()
            KeyEvent.KEYCODE_MEDIA_PAUSE -> if (first && !vm.paused) vm.togglePause()
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD, KeyEvent.KEYCODE_MEDIA_STEP_FORWARD -> vm.skip(1)
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD, KeyEvent.KEYCODE_MEDIA_STEP_BACKWARD -> vm.skip(-1)
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> if (first) vm.shiftDay(1)
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> if (first) vm.shiftDay(-1)
            KeyEvent.KEYCODE_MEDIA_RECORD, KeyEvent.KEYCODE_PROG_RED -> if (first) vm.toggleArchiveRecording()
            KeyEvent.KEYCODE_CAMERA, KeyEvent.KEYCODE_PROG_GREEN -> if (first) vm.archiveSnapshot()
            KeyEvent.KEYCODE_PROG_YELLOW -> if (first) vm.cycleSpeed()
            KeyEvent.KEYCODE_MUTE -> if (first) vm.toggleArchiveMute()
            KeyEvent.KEYCODE_MEDIA_STOP -> if (first) vm.closePlayback()
            else -> if (letters) when (code) {
                KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_K -> if (first) vm.togglePause()
                KeyEvent.KEYCODE_L -> vm.skip(1)
                KeyEvent.KEYCODE_J -> vm.skip(-1)
                KeyEvent.KEYCODE_M -> if (first) vm.toggleArchiveMute()
                KeyEvent.KEYCODE_R -> if (first) vm.toggleArchiveRecording()
                KeyEvent.KEYCODE_S -> if (first) vm.archiveSnapshot()
                else -> return false
            } else return false
        }
        return true
    }
}

@androidx.compose.runtime.Composable
private fun App(vm: AppViewModel, tv: Boolean) {
    val view = LocalView.current
    DisposableEffect(vm.screen) {
        view.keepScreenOn = vm.screen != Screen.Devices
        onDispose { }
    }
    // Video screens are edge to edge. Hide the system bars in landscape or full screen.
    val landscape = androidx.compose.ui.platform.LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val immersive = vm.screen != Screen.Devices && (tv || landscape || vm.expanded)
    DisposableEffect(immersive) {
        val window = (view.context as? android.app.Activity)?.window
        if (window != null) {
            val controller = WindowCompat.getInsetsController(window, view)
            if (immersive) {
                controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose { }
    }

    BackHandler(enabled = vm.screen != Screen.Live || vm.expanded) {
        when {
            vm.screen == Screen.Playback -> vm.closePlayback()
            vm.screen == Screen.Devices -> vm.screen = Screen.Live
            vm.expanded -> vm.toggleExpanded()
        }
    }

    Box(Modifier.fillMaxSize().background(Background)) {
        when (vm.screen) {
            Screen.Live -> LiveScreen(vm)
            Screen.Playback -> PlaybackScreen(vm)
            Screen.Devices -> DevicesScreen(vm)
        }
        vm.message?.let { text ->
            LaunchedEffect(text) {
                delay(3_500)
                if (vm.message == text) vm.message = null
            }
            Text(
                text, color = Color.White,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 88.dp)
                    .background(Surface2, RoundedCornerShape(8.dp)).padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }
    }
}
