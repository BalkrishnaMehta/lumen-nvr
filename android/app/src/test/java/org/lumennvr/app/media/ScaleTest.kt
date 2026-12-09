package org.lumennvr.app.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScaleTest {
    @Test
    fun playRequestGetsAScaleHeader() {
        val play = "PLAY rtsp://nvr/cam/playback RTSP/1.0\r\nCSeq: 4\r\nRange: npt=0.000-\r\n\r\n"
        assertEquals(
            "PLAY rtsp://nvr/cam/playback RTSP/1.0\r\nCSeq: 4\r\nRange: npt=0.000-\r\nScale: 4.0\r\n\r\n",
            PlayScaleStream.rewrite(play, 4f),
        )
    }

    @Test
    fun otherRequestsPassThrough() {
        assertNull(PlayScaleStream.rewrite("DESCRIBE rtsp://nvr/ RTSP/1.0\r\nCSeq: 1\r\n\r\n", 2f))
    }
}
