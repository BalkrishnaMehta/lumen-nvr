package org.lumennvr.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Date

@Composable
fun PlaybackScreen(vm: AppViewModel) {
    var picker by remember { mutableStateOf(vm.cameras.none { it.device.supportsArchive }) }
    val rootFocus = remember { FocusRequester() }
    val timelineFocus = remember { FocusRequester() }
    val playFocus = remember { FocusRequester() }
    var focusTarget by remember { mutableStateOf<FocusRequester?>(null) }
    val playing = vm.archivePlayer != null && !vm.paused && vm.archiveStatus == Status.Playing
    val chrome = rememberChrome(autoHide = playing && !picker) { focusTarget = rootFocus }
    LaunchedEffect(focusTarget) {
        val target = focusTarget ?: return@LaunchedEffect
        delay(60)
        runCatching { target.requestFocus() }
        focusTarget = null
    }
    LaunchedEffect(Unit) { focusTarget = if (vm.clip == null && vm.playbackCamera != null) timelineFocus else playFocus }
    BackHandler(enabled = picker) { picker = false; focusTarget = playFocus }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onPreviewKeyEvent { if (it.type == KeyEventType.KeyDown) chrome.poke(); false },
    ) {
        // Video and the hidden-controls focus catcher: any arrow brings the controls back.
        Box(
            Modifier
                .fillMaxSize()
                .focusRequester(rootFocus)
                .onKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                    when (event.key) {
                        Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight,
                        Key.DirectionCenter, Key.Enter -> {
                            focusTarget = if (vm.clip == null && vm.playbackCamera != null) timelineFocus else playFocus; true
                        }
                        else -> false
                    }
                }
                .focusable()
                .pointerInput(Unit) { detectTapGestures { if (chrome.visible && playing) chrome.visible = false else chrome.poke() } },
            contentAlignment = Alignment.Center,
        ) {
            vm.archivePlayer?.let { VideoSurface(it, Modifier.fillMaxSize(), onTexture = vm::attachArchiveTexture) }
            when {
                vm.rangesLoading -> CircularProgressIndicator(color = Accent)
                vm.playbackError != null -> Text(vm.playbackError!!, color = Color(0xFFFFB4B4),
                    modifier = Modifier.padding(24.dp).background(Color(0xAA000000), RoundedCornerShape(6.dp)).padding(10.dp))
                vm.archivePlayer != null && vm.archiveStatus == Status.Connecting -> CircularProgressIndicator(color = Accent)
                vm.archivePlayer == null -> Text("Choose a camera or a saved recording", color = Muted)
            }
        }

        AnimatedVisibility(chrome.visible, Modifier.align(Alignment.TopCenter), enter = fadeIn(), exit = fadeOut()) {
            PlaybackTop(vm, onPick = { picker = true })
        }
        AnimatedVisibility(chrome.visible, Modifier.align(Alignment.BottomCenter), enter = fadeIn(), exit = fadeOut()) {
            PlaybackBottom(vm, timelineFocus, playFocus)
        }
        if (vm.recordings.containsKey(AppViewModel.ARCHIVE_KEY)) {
            Text("● REC", color = Danger, fontWeight = FontWeight.Bold, fontSize = 12.sp,
                modifier = Modifier.align(Alignment.TopEnd).windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(top = 60.dp, end = 12.dp).background(Color(0xAA000000), RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 2.dp))
        }
        if (picker) SourcePicker(vm, onDone = { picker = false; focusTarget = playFocus })
    }
}

@Composable
private fun PlaybackTop(vm: AppViewModel, onPick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(TopScrim).windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OverlayButton(Icons.AutoMirrored.Filled.ArrowBack, "Back to live", onClick = vm::closePlayback)
        Column(Modifier.weight(1f)) {
            Text(vm.clip?.cameraName ?: vm.playbackCamera?.title ?: "Playback", color = Color.White,
                fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (vm.clip != null) "Saved recording" else vm.playbackDate.format(DateTimeFormatter.ofPattern("EEE d MMM yyyy")),
                color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
        }
        if (vm.clip == null && vm.playbackCamera != null) {
            var calendar by remember { mutableStateOf(false) }
            OverlayButton(Icons.Filled.CalendarMonth, "Choose date", onClick = { calendar = true })
            if (calendar) DayPicker(vm.playbackDate, onPick = { vm.chooseDay(it); calendar = false }, onDismiss = { calendar = false })
        }
        OverlayButton(Icons.Filled.VideoLibrary, "Cameras and recordings", onClick = onPick)
    }
}

@Composable
private fun PlaybackBottom(vm: AppViewModel, timelineFocus: FocusRequester, playFocus: FocusRequester) {
    val recording = vm.recordings.containsKey(AppViewModel.ARCHIVE_KEY)
    Column(
        Modifier.fillMaxWidth().background(BottomScrim).windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val clip = vm.clip
        if (clip != null) {
            val (pos, dur) = vm.clipPosition
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(clock((pos / 1000).toInt()), color = Color.White, fontSize = 12.sp)
                Spacer(Modifier.width(8.dp))
                Canvas(Modifier.weight(1f).height(4.dp)) {
                    drawRect(Color.White.copy(alpha = 0.3f), size = size)
                    if (dur > 0) drawRect(Accent, size = Size(size.width * pos / dur, size.height))
                }
                Spacer(Modifier.width(8.dp))
                Text(clock((dur / 1000).toInt()), color = Color.White, fontSize = 12.sp)
            }
        } else if (vm.playbackCamera != null) {
            Timeline(vm, Modifier.fillMaxWidth().height(44.dp).focusRequester(timelineFocus))
        }
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OverlayButton(Icons.Filled.FastRewind, "Rewind", onClick = { vm.skip(-1) })
            OverlayButton(if (vm.paused) Icons.Filled.PlayArrow else Icons.Filled.Pause, if (vm.paused) "Play" else "Pause",
                onClick = vm::togglePause, modifier = Modifier.focusRequester(playFocus))
            OverlayButton(Icons.Filled.FastForward, "Forward", onClick = { vm.skip(1) })
            val speedLabel = if (vm.speed < 1f) "0.5×" else "${vm.speed.toInt()}×"
            OverlayChip(speedLabel, active = vm.speed != 1f, onClick = vm::cycleSpeed)
            if (clip == null) vm.currentArchiveQuality()?.let { OverlayChip(it.label, onClick = vm::toggleArchiveQuality) }
            if (clip == null && vm.playbackCamera != null) {
                for (zoom in Zoom.entries) OverlayChip(zoom.label, active = vm.zoom == zoom, onClick = { vm.zoom = zoom })
                Text(clock(vm.position), color = Color.White, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 4.dp))
            }
            val unmuted = vm.unmuted == AppViewModel.ARCHIVE_KEY
            OverlayButton(if (unmuted) Icons.AutoMirrored.Filled.VolumeUp else Icons.AutoMirrored.Filled.VolumeOff,
                if (unmuted) "Mute" else "Unmute", active = unmuted, onClick = vm::toggleArchiveMute)
            OverlayButton(Icons.Filled.PhotoCamera, "Snapshot", onClick = vm::archiveSnapshot)
            if (clip == null) OverlayButton(Icons.Filled.FiberManualRecord, if (recording) "Stop recording" else "Record",
                tint = Danger, active = recording, onClick = vm::toggleArchiveRecording)
        }
    }
}

/** Slides over the left of the video: recorder cameras and recordings saved on this device. */
@Composable
private fun SourcePicker(vm: AppViewModel, onDone: () -> Unit) {
    val archive = vm.cameras.filter { it.device.supportsArchive }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { delay(60); runCatching { first.requestFocus() } }
    Box(Modifier.fillMaxSize().background(Color(0x88000000)).pointerInput(Unit) { detectTapGestures { onDone() } }) {
        LazyColumn(
            Modifier.fillMaxHeight().widthIn(max = 360.dp).fillMaxWidth(0.85f).background(Surface1)
                .pointerInput(Unit) { detectTapGestures { } }
                .windowInsetsPadding(WindowInsets.safeDrawing).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item { SectionTitle("RECORDER ARCHIVE", Modifier.padding(4.dp)) }
            if (archive.isEmpty()) item {
                Text("Archive playback needs a Dahua LAN/IP device. ONVIF archive playback is not supported yet.",
                    color = Muted, fontSize = 13.sp, modifier = Modifier.padding(4.dp))
            }
            items(archive, key = { it.key }) { ref ->
                FocusButton(ref.title, active = vm.clip == null && vm.playbackKey == ref.key,
                    onClick = { vm.choosePlaybackCamera(ref.key); onDone() },
                    modifier = Modifier.fillMaxWidth().then(if (ref == archive.first()) Modifier.focusRequester(first) else Modifier))
            }
            item { SectionTitle("SAVED ON THIS DEVICE", Modifier.padding(start = 4.dp, top = 14.dp, bottom = 4.dp)) }
            if (vm.settings.clips.isEmpty()) item {
                Text("Recordings you make appear here.", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(4.dp))
            }
            items(vm.settings.clips, key = { it.uri }) { clip ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val label = clip.cameraName + " · " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(clip.startedAt))
                    FocusButton(label, active = vm.clip == clip, onClick = { vm.playClip(clip); onDone() },
                        modifier = Modifier.weight(1f).then(if (archive.isEmpty() && clip == vm.settings.clips.first()) Modifier.focusRequester(first) else Modifier))
                    FocusButton(null, icon = Icons.Filled.Delete, onClick = { vm.deleteClip(clip) })
                }
            }
        }
    }
}

/**
 * 24 h / 1 h / 10 min archive timeline. D-pad Left/Right moves the cursor, OK plays from it.
 * On touch screens the cursor follows your finger (drag right = later) and grows and turns
 * green while pressed; playback starts from the cursor when you let go.
 */
@Composable
private fun Timeline(vm: AppViewModel, modifier: Modifier) {
    var focused by remember { mutableStateOf(false) }
    var pressed by remember { mutableStateOf(false) }
    // While a finger is down the window stays put, so the time under the finger does not slide.
    var frozenStart by remember { mutableStateOf<Int?>(null) }
    val span = vm.zoom.span
    val windowStart = frozenStart ?: (vm.cursor - span / 2).coerceIn(0, 86_400 - span)
    val spans = vm.ranges.mapNotNull { ArchiveStart.secondsOf(vm.playbackDate, it) }
    val highlight = pressed || focused
    Column(modifier) {
        Canvas(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .onFocusChanged { focused = it.isFocused }
                .onKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                    when (event.key) {
                        Key.DirectionLeft -> { vm.moveCursor(-1); true }
                        Key.DirectionRight -> { vm.moveCursor(1); true }
                        Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> { vm.playArchiveAt(vm.cursor); true }
                        else -> false
                    }
                }
                .focusable()
                .pointerInput(span) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val start = (vm.cursor - span / 2).coerceIn(0, 86_400 - span)
                        frozenStart = start
                        pressed = true
                        fun at(x: Float) = (start + (x / size.width * span).toInt()).coerceIn(0, 86_399)
                        vm.cursor = at(down.position.x)
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            vm.cursor = at(change.position.x)
                            change.consume()
                        }
                        pressed = false
                        frozenStart = null
                        vm.playArchiveAt(vm.cursor)
                    }
                },
        ) {
            val w = size.width
            val h = size.height
            fun x(second: Int) = (second - windowStart).toFloat() / span * w
            drawRect(Color.White.copy(alpha = 0.12f), Offset(0f, h * 0.3f), Size(w, h * 0.4f))
            for ((start, end) in spans) {
                val left = x(start).coerceIn(0f, w)
                val right = x(end).coerceIn(0f, w)
                if (right > left) drawRect(Accent.copy(alpha = 0.6f), Offset(left, h * 0.3f), Size(maxOf(right - left, 1f), h * 0.4f))
            }
            val tick = when (vm.zoom) { Zoom.Day -> 3_600; Zoom.Hour -> 300; Zoom.TenMinutes -> 60 }
            var t = (windowStart / tick) * tick
            while (t <= windowStart + span) {
                val px = x(t)
                drawLine(Color.White.copy(alpha = 0.4f), Offset(px, h * 0.12f), Offset(px, h * 0.26f), strokeWidth = 1.5f)
                t += tick
            }
            drawLine(Color(0xFF6CB4FF), Offset(x(vm.position), h * 0.2f), Offset(x(vm.position), h * 0.8f), strokeWidth = 3f)
            // Cursor: white line with a knob; 1.5x larger and green while pressed or focused.
            val scale = if (highlight) 1.5f else 1f
            val color = if (highlight) Accent else Color.White
            val cx = x(vm.cursor)
            drawLine(color, Offset(cx, 0f), Offset(cx, h), strokeWidth = 2.5f * scale)
            drawCircle(color, radius = 5.dp.toPx() * scale, center = Offset(cx, h / 2))
        }
        Box(Modifier.fillMaxWidth().height(14.dp)) {
            Text(clock(windowStart), color = Color.White.copy(alpha = 0.6f), fontSize = 10.sp, modifier = Modifier.align(Alignment.CenterStart))
            Text(clock(vm.cursor), color = if (highlight) Accent else Color.White, fontSize = if (pressed) 13.sp else 10.sp,
                fontWeight = if (pressed) FontWeight.Bold else FontWeight.Normal, modifier = Modifier.align(Alignment.Center))
            Text(clock((windowStart + span).coerceAtMost(86_399)), color = Color.White.copy(alpha = 0.6f), fontSize = 10.sp, modifier = Modifier.align(Alignment.CenterEnd))
        }
    }
}

/**
 * Compact month calendar for choosing the archive day. It fits a landscape phone and works
 * with a TV remote: arrows move between days, OK picks. Future days are disabled.
 */
@Composable
private fun DayPicker(current: LocalDate, onPick: (LocalDate) -> Unit, onDismiss: () -> Unit) {
    val today = LocalDate.now()
    var month by remember { mutableStateOf(current.withDayOfMonth(1)) }
    val selectedFocus = remember { FocusRequester() }
    LaunchedEffect(month) { delay(50); runCatching { selectedFocus.requestFocus() } }
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.width(300.dp).background(Surface1, RoundedCornerShape(14.dp)).padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OverlayButton(Icons.Filled.ChevronLeft, "Previous month", onClick = { month = month.minusMonths(1) })
                Text(
                    month.format(DateTimeFormatter.ofPattern("MMMM yyyy")), color = Color.White,
                    fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.weight(1f),
                )
                OverlayButton(Icons.Filled.ChevronRight, "Next month", enabled = month.plusMonths(1) <= today,
                    onClick = { month = month.plusMonths(1) })
            }
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth()) {
                for (label in listOf("M", "T", "W", "T", "F", "S", "S")) {
                    Text(label, color = Muted, fontSize = 11.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        modifier = Modifier.weight(1f))
                }
            }
            val lead = month.dayOfWeek.value - 1 // Monday first
            val days = month.lengthOfMonth()
            val rows = (lead + days + 6) / 7
            for (row in 0 until rows) {
                Row(Modifier.fillMaxWidth()) {
                    for (col in 0 until 7) {
                        val dayNumber = row * 7 + col - lead + 1
                        Box(Modifier.weight(1f).height(34.dp).padding(2.dp), contentAlignment = Alignment.Center) {
                            if (dayNumber in 1..days) {
                                val day = month.withDayOfMonth(dayNumber)
                                DayCell(
                                    day.dayOfMonth, selected = day == current, isToday = day == today,
                                    enabled = !day.isAfter(today), onClick = { onPick(day) },
                                    modifier = if (day == current || (current.withDayOfMonth(1) != month && dayNumber == 1)) Modifier.focusRequester(selectedFocus) else Modifier,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DayCell(day: Int, selected: Boolean, isToday: Boolean, enabled: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Box(
        modifier
            .fillMaxSize()
            .background(
                when {
                    focused -> Color.White
                    selected -> Accent
                    else -> Color.Transparent
                },
                androidx.compose.foundation.shape.CircleShape,
            )
            .then(if (isToday && !selected && !focused) Modifier.border(1.dp, Accent, androidx.compose.foundation.shape.CircleShape) else Modifier)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            day.toString(), fontSize = 13.sp,
            color = when {
                focused || selected -> Color.Black
                !enabled -> Muted.copy(alpha = 0.4f)
                else -> Color.White
            },
        )
    }
}
