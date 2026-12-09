package org.lumennvr.app.net

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom

class HttpStatusException(val status: Int, val body: String) : IOException("HTTP $status")

data class HttpResponse(val status: Int, val body: String)

/** Small blocking HTTP client with RFC 2617/7616 digest authentication. Call it off the main thread. */
object Http {
    private const val TIMEOUT_MS = 5000
    private const val MAX_BODY = 1 shl 20

    /**
     * Sends a request and answers one digest challenge if the server sends 401.
     * Returns the final response; 4xx/5xx are returned too so ONVIF faults can be read.
     */
    fun request(
        url: String,
        method: String = "GET",
        username: String,
        password: String,
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): HttpResponse {
        val first = send(url, method, body, headers, null)
        log("$method ${redact(url)} -> ${first.status}")
        if (first.status != 401) return first.response
        val challenge = first.challenges
            .firstNotNullOfOrNull { Digest.parse(it) }
            ?: throw IOException("The device requires an authentication method this app does not support")
        val target = URL(url).let { it.path.ifEmpty { "/" } + (it.query?.let { q -> "?$q" } ?: "") }
        val authorization = challenge.respond(method, target, username, password)
        log("challenge: ${first.challenges.joinToString(" | ")}")
        val second = send(url, method, body, headers, authorization)
        log("$method ${redact(url)} with digest -> ${second.status}" +
            if (second.status >= 400) " body=${second.response.body.take(200).replace("\r", "").replace("\n", " ")}" else "")
        return second.response
    }

    private fun redact(url: String) = url.substringBefore('?') + (if ('?' in url) "?" + url.substringAfter('?').take(60) else "")

    private fun log(message: String) {
        runCatching { android.util.Log.i("LumenHttp", message) }
    }

    fun get(url: String, username: String, password: String): String {
        val response = request(url, "GET", username, password)
        if (response.status !in 200..299) throw HttpStatusException(response.status, response.body)
        return response.body
    }

    private class Raw(val status: Int, val response: HttpResponse, val challenges: List<String>)

    private fun send(
        url: String,
        method: String,
        body: String?,
        headers: Map<String, String>,
        authorization: String?,
    ): Raw {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.requestMethod = method
            connection.useCaches = false
            headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
            authorization?.let { connection.setRequestProperty("Authorization", it) }
            if (body != null) {
                val bytes = body.toByteArray(Charsets.UTF_8)
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            val text = stream?.use { input ->
                val buffer = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                while (buffer.size() < MAX_BODY) {
                    val read = input.read(chunk)
                    if (read < 0) break
                    buffer.write(chunk, 0, read)
                }
                buffer.toString("UTF-8")
            } ?: ""
            val challenges = connection.headerFields.entries
                .filter { it.key.equals("WWW-Authenticate", ignoreCase = true) }
                .flatMap { it.value }
            return Raw(status, HttpResponse(status, text), challenges)
        } finally {
            connection.disconnect()
        }
    }
}

class Digest(
    val realm: String,
    val nonce: String,
    val qop: String?,
    val opaque: String?,
    val algorithm: String,
) {
    fun respond(
        method: String,
        uri: String,
        username: String,
        password: String,
        cnonce: String = randomCnonce(),
        nc: String = "00000001",
    ): String {
        val hash: (String) -> String = { hex(it, algorithm) }
        var ha1 = hash("$username:$realm:$password")
        if (algorithm.endsWith("-sess", ignoreCase = true)) ha1 = hash("$ha1:$nonce:$cnonce")
        val ha2 = hash("$method:$uri")
        val response = if (qop != null) hash("$ha1:$nonce:$nc:$cnonce:$qop:$ha2") else hash("$ha1:$nonce:$ha2")
        return buildString {
            append("Digest username=\"").append(quote(username)).append('"')
            append(", realm=\"").append(quote(realm)).append('"')
            append(", nonce=\"").append(quote(nonce)).append('"')
            append(", uri=\"").append(quote(uri)).append('"')
            if (qop != null) append(", qop=").append(qop).append(", nc=").append(nc).append(", cnonce=\"").append(cnonce).append('"')
            append(", response=\"").append(response).append('"')
            if (opaque != null) append(", opaque=\"").append(quote(opaque)).append('"')
            append(", algorithm=").append(algorithm)
        }
    }

    companion object {
        /** Parses a `WWW-Authenticate: Digest ...` header; returns null for other schemes. */
        fun parse(header: String): Digest? {
            val trimmed = header.trim()
            if (!trimmed.startsWith("Digest", ignoreCase = true)) return null
            val params = parseParams(trimmed.substring(6))
            val realm = params["realm"] ?: return null
            val nonce = params["nonce"] ?: return null
            val algorithm = params["algorithm"] ?: "MD5"
            if (!algorithm.uppercase().removeSuffix("-SESS").let { it == "MD5" || it == "SHA-256" }) return null
            val qop = params["qop"]?.split(',')?.map { it.trim() }?.let { options ->
                when {
                    "auth" in options -> "auth"
                    else -> null
                }
            }
            return Digest(realm, nonce, qop, params["opaque"], algorithm)
        }

        private fun parseParams(text: String): Map<String, String> {
            val result = mutableMapOf<String, String>()
            var i = 0
            while (i < text.length) {
                while (i < text.length && (text[i] == ',' || text[i].isWhitespace())) i++
                val keyStart = i
                while (i < text.length && text[i] != '=') i++
                if (i >= text.length) break
                val key = text.substring(keyStart, i).trim().lowercase()
                i++
                val value: String
                if (i < text.length && text[i] == '"') {
                    i++
                    val sb = StringBuilder()
                    while (i < text.length && text[i] != '"') {
                        if (text[i] == '\\' && i + 1 < text.length) i++
                        sb.append(text[i]); i++
                    }
                    i++
                    value = sb.toString()
                } else {
                    val start = i
                    while (i < text.length && text[i] != ',') i++
                    value = text.substring(start, i).trim()
                }
                result[key] = value
            }
            return result
        }

        private fun hex(value: String, algorithm: String): String {
            val name = if (algorithm.uppercase().startsWith("SHA-256")) "SHA-256" else "MD5"
            return MessageDigest.getInstance(name).digest(value.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }

        private fun quote(value: String) = value.replace("\\", "\\\\").replace("\"", "\\\"")

        private fun randomCnonce(): String {
            val bytes = ByteArray(8).also { SecureRandom().nextBytes(it) }
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
