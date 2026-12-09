package org.lumennvr.app.media

import java.io.FilterOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import javax.net.SocketFactory

/**
 * Adds an RTSP `Scale` header to the PLAY request so a Dahua recorder streams its archive
 * faster than real time. Media3's RTSP client has no header option, so the request is
 * rewritten as it leaves the socket. The desktop app sets the same header through GStreamer.
 */
class ScaleSocketFactory(private val scale: Float) : SocketFactory() {
    override fun createSocket(): Socket = ScaleSocket(scale)
    override fun createSocket(host: String, port: Int): Socket =
        ScaleSocket(scale).apply { connect(InetSocketAddress(host, port)) }
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        ScaleSocket(scale).apply { bind(InetSocketAddress(localHost, localPort)); connect(InetSocketAddress(host, port)) }
    override fun createSocket(host: InetAddress, port: Int): Socket =
        ScaleSocket(scale).apply { connect(InetSocketAddress(host, port)) }
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        ScaleSocket(scale).apply { bind(InetSocketAddress(localAddress, localPort)); connect(InetSocketAddress(address, port)) }
}

private class ScaleSocket(private val scale: Float) : Socket() {
    private var output: OutputStream? = null
    private var input: java.io.InputStream? = null

    @Synchronized
    override fun getOutputStream(): OutputStream =
        output ?: PlayScaleStream(super.getOutputStream(), scale).also { output = it }

    /** Logs the recorder's RTSP replies (not the video data) so fast playback can be diagnosed. */
    @Synchronized
    override fun getInputStream(): java.io.InputStream =
        input ?: ReplyLogger(super.getInputStream()).also { input = it }
}

internal class PlayScaleStream(out: OutputStream, private val scale: Float) : FilterOutputStream(out) {
    override fun write(b: ByteArray, off: Int, len: Int) {
        val text = String(b, off, len, Charsets.US_ASCII)
        if (text.length > 4 && text[0].isLetter() && text.contains(" RTSP/1.0")) {
            runCatching { android.util.Log.e("LumenRtsp", ">> " + text.substringBefore("\r\n").substringBefore("://") + " … " + text.substringAfter("\r\n").replace(Regex("Authorization: [^\r]*"), "Authorization: …").take(400)) }
        }
        val rewritten = rewrite(text, scale)
        if (rewritten != null) runCatching { android.util.Log.e("LumenRtsp", "PLAY sent with Scale: $scale") }
        if (rewritten != null) out.write(rewritten.toByteArray(Charsets.US_ASCII)) else out.write(b, off, len)
    }

    companion object {
        /** Returns the PLAY request with a Scale header, or null when [message] is anything else. */
        fun rewrite(message: String, scale: Float): String? {
            if (!message.startsWith("PLAY ")) return null
            val end = message.indexOf("\r\n\r\n")
            if (end < 0 || message.contains("\r\nScale:", ignoreCase = true)) return null
            val value = if (scale == scale.toInt().toFloat()) "%.1f".format(Locale.US, scale) else scale.toString()
            return message.substring(0, end) + "\r\nScale: $value" + message.substring(end)
        }
    }
}

/** Picks RTSP replies out of the interleaved stream and logs their headers. */
private class ReplyLogger(source: java.io.InputStream) : java.io.FilterInputStream(source) {
    private val line = StringBuilder()
    private var logged = 0

    override fun read(): Int {
        val value = super.read()
        if (value >= 0) see(value)
        return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = super.read(b, off, len)
        for (i in off until off + maxOf(n, 0)) see(b[i].toInt() and 0xff)
        return n
    }

    private fun see(value: Int) {
        if (logged >= 8) return
        if (line.isEmpty() && value != 'R'.code) return
        line.append(value.toChar())
        if (line.length == 5 && line.toString() != "RTSP/") { line.clear(); return }
        if (line.endsWith("\r\n\r\n") || line.length > 1500) {
            runCatching { android.util.Log.e("LumenRtsp", "<< " + line.toString().trim()) }
            logged++
            line.clear()
        }
    }
}
