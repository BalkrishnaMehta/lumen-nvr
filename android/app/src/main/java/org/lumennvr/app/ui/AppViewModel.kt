package org.lumennvr.app.ui

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.wifi.WifiManager
import android.os.Environment
import android.view.TextureView
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.lumennvr.app.data.ArchiveRange
import org.lumennvr.app.data.Camera
import org.lumennvr.app.data.Clip
import org.lumennvr.app.data.CredentialStore
import org.lumennvr.app.data.Device
import org.lumennvr.app.data.Settings
import org.lumennvr.app.data.SettingsStore
import org.lumennvr.app.data.StreamQuality
import org.lumennvr.app.media.MediaOutput
import org.lumennvr.app.media.Players
import org.lumennvr.app.media.Recording
import org.lumennvr.app.net.DahuaArchive
import org.lumennvr.app.net.DeviceSetup
import org.lumennvr.app.net.Discovery
import org.lumennvr.app.net.Onvif
import org.lumennvr.app.net.Setup
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.Date
import java.util.Locale

class CameraRef(val key: String, val device: Device, val camera: Camera) {
    /** Short label: "Ch 3" for recorder channels, the profile name for ONVIF, the device name for one RTSP URL. */
    val title: String get() = when (device.mode) {
        org.lumennvr.app.data.Mode.Dahua -> "Ch ${camera.channel}"
        org.lumennvr.app.data.Mode.Onvif -> camera.name.ifBlank { "Ch ${camera.channel}" }
        org.lumennvr.app.data.Mode.Rtsp -> device.name.ifBlank { camera.name }
    }
}

enum class Status { Connecting, Playing, Error }

data class TileState(val status: Status = Status.Connecting, val message: String? = null, val width: Int = 0, val height: Int = 0)

enum class Screen { Live, Devices, Playback }

enum class Zoom(val label: String, val span: Int, val step: Int) {
    Day("24 h", 86_400, 300),
    Hour("1 h", 3_600, 30),
    TenMinutes("10 min", 600, 5),
}

class AppViewModel(app: Application) : AndroidViewModel(app) {
    init { org.lumennvr.app.media.DebugLog.init(app) }
    private val context: Context get() = getApplication()
    private val store = SettingsStore(app)
    private val credentials = CredentialStore(app)
    private val passwords = HashMap<String, String>()

    var settings by mutableStateOf(store.load()); private set
    var screen by mutableStateOf(if (settings.devices.isEmpty()) Screen.Devices else Screen.Live)
    var message by mutableStateOf<String?>(null)

    // ---------- Live grid ----------
    val cameras: List<CameraRef> by derivedStateOf {
        val all = settings.devices.flatMap { device ->
            device.cameras.mapIndexed { index, camera -> CameraRef("${device.id}#$index", device, camera) }
        }
        val rank = settings.order.withIndex().associate { it.value to it.index }
        all.sortedBy { rank[it.key] ?: (Int.MAX_VALUE / 2 + all.indexOf(it)) }
    }
    var selected by mutableIntStateOf(0)
    var expanded by mutableStateOf(false)
    val tiles = mutableStateMapOf<String, TileState>()
    val quality = mutableStateMapOf<String, StreamQuality>()
    var unmuted by mutableStateOf<String?>(null); private set
    val recordings = mutableStateMapOf<String, Recording>()
    val livePlayers = mutableStateMapOf<String, ExoPlayer>()
    private val liveUrls = HashMap<String, String>()
    private val retries = HashMap<String, Job>()
    private val textures = HashMap<String, TextureView>()

    val layout: Int get() = settings.layout
    val page: Int get() = selected / layout
    val pageCount: Int get() = GridNav.pageCount(cameras.size, layout)
    val selectedCamera: CameraRef? get() = cameras.getOrNull(selected)

    fun password(device: Device): String = passwords.getOrPut(device.id) { credentials.password(device.id) }

    fun setLayout(value: Int) {
        if (value == layout) return
        save(settings.copy(layout = value))
    }

    fun setForceTcp(value: Boolean) {
        save(settings.copy(forceTcp = value))
        livePlayers.keys.toList().forEach(::releaseLive)
    }

    fun select(index: Int) {
        if (cameras.isEmpty()) return
        selected = index.coerceIn(0, cameras.size - 1)
    }

    fun moveSelection(horizontal: Boolean, delta: Int, columns: Int): Boolean {
        val next = GridNav.move(selected, cameras.size, layout, columns, horizontal, delta) ?: return false
        selected = next
        return true
    }

    fun turnPage(delta: Int): Boolean {
        val next = GridNav.turnPage(selected, cameras.size, layout, delta) ?: return false
        selected = next
        expanded = false
        return true
    }

    fun toggleExpanded() {
        if (cameras.isNotEmpty()) expanded = !expanded
    }

    /** Moves the selected camera one place earlier or later in the grid order. */
    fun moveCamera(delta: Int) {
        val keys = cameras.map { it.key }.toMutableList()
        val target = selected + delta
        if (selected !in keys.indices || target !in keys.indices) return
        keys.add(target, keys.removeAt(selected))
        save(settings.copy(order = keys))
        selected = target
    }

    /** Drops the camera at [from] into position [to] (long-press drag in the grid). */
    fun moveCameraTo(from: Int, to: Int) {
        val keys = cameras.map { it.key }.toMutableList()
        if (from !in keys.indices || to !in keys.indices || from == to) return
        keys.add(to, keys.removeAt(from))
        save(settings.copy(order = keys))
        selected = to
    }

    /** Keys whose feeds should be open now: the expanded tile, or the current page. */
    fun visibleKeys(): Set<String> {
        if (cameras.isEmpty()) return emptySet()
        if (expanded) return setOfNotNull(selectedCamera?.key)
        val start = page * layout
        return cameras.subList(start, minOf(start + layout, cameras.size)).map { it.key }.toSet()
    }

    /** Opens feeds for [keys] and releases the rest, so pages you leave stop streaming. */
    fun syncLive(keys: Set<String>) {
        livePlayers.keys.filter { it !in keys }.forEach(::releaseLive)
        for (key in keys) {
            val ref = cameras.firstOrNull { it.key == key } ?: continue
            val url = runCatching { liveUrl(ref) }.getOrElse {
                tiles[key] = TileState(Status.Error, it.message); continue
            }
            val existing = livePlayers[key]
            if (existing != null && liveUrls[key] == url) continue
            val player = existing ?: Players.live(context).also { player ->
                player.addListener(TileListener(key, player))
                livePlayers[key] = player
            }
            liveUrls[key] = url
            tiles[key] = TileState(Status.Connecting)
            player.volume = if (unmuted == key) 1f else 0f
            player.setMediaSource(Players.rtspSource(url, settings.forceTcp))
            player.playWhenReady = true
            player.prepare()
        }
    }

    fun releaseAllLive() = livePlayers.keys.toList().forEach(::releaseLive)

    private fun releaseLive(key: String) {
        retries.remove(key)?.cancel()
        livePlayers.remove(key)?.release()
        liveUrls.remove(key)
        textures.remove(key)
        tiles.remove(key)
    }

    private fun liveUrl(ref: CameraRef) = ref.device.liveStream(ref.camera, password(ref.device), quality[ref.key])

    private inner class TileListener(val key: String, val player: ExoPlayer) : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            val current = tiles[key] ?: TileState()
            if (state == Player.STATE_READY) tiles[key] = current.copy(status = Status.Playing, message = null)
        }

        override fun onVideoSizeChanged(size: VideoSize) {
            if (size.width > 0) tiles[key] = (tiles[key] ?: TileState()).copy(width = size.width, height = size.height)
        }

        override fun onPlayerError(error: PlaybackException) {
            // A player being released reports its shutdown timeout; that is not a camera fault.
            if (livePlayers[key] !== player) return
            org.lumennvr.app.media.DebugLog.e("LumenPlayer", "Live $key failed: ${error.errorCodeName}", error)
            tiles[key] = (tiles[key] ?: TileState()).copy(status = Status.Error, message = Players.describe(error))
            retries.remove(key)?.cancel()
            retries[key] = viewModelScope.launch {
                delay(5_000)
                if (livePlayers[key] === player) {
                    tiles[key] = (tiles[key] ?: TileState()).copy(status = Status.Connecting)
                    player.prepare()
                }
            }
        }
    }

    fun attachTexture(key: String, view: TextureView?) {
        if (view == null) textures.remove(key) else textures[key] = view
    }

    fun toggleMute(key: String? = selectedCamera?.key) {
        key ?: return
        unmuted = if (unmuted == key) null else key
        livePlayers.forEach { (k, p) -> p.volume = if (k == unmuted) 1f else 0f }
        archivePlayer?.volume = if (unmuted == ARCHIVE_KEY) 1f else 0f
    }

    fun setQuality(key: String, value: StreamQuality) {
        quality[key] = value
        syncLive(visibleKeys())
    }

    fun cycleQuality(key: String? = selectedCamera?.key) {
        val ref = cameras.firstOrNull { it.key == key } ?: return
        val current = quality[ref.key] ?: ref.device.liveQuality(ref.camera) ?: return
        setQuality(ref.key, if (current == StreamQuality.Hd) StreamQuality.Sd else StreamQuality.Hd)
    }

    fun snapshot(key: String? = selectedCamera?.key) {
        val view = textures[key ?: return] ?: run { message = "No picture to capture yet"; return }
        val name = cameras.firstOrNull { it.key == key }?.title ?: "camera"
        val bitmap = view.bitmap ?: run { message = "No picture to capture yet"; return }
        saveSnapshot(bitmap, name)
    }

    private fun saveSnapshot(bitmap: Bitmap, title: String) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                    val safe = title.replace(Regex("[^A-Za-z0-9_-]+"), "_").take(40)
                    val output = MediaOutput.create(context, "image/png", Environment.DIRECTORY_PICTURES, "lumen-$safe-$stamp.png")
                    try {
                        FileOutputStream(output.descriptor.fileDescriptor).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        output.publish()
                    } catch (error: Throwable) {
                        output.discard(); throw error
                    }
                    output.displayName
                }
            }
            message = result.fold({ "Snapshot saved to Pictures/Lumen NVR" }, { "Snapshot failed: ${it.message}" })
        }
    }

    fun toggleRecording(key: String? = selectedCamera?.key) {
        key ?: return
        recordings[key]?.let { stopRecording(key, it); return }
        val ref = cameras.firstOrNull { it.key == key } ?: return
        val url = runCatching { liveUrl(ref) }.getOrElse { message = it.message; return }
        startRecording(key, ref.title, url, includeAudio = unmuted == key, tiles[key]?.let { it.width to it.height })
    }

    private fun startRecording(key: String, title: String, url: String, includeAudio: Boolean, size: Pair<Int, Int>?) {
        runCatching {
            Recording(context, url, settings.forceTcp, title, includeAudio, size?.takeIf { it.first > 0 }) { reason ->
                viewModelScope.launch {
                    recordings[key]?.let { stopRecording(key, it) }
                    message = "Recording stopped: $reason"
                }
            }
        }.onSuccess {
            recordings[key] = it
            message = if (includeAudio) "Recording with audio" else "Recording video only (unmute first to include audio)"
        }.onFailure { message = "Could not start recording: ${it.message}" }
    }

    private fun stopRecording(key: String, recording: Recording) {
        recordings.remove(key)
        viewModelScope.launch {
            val clip = withContext(Dispatchers.IO) { runCatching { recording.stop() }.getOrNull() }
            if (clip != null) {
                save(settings.copy(clips = listOf(clip) + settings.clips))
                message = "Recording saved to Movies/Lumen NVR"
            } else {
                message = "The recording captured no video"
            }
        }
    }

    // ---------- Devices ----------
    val discovered = mutableStateListOf<Discovery>()
    var discovering by mutableStateOf(false); private set
    var setupBusy by mutableStateOf(false); private set
    var setupResult by mutableStateOf<String?>(null)

    fun discover() {
        if (discovering) return
        discovering = true
        viewModelScope.launch {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val lock = wifi?.createMulticastLock("lumen-discovery")?.apply { setReferenceCounted(false); acquire() }
            val result = withContext(Dispatchers.IO) { runCatching { Onvif.discover() } }
            lock?.release()
            discovering = false
            result.onSuccess { found ->
                discovered.clear(); discovered.addAll(found)
            }.onFailure { setupResult = it.message }
        }
    }

    fun testConnection(setup: Setup) = runSetup(setup, save = false)
    fun addDevice(setup: Setup) = runSetup(setup, save = true)

    private fun runSetup(setup: Setup, save: Boolean) {
        if (setupBusy) return
        setupBusy = true
        setupResult = null
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { DeviceSetup.prepare(setup) } }
            setupBusy = false
            result.onSuccess { device ->
                val summary = "${device.cameras.size} camera(s)" + if (device.serial.isNotBlank()) ", serial ${device.serial}" else ""
                if (save) {
                    credentials.setPassword(device.id, setup.password)
                    passwords[device.id] = setup.password
                    save(settings.copy(devices = settings.devices + device))
                    setupResult = null
                    message = "Added ${device.name}: $summary"
                    selected = cameras.indexOfFirst { it.device.id == device.id }.coerceAtLeast(0)
                    screen = Screen.Live
                } else {
                    setupResult = "Connected: $summary"
                }
            }.onFailure { setupResult = it.message ?: "Connection failed" }
        }
    }

    fun removeDevice(device: Device) {
        val keys = cameras.filter { it.device.id == device.id }.map { it.key }.toSet()
        keys.forEach { key -> recordings[key]?.let { stopRecording(key, it) }; releaseLive(key) }
        credentials.remove(device.id)
        passwords.remove(device.id)
        save(settings.copy(devices = settings.devices.filter { it.id != device.id }, order = settings.order - keys))
        selected = selected.coerceIn(0, (cameras.size - 1).coerceAtLeast(0))
        expanded = false
    }

    // ---------- Playback ----------
    var playbackKey by mutableStateOf<String?>(null); private set
    var playbackDate by mutableStateOf(LocalDate.now()); private set
    var ranges by mutableStateOf<List<ArchiveRange>>(emptyList()); private set
    var rangesLoading by mutableStateOf(false); private set
    var playbackError by mutableStateOf<String?>(null); private set
    var zoom by mutableStateOf(Zoom.Day)
    var cursor by mutableIntStateOf(0)
    var position by mutableIntStateOf(0); private set
    var archivePlayer by mutableStateOf<ExoPlayer?>(null); private set
    var archiveStatus by mutableStateOf(Status.Connecting); private set
    var clip by mutableStateOf<Clip?>(null); private set
    var clipPosition by mutableStateOf(0L to 0L); private set
    var speed by mutableStateOf(1f); private set
    var archiveQuality by mutableStateOf<StreamQuality?>(null); private set
    var paused by mutableStateOf(false); private set
    private var archiveStartSecond = 0
    /** Content seconds per second of stream time: the RTSP Scale the recorder was asked for. */
    private var archiveScale = 1f
    /** True while the archive plays from an HTTP `.dav` download instead of RTSP. */
    private var archiveDownload = false
    /** Set once a download fails for this camera, so later fast plays use RTSP Scale. */
    private var downloadBroken = false
    /** Identifies the current archive load, so late callbacks from an old one are ignored. */
    private var archiveLoad = 0
    private var rangeRequest = 0
    private var ticker: Job? = null
    private var archiveTexture: TextureView? = null

    val playbackCamera: CameraRef? get() = cameras.firstOrNull { it.key == playbackKey }

    fun openPlayback(key: String? = selectedCamera?.key) {
        releaseAllLive()
        expanded = false
        screen = Screen.Playback
        val target = cameras.firstOrNull { it.key == key && it.device.supportsArchive }
            ?: cameras.firstOrNull { it.device.supportsArchive }
        playbackKey = target?.key
        if (target != null) loadDay(playbackDate) else stopArchive()
        startTicker()
    }

    fun closePlayback() {
        stopArchive()
        ticker?.cancel()
        screen = Screen.Live
    }

    fun choosePlaybackCamera(key: String) {
        if (key == playbackKey && clip == null) return
        playbackKey = key
        archiveQuality = null
        downloadBroken = false
        loadDay(playbackDate)
    }

    fun shiftDay(delta: Long) = chooseDay(playbackDate.plusDays(delta))

    fun chooseDay(day: LocalDate) {
        if (day.isAfter(LocalDate.now()) || playbackCamera == null) return
        loadDay(day)
    }

    private fun loadDay(day: LocalDate) {
        val ref = playbackCamera ?: return
        clip = null
        playbackDate = day
        ranges = emptyList()
        playbackError = null
        rangesLoading = true
        val request = ++rangeRequest
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { DahuaArchive.day(ref.device, ref.camera.channel, day, password(ref.device)) }
            }
            // A newer day or camera was chosen while this one loaded: drop the stale answer.
            if (request != rangeRequest) return@launch
            rangesLoading = false
            result.onSuccess { found ->
                ranges = found
                val start = ArchiveStart.pick(day, found, LocalDateTime.now())
                if (start == null) {
                    stopArchive(); playbackError = "No recordings on this day"
                } else {
                    cursor = start
                    playArchiveAt(start)
                }
            }.onFailure {
                playbackError = it.message ?: "Archive search failed"
                cursor = 0
            }
        }
    }

    fun playArchiveAt(second: Int) {
        val ref = playbackCamera ?: return
        clip = null
        val start = second.coerceIn(0, 86_398)
        val startTime = playbackDate.atStartOfDay().plusSeconds(start.toLong())
        // 2x and 4x download the recording over HTTP and play every frame faster locally.
        // RTSP Scale would make the recorder send keyframes only, which looks like a slideshow.
        val download = speed in DOWNLOAD_SPEEDS && !downloadBroken
        val load = ++archiveLoad
        val source = runCatching {
            if (download) {
                // 8x of the main stream is more than a phone decoder can do; the substream is light enough.
                val quality = if (speed >= 8f && currentArchiveQuality() != null) StreamQuality.Sd else currentArchiveQuality()
                Players.davSource(
                    DahuaArchive.downloadUrls(ref.device, ref.camera.channel, startTime, quality),
                    ref.device.username, password(ref.device),
                ) { recorded ->
                    // The recorder starts at the keyframe before the requested time; align the timeline to it.
                    viewModelScope.launch {
                        if (archiveLoad == load && kotlin.math.abs(recorded - start) < 600) archiveStartSecond = recorded
                    }
                }
            } else {
                // Above 1x RTSP Scale makes the recorder send footage already sped up but paced in
                // real time (the applied rate), so the player stays at 1x.
                val scale = if (speed > 1f) speed else 1f
                Players.rtspSource(
                    ref.device.replay(ref.camera, startTime, password(ref.device), currentArchiveQuality()),
                    settings.forceTcp, scale = scale,
                )
            }
        }.getOrElse { playbackError = it.message; return }
        if (archivePlayer != null && archiveDownload != download) {
            archivePlayer?.release()
            archivePlayer = null
        }
        archiveDownload = download
        val player = archivePlayer ?: newArchivePlayer(download)
        archiveStartSecond = start
        position = start
        cursor = start
        archiveStatus = Status.Connecting
        playbackError = null
        paused = false
        archiveScale = if (!download && speed > 1f) speed else 1f
        player.setPlaybackSpeed(if (archiveScale > 1f) 1f else speed)
        // Fast playback is video only: recorders send no audio under Scale, and the
        // download extractor emits video alone. A selected audio track would stall the player.
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_AUDIO, speed > 1f)
            .build()
        player.setMediaSource(source)
        player.playWhenReady = true
        player.prepare()
    }

    fun playClip(value: Clip) {
        stopArchive()
        clip = value
        val player = Players.local(context).also { attachArchiveListener(it) }
        archivePlayer = player
        archiveStatus = Status.Connecting
        paused = false
        player.volume = if (unmuted == ARCHIVE_KEY) 1f else 0f
        player.setMediaSource(Players.localSource(context, value.uri))
        player.setPlaybackSpeed(speed)
        player.playWhenReady = true
        player.prepare()
    }

    fun deleteClip(value: Clip) {
        if (clip == value) stopArchive()
        runCatching {
            val uri = android.net.Uri.parse(value.uri)
            if (uri.scheme == "file") java.io.File(uri.path!!).delete() else context.contentResolver.delete(uri, null, null)
        }
        save(settings.copy(clips = settings.clips - value))
    }

    private fun newArchivePlayer(download: Boolean): ExoPlayer =
        (if (download) Players.download(context) else Players.live(context)).also {
        attachArchiveListener(it)
        it.volume = if (unmuted == ARCHIVE_KEY) 1f else 0f
        archivePlayer = it
    }

    private fun attachArchiveListener(player: ExoPlayer) {
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) archiveStatus = Status.Playing
                // A download covers one hour; continue with the next recorded footage.
                if (state == Player.STATE_ENDED && archivePlayer === player && clip == null && archiveDownload) {
                    val next = ranges.mapNotNull { ArchiveStart.secondsOf(playbackDate, it) }
                        .firstOrNull { (_, end) -> end > position + 1 }
                    if (next == null) {
                        org.lumennvr.app.media.DebugLog.e("LumenPlayer", "download ended at $position; no more footage today")
                        paused = true
                    } else {
                        val from = maxOf(position + 1, next.first)
                        org.lumennvr.app.media.DebugLog.e("LumenPlayer", "download ended at $position; continuing at $from")
                        playArchiveAt(from)
                    }
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                if (archivePlayer !== player) return
                org.lumennvr.app.media.DebugLog.e("LumenPlayer", "Archive failed: ${error.errorCodeName}", error)
                // The HTTP download is the newer path; if it fails, fall back to RTSP Scale.
                if (clip == null && archiveDownload) {
                    downloadBroken = true
                    message = "Fast download playback failed (${Players.describe(error)}). Using the stream instead."
                    playArchiveAt(position)
                    return
                }
                // Many recorders only keep the main stream, so an SD archive request fails. Fall back to HD.
                if (clip == null && currentArchiveQuality() == StreamQuality.Sd) {
                    archiveQuality = StreamQuality.Hd
                    message = "This recorder has no SD recording for this camera. Playing HD."
                    playArchiveAt(position)
                    return
                }
                // If the recorder refuses fast playback, drop back to normal speed.
                if (clip == null && archiveScale > 1f) {
                    speed = 1f
                    message = "The recorder does not support fast playback here. Playing at 1×."
                    playArchiveAt(position)
                    return
                }
                archiveStatus = Status.Error
                playbackError = Players.describe(error)
            }
        })
    }

    fun stopArchive() {
        archivePlayer?.release()
        archivePlayer = null
        archiveTexture = null
        clip = null
        recordings[ARCHIVE_KEY]?.let { stopRecording(ARCHIVE_KEY, it) }
    }

    fun togglePause() {
        val player = archivePlayer ?: return
        paused = !paused
        player.playWhenReady = !paused
    }

    /** One button steps through 0.5x, 1x, 2x, 4x, 8x and wraps around. */
    fun cycleSpeed() {
        speed = SPEEDS[(SPEEDS.indexOf(speed) + 1) % SPEEDS.size]
        // 8x downloads a different stream (SD), so only 2x <-> 4x can stay on the running download.
        if (clip != null || (archiveDownload && speed in SAME_DOWNLOAD && archivePlayer?.playbackParameters?.speed in SAME_DOWNLOAD &&
                archiveStatus != Status.Error)) {
            // Local clips and a running download change speed in the player, without reloading.
            archivePlayer?.setPlaybackSpeed(speed)
        } else if (playbackCamera != null && archivePlayer != null) {
            playArchiveAt(position) // the recorder only applies a new Scale on a fresh PLAY
        }
    }

    /** The archive stream quality: the user's choice, else the camera's configured stream. */
    fun currentArchiveQuality(): StreamQuality? {
        val ref = playbackCamera ?: return null
        return archiveQuality ?: ref.device.liveQuality(ref.camera)
    }

    fun toggleArchiveQuality() {
        val current = currentArchiveQuality() ?: return
        archiveQuality = if (current == StreamQuality.Hd) StreamQuality.Sd else StreamQuality.Hd
        if (clip == null && archivePlayer != null) playArchiveAt(position)
    }

    /** Fast-forward / rewind by the current zoom step (archive) or 10 s (local clips). */
    fun skip(direction: Int) {
        if (clip != null) {
            val player = archivePlayer ?: return
            player.seekTo((player.currentPosition + direction * 10_000L).coerceAtLeast(0))
            return
        }
        playArchiveAt((position + direction * zoom.step).coerceIn(0, 86_398))
    }

    fun moveCursor(direction: Int) {
        cursor = (cursor + direction * zoom.step).coerceIn(0, 86_399)
    }

    fun attachArchiveTexture(view: TextureView?) { archiveTexture = view }

    fun archiveSnapshot() {
        val bitmap = archiveTexture?.bitmap ?: run { message = "No picture to capture yet"; return }
        saveSnapshot(bitmap, "playback-" + (clip?.cameraName ?: playbackCamera?.title ?: "camera"))
    }

    fun toggleArchiveMute() = toggleMute(ARCHIVE_KEY)

    fun toggleArchiveRecording() {
        recordings[ARCHIVE_KEY]?.let { stopRecording(ARCHIVE_KEY, it); return }
        if (clip != null) { message = "This clip is already saved on the device"; return }
        val ref = playbackCamera ?: return
        val url = runCatching {
            ref.device.replay(ref.camera, playbackDate.atStartOfDay().plusSeconds(position.toLong()), password(ref.device), currentArchiveQuality())
        }.getOrElse { message = it.message; return }
        val size = archivePlayer?.videoSize?.let { it.width to it.height }
        startRecording(ARCHIVE_KEY, "playback-${ref.title}", url, unmuted == ARCHIVE_KEY, size)
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker = viewModelScope.launch {
            while (isActive) {
                archivePlayer?.let { player ->
                    if (clip != null) {
                        clipPosition = player.currentPosition to player.duration.coerceAtLeast(0)
                    } else if (archiveStatus == Status.Playing) {
                        position = (archiveStartSecond + player.currentPosition * archiveScale / 1000).toInt().coerceIn(0, 86_399)
                    }
                }
                delay(500)
            }
        }
    }

    // ---------- Lifecycle ----------
    fun onBackground() {
        releaseAllLive()
        archivePlayer?.playWhenReady = false
    }

    fun onForeground() {
        if (screen == Screen.Playback) archivePlayer?.playWhenReady = !paused
    }

    private fun save(next: Settings) {
        settings = next
        runCatching { store.save(next) }.onFailure { message = "Could not save settings: ${it.message}" }
    }

    override fun onCleared() {
        recordings.values.forEach { runCatching { it.stop() } }
        recordings.clear()
        releaseAllLive()
        archivePlayer?.release()
    }

    companion object {
        const val ARCHIVE_KEY = "#archive"
        val SPEEDS = listOf(0.5f, 1f, 2f, 4f, 8f)
        val DOWNLOAD_SPEEDS = setOf(2f, 4f, 8f)
        private val SAME_DOWNLOAD = setOf(2f, 4f)
    }
}
