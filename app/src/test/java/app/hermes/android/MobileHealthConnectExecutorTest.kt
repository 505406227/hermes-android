package app.hermes.android

import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

class MobileHealthConnectExecutorTest {
    private val utc = ZoneId.of("UTC")
    private val fixedClock = Clock.fixed(Instant.parse("2026-05-10T12:00:00Z"), utc)

    private class FakeHealthBackend(
        var availabilityState: HealthConnectAvailability = HealthConnectAvailability.Available,
    ) : HealthConnectBackend {
        val summed = mutableMapOf<String, List<HealthIntervalSample>>()
        val measured = mutableMapOf<String, List<HealthPointSample>>()
        var bloodPressure: List<HealthBloodPressureSample> = emptyList()
        var sleepNights: List<HealthSleepNightRecord> = emptyList()
        var mindfulness: List<HealthIntervalSample> = emptyList()
        var workouts: List<HealthWorkoutRecord> = emptyList()
        val written = mutableListOf<HealthLogEntry>()

        override fun availability(): HealthConnectAvailability = availabilityState

        override suspend fun grantedPermissions(): Set<String> = emptySet()

        override suspend fun readSummedIntervals(
            metric: String,
            start: Instant,
            end: Instant,
        ): List<HealthIntervalSample> = summed[metric].orEmpty()

        override suspend fun readMeasuredPoints(
            metric: String,
            start: Instant,
            end: Instant,
        ): List<HealthPointSample> = measured[metric].orEmpty()

        override suspend fun readBloodPressure(
            start: Instant,
            end: Instant,
        ): List<HealthBloodPressureSample> = bloodPressure

        override suspend fun readSleepNights(
            start: Instant,
            end: Instant,
        ): List<HealthSleepNightRecord> = sleepNights

        override suspend fun readMindfulnessIntervals(
            start: Instant,
            end: Instant,
        ): List<HealthIntervalSample> = mindfulness

        override suspend fun readWorkouts(
            start: Instant,
            end: Instant,
        ): List<HealthWorkoutRecord> = workouts

        override suspend fun writeEntries(entries: List<HealthLogEntry>): List<HealthLoggedRecord> {
            written.addAll(entries)
            return entries.mapIndexed { idx, entry -> HealthLoggedRecord(entry, "rec-$idx") }
        }
    }

    @Test
    fun permissionCatalogCoversAll34SupportedReadMetricsAnd12WriteMetrics() {
        assertEquals(34, HEALTH_ANDROID_SUPPORTED_METRICS.size)
        assertEquals(setOf("stand_minutes"), HEALTH_ANDROID_UNSUPPORTED_METRICS)
        assertTrue(HealthConnectPermissionCatalog.requiredReadPermissions(listOf("stand_minutes")).isEmpty())
        val allReadPerms = HealthConnectPermissionCatalog.requiredReadPermissions(HEALTH_ANDROID_SUPPORTED_METRICS)
        assertTrue(allReadPerms.size >= 18)
        val allWritePerms = HealthConnectPermissionCatalog.requiredWritePermissions(MOBILE_CONNECTOR_HEALTH_WRITE_METRICS)
        assertEquals(5, allWritePerms.size)
    }

    @Test
    fun summaryReturnsNullForMissingDataNeverZeroAndReportsStandMinutesUnavailable() =
        runTest {
            val backend = FakeHealthBackend()
            // Steps spanning bucket 0 and bucket 1 (50/50 split -> 600 + 600); bucket 2 empty -> NULL!
            backend.summed["steps"] =
                listOf(
                    HealthIntervalSample(
                        start = Instant.parse("2026-05-01T23:00:00Z"),
                        end = Instant.parse("2026-05-02T01:00:00Z"),
                        value = 1200.0,
                    ),
                )
            backend.measured["heart_rate"] =
                listOf(
                    HealthPointSample(Instant.parse("2026-05-01T10:00:00Z"), 60.0),
                    HealthPointSample(Instant.parse("2026-05-01T18:00:00Z"), 90.0),
                )
            val executor = MobileHealthConnectExecutor(backend, fixedClock)

            val result =
                executor.executeWireSummary(
                    arguments =
                        JSONObject()
                            .put("start", "2026-05-01T00:00:00Z")
                            .put("end", "2026-05-04T00:00:00Z")
                            .put(
                                "metrics",
                                JSONArray(listOf("steps", "water", "heart_rate", "weight", "stand_minutes")),
                            ),
                    allowedReadMetrics = setOf("steps", "water", "heart_rate", "weight", "stand_minutes"),
                )

            assertEquals("day", result.getString("interval"))
            val metrics = result.getJSONObject("metrics")

            // Steps split across day 1 & day 2; day 3 has NULL (never 0).
            val steps = metrics.getJSONObject("steps")
            assertEquals("count", steps.getString("unit"))
            assertEquals(1200.0, steps.getDouble("total"), 0.01)
            val stepSeries = steps.getJSONArray("series")
            assertEquals(3, stepSeries.length())
            assertEquals(600.0, stepSeries.getJSONObject(0).getDouble("value"), 0.01)
            assertEquals(600.0, stepSeries.getJSONObject(1).getDouble("value"), 0.01)
            assertTrue(stepSeries.getJSONObject(2).isNull("value"))

            // Completely empty summed metric (water) has total == NULL, NOT 0.
            val water = metrics.getJSONObject("water")
            assertEquals("ml", water.getString("unit"))
            assertTrue(water.isNull("total"))
            assertTrue(water.getJSONArray("series").getJSONObject(0).isNull("value"))

            // Measured metric with samples vs empty measured metric.
            val hr = metrics.getJSONObject("heart_rate")
            assertEquals(75.0, hr.getDouble("average"), 0.01)
            assertEquals(60.0, hr.getDouble("minimum"), 0.01)
            assertEquals(90.0, hr.getDouble("maximum"), 0.01)
            assertEquals(90.0, hr.getJSONObject("latest").getDouble("value"), 0.01)
            assertTrue(hr.getJSONArray("series").getJSONObject(1).isNull("average"))

            val weight = metrics.getJSONObject("weight")
            assertTrue(weight.isNull("average"))
            assertTrue(weight.isNull("latest"))

            // stand_minutes explicitly unavailable on Android.
            assertTrue(metrics.isNull("stand_minutes"))
            assertEquals("stand_minutes", result.getJSONArray("unavailable_metrics").getString(0))
            assertTrue(result.getJSONObject("unavailable_reasons").has("stand_minutes"))
        }

    @Test
    fun summaryAggregatesBloodPressureSleepMindfulnessAndCapsWorkoutsAt60() =
        runTest {
            val backend = FakeHealthBackend()
            backend.bloodPressure =
                listOf(
                    HealthBloodPressureSample(Instant.parse("2026-05-01T08:00:00Z"), 118.0, 76.0),
                    HealthBloodPressureSample(Instant.parse("2026-05-01T20:00:00Z"), 124.0, 82.0),
                )
            backend.sleepNights =
                listOf(
                    HealthSleepNightRecord(
                        start = Instant.parse("2026-05-01T22:00:00Z"),
                        end = Instant.parse("2026-05-02T06:00:00Z"),
                        stages =
                            listOf(
                                HealthSleepStageSample(
                                    Instant.parse("2026-05-01T22:00:00Z"),
                                    Instant.parse("2026-05-02T02:00:00Z"),
                                    HealthSleepStage.Core,
                                ),
                                HealthSleepStageSample(
                                    Instant.parse("2026-05-02T02:00:00Z"),
                                    Instant.parse("2026-05-02T03:30:00Z"),
                                    HealthSleepStage.Deep,
                                ),
                                HealthSleepStageSample(
                                    Instant.parse("2026-05-02T03:30:00Z"),
                                    Instant.parse("2026-05-02T05:30:00Z"),
                                    HealthSleepStage.Rem,
                                ),
                                HealthSleepStageSample(
                                    Instant.parse("2026-05-02T05:30:00Z"),
                                    Instant.parse("2026-05-02T06:00:00Z"),
                                    HealthSleepStage.Awake,
                                ),
                            ),
                    ),
                )
            backend.mindfulness =
                listOf(
                    HealthIntervalSample(
                        Instant.parse("2026-05-01T07:00:00Z"),
                        Instant.parse("2026-05-01T07:15:00Z"),
                        15.0,
                    ),
                )
            val workoutBase = Instant.parse("2026-05-01T06:00:00Z")
            backend.workouts =
                (1..75).map { idx ->
                    val s = workoutBase.plus(Duration.ofMinutes(idx.toLong() * 20))
                    HealthWorkoutRecord(
                        activityType = "running",
                        start = s,
                        end = s.plus(Duration.ofMinutes(15)),
                        source = "com.example.fitness",
                        title = "Run #$idx",
                    )
                }

            val executor = MobileHealthConnectExecutor(backend, fixedClock)
            val result =
                executor.executeWireSummary(
                    arguments =
                        JSONObject()
                            .put("start", "2026-05-01T00:00:00Z")
                            .put("end", "2026-05-03T00:00:00Z")
                            .put(
                                "metrics",
                                JSONArray(listOf("blood_pressure", "sleep", "mindful_minutes", "workouts")),
                            ),
                    allowedReadMetrics = setOf("blood_pressure", "sleep", "mindful_minutes", "workouts"),
                )
            val metrics = result.getJSONObject("metrics")

            val bp = metrics.getJSONObject("blood_pressure")
            assertEquals("mmHg", bp.getString("unit"))
            assertEquals(121.0, bp.getJSONObject("systolic").getDouble("average"), 0.01)
            assertEquals(79.0, bp.getJSONObject("diastolic").getDouble("average"), 0.01)

            val sleep = metrics.getJSONObject("sleep")
            assertEquals(7.5, sleep.getDouble("asleep"), 0.01)
            assertEquals(8.0, sleep.getDouble("in_bed"), 0.01)
            assertEquals(0.5, sleep.getDouble("awake"), 0.01)
            assertEquals(4.0, sleep.getJSONObject("stages").getDouble("core"), 0.01)
            assertEquals(1.5, sleep.getJSONObject("stages").getDouble("deep"), 0.01)
            assertEquals(2.0, sleep.getJSONObject("stages").getDouble("rem"), 0.01)
            assertEquals(1, sleep.getJSONArray("nights").length())

            val mindful = metrics.getJSONObject("mindful_minutes")
            assertEquals(1, mindful.getInt("sessions"))
            assertEquals(15.0, mindful.getDouble("total"), 0.01)

            val workouts = metrics.getJSONArray("workouts")
            assertEquals(HEALTH_MAX_WORKOUTS, workouts.length())
            assertEquals("Run #75", workouts.getJSONObject(0).getString("title"))
        }

    @Test
    fun summaryValidatesIntervalBoundsDefaultWeekAndAvailability() =
        runTest {
            val backend = FakeHealthBackend()
            val executor = MobileHealthConnectExecutor(backend, fixedClock)

            // >92 days defaults to "week".
            val longSpan =
                executor.executeWireSummary(
                    arguments =
                        JSONObject()
                            .put("start", "2026-01-01T00:00:00Z")
                            .put("end", "2026-05-01T00:00:00Z")
                            .put("metrics", JSONArray(listOf("steps"))),
                    allowedReadMetrics = setOf("steps"),
                )
            assertEquals("week", longSpan.getString("interval"))

            // hour interval > 4 days fails.
            try {
                executor.executeWireSummary(
                    arguments =
                        JSONObject()
                            .put("start", "2026-05-01T00:00:00Z")
                            .put("end", "2026-05-06T00:00:00Z")
                            .put("interval", "hour")
                            .put("metrics", JSONArray(listOf("steps"))),
                    allowedReadMetrics = setOf("steps"),
                )
                fail("Expected hour interval bound rejection")
            } catch (_: MobileHealthRequestException) {
            }

            // Unshared metric fails with permission exception.
            try {
                executor.executeWireSummary(
                    arguments =
                        JSONObject()
                            .put("start", "2026-05-01T00:00:00Z")
                            .put("end", "2026-05-02T00:00:00Z")
                            .put("metrics", JSONArray(listOf("heart_rate"))),
                    allowedReadMetrics = setOf("steps"),
                )
                fail("Expected MobileHealthPermissionException")
            } catch (_: MobileHealthPermissionException) {
            }

            // Unavailable SDK fails cleanly.
            backend.availabilityState = HealthConnectAvailability.ProviderUpdateRequired
            try {
                executor.executeWireSummary(
                    arguments =
                        JSONObject()
                            .put("start", "2026-05-01T00:00:00Z")
                            .put("end", "2026-05-02T00:00:00Z")
                            .put("metrics", JSONArray(listOf("steps"))),
                    allowedReadMetrics = setOf("steps"),
                )
                fail("Expected MobileHealthUnavailableException")
            } catch (_: MobileHealthUnavailableException) {
            }
        }

    @Test
    fun healthLogWritesAll12MetricsWithFixedUnitsAndEnforcesBounds() =
        runTest {
            val backend = FakeHealthBackend()
            val executor = MobileHealthConnectExecutor(backend, fixedClock)

            val entries =
                JSONArray()
                    .put(JSONObject().put("metric", "weight").put("value", 70.5))
                    .put(JSONObject().put("metric", "body_fat").put("value", 16.2))
                    .put(JSONObject().put("metric", "dietary_energy").put("value", 520).put("food", "Salmon bowl"))
                    .put(JSONObject().put("metric", "protein").put("value", 42).put("food", "Salmon bowl"))
                    .put(JSONObject().put("metric", "carbohydrates").put("value", 55))
                    .put(JSONObject().put("metric", "fat").put("value", 14))
                    .put(JSONObject().put("metric", "sugar").put("value", 6))
                    .put(JSONObject().put("metric", "fiber").put("value", 9))
                    .put(JSONObject().put("metric", "sodium").put("value", 650))
                    .put(JSONObject().put("metric", "caffeine").put("value", 95).put("food", "Espresso"))
                    .put(JSONObject().put("metric", "water").put("value", 350))
                    .put(
                        JSONObject()
                            .put("metric", "mindful_minutes")
                            .put("value", 10)
                            .put("date", "2026-05-10T08:00:00+08:00"),
                    )

            val response =
                executor.executeWireLog(
                    arguments = JSONObject().put("entries", entries),
                    allowedWriteMetrics = MOBILE_CONNECTOR_HEALTH_WRITE_METRICS,
                )
            assertEquals(12, response.getInt("count"))
            assertEquals(12, backend.written.size)
            val unitsByMetric = backend.written.associate { it.metric to it.unit }
            assertEquals("kg", unitsByMetric["weight"])
            assertEquals("%", unitsByMetric["body_fat"])
            assertEquals("kcal", unitsByMetric["dietary_energy"])
            assertEquals("grams", unitsByMetric["protein"])
            assertEquals("mg", unitsByMetric["sodium"])
            assertEquals("mg", unitsByMetric["caffeine"])
            assertEquals("ml", unitsByMetric["water"])
            assertEquals("minutes", unitsByMetric["mindful_minutes"])

            // Reject >20 entries, body_fat > 100, non-positive value, >1yr old date, unshared write metric.
            val tooMany = JSONArray()
            repeat(21) { tooMany.put(JSONObject().put("metric", "water").put("value", 100)) }
            assertLogError<MobileHealthRequestException> {
                executor.executeWireLog(JSONObject().put("entries", tooMany), MOBILE_CONNECTOR_HEALTH_WRITE_METRICS)
            }
            assertLogError<MobileHealthRequestException> {
                executor.executeWireLog(
                    JSONObject().put("entries", JSONArray().put(JSONObject().put("metric", "body_fat").put("value", 105))),
                    MOBILE_CONNECTOR_HEALTH_WRITE_METRICS,
                )
            }
            assertLogError<MobileHealthRequestException> {
                executor.executeWireLog(
                    JSONObject().put("entries", JSONArray().put(JSONObject().put("metric", "water").put("value", 0))),
                    MOBILE_CONNECTOR_HEALTH_WRITE_METRICS,
                )
            }
            assertLogError<MobileHealthRequestException> {
                executor.executeWireLog(
                    JSONObject().put(
                        "entries",
                        JSONArray().put(
                            JSONObject()
                                .put("metric", "water")
                                .put("value", 200)
                                .put("date", "2024-01-01T00:00:00Z"),
                        ),
                    ),
                    MOBILE_CONNECTOR_HEALTH_WRITE_METRICS,
                )
            }
            assertLogError<MobileHealthPermissionException> {
                executor.executeWireLog(
                    JSONObject().put("entries", JSONArray().put(JSONObject().put("metric", "weight").put("value", 70))),
                    allowedWriteMetrics = setOf("water"),
                )
            }
            assertFalse(backend.written.any { it.value <= 0.0 })
        }

    @Test
    fun skinTempSkipsMissingBaselineAndRestingEnergyPreservesPerDayGapsWithoutSmearing() =
        runTest {
            // Delta-only skin temperature (no baseline) returns null rather than fabricating 0.0 + delta.
            assertEquals(null, computeSkinTemperatureCelsius(baselineCelsius = null, deltaCelsius = 0.35))
            assertEquals(null, computeSkinTemperatureCelsius(baselineCelsius = null, deltaCelsius = -0.4))
            assertEquals(36.85, computeSkinTemperatureCelsius(baselineCelsius = 36.5, deltaCelsius = 0.35)!!, 0.001)

            // Multi-day total vs active energy: Day 1 has data, Day 2 is empty, Day 3 has data.
            val totalIntervals =
                listOf(
                    HealthIntervalSample(
                        Instant.parse("2026-05-01T00:00:00Z"),
                        Instant.parse("2026-05-02T00:00:00Z"),
                        1800.0,
                    ),
                    HealthIntervalSample(
                        Instant.parse("2026-05-03T00:00:00Z"),
                        Instant.parse("2026-05-04T00:00:00Z"),
                        1900.0,
                    ),
                )
            val activeIntervals =
                listOf(
                    HealthIntervalSample(
                        Instant.parse("2026-05-01T08:00:00Z"),
                        Instant.parse("2026-05-01T09:00:00Z"),
                        300.0,
                    ),
                    HealthIntervalSample(
                        Instant.parse("2026-05-03T18:00:00Z"),
                        Instant.parse("2026-05-03T19:00:00Z"),
                        400.0,
                    ),
                )
            val resting = computeRestingEnergyIntervals(totalIntervals, activeIntervals)
            assertEquals(2, resting.size)
            assertEquals(1500.0, resting[0].value, 0.01)
            assertEquals(1500.0, resting[1].value, 0.01)

            // Feed into executor summary: Day 2 MUST stay NULL (no smearing across days).
            val backend = FakeHealthBackend()
            backend.summed["resting_energy"] = resting
            val executor = MobileHealthConnectExecutor(backend, fixedClock)
            val summary =
                executor.executeWireSummary(
                    arguments =
                        JSONObject()
                            .put("start", "2026-05-01T00:00:00Z")
                            .put("end", "2026-05-04T00:00:00Z")
                            .put("metrics", JSONArray(listOf("resting_energy"))),
                    allowedReadMetrics = setOf("resting_energy"),
                )
            val series = summary.getJSONObject("metrics").getJSONObject("resting_energy").getJSONArray("series")
            assertEquals(1500.0, series.getJSONObject(0).getDouble("value"), 0.01)
            assertTrue(series.getJSONObject(1).isNull("value"))
            assertEquals(1500.0, series.getJSONObject(2).getDouble("value"), 0.01)
        }

    private suspend inline fun <reified T : Throwable> assertLogError(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected ${T::class.simpleName}")
        } catch (error: Throwable) {
            assertTrue("Expected ${T::class.simpleName} but got ${error::class.simpleName}", error is T)
        }
    }
}
