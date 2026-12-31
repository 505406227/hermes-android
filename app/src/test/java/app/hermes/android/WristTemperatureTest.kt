package app.hermes.android

import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Temperature
import androidx.health.connect.client.units.TemperatureDelta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

class WristTemperatureTest {
    private val start = Instant.parse("2026-11-01T08:00:00Z")

    private fun record(
        location: Int,
        baseline: Temperature? = Temperature.celsius(34.25),
    ) = SkinTemperatureRecord(
        startTime = start,
        endTime = start.plusSeconds(60),
        startZoneOffset = ZoneOffset.ofHours(8),
        endZoneOffset = null,
        metadata = Metadata.manualEntry(),
        deltas = listOf(SkinTemperatureRecord.Delta(start.plusSeconds(30), TemperatureDelta.celsius(-0.25))),
        baseline = baseline,
        measurementLocation = location,
    )

    @Test
    fun fingerToeAndUnspecifiedMeasurementsCannotStandInForTheWrist() {
        val readings =
            listOf(
                record(SkinTemperatureRecord.MEASUREMENT_LOCATION_FINGER),
                record(SkinTemperatureRecord.MEASUREMENT_LOCATION_TOE),
                record(SkinTemperatureRecord.MEASUREMENT_LOCATION_UNKNOWN),
            )
        assertTrue(readings.flatMap(SkinTemperatureRecord::wristTemperaturePoints).isEmpty())
        val sample =
            (readings + record(SkinTemperatureRecord.MEASUREMENT_LOCATION_WRIST))
                .flatMap(SkinTemperatureRecord::wristTemperaturePoints)
                .single()
        assertEquals(34.0, sample.value, 0.0001)
        assertEquals(start.plusSeconds(30), sample.time)
        assertEquals(ZoneOffset.ofHours(8), sample.zoneOffset)
    }

    @Test
    fun aWristDeltaNeedsItsOwnBaseline() {
        assertTrue(record(SkinTemperatureRecord.MEASUREMENT_LOCATION_WRIST, null).wristTemperaturePoints().isEmpty())
    }
}
