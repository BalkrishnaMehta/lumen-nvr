package org.lumennvr.app.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DhavTest {
    private fun frame(type: Int, clockMs: Int, ext: ByteArray, payload: ByteArray): ByteArray {
        val length = DhavHeader.HEADER + ext.size + payload.size + DhavHeader.TRAILER
        val header = ByteArray(DhavHeader.HEADER)
        "DHAV".toByteArray().copyInto(header)
        header[4] = type.toByte()
        for (i in 0..3) header[12 + i] = (length ushr (8 * i)).toByte()
        // 2026-12-09 10:30:15
        val packed = (26 shl 26) or (12 shl 22) or (9 shl 17) or (10 shl 12) or (30 shl 6) or 15
        for (i in 0..3) header[16 + i] = (packed ushr (8 * i)).toByte()
        header[20] = clockMs.toByte(); header[21] = (clockMs ushr 8).toByte()
        header[22] = ext.size.toByte()
        return header + ext + payload + "dhav".toByteArray() + ByteArray(4)
    }

    @Test
    fun parsesVideoKeyframeHeader() {
        val ext = byteArrayOf(0x81.toByte(), 0, 0x0c, 0, 0x82.toByte(), 0, 0, 0, 0x00, 0x0a, 0xa0.toByte(), 0x05)
        val bytes = frame(0xFD, 0x1234, ext, ByteArray(100))
        val header = DhavHeader.parse(bytes)!!
        assertTrue(header.isVideo && header.isKeyFrame && header.valid)
        assertEquals(100, header.payloadLength)
        assertEquals(0x1234, header.clockMs)
        assertEquals("2026-12-09 10:30:15", header.recordedAt)
        assertEquals(Triple(0x0c, 2560, 1440), DhavHeader.extension(ext))
    }

    @Test
    fun rejectsOtherDataAndAudio() {
        assertNull(DhavHeader.parse("HTTP/1.1 200 OK\r\n\r\n".toByteArray() + ByteArray(8)))
        val audio = DhavHeader.parse(frame(0xF0, 0, ByteArray(0), ByteArray(10)))!!
        assertFalse(audio.isVideo)
    }

    @Test
    fun clockUnwrapsThe16BitCounter() {
        val clock = DhavClock()
        assertEquals(0L, clock.timeUs(65_000))
        assertEquals(500_000L, clock.timeUs(65_500))
        assertEquals(1_036_000L, clock.timeUs(500)) // wrapped past 65535
    }
}
