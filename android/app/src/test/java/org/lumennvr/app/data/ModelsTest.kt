package org.lumennvr.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDateTime

class ModelsTest {
    private val dahua = Device(
        name = "NVR", address = "192.0.2.5", serial = "", username = "admin", mode = Mode.Dahua,
        cameras = listOf(Camera("Channel 01", "rtsp://192.0.2.5:554/cam/realmonitor?channel=3&subtype=1", 3)),
    )

    @Test
    fun liveStreamSwitchesTheDahuaSubtypeAndEncodesCredentials() {
        val url = dahua.liveStream(dahua.cameras[0], "p@ss:w/rd", StreamQuality.Hd)
        assertEquals("rtsp://admin:p%40ss%3Aw%2Frd@192.0.2.5:554/cam/realmonitor?channel=3&subtype=0", url)
        assertEquals(StreamQuality.Sd, dahua.liveQuality(dahua.cameras[0]))
    }

    @Test
    fun replayRunsFromTheStartToTheEndOfThatDay() {
        val url = dahua.replay(dahua.cameras[0], LocalDateTime.of(2026, 12, 5, 10, 30, 0), "")
        assertEquals("rtsp://admin@192.0.2.5:554/cam/playback?channel=3&starttime=2026_12_05_10_30_00&endtime=2026_12_05_23_59_59", url)
    }

    @Test
    fun onvifCamerasHaveNoQualitySwitch() {
        assertNull(dahua.copy(mode = Mode.Onvif).liveQuality(dahua.cameras[0]))
    }

    @Test
    fun settingsRoundTripThroughJson() {
        val settings = Settings(devices = listOf(dahua), layout = 8, forceTcp = false, order = listOf("a", "b"))
        assertEquals(settings, Settings.fromJson(org.json.JSONObject(settings.toJson().toString())))
    }
}
