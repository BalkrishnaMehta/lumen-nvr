package org.lumennvr.app.data

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDateTime
import java.util.UUID

enum class Mode(val label: String) {
    Dahua("Dahua LAN / IP"),
    Onvif("ONVIF"),
    Rtsp("Direct RTSP"),
}

enum class StreamQuality(val label: String, val subtype: String) {
    Sd("SD", "1"),
    Hd("HD", "0"),
}

data class Camera(val name: String, val uri: String, val channel: Int)

data class Device(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val address: String,
    val serial: String,
    val username: String,
    val mode: Mode,
    val cameras: List<Camera>,
) {
    /** Dahua live feeds expose a main stream (subtype=0) and substream (subtype=1). */
    fun liveQuality(camera: Camera): StreamQuality? {
        if (mode != Mode.Dahua) return null
        val uri = runCatching { java.net.URI(camera.uri) }.getOrNull() ?: return null
        if (uri.path != "/cam/realmonitor") return null
        return when (Rtsp.queryValue(uri.rawQuery, "subtype")) {
            "0" -> StreamQuality.Hd
            "1" -> StreamQuality.Sd
            else -> null
        }
    }

    fun liveStream(camera: Camera, password: String, quality: StreamQuality?): String {
        var uri = camera.uri
        if (quality != null && liveQuality(camera) != null) {
            uri = Rtsp.replaceQueryValue(uri, "subtype", quality.subtype)
        }
        return Rtsp.withCredentials(uri, username, password)
    }

    val supportsArchive: Boolean get() = mode == Mode.Dahua

    /** Dahua RTSP archive URL starting at [start] and running to the end of that day. */
    fun replay(camera: Camera, start: LocalDateTime, password: String, quality: StreamQuality? = null): String {
        require(mode == Mode.Dahua) { "This connection exposes live video. Choose a local recording for playback." }
        val end = start.toLocalDate().atTime(23, 59, 59)
        require(start.isBefore(end)) { "Choose a time before the end of the day" }
        val base = java.net.URI(camera.uri)
        val port = if (base.port > 0) ":${base.port}" else ""
        val subtype = quality?.let { "&subtype=${it.subtype}" }.orEmpty()
        val uri = "${base.scheme}://${base.host}$port/cam/playback?channel=${camera.channel}$subtype" +
            "&starttime=${start.format(Rtsp.DAHUA_TIME)}&endtime=${end.format(Rtsp.DAHUA_TIME)}"
        return Rtsp.withCredentials(uri, username, password)
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("address", address).put("serial", serial)
        .put("username", username).put("mode", mode.name)
        .put("cameras", JSONArray(cameras.map {
            JSONObject().put("name", it.name).put("uri", it.uri).put("channel", it.channel)
        }))

    companion object {
        fun fromJson(json: JSONObject): Device {
            val cams = json.optJSONArray("cameras") ?: JSONArray()
            return Device(
                id = json.getString("id"),
                name = json.optString("name", "Recorder"),
                address = json.optString("address"),
                serial = json.optString("serial"),
                username = json.optString("username"),
                mode = runCatching { Mode.valueOf(json.optString("mode")) }.getOrDefault(Mode.Dahua),
                cameras = (0 until cams.length()).map { index ->
                    val cam = cams.getJSONObject(index)
                    Camera(cam.optString("name"), cam.getString("uri"), cam.optInt("channel", index + 1))
                },
            )
        }
    }
}

/** A recording saved on this device. */
data class Clip(
    val uri: String,
    val title: String,
    val cameraName: String,
    val startedAt: Long,
    val durationMs: Long,
) {
    fun toJson(): JSONObject = JSONObject().put("uri", uri).put("title", title)
        .put("camera", cameraName).put("startedAt", startedAt).put("durationMs", durationMs)

    companion object {
        fun fromJson(json: JSONObject) = Clip(
            json.getString("uri"), json.optString("title"), json.optString("camera"),
            json.optLong("startedAt"), json.optLong("durationMs"),
        )
    }
}

data class ArchiveRange(val start: LocalDateTime, val end: LocalDateTime)

/** Cameras per page offered in the grid. Eight keeps every tile decodable on phones and TV boxes. */
val LAYOUTS = listOf(1, 2, 4, 6, 8)

data class Settings(
    val devices: List<Device> = emptyList(),
    val layout: Int = 4,
    val forceTcp: Boolean = true,
    val clips: List<Clip> = emptyList(),
    /** Camera keys in the order the user arranged the grid. */
    val order: List<String> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("order", JSONArray(order))
        .put("devices", JSONArray(devices.map { it.toJson() }))
        .put("layout", layout)
        .put("forceTcp", forceTcp)
        .put("clips", JSONArray(clips.map { it.toJson() }))

    companion object {
        fun fromJson(json: JSONObject): Settings {
            val devices = json.optJSONArray("devices") ?: JSONArray()
            val clips = json.optJSONArray("clips") ?: JSONArray()
            val order = json.optJSONArray("order") ?: JSONArray()
            return Settings(
                order = (0 until order.length()).map { order.getString(it) },
                devices = (0 until devices.length()).mapNotNull {
                    runCatching { Device.fromJson(devices.getJSONObject(it)) }.getOrNull()
                },
                layout = json.optInt("layout", 4).takeIf { it in LAYOUTS } ?: 4,
                forceTcp = json.optBoolean("forceTcp", true),
                clips = (0 until clips.length()).mapNotNull {
                    runCatching { Clip.fromJson(clips.getJSONObject(it)) }.getOrNull()
                },
            )
        }
    }
}

/** RTSP URL helpers that run on the plain JVM so they can be unit tested. */
object Rtsp {
    val DAHUA_TIME: java.time.format.DateTimeFormatter =
        java.time.format.DateTimeFormatter.ofPattern("yyyy_MM_dd_HH_mm_ss")

    fun queryValue(rawQuery: String?, key: String): String? =
        rawQuery?.split('&')?.firstNotNullOfOrNull { pair ->
            val (k, v) = pair.split('=', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            v.takeIf { k == key }
        }

    fun replaceQueryValue(uri: String, key: String, value: String): String {
        val q = uri.indexOf('?')
        if (q < 0) return uri
        val pairs = uri.substring(q + 1).split('&').map { pair ->
            if (pair.substringBefore('=') == key) "$key=$value" else pair
        }
        return uri.substring(0, q + 1) + pairs.joinToString("&")
    }

    /** Puts percent-encoded credentials in the URL authority, as Media3's RTSP client expects. */
    fun withCredentials(uri: String, user: String, password: String): String {
        val schemeEnd = uri.indexOf("://")
        require(schemeEnd > 0) { "Invalid stream URL" }
        val scheme = uri.substring(0, schemeEnd).lowercase()
        require(scheme == "rtsp" || scheme == "rtsps") { "Enter an RTSP or RTSPS URL with a host" }
        var rest = uri.substring(schemeEnd + 3)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authorityEnd)
        val host = authority.substringAfterLast('@')
        require(host.isNotBlank()) { "Enter an RTSP or RTSPS URL with a host" }
        rest = rest.substring(authorityEnd)
        if (user.isEmpty() && password.isEmpty()) return "$scheme://$host$rest"
        val userInfo = buildString {
            append(encode(user))
            if (password.isNotEmpty()) append(':').append(encode(password))
        }
        return "$scheme://$userInfo@$host$rest"
    }

    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")
}
