package org.lumennvr.app.net

import org.lumennvr.app.data.Camera
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID
import javax.xml.parsers.DocumentBuilderFactory

data class Discovery(val address: String, val endpoint: String, val name: String)

object Xml {
    fun parse(text: String): Document? = runCatching {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = true
        runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        factory.newDocumentBuilder().parse(text.byteInputStream(Charsets.UTF_8))
    }.getOrNull()

    fun elements(root: Node, localName: String): List<Element> {
        val list = when (root) {
            is Document -> root.getElementsByTagNameNS("*", localName)
            is Element -> root.getElementsByTagNameNS("*", localName)
            else -> return emptyList()
        }
        return (0 until list.length).map { list.item(it) as Element }
    }

    fun text(root: Node, localName: String): String? =
        elements(root, localName).firstOrNull()?.textContent?.trim()?.takeIf { it.isNotEmpty() }

    fun escape(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}

object Onvif {
    private const val MULTICAST = "239.255.255.250"
    private const val PORT = 3702

    /**
     * WS-Discovery probe for ONVIF NetworkVideoTransmitter devices on every active IPv4 interface.
     * The caller must hold a Wi-Fi MulticastLock on Android.
     */
    fun discover(timeoutMs: Long = 3000): List<Discovery> {
        val probe = """<s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope" xmlns:a="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery" xmlns:n="http://www.onvif.org/ver10/network/wsdl"><s:Header><a:MessageID>urn:uuid:${UUID.randomUUID()}</a:MessageID><a:To>urn:schemas-xmlsoap-org:ws:2005:04:discovery</a:To><a:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</a:Action></s:Header><s:Body><d:Probe><d:Types>n:NetworkVideoTransmitter</d:Types></d:Probe></s:Body></s:Envelope>"""
            .toByteArray(Charsets.UTF_8)
        val group = InetAddress.getByName(MULTICAST)
        val addresses = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
        }.getOrDefault(emptyList())
        val sockets = (addresses.map { InetSocketAddress(it, 0) } + InetSocketAddress(0)).mapNotNull { bind ->
            runCatching {
                DatagramSocket(bind).apply {
                    soTimeout = 100
                    send(DatagramPacket(probe, probe.size, group, PORT))
                }
            }.getOrNull()
        }
        if (sockets.isEmpty()) throw IOException("Could not send discovery on an active network interface")
        val results = sortedMapOf<String, Discovery>()
        val stop = System.currentTimeMillis() + timeoutMs
        val buffer = ByteArray(16384)
        try {
            while (System.currentTimeMillis() < stop) {
                for (socket in sockets) {
                    while (true) {
                        val packet = DatagramPacket(buffer, buffer.size)
                        try {
                            socket.receive(packet)
                        } catch (_: SocketTimeoutException) {
                            break
                        }
                        val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        for (match in discoveryMatches(text, packet.address.hostAddress ?: continue)) {
                            results[match.address] = match
                        }
                        if (System.currentTimeMillis() >= stop) break
                    }
                }
            }
        } finally {
            sockets.forEach { it.close() }
        }
        return results.values.toList()
    }

    /** Parses ProbeMatches and rewrites the XAddr host to the responder's address. */
    fun discoveryMatches(xml: String, peer: String): List<Discovery> {
        val document = Xml.parse(xml) ?: return emptyList()
        return Xml.elements(document, "ProbeMatch").mapNotNull { node ->
            val endpoint = Xml.text(node, "XAddrs")?.split(Regex("\\s+"))
                ?.mapNotNull { runCatching { URI(it) }.getOrNull() }
                ?.firstOrNull { it.scheme == "http" || it.scheme == "https" } ?: return@mapNotNull null
            val rewritten = URI(endpoint.scheme, null, peer, endpoint.port, endpoint.path, endpoint.query, null)
            val name = Xml.text(node, "Scopes").orEmpty().split(Regex("\\s+"))
                .firstNotNullOfOrNull { it.removePrefix("onvif://www.onvif.org/name/").takeIf { s -> s != it } }
                ?.replace("%20", " ") ?: "ONVIF device"
            Discovery(peer, rewritten.toString(), name)
        }
    }

    private fun envelope(header: String, body: String) =
        """<s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope" xmlns:d="http://www.onvif.org/ver10/device/wsdl" xmlns:m="http://www.onvif.org/ver10/media/wsdl" xmlns:t="http://www.onvif.org/ver10/schema" xmlns:w="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd" xmlns:u="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd">$header<s:Body>$body</s:Body></s:Envelope>"""

    fun usernameToken(username: String, password: String, nonce: ByteArray, created: String): String {
        val sha = MessageDigest.getInstance("SHA-1")
        sha.update(nonce); sha.update(created.toByteArray()); sha.update(password.toByteArray(Charsets.UTF_8))
        val digest = Base64.getEncoder().encodeToString(sha.digest())
        val encodedNonce = Base64.getEncoder().encodeToString(nonce)
        return """<s:Header><w:Security><w:UsernameToken><w:Username>${Xml.escape(username)}</w:Username><w:Password Type="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest">$digest</w:Password><w:Nonce EncodingType="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary">$encodedNonce</w:Nonce><u:Created>$created</u:Created></w:UsernameToken></w:Security></s:Header>"""
    }

    /** Sends a SOAP call. HTTP digest is tried first; WS-UsernameToken is the fallback on auth faults. */
    fun soap(endpoint: String, username: String, password: String, action: String, body: String): String {
        val nonce = UUID.randomUUID().let {
            java.nio.ByteBuffer.allocate(16).putLong(it.mostSignificantBits).putLong(it.leastSignificantBits).array()
        }
        val created = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()
        val operation = action.substringAfterLast('/')
        return try {
            post(endpoint, username, password, action, envelope("", body),
                envelope(usernameToken(username, password, nonce, created), body))
        } catch (error: IOException) {
            throw IOException("ONVIF $operation: ${error.message}", error)
        }
    }

    private fun post(endpoint: String, username: String, password: String, action: String, message: String, legacy: String?): String {
        val headers = mapOf("Content-Type" to """application/soap+xml; charset=utf-8; action="$action"""")
        val response = try {
            Http.request(endpoint, "POST", username, password, message, headers)
        } catch (error: IOException) {
            throw IOException("Could not connect to the ONVIF service. Check its address, port, and HTTPS settings.", error)
        }
        var final = response
        if (response.status in listOf(200, 400, 500) && fault(response.body) != null && legacy != null && isAuthFault(response.body)) {
            final = Http.request(endpoint, "POST", username, password, legacy, headers)
        }
        fault(final.body)?.let { throw IOException(it) }
        return when (final.status) {
            in 200..299 -> final.body
            401, 403 -> throw IOException("The recorder rejected ONVIF access. Check the ONVIF account and permissions.")
            404 -> throw IOException("The recorder could not find its ONVIF service. Check the port and service settings.")
            else -> throw IOException("The recorder returned HTTP ${final.status} for the ONVIF request")
        }
    }

    private fun isAuthFault(payload: String) =
        listOf("NotAuthorized", "FailedAuthentication", "MessageExpired", "InvalidSecurityTimestamp").any { it in payload }

    fun fault(payload: String): String? {
        val doc = Xml.parse(payload) ?: return null
        val node = Xml.elements(doc, "Fault").firstOrNull() ?: return null
        val values = node.textContent.orEmpty()
        return when {
            "MessageExpired" in values || "InvalidSecurityTimestamp" in values ->
                "The recorder rejected the ONVIF timestamp. Check its date, time, and time zone."
            "NotAuthorized" in values || "FailedAuthentication" in values ->
                "ONVIF sign-in was rejected. Check the ONVIF account, permissions, and recorder clock."
            else -> "The recorder returned an ONVIF service fault"
        }
    }

    fun deviceSerial(endpoint: String, username: String, password: String): String {
        val result = soap(endpoint, username, password,
            "http://www.onvif.org/ver10/device/wsdl/GetDeviceInformation", "<d:GetDeviceInformation/>")
        val doc = Xml.parse(result) ?: throw IOException("Unreadable ONVIF response")
        return Xml.text(doc, "SerialNumber") ?: throw IOException("Recorder did not report a serial number")
    }

    fun cameras(endpoint: String, username: String, password: String): List<Camera> {
        val endpointHost = URI(endpoint).host
        val caps = soap(endpoint, username, password,
            "http://www.onvif.org/ver10/device/wsdl/GetCapabilities",
            "<d:GetCapabilities><d:Category>Media</d:Category></d:GetCapabilities>")
        val capsDoc = Xml.parse(caps) ?: throw IOException("Unreadable ONVIF response")
        val mediaAddr = Xml.elements(capsDoc, "Media").firstNotNullOfOrNull { Xml.text(it, "XAddr") }
            ?: throw IOException("Recorder did not advertise an ONVIF Media endpoint")
        val advertised = URI(mediaAddr)
        if (advertised.scheme != "http" && advertised.scheme != "https") throw IOException("Unexpected ONVIF Media endpoint")
        val media = URI(advertised.scheme, null, endpointHost, advertised.port, advertised.path, advertised.query, null).toString()
        val profiles = soap(media, username, password, "http://www.onvif.org/ver10/media/wsdl/GetProfiles", "<m:GetProfiles/>")
        val doc = Xml.parse(profiles) ?: throw IOException("Unreadable ONVIF response")
        val cameras = mutableListOf<Camera>()
        val sources = mutableSetOf<String>()
        for (profile in Xml.elements(doc, "Profiles").take(64)) {
            val token = profile.getAttribute("token").takeIf { it.isNotEmpty() } ?: continue
            val source = Xml.text(profile, "SourceToken") ?: token
            if (source in sources) continue
            val request = "<m:GetStreamUri><m:StreamSetup><t:Stream>RTP-Unicast</t:Stream><t:Transport><t:Protocol>RTSP</t:Protocol></t:Transport></m:StreamSetup><m:ProfileToken>${Xml.escape(token)}</m:ProfileToken></m:GetStreamUri>"
            val response = runCatching {
                soap(media, username, password, "http://www.onvif.org/ver10/media/wsdl/GetStreamUri", request)
            }.getOrNull() ?: continue
            val uriText = Xml.parse(response)?.let { Xml.text(it, "Uri") } ?: continue
            val uri = runCatching { URI(uriText) }.getOrNull() ?: continue
            if (uri.scheme != "rtsp" && uri.scheme != "rtsps") continue
            val rewritten = URI(uri.scheme, null, endpointHost, uri.port, uri.path, null, null).toString() +
                (uri.rawQuery?.let { "?$it" } ?: "")
            sources += source
            cameras += Camera(Xml.text(profile, "Name") ?: "Camera", rewritten, cameras.size + 1)
            if (cameras.size >= 32) break
        }
        if (cameras.isEmpty()) throw IOException("The recorder did not return a playable ONVIF media profile")
        return cameras
    }
}
