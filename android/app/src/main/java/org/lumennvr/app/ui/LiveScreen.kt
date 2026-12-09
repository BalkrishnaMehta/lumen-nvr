package org.lumennvr.app.ui

import android.content.res.Configuration
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.delay
import org.lumennvr.app.data.LAYOUTS

@Composable
fun LiveScreen(vm: AppViewModel) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val started = lifecycle.isAtLeast(Lifecycle.State.STARTED)
    val keys = vm.visibleKeys()
    LaunchedEffect(keys, started, vm.quality.toMap(), vm.settings.forceTcp) {
        if (started) vm.syncLive(keys) else vm.releaseAllLive()
    }
    DisposableEffect(Unit) { onDispose { vm.releaseAllLive() } }

    val portrait = LocalConfiguration.current.orientation == Configuration.ORIENTATION_PORTRAIT
    val (columns, rows) = GridNav.shape(vm.layout, portrait)
    val gridFocus = remember { FocusRequester() }
    val topFocus = remember { FocusRequester() }
    val bottomFocus = remember { FocusRequester() }
    var focusTarget by remember { mutableStateOf<FocusRequester?>(null) }
    val chrome = rememberChrome(autoHide = vm.cameras.isNotEmpty()) { focusTarget = gridFocus }
    LaunchedEffect(focusTarget) {
        val target = focusTarget ?: return@LaunchedEffect
        delay(60) // let the overlay appear before focusing into it
        runCatching { target.requestFocus() }
        focusTarget = null
    }
    LaunchedEffect(Unit) { runCatching { gridFocus.requestFocus() } }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onPreviewKeyEvent { if (it.type == KeyEventType.KeyDown) chrome.poke(); false },
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .focusRequester(gridFocus)
                .gridKeys(vm, columns,
                    toTop = { focusTarget = topFocus },
                    toBottom = { focusTarget = bottomFocus })
                .focusable(),
        ) {
            when {
                vm.cameras.isEmpty() -> EmptyState(vm)
                vm.expanded -> vm.selectedCamera?.let { ExpandedTile(vm, it, chrome) }
                else -> Grid(vm, columns, rows, chrome)
            }
        }

        AnimatedVisibility(chrome.visible, Modifier.align(Alignment.TopCenter), enter = fadeIn(), exit = fadeOut()) {
            TopOverlay(vm, topFocus, onDown = { focusTarget = gridFocus })
        }
        if (vm.cameras.isNotEmpty()) {
            AnimatedVisibility(chrome.visible, Modifier.align(Alignment.BottomCenter), enter = fadeIn(), exit = fadeOut()) {
                BottomOverlay(vm, bottomFocus, onUp = { focusTarget = gridFocus })
            }
        }
        if (!chrome.visible && !vm.expanded && vm.pageCount > 1) {
            PageDots(vm.page, vm.pageCount, Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp))
        }
    }
}

/** D-pad and number keys inside the grid. At the top or bottom edge, focus moves into the overlay. */
private fun Modifier.gridKeys(vm: AppViewModel, columns: Int, toTop: () -> Unit, toBottom: () -> Unit): Modifier =
    onKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
        if (vm.expanded) {
            return@onKeyEvent when (event.key) {
                Key.DirectionLeft -> { vm.select(vm.selected - 1); true }
                Key.DirectionRight -> { vm.select(vm.selected + 1); true }
                Key.DirectionUp -> { toTop(); true }
                Key.DirectionDown -> { toBottom(); true }
                Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> { vm.toggleExpanded(); true }
                else -> false
            }
        }
        when (event.key) {
            Key.DirectionLeft -> { vm.moveSelection(true, -1, columns); true }
            Key.DirectionRight -> { vm.moveSelection(true, 1, columns); true }
            Key.DirectionUp -> { if (!vm.moveSelection(false, -1, columns)) toTop(); true }
            Key.DirectionDown -> { if (!vm.moveSelection(false, 1, columns)) toBottom(); true }
            Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> { vm.toggleExpanded(); true }
            else -> {
                val digit = NUMBER_KEYS.indexOf(event.key)
                if (digit >= 1) {
                    val index = vm.page * vm.layout + digit - 1
                    if (index < vm.cameras.size) vm.select(index)
                    true
                } else false
            }
        }
    }

private val NUMBER_KEYS = listOf(
    Key.Zero, Key.One, Key.Two, Key.Three, Key.Four, Key.Five, Key.Six, Key.Seven, Key.Eight, Key.Nine,
)

@Composable
private fun Grid(vm: AppViewModel, columns: Int, rows: Int, chrome: Chrome) {
    val swipe = with(LocalDensity.current) { 80.dp.toPx() }
    // Long-press a tile, drag it onto another, and let go to reorder.
    var dragFrom by remember { mutableStateOf<Int?>(null) }
    var dragOver by remember { mutableStateOf<Int?>(null) }
    var dragAt by remember { mutableStateOf(Offset.Zero) }
    fun indexAt(position: Offset, width: Int, height: Int): Int? {
        val column = (position.x / width * columns).toInt()
        val row = (position.y / height * rows).toInt()
        if (column !in 0 until columns || row !in 0 until rows) return null
        return (vm.page * vm.layout + row * columns + column).takeIf { it < vm.cameras.size }
    }
    Column(
        Modifier
            .fillMaxSize()
            .pointerInput(vm.layout) {
                var drag = 0f
                detectHorizontalDragGestures(
                    onDragStart = { drag = 0f },
                    onHorizontalDrag = { _, amount ->
                        drag += amount
                        if (kotlin.math.abs(drag) >= swipe) {
                            vm.turnPage(if (drag < 0) 1 else -1)
                            chrome.poke()
                            drag = 0f
                        }
                    },
                )
            }
            .pointerInput(vm.layout, vm.page, columns, rows) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { at ->
                        dragAt = at
                        dragFrom = indexAt(at, size.width, size.height)
                        dragOver = dragFrom
                        dragFrom?.let { vm.select(it) }
                    },
                    onDrag = { change, amount ->
                        change.consume()
                        dragAt += amount
                        dragOver = indexAt(dragAt, size.width, size.height)
                    },
                    onDragEnd = {
                        val from = dragFrom
                        val to = dragOver
                        if (from != null && to != null) vm.moveCameraTo(from, to)
                        dragFrom = null; dragOver = null
                    },
                    onDragCancel = { dragFrom = null; dragOver = null },
                )
            },
    ) {
        val start = vm.page * vm.layout
        for (row in 0 until rows) {
            Row(Modifier.weight(1f).fillMaxWidth()) {
                for (column in 0 until columns) {
                    val index = start + row * columns + column
                    Box(Modifier.weight(1f).fillMaxHeight().padding(1.dp)) {
                        val ref = vm.cameras.getOrNull(index)
                        if (ref != null) {
                            Tile(vm, ref, selected = index == vm.selected && vm.layout > 1 && dragFrom == null,
                                dragging = index == dragFrom, dropTarget = index == dragOver && index != dragFrom,
                                onTap = { vm.select(index); chrome.poke() },
                                onDoubleTap = { vm.select(index); vm.toggleExpanded() })
                        } else {
                            Box(Modifier.fillMaxSize().background(Color(0xFF0B0D10)))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Tile(
    vm: AppViewModel, ref: CameraRef, selected: Boolean, onTap: () -> Unit, onDoubleTap: () -> Unit,
    dragging: Boolean = false, dropTarget: Boolean = false,
) {
    Box(
        Modifier
            .fillMaxSize()
            .alpha(if (dragging) 0.45f else 1f)
            .background(Color(0xFF07080A))
            .pointerInput(ref.key) { detectTapGestures(onTap = { onTap() }, onDoubleTap = { onDoubleTap() }) },
    ) {
        TileVideo(vm, ref, Modifier.fillMaxSize())
        TileLabel(vm, ref, large = false)
        if (selected) Box(Modifier.fillMaxSize().border(2.dp, Accent))
        if (dropTarget) Box(Modifier.fillMaxSize().background(Accent.copy(alpha = 0.25f)).border(3.dp, Accent))
    }
}

@Composable
private fun ExpandedTile(vm: AppViewModel, ref: CameraRef, chrome: Chrome) {
    val swipe = with(LocalDensity.current) { 80.dp.toPx() }
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(ref.key) {
                detectTapGestures(
                    onTap = { if (chrome.visible) chrome.visible = false else chrome.poke() },
                    onDoubleTap = { vm.toggleExpanded() },
                )
            }
            .pointerInput(ref.key) {
                var drag = 0f
                detectHorizontalDragGestures(onDragStart = { drag = 0f }, onHorizontalDrag = { _, amount ->
                    drag += amount
                    if (kotlin.math.abs(drag) >= swipe) {
                        vm.select(vm.selected + if (drag < 0) 1 else -1); drag = 0f
                    }
                })
            },
    ) {
        TileVideo(vm, ref, Modifier.fillMaxSize())
        if (!chrome.visible) TileLabel(vm, ref, large = true)
    }
}

@Composable
private fun TileVideo(vm: AppViewModel, ref: CameraRef, modifier: Modifier) {
    val player = vm.livePlayers[ref.key]
    val state = vm.tiles[ref.key]
    Box(modifier, contentAlignment = Alignment.Center) {
        if (player != null) {
            VideoSurface(player, Modifier.fillMaxSize(), onTexture = { vm.attachTexture(ref.key, it) })
        }
        when (state?.status) {
            Status.Playing -> Unit
            Status.Error -> Text(
                state.message ?: "Stream error",
                color = Color(0xFFFFB4B4), fontSize = 12.sp,
                modifier = Modifier.padding(10.dp).background(Color(0xAA000000), RoundedCornerShape(4.dp)).padding(6.dp),
            )
            else -> CircularProgressIndicator(Modifier.size(22.dp), color = Accent, strokeWidth = 2.dp)
        }
    }
}

/** Camera name with REC and audio markers, kept small in the tile corner. */
@Composable
private fun TileLabel(vm: AppViewModel, ref: CameraRef, large: Boolean) {
    val recording = vm.recordings.containsKey(ref.key)
    Row(
        Modifier.padding(6.dp).background(Color(0x80000000), RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (recording) Box(Modifier.size(7.dp).clip(CircleShape).background(Danger))
        Text(ref.title, color = Color.White, fontSize = if (large) 14.sp else 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (vm.unmuted == ref.key) Icon(Icons.AutoMirrored.Filled.VolumeUp, "Audio on", tint = Color.White, modifier = Modifier.size(12.dp))
    }
}

@Composable
private fun PageDots(page: Int, count: Int, modifier: Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        repeat(count) { index ->
            Box(Modifier.size(if (index == page) 8.dp else 6.dp).clip(CircleShape)
                .background(if (index == page) Color.White else Color.White.copy(alpha = 0.4f)))
        }
    }
}

@Composable
private fun TopOverlay(vm: AppViewModel, focus: FocusRequester, onDown: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(TopScrim)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .onKeyEvent { if (it.type == KeyEventType.KeyDown && it.key == Key.DirectionDown) { onDown(); true } else false },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text("Lumen NVR", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1)
            if (vm.pageCount > 1 && !vm.expanded) Text("Page ${vm.page + 1} of ${vm.pageCount}", color = Color.White.copy(alpha = 0.7f), fontSize = 11.sp)
        }
        if (vm.cameras.isNotEmpty() && !vm.expanded) {
            LAYOUTS.forEachIndexed { index, layout ->
                OverlayChip(layout.toString(), active = vm.layout == layout, onClick = { vm.setLayout(layout) },
                    modifier = if (index == 0) Modifier.focusRequester(focus) else Modifier)
            }
            Spacer(Modifier.width(4.dp))
        }
        OverlayButton(Icons.Filled.History, "Playback", onClick = { vm.openPlayback() },
            modifier = if (vm.cameras.isEmpty() || vm.expanded) Modifier.focusRequester(focus) else Modifier)
        OverlayButton(Icons.Filled.Settings, "Devices", onClick = { vm.screen = Screen.Devices })
    }
}

@Composable
private fun BottomOverlay(vm: AppViewModel, focus: FocusRequester, onUp: () -> Unit) {
    val ref = vm.selectedCamera ?: return
    val state = vm.tiles[ref.key]
    val quality = vm.quality[ref.key] ?: ref.device.liveQuality(ref.camera)
    val recording = vm.recordings.containsKey(ref.key)
    val muted = vm.unmuted != ref.key
    Column(
        Modifier
            .fillMaxWidth()
            .background(BottomScrim)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .onKeyEvent { if (it.type == KeyEventType.KeyDown && it.key == Key.DirectionUp) { onUp(); true } else false },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(ref.title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Spacer(Modifier.width(8.dp))
            Text(
                when (state?.status) {
                    Status.Playing -> if (state.width > 0) "${state.width}×${state.height}" else "Live"
                    Status.Error -> state.message ?: "Error"
                    else -> "Connecting…"
                },
                color = if (state?.status == Status.Error) Color(0xFFFFB4B4) else Color.White.copy(alpha = 0.7f),
                fontSize = 12.sp, maxLines = 1,
            )
        }
        Spacer(Modifier.size(6.dp))
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OverlayButton(if (muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                if (muted) "Unmute" else "Mute", active = !muted, onClick = { vm.toggleMute(ref.key) },
                modifier = Modifier.focusRequester(focus))
            OverlayButton(Icons.Filled.PhotoCamera, "Snapshot", onClick = { vm.snapshot(ref.key) })
            OverlayButton(Icons.Filled.FiberManualRecord, if (recording) "Stop recording" else "Record",
                tint = Danger, active = recording, onClick = { vm.toggleRecording(ref.key) })
            if (quality != null) OverlayChip(quality.label, onClick = { vm.cycleQuality(ref.key) })
            OverlayButton(if (vm.expanded) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
                if (vm.expanded) "Back to grid" else "Full screen", onClick = vm::toggleExpanded)
            // Touch screens reorder by long-press drag; a TV remote cannot drag, so it keeps these.
            if (LocalIsTv.current && !vm.expanded && vm.layout > 1) {
                OverlayButton(Icons.AutoMirrored.Filled.ArrowBack, "Move earlier", enabled = vm.selected > 0, onClick = { vm.moveCamera(-1) })
                OverlayButton(Icons.AutoMirrored.Filled.ArrowForward, "Move later", enabled = vm.selected < vm.cameras.size - 1, onClick = { vm.moveCamera(1) })
            }
        }
    }
}

@Composable
private fun EmptyState(vm: AppViewModel) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Filled.Videocam, null, tint = Muted, modifier = Modifier.size(48.dp))
        Spacer(Modifier.size(12.dp))
        Text("No cameras yet", color = Color.White, fontSize = 18.sp)
        Spacer(Modifier.size(4.dp))
        Text("Add a recorder or camera to start the live view.", color = Muted, fontSize = 13.sp)
        Spacer(Modifier.size(16.dp))
        FocusButton("Add a device", onClick = { vm.screen = Screen.Devices })
    }
}
