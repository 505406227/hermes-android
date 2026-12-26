package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneId

class TaskTimestampDisplayTest {
    private val phone = ZoneId.of("Asia/Shanghai")
    private val next = "2034-12-30T01:00:00Z"

    @Test
    fun localEventsUseShortDeviceTimeAndRetainTheDateAcrossMidnight() {
        for (source in listOf(null, "", "  ", "Asia/Shanghai", " Asia/Shanghai ")) {
            assertEquals("2034-12-30 09:00", taskDeviceTime(next, source, phone))
        }
        assertEquals("2035-01-01 00:10", taskDeviceTime("2034-12-31T16:10:00Z", deviceZone = phone))
    }

    @Test
    fun foreignSchedulesKeepThePhoneOffsetAndNeverReinterpretTheInstant() {
        val kathmandu = ZoneId.of("Asia/Kathmandu")
        assertEquals("2034-12-30 06:45 +05:45", taskDeviceTime(next, "Asia/Shanghai", kathmandu))
        assertEquals("2034-12-30 09:00 +08:00", taskDeviceTime(next, "Missing/Region", phone))
        assertEquals("2034-12-30 01:00 Z", taskDeviceTime(next, "Asia/Shanghai", ZoneId.of("UTC")))
    }

    @Test
    fun repeatedWallTimeRetainsBothOffsetsEvenOnTheSamePhone() {
        val ny = ZoneId.of("America/New_York")
        assertEquals("2026-11-01 01:30 -04:00", taskDeviceTime("2026-11-01T05:30:00Z", ny.id, ny))
        assertEquals("2026-11-01 01:30 -05:00", taskDeviceTime("2026-11-01T06:30:00Z", ny.id, ny))
        assertEquals("2026-11-01 02:30", taskDeviceTime("2026-11-01T07:30:00Z", ny.id, ny))
    }

    @Test
    fun scheduleConfirmationsRemainExplicitAndMalformedValuesStayVisible() {
        assertEquals("2034-12-30 09:00 +08:00", taskTimestamp(next, phone))
        assertEquals("一次 · 2034-12-30 09:00 +08:00", TaskSchedule("once", next, "").label(phone, phone.id))
        for (original in listOf("", "waiting", "2034-12-30T01:00:00")) {
            assertEquals(original, taskDeviceTime(original, deviceZone = phone))
        }
    }
}
