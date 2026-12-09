package org.lumennvr.app.net

import org.lumennvr.app.data.ArchiveRange
import org.lumennvr.app.data.Camera
import org.lumennvr.app.data.Device
import org.lumennvr.app.data.Mode
import org.lumennvr.app.data.StreamQuality
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

data class Setup(
    val mode: Mode,
    val address: String,
    val endpoint: String = "",
    val name: String = "",
    val serial: String = "",
    val username: String = "",
    val password: String = "",
    val channels: Int = 0,
    val substream: Boolean = true,
)

object DeviceSetup {
    /** Validates the input and asks the device for its serial and cameras. Blocking. */
    fun prepare(input: Setup): Device {
        var serial = input.serial.trim()
        var address = input.address.trim()
        val cameras: List<Camera> = when (input.mode) {
            Mode.Rtsp -> {
                val uri = runCatching { URI(address) }.getOrNull()
                    ?: throw IOException("Enter the complete RTSP URL")
                if ((uri.scheme != "rtsp" && uri.scheme != "rtsps") || uri.host == null) throw IOException("Enter an RTSP or RTSPS URL")
                if (uri.rawUserInfo != null) throw IOException("Use the username and password fields for RTSP credentials")
                address = uri.toString()
                listOf(Camera("Camera 1", address, 1))
            }
            Mode.Dahua, Mode.Onvif -> {
                val base = managementUrl(address)
                val endpoint = input.endpoint.ifBlank { base.resolve("/onvif/device_service").toString() }
                if (input.mode == Mode.Dahua) {
                    val reply = runCatching {
                        Http.get(base.resolve("/cgi-bin/magicBox.cgi?action=getSerialNo").toString(), input.username, input.password)
                    }.recoverCatching { cgiError ->
                        // A 401 means the password is wrong (or the account is locked). Trying ONVIF too
                        // would spend two more failed logins and lock Dahua accounts faster.
                        if ((cgiError as? HttpStatusException)?.status == 401) throw cgiError
                        "sn=" + Onvif.deviceSerial(endpoint, input.username, input.password)
                    }.getOrElse { throw IOException(explain(base, it), it) }
                    reply.lines().firstNotNullOfOrNull { it.trim().removePrefix("sn=").takeIf { s -> s != it.trim() } }
                        ?.takeIf { it.isNotBlank() }?.let { serial = it.trim() }
                    val channels = if (input.channels != 0) input.channels else {
                        val collect = runCatching {
                            positiveCount(Http.get(base.resolve("/cgi-bin/devVideoInput.cgi?action=getCollect").toString(), input.username, input.password), "result=")
                        }.getOrNull()
                        val remote = runCatching {
                            positiveCount(Http.get(base.resolve("/cgi-bin/magicBox.cgi?action=getProductDefinition&name=MaxRemoteInputChannels").toString(), input.username, input.password), "table.MaxRemoteInputChannels=")
                        }.getOrNull()
                        listOfNotNull(collect, remote).maxOrNull()
                            ?: throw IOException("The recorder did not report its channel count. Set Channels manually.")
                    }
                    (1..channels.coerceIn(1, 32)).map { channel ->
                        Camera(
                            "Channel $channel",
                            "rtsp://${hostForUrl(base.host)}:554/cam/realmonitor?channel=$channel&subtype=${if (input.substream) 1 else 0}",
                            channel,
                        )
                    }
                } else {
                    serial = Onvif.deviceSerial(endpoint, input.username, input.password)
                    Onvif.cameras(endpoint, input.username, input.password)
                }
            }
        }
        return Device(
            name = input.name.trim().ifEmpty { "Recorder" },
            address = address,
            serial = serial,
            username = input.username.trim(),
            mode = input.mode,
            cameras = cameras,
        )
    }

    /** Turns a failed CGI or ONVIF sign-in into a message that says what went wrong. */
    fun explain(base: URI, error: Throwable): String {
        val causes = generateSequence(error) { it.cause }.toList()
        val status = causes.filterIsInstance<HttpStatusException>().firstOrNull()?.status
        return when {
            status == 401 || causes.any { "rejected" in it.message.orEmpty() || "NotAuthorized" in it.message.orEmpty() } ->
                "The recorder rejected the username or password. Dahua recorders lock the account for a while after several wrong attempts."
            status != null -> "The recorder answered HTTP $status. Check that it is a Dahua device, or try ONVIF."
            causes.any { it is java.net.SocketTimeoutException || it is java.net.ConnectException || it is java.net.UnknownHostException } ->
                "Could not reach ${base.host}. Check the address and that this device is on the same network."
            else -> error.message ?: "Could not read the recorder identity"
        }
    }

    fun managementUrl(address: String): URI {
        val uri = runCatching { URI(if ("://" in address) address else "http://$address") }.getOrNull()
        if (uri == null || (uri.scheme != "http" && uri.scheme != "https") || uri.host == null || uri.rawUserInfo != null) {
            throw IOException("Enter the recorder IP address or HTTP(S) management URL")
        }
        return uri
    }

    private fun hostForUrl(host: String) = if (':' in host && !host.startsWith("[")) "[$host]" else host

    fun positiveCount(reply: String, prefix: String): Int? =
        reply.lines().firstNotNullOfOrNull { line -> line.trim().takeIf { it.startsWith(prefix) }?.removePrefix(prefix) }
            ?.trim()?.toIntOrNull()?.takeIf { it > 0 }
}

object DahuaArchive {
    private val CGI_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    /** Lists the recorded spans for one channel and day using mediaFileFind.cgi. Blocking. */
    fun day(device: Device, channel: Int, day: LocalDate, password: String): List<ArchiveRange> {
        val base = DeviceSetup.managementUrl(device.address)
        fun finder(vararg params: Pair<String, String>): String {
            // Older Dahua CGI parsers expect an escaped space (%20), not '+'.
            val query = params.joinToString("&") { (k, v) ->
                URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v, "UTF-8").replace("+", "%20")
            }
            return Http.get(base.resolve("/cgi-bin/mediaFileFind.cgi?$query").toString(), device.username, password)
        }
        val created = finder("action" to "factory.create")
        val handle = created.lines().firstNotNullOfOrNull { it.trim().takeIf { l -> l.startsWith("result=") }?.removePrefix("result=") }
            ?.trim()?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
            ?: throw IOException("Recorder did not provide an archive search handle")
        val date = day.toString()
        try {
            val response = finder(
                "action" to "findFile", "object" to handle,
                "condition.Channel" to channel.toString(),
                "condition.StartTime" to "$date 00:00:00",
                "condition.EndTime" to "$date 23:59:59",
            )
            if (response.lines().none { it.trim() == "OK" }) throw IOException("Recorder rejected the archive search")
            val ranges = mutableListOf<ArchiveRange>()
            var previous: String? = null
            while (true) {
                val reply = finder("action" to "findNextFile", "object" to handle, "count" to "100")
                val found = reply.lines().firstNotNullOfOrNull { it.trim().takeIf { l -> l.startsWith("found=") }?.removePrefix("found=") }
                    ?.trim()?.toIntOrNull() ?: throw IOException("Unexpected archive search response")
                if (found == 0) break
                if (reply == previous) throw IOException("Recorder repeated a page of archive results")
                ranges += parseRanges(reply)
                previous = reply
            }
            return ranges.sortedBy { it.start }
        } finally {
            runCatching { finder("action" to "close", "object" to handle) }
            runCatching { finder("action" to "destroy", "object" to handle) }
        }
    }

    /**
     * HTTP download URLs for the recorded `.dav` stream from [start] onwards, best guess first.
     * Firmware versions differ in what `loadfile.cgi` accepts, so the player tries them in order.
     * The stream arrives as fast as the network allows, so it can play at 2x or 4x with every frame.
     */
    fun downloadUrls(
        device: Device,
        channel: Int,
        start: LocalDateTime,
        quality: StreamQuality?,
        now: LocalDateTime = LocalDateTime.now(),
    ): List<String> {
        val base = DeviceSetup.managementUrl(device.address)
        var end = start.toLocalDate().atTime(23, 59, 59)
        // A window ending in the future is rejected by some recorders.
        if (end.isAfter(now)) end = now.minusSeconds(5)
        if (!end.isAfter(start)) end = start.plusMinutes(1)
        val hour = minOf(end, start.plusHours(1))
        fun time(t: LocalDateTime) = t.format(CGI_TIME).replace(" ", "%20")
        fun url(from: String, to: String, endTime: LocalDateTime, subtype: Boolean) = base.resolve(
            "/cgi-bin/loadfile.cgi?action=startLoad&channel=$channel&$from=${time(start)}&$to=${time(endTime)}" +
                (if (subtype && quality != null) "&subtype=${quality.subtype}" else ""),
        ).toString()
        // Tested on a Dahua NVR: a one-hour window is accepted, a window to the end of the day is not.
        return listOf(
            url("startTime", "endTime", hour, subtype = true),
            url("startTime", "endTime", hour, subtype = false),
            url("startTime", "endTime", end, subtype = true),
            url("starttime", "endtime", hour, subtype = false),
        ).distinct()
    }

    fun parseRanges(text: String): List<ArchiveRange> {
        val values = sortedMapOf<String, Pair<LocalDateTime?, LocalDateTime?>>()
        for (line in text.lines()) {
            val key = line.substringBefore('=', "").takeIf { it.isNotEmpty() } ?: continue
            val value = line.substringAfter('=').trim()
            val item = key.substringBefore("].", "").takeIf { it.isNotEmpty() } ?: continue
            val field = key.substringAfter("].")
            val time = runCatching { LocalDateTime.parse(value, CGI_TIME) }.getOrNull() ?: continue
            val pair = values[item] ?: (null to null)
            values[item] = when (field) {
                "StartTime" -> time to pair.second
                "EndTime" -> pair.first to time
                else -> pair
            }
        }
        return values.values.mapNotNull { (start, end) ->
            if (start != null && end != null && start.isBefore(end)) ArchiveRange(start, end) else null
        }
    }
}
