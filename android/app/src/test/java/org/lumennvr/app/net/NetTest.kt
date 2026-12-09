package org.lumennvr.app.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumennvr.app.data.Mode
import java.util.concurrent.atomic.AtomicInteger

class NetTest {
    @Test
    fun discoveryUsesTheRespondersAddress() {
        val results = Onvif.discoveryMatches(
            "<ProbeMatches><ProbeMatch><XAddrs>http://192.0.2.9:8080/onvif/device_service</XAddrs><Scopes>onvif://www.onvif.org/name/Store%20NVR</Scopes></ProbeMatch></ProbeMatches>",
            "192.0.2.4",
        )
        assertEquals(1, results.size)
        assertEquals("http://192.0.2.4:8080/onvif/device_service", results[0].endpoint)
        assertEquals("Store NVR", results[0].name)
    }

    @Test
    fun archiveRangesPairTimesByRecordIndex() {
        val ranges = DahuaArchive.parseRanges(
            "found=2\nitems[0].StartTime=2026-12-05 00:01:00\nitems[1].StartTime=2026-12-05 00:02:00\nitems[0].EndTime=2026-12-05 00:01:30",
        )
        assertEquals(1, ranges.size)
        assertEquals(30L, java.time.Duration.between(ranges[0].start, ranges[0].end).seconds)
    }

    @Test
    fun digestMatchesRfc2617Example() {
        val digest = Digest.parse("""Digest realm="testrealm@host.com", qop="auth,auth-int", nonce="dcd98b7102dd2f0e8b11d0f600bfb0c093", opaque="5ccc069c403ebaf9f0171e9517f40e41"""")!!
        val header = digest.respond("GET", "/dir/index.html", "Mufasa", "Circle Of Life", cnonce = "0a4f113b")
        assertTrue(header, header.contains("response=\"6629fae49393a05397450978507c4ef1\""))
        assertTrue(header.contains("opaque=\"5ccc069c403ebaf9f0171e9517f40e41\""))
    }

    @Test
    fun dahuaSetupImportsTheReportedSerialAndChannels() {
        val server = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val calls = AtomicInteger()
        val thread = Thread {
            runCatching {
                while (!server.isClosed) {
                    val socket = server.accept()
                    socket.use {
                        val reader = it.getInputStream().bufferedReader()
                        val request = reader.readLine().orEmpty()
                        var auth = false
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Authorization:", ignoreCase = true)) auth = true
                        }
                        calls.incrementAndGet()
                        val (head, body) = when {
                            !auth -> "401 Unauthorized\r\nWWW-Authenticate: Digest realm=\"fixture\", nonce=\"abc\", qop=\"auth\"" to ""
                            "getSerialNo" in request -> "200 OK" to "sn=FIXTURE-NVR\r\n"
                            "getCollect" in request -> "200 OK" to "result=2\r\n"
                            "getProductDefinition" in request -> "200 OK" to "table.MaxRemoteInputChannels=2\r\n"
                            else -> "404 Not Found" to ""
                        }
                        it.getOutputStream().write("HTTP/1.1 $head\r\nConnection: close\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray())
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val device = DeviceSetup.prepare(
                Setup(Mode.Dahua, "127.0.0.1:${server.localPort}", name = "Fixture", username = "operator", password = "secret"),
            )
            assertEquals("FIXTURE-NVR", device.serial)
            assertEquals(2, device.cameras.size)
            assertTrue(device.cameras[1].uri.endsWith("channel=2&subtype=1"))
            assertEquals("Channel 2", device.cameras[1].name)
            assertEquals(6, calls.get()) // three CGI calls, each challenged once
        } finally {
            server.close()
            thread.join(1000)
        }
    }

    @Test
    fun rtspSetupRejectsCredentialsInTheUrl() {
        val error = runCatching { DeviceSetup.prepare(Setup(Mode.Rtsp, "rtsp://u:p@cam/stream")) }.exceptionOrNull()
        assertEquals("Use the username and password fields for RTSP credentials", error?.message)
    }

    @Test
    fun annexBSplitsUnitsAndFindsParameterSets() {
        val data = byteArrayOf(0, 0, 0, 1, 0x67, 1, 2, 0, 0, 1, 0x68, 3, 0, 0, 0, 1, 0x65, 9)
        val units = org.lumennvr.app.media.AnnexB.units(data)
        assertEquals(listOf(7, 8, 5), units.map { org.lumennvr.app.media.AnnexB.h264Type(it) })
    }
}
