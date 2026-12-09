package org.lumennvr.app.media

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import org.lumennvr.app.net.Digest
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Streams an HTTP download from a recorder that wants digest authentication
 * (Dahua `loadfile.cgi`). Media3's own HTTP source cannot answer a digest challenge.
 */
@OptIn(UnstableApi::class)
class DigestHttpDataSource(
    /** Alternative URLs for the same footage; the first that the server accepts is used. */
    private val candidates: List<String>,
    private val username: String,
    private val password: String,
) : BaseDataSource(true) {
    private var connection: HttpURLConnection? = null
    private var stream: InputStream? = null
    private var uri: Uri? = null
    private var opened = false
    private var total = 0L
    private var started = 0L
    private var logged = 0L

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        // Start with the variant that worked last time for this host.
        val first = working[dataSpec.uri.host]?.takeIf { it < candidates.size } ?: 0
        var lastStatus = 0
        var lastMessage: String? = null
        var lastHeaders: Map<String, List<String>> = emptyMap()
        for (index in (first until candidates.size) + (0 until first)) {
            val url = candidates[index]
            val connection = authorized(url, dataSpec)
            val status = connection.responseCode
            DebugLog.e(TAG, "GET variant $index ${url.substringAfter("/cgi-bin/")} -> $status ${connection.contentType}")
            if (status in 200..299) {
                working[dataSpec.uri.host ?: ""] = index
                this.connection = connection
                stream = connection.inputStream
                break
            }
            val body = runCatching { connection.errorStream?.use { it.readBytes().decodeToString().take(300) } }.getOrNull()
            DebugLog.e(TAG, "  rejected: ${body?.replace("\r", "")?.replace("\n", " ")}")
            lastStatus = status
            lastMessage = connection.responseMessage
            lastHeaders = connection.headerFields
            connection.disconnect()
            // Only a malformed or unknown request is worth another variant.
            if (status != 400 && status != 404) break
        }
        if (stream == null) {
            throw HttpDataSource.InvalidResponseCodeException(
                lastStatus, lastMessage, null, lastHeaders, dataSpec, ByteArray(0),
            )
        }
        // The recorder streams a growing file; positions past 0 are only used after a failed load.
        if (dataSpec.position > 0) skip(dataSpec.position)
        opened = true
        total = 0
        started = System.currentTimeMillis()
        logged = started
        transferStarted(dataSpec)
        return C.LENGTH_UNSET.toLong()
    }

    /** Connects to [url], answering one digest challenge. */
    private fun authorized(url: String, dataSpec: DataSpec): HttpURLConnection {
        val connection = connect(url, null)
        if (connection.responseCode != 401) return connection
        val challenge = connection.headerFields.entries
            .filter { it.key != null && it.key.equals("WWW-Authenticate", ignoreCase = true) }
            .flatMap { it.value }
            .firstNotNullOfOrNull { Digest.parse(it) }
        connection.disconnect()
        if (challenge == null) throw failure(dataSpec, "No digest challenge")
        val target = URL(url).let { it.path + (it.query?.let { q -> "?$q" } ?: "") }
        return connect(url, challenge.respond("GET", target, username, password))
    }

    private fun connect(url: String, authorization: String?): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 8_000
            readTimeout = 20_000
            useCaches = false
            setRequestProperty("Accept-Encoding", "identity")
            authorization?.let { setRequestProperty("Authorization", it) }
        }

    private fun skip(bytes: Long) {
        val input = stream ?: return
        val scratch = ByteArray(64 * 1024)
        var left = bytes
        while (left > 0) {
            val read = input.read(scratch, 0, minOf(left, scratch.size.toLong()).toInt())
            if (read < 0) throw IOException("Stream ended while resuming")
            left -= read
        }
    }

    private fun failure(spec: DataSpec, message: String) = HttpDataSource.HttpDataSourceException(
        message, spec, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, HttpDataSource.HttpDataSourceException.TYPE_OPEN,
    )

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val read = (stream ?: return C.RESULT_END_OF_INPUT).read(buffer, offset, length)
        if (read < 0) {
            DebugLog.e(TAG, "end of download after ${total / 1024} KiB")
            return C.RESULT_END_OF_INPUT
        }
        if (total == 0L) {
            DebugLog.e(TAG, "first bytes: " + buffer.copyOfRange(offset, offset + minOf(read, 16))
                .joinToString(" ") { "%02x".format(it) })
        }
        total += read
        val now = System.currentTimeMillis()
        if (now - logged > 5_000) {
            logged = now
            DebugLog.e(TAG, "downloaded ${total / 1024} KiB at ${total * 8 / 1000 / maxOf(1, (now - started) / 1000)} kbit/s")
        }
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        runCatching { stream?.close() }
        connection?.disconnect()
        stream = null
        connection = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    class Factory(
        private val candidates: List<String>,
        private val username: String,
        private val password: String,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = DigestHttpDataSource(candidates, username, password)
    }

    companion object {
        const val TAG = "LumenDav"
        private val working = java.util.concurrent.ConcurrentHashMap<String, Int>()
    }
}
