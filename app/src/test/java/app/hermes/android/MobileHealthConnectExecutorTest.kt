package app.hermes.android

import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.NutritionRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Power
import kotlinx.coroutines.CancellationException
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
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset

class MobileHealthConnectExecutorTest {
    private val utc = ZoneId.of("UTC")
    private val fixedClock = Clock.fixed(Instant.parse("2026-05-10T12:00:00Z"), utc)

    private class FakeHealthBackend(
        var availabilityState: HealthConnectAvailability = HealthConnectAvailability.Available,
        val granted: MutableSet<String> =
            (
                HealthConnectPermissionCatalog.requiredReadPermissions(HEALTH_ANDROID_SUPPORTED_METRICS) +
                    HealthConnectPermissionCatalog.requiredWritePermissions(MOBILE_CONNECTOR_HEALTH_WRITE_METRICS) +
                    HealthConnectPermissionCatalog.backgroundReadPermission +
                    HealthConnectPermissionCatalog.historyReadPermission
            ).toMutableSet(),
        var nativeAggregation: Boolean = false,
    ) : HealthConnectBackend {
        val summed = mutableMapOf<String, List<HealthIntervalSample>>()
        val measured = mutableMapOf<String, List<HealthPointSample>>()
        val aggregates = mutableMapOf<Triple<String, Instant, Instant>, HealthAggregateResult>()
        val aggregateCalls = mutableListOf<Triple<String, Instant, Instant>>()
        val batchAggregateCalls = mutableListOf<Set<String>>()
        val groupedAggregateCalls = mutableListOf<Pair<Set<String>, HealthSummaryInterval>>()
        var groupedBuckets: List<HealthGroupedAggregateBucket>? = null
        var cyclingWindows: List<HealthTimeWindow> = emptyList()
        var bloodPressure: List<HealthBloodPressureSample> = emptyList()
        var sleepNights: List<HealthSleepNightRecord> = emptyList()
        var mindfulness: List<HealthIntervalSample> = emptyList()
        var workouts: List<HealthWorkoutRecord> = emptyList()
        val written = mutableListOf<HealthLogEntry>()
        var readCalls = 0
        var failBasalBatch = false
        val readMetrics = mutableListOf<String>()

        override fun availability(): HealthConnectAvailability = availabilityState

        override fun supportsNativeAggregation(): Boolean = nativeAggregation

        override suspend fun aggregateMetric(
            metric: String,
            start: Instant,
            end: Instant,
        ): HealthAggregateResult? {
            aggregateCalls.add(Triple(metric, start, end))
            return aggregates[Triple(metric, start, end)]
        }

        override suspend fun aggregateMetrics(
            metrics: Set<String>,
            start: Instant,
            end: Instant,
        ): Map<String, HealthAggregateResult> {
            batchAggregateCalls.add(metrics)
            if (failBasalBatch && "basal_calories" in metrics) error("basal unavailable")
            return metrics
                .mapNotNull { metric ->
                    aggregates[Triple(metric, start, end)]?.let { metric to it }
                }.toMap()
        }

        override suspend fun aggregateGrouped(
            metrics: Set<String>,
            start: OffsetDateTime,
            end: OffsetDateTime,
            interval: HealthSummaryInterval,
            checkActive: () -> Unit,
        ): List<HealthGroupedAggregateBucket>? {
            checkActive()
            groupedAggregateCalls.add(metrics to interval)
            val buckets = groupedBuckets ?: return null
            buckets.forEach { _ -> checkActive() }
            return buckets
        }

        override suspend fun readCyclingWindows(
            start: Instant,
            end: Instant,
        ): List<HealthTimeWindow> = cyclingWindows

        override suspend fun grantedPermissions(): Set<String> = granted.toSet()

        override suspend fun readSummedIntervals(
            metric: String,
            start: Instant,
            end: Instant,
        ): List<HealthIntervalSample> {
            readCalls++
            readMetrics.add(metric)
            return summed[metric].orEmpty()
        }

        override suspend fun readMeasuredPoints(
            metric: String,
            start: Instant,
            end: Instant,
        ): List<HealthPointSample> {
            readCalls++
            return measured[metric].orEmpty()
        }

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

    private val energyStart = Instant.parse("2026-05-01T00:00:00Z")

    private fun energyValues(
        total: Double?,
        active: Double?,
        basal: Double?,
    ) = mapOf(
        "total_calories" to HealthAggregateResult(total),
        "active_energy" to HealthAggregateResult(active),
        "basal_calories" to HealthAggregateResult(basal),
    )

    private fun FakeHealthBackend.addEnergyRecords(
        days: List<Map<String, HealthAggregateResult>>,
        start: Instant = energyStart,
    ) {
        for (metric in listOf("total_calories", "active_energy", "basal_calories")) {
            summed[metric] =
                days.mapIndexedNotNull { index, day ->
                    val time = start.plus(Duration.ofDays(index.toLong()))
                    day[metric]?.value?.let { HealthIntervalSample(time, time.plus(Duration.ofDays(1)), it, "example.$metric") }
                }
        }
    }

    private suspend fun energySummary(
        backend: FakeHealthBackend,
        overall: Map<String, HealthAggregateResult>,
        days: List<Map<String, HealthAggregateResult>>,
        metrics: Set<String> = setOf("resting_energy"),
    ): JSONObject {
        val end = energyStart.plus(Duration.ofDays(days.size.toLong()))
        for ((metric, value) in overall) backend.aggregates[Triple(metric, energyStart, end)] = value
        backend.groupedBuckets =
            days.mapIndexed { index, values ->
                val day = energyStart.plus(Duration.ofDays(index.toLong()))
                HealthGroupedAggregateBucket(day, day.plus(Duration.ofDays(1)), values)
            }
        return MobileHealthConnectExecutor(backend, fixedClock)
            .executeWireSummary(
                arguments =
                    JSONObject()
                        .put("start", energyStart.toString())
                        .put("end", end.toString())
                        .put("interval", "day")
                        .put("metrics", JSONArray(metrics)),
                allowedReadMetrics = metrics,
            ).getJSONObject("metrics")
    }

    @Test
    fun missingActiveEnergyUsesOnlyTheGrantedBasalAggregateForThatPeriod() =
        runTest {
            val backend = FakeHealthBackend(nativeAggregation = true)
            val days = List(7) { day -> energyValues(2000.0, null, if (day == 3) null else 1500.0) }
            backend.addEnergyRecords(days)
            val result =
                energySummary(
                    backend,
                    energyValues(14000.0, null, 10500.0),
                    days,
                    setOf("active_energy", "resting_energy"),
                )
            assertTrue(result.getJSONObject("active_energy").isNull("total"))
            val resting = result.getJSONObject("resting_energy")
            assertTrue(resting.isNull("total"))
            val series = resting.getJSONArray("series")
            assertEquals(1500.0, series.getJSONObject(0).getDouble("value"), 0.01)
            assertTrue(series.getJSONObject(3).isNull("value"))
            assertEquals(2, backend.batchAggregateCalls.size)
            assertEquals(2, backend.groupedAggregateCalls.size)
            assertEquals(setOf("basal_calories"), backend.batchAggregateCalls.last())
            assertEquals(setOf("basal_calories"), backend.groupedAggregateCalls.last().first)
        }

    @Test
    fun aMissingOrImpossiblePairIsNotZeroAndCannotBorrowAnotherDaysCalories() =
        runTest {
            val days =
                listOf(
                    energyValues(2000.0, null, 1500.0),
                    energyValues(null, 400.0, 1400.0),
                )
            for (granted in listOf(false, true)) {
                val backend = FakeHealthBackend(nativeAggregation = true)
                if (!granted) backend.granted.remove("android.permission.health.READ_BASAL_METABOLIC_RATE")
                backend.addEnergyRecords(days)
                val result = energySummary(backend, energyValues(2000.0, 400.0, 2900.0), days).getJSONObject("resting_energy")
                val series = result.getJSONArray("series")
                if (granted) {
                    assertEquals(2900.0, result.getDouble("total"), 0.01)
                    assertEquals(1500.0, series.getJSONObject(0).getDouble("value"), 0.01)
                    assertEquals(1400.0, series.getJSONObject(1).getDouble("value"), 0.01)
                } else {
                    assertTrue(result.isNull("total"))
                    assertTrue(series.getJSONObject(0).isNull("value"))
                    assertTrue(series.getJSONObject(1).isNull("value"))
                    assertTrue(backend.batchAggregateCalls.none { "basal_calories" in it })
                    assertTrue(backend.groupedAggregateCalls.none { "basal_calories" in it.first })
                    assertFalse("basal_calories" in backend.readMetrics)
                }
            }
        }

    @Test
    fun zeroIsMeasuredDataAndBadEnergyDoesNotBecomeZero() =
        runTest {
            val backend = FakeHealthBackend(nativeAggregation = true)
            val days =
                listOf(
                    energyValues(2000.0, 0.0, 800.0),
                    energyValues(2000.0, 2000.0, 800.0),
                    energyValues(2000.0, 2200.0, 900.0),
                    energyValues(2000.0, -20.0, -100.0),
                    energyValues(Double.NaN, 200.0, 0.0),
                    energyValues(1000.0, Double.POSITIVE_INFINITY, null),
                )
            backend.addEnergyRecords(days)
            val result = energySummary(backend, energyValues(0.0, 2200.0, null), days).getJSONObject("resting_energy")
            assertTrue(result.isNull("total"))
            val series = result.getJSONArray("series")
            assertEquals(2000.0, series.getJSONObject(0).getDouble("value"), 0.01)
            assertEquals(0.0, series.getJSONObject(1).getDouble("value"), 0.01)
            assertEquals(900.0, series.getJSONObject(2).getDouble("value"), 0.01)
            assertTrue(series.getJSONObject(3).isNull("value"))
            assertTrue(series.getJSONObject(4).isNull("value"))
            assertTrue(series.getJSONObject(5).isNull("value"))
            val day = energyValues(2000.0, 0.0, 1500.0)
            val one = energySummary(backend, day, listOf(day)).getJSONObject("resting_energy")
            assertEquals(2000.0, one.getDouble("total"), 0.01)
        }

    @Test
    fun activeEnergyOnlyDoesNotReadBasalOrTotalCalories() =
        runTest {
            val backend = FakeHealthBackend(nativeAggregation = true)
            val day = energyValues(2000.0, 0.0, 1500.0)
            val result = energySummary(backend, day, listOf(day, day), setOf("active_energy"))
            assertFalse(result.has("resting_energy"))
            assertEquals(setOf("active_energy"), backend.batchAggregateCalls.single())
            assertEquals(setOf("active_energy"), backend.groupedAggregateCalls.single().first)
            assertTrue(backend.readMetrics.isEmpty())
        }

    @Test
    fun rawRestingEnergyRequiresValidOverlappingActivityIncludingAnExplicitZero() {
        val end = energyStart.plus(Duration.ofDays(1))
        val total = HealthIntervalSample(energyStart, end, 2000.0)
        val totals = listOf(total)
        assertTrue(computeRestingEnergyIntervals(totals, emptyList()).isEmpty())
        assertTrue(computeRestingEnergyIntervals(totals, listOf(total.copy(start = end, end = end.plusSeconds(3600)))).isEmpty())
        assertTrue(computeRestingEnergyIntervals(totals, listOf(total.copy(value = 2001.0))).isEmpty())
        val zero = computeRestingEnergyIntervals(totals, listOf(total.copy(value = 0.0)))
        assertEquals(2000.0, zero.single().value, 0.01)
    }

    @Test
    fun rawBasalRecordFillsOnlyUnpairedIntervalsAndPreservesExplicitZero() =
        runTest {
            val second = energyStart.plus(Duration.ofDays(1))
            val end = second.plus(Duration.ofDays(1))
            val measured = HealthIntervalSample(energyStart, second, 0.0)
            val firstOnly = listOf(measured)
            val complete = supplementRestingEnergy(firstOnly, energyStart, second, {}) { error("already measured") }
            assertEquals(firstOnly, complete)
            val basal = HealthIntervalSample(energyStart, end, 3000.0, "scale")
            val filled =
                supplementRestingEnergy(firstOnly, energyStart, end, {}) {
                    listOf(basal)
                }
            assertEquals(listOf(measured, basal.copy(start = second, value = 1500.0)), filled)
            val backend = FakeHealthBackend()
            backend.summed["resting_energy"] = filled
            val result = energySummary(backend, emptyMap(), listOf(emptyMap(), emptyMap())).getJSONObject("resting_energy")
            assertEquals(1500.0, result.getDouble("total"), 0.01)
            val series = result.getJSONArray("series")
            assertEquals(0.0, series.getJSONObject(0).getDouble("value"), 0.01)
            assertEquals(1500.0, series.getJSONObject(1).getDouble("value"), 0.01)
        }

    @Test
    fun invalidSamplesSurvivePairingAndBasalFillingOnlyForTheAffectedDay() =
        runTest {
            val second = energyStart.plus(Duration.ofDays(1))
            val end = second.plus(Duration.ofDays(1))
            val first = HealthIntervalSample(energyStart, second, 2000.0)
            val basal = HealthIntervalSample(energyStart, end, 3000.0)
            val activity = first.copy(value = 100.0)
            for (bad in listOf(-1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
                val broken = first.copy(value = bad)
                val cases =
                    listOf(
                        computeRestingEnergyIntervals(listOf(broken), listOf(activity)) to listOf(basal),
                        computeRestingEnergyIntervals(listOf(first), listOf(activity, broken)) to listOf(basal),
                        computeRestingEnergyIntervals(emptyList(), listOf(broken)) to listOf(basal),
                        emptyList<HealthIntervalSample>() to listOf(basal, broken),
                    )
                for ((measured, fallback) in cases) {
                    val backend = FakeHealthBackend()
                    backend.summed["resting_energy"] = supplementRestingEnergy(measured, energyStart, end, {}) { fallback }
                    val result = energySummary(backend, emptyMap(), listOf(emptyMap(), emptyMap())).getJSONObject("resting_energy")
                    assertTrue(result.isNull("total"))
                    val days = result.getJSONArray("series")
                    assertTrue(days.getJSONObject(0).isNull("value"))
                    assertEquals(1500.0, days.getJSONObject(1).getDouble("value"), 0.001)
                }
            }
        }

    @Test
    fun equalTimeBasalUpdatesCannotCreateAnInvalidEmptySegment() =
        runTest {
            val end = energyStart.plus(Duration.ofDays(1))
            val rate = Power.kilocaloriesPerDay(1600.0)
            val record = BasalMetabolicRateRecord(energyStart, ZoneOffset.UTC, rate, Metadata.manualEntry())
            val earlier = BasalMetabolicRateRecord(energyStart, ZoneOffset.UTC, Power.kilocaloriesPerDay(1400.0), Metadata.manualEntry())
            val segments = basalEnergyIntervals(listOf(earlier, record, record), energyStart, end)
            assertEquals(1, segments.size)
            assertEquals(energyStart, segments.single().start)
            assertEquals(end, segments.single().end)
            assertEquals(1600.0, segments.single().value, 0.001)
            val backend = FakeHealthBackend(nativeAggregation = true)
            backend.summed["basal_calories"] = segments
            val day = energyValues(null, null, 1600.0)
            val result = energySummary(backend, day, listOf(day)).getJSONObject("resting_energy")
            assertEquals(1600.0, result.getDouble("total"), 0.001)
            assertEquals(1600.0, result.getJSONArray("series").getJSONObject(0).getDouble("value"), 0.001)
        }

    @Test
    fun invalidUnderlyingEnergyDoesNotBorrowBasalButAMissingPairCanStillBeZero() =
        runTest {
            val days = listOf(energyValues(2000.0, 100.0, 1500.0), energyValues(null, null, 0.0))
            for (metric in listOf("active_energy", "total_calories")) {
                val backend = FakeHealthBackend(nativeAggregation = true)
                backend.addEnergyRecords(days)
                val measured = backend.summed.getValue(metric).single()
                backend.summed[metric] = listOf(measured, measured.copy(value = Double.NaN))
                val result = energySummary(backend, days.first(), days).getJSONObject("resting_energy")
                assertTrue(result.isNull("total"))
                assertTrue(result.getJSONArray("series").getJSONObject(0).isNull("value"))
                assertEquals(0.0, result.getJSONArray("series").getJSONObject(1).getDouble("value"), 0.001)
            }
        }

    @Test
    fun discardedAndOverflowingRecordsStillInvalidateTheirOwnPeriod() =
        runTest {
            val end = energyStart.plus(Duration.ofDays(1))
            val basal = energyValues(null, null, 1500.0)
            val second = energyValues(null, null, 1600.0)
            for (broken in listOf(
                HealthIntervalSample(energyStart, end, -1.0),
                HealthIntervalSample(energyStart, end, Double.POSITIVE_INFINITY),
                HealthIntervalSample(energyStart, energyStart.plusNanos(1L), Double.MAX_VALUE),
            )) {
                for (metric in listOf("total_calories", "active_energy", "basal_calories")) {
                    val backend = FakeHealthBackend(nativeAggregation = true)
                    backend.addEnergyRecords(listOf(basal, second))
                    backend.summed[metric] = backend.summed.getValue(metric) + broken
                    val result = energySummary(backend, second, listOf(basal, second)).getJSONObject("resting_energy")
                    assertTrue(result.isNull("total"))
                    assertTrue(result.getJSONArray("series").getJSONObject(0).isNull("value"))
                    assertEquals(1600.0, result.getJSONArray("series").getJSONObject(1).getDouble("value"), 0.001)
                    assertEquals(backend.readMetrics.distinct(), backend.readMetrics)
                }
            }
        }

    @Test
    fun platformCaloriesWithoutEnergyRecordsAreNotMeasurements() =
        runTest {
            // Android 14 returned these seven daily values and the last value as the weekly total.
            val reported = listOf(1564.5, 32397804.272, 32378573.961, 32421711.084, 32444061.395, 32404038.272, 32364011.149)
            for (values in listOf(reported, List(7) { 1564.5 }, List(7) { 0.0 })) {
                val backend = FakeHealthBackend(nativeAggregation = true)
                backend.measured["weight"] = listOf(HealthPointSample(energyStart, 72.4, "example.scale"))
                val days = values.map { energyValues(it + 250.0, 250.0, it) }
                val result = energySummary(backend, days.last(), days, setOf("resting_energy", "weight"))
                val resting = result.getJSONObject("resting_energy")
                assertTrue(resting.isNull("total"))
                for (index in values.indices) assertTrue(resting.getJSONArray("series").getJSONObject(index).isNull("value"))
                assertEquals(72.4, result.getJSONObject("weight").getDouble("average"), 0.001)
                assertFalse("example.scale" in result.toString())
                assertEquals(1, backend.batchAggregateCalls.size)
                assertEquals(1, backend.groupedAggregateCalls.size)
                assertTrue(backend.batchAggregateCalls.none { "basal_calories" in it })
                assertEquals(backend.readMetrics.distinct(), backend.readMetrics)
            }
        }

    @Test
    fun sparseEnergyRecordsOnlyValidateTheirOwnBuckets() =
        runTest {
            for (basalOnly in listOf(true, false)) {
                val backend = FakeHealthBackend(nativeAggregation = true)
                val onRecord = if (basalOnly) energyValues(null, null, 1400.0) else energyValues(1400.0, 0.0, null)
                val invented = if (basalOnly) energyValues(null, null, 1564.5) else energyValues(2000.0, 0.0, null)
                val days = List(7) { if (it == 3) onRecord else invented }
                backend.addEnergyRecords(List(7) { if (it == 3) onRecord else emptyMap() })
                val result = energySummary(backend, energyValues(32364011.149, 0.0, 32364011.149), days).getJSONObject("resting_energy")
                assertTrue(result.isNull("total"))
                for (index in days.indices) {
                    val entry = result.getJSONArray("series").getJSONObject(index)
                    if (index == 3) assertEquals(1400.0, entry.getDouble("value"), 0.001) else assertTrue(entry.isNull("value"))
                }
                assertEquals(backend.readMetrics.distinct(), backend.readMetrics)
            }
        }

    @Test
    fun mixedSourcesDoNotValidateEachOthersTotalsOrUnusedOverlaps() =
        runTest {
            val backend = FakeHealthBackend(nativeAggregation = true)
            val days = listOf(energyValues(2000.0, 500.0, 1700.0), energyValues(null, 400.0, 1400.0))
            backend.addEnergyRecords(days)
            val result = energySummary(backend, energyValues(2000.0, 900.0, 1400.0), days).getJSONObject("resting_energy")
            val series = result.getJSONArray("series")
            assertEquals(1500.0, series.getJSONObject(0).getDouble("value"), 0.001)
            assertEquals(1400.0, series.getJSONObject(1).getDouble("value"), 0.001)
            assertTrue(result.isNull("total"))
            assertFalse(result.has("source_overlap"))
            assertFalse(result.has("multiple_sources"))
        }

    @Test
    fun neitherSyntheticGapFillingNorSeparatedRecordsProveTheReportedAmount() =
        runTest {
            val backend = FakeHealthBackend(nativeAggregation = true)
            val half = energyStart.plus(Duration.ofHours(12))
            val end = energyStart.plus(Duration.ofDays(1))
            val reported = energyValues(2000.0, 200.0, 1700.0)
            backend.summed["total_calories"] = listOf(HealthIntervalSample(energyStart, half, 2000.0))
            backend.summed["active_energy"] = listOf(HealthIntervalSample(half, end, 200.0))
            backend.summed["basal_calories"] = listOf(HealthIntervalSample(half, end, 850.0))
            val separated = energySummary(backend, reported, listOf(reported)).getJSONObject("resting_energy")
            assertTrue(separated.isNull("total"))
            assertTrue(separated.getJSONArray("series").getJSONObject(0).isNull("value"))
            backend.summed["active_energy"] = listOf(HealthIntervalSample(energyStart, half, 200.0))
            val inflated = energyValues(32364011.149, 200.0, 1700.0)
            assertTrue(energySummary(backend, inflated, listOf(inflated)).getJSONObject("resting_energy").isNull("total"))
            val verified = energySummary(backend, reported, listOf(reported)).getJSONObject("resting_energy")
            assertEquals(1800.0, verified.getDouble("total"), 0.001)
        }

    @Test
    fun partiallyOverlappingDevicesOnlyContributeOncePerInterval() =
        runTest {
            val backend = FakeHealthBackend(nativeAggregation = true)
            val noon = energyStart.plus(Duration.ofHours(12))
            val evening = energyStart.plus(Duration.ofHours(18))
            val end = energyStart.plus(Duration.ofDays(1))
            backend.summed["basal_calories"] =
                listOf(
                    HealthIntervalSample(evening, end, 400.0, "example.second"),
                    HealthIntervalSample(noon, end, 782.25, "example.first"),
                )
            for (native in listOf(977.0, 791.125, 782.25)) {
                val day = energyValues(null, null, native)
                val result = energySummary(backend, day, listOf(day)).getJSONObject("resting_energy")
                if (native == 977.0) {
                    assertTrue(result.isNull("total"))
                    assertTrue(result.getJSONArray("series").getJSONObject(0).isNull("value"))
                    assertFalse(result.has("source_overlap"))
                } else {
                    assertEquals(native, result.getDouble("total"), 0.001)
                    assertTrue(result.getBoolean("source_overlap"))
                    assertFalse("example." in result.toString())
                }
            }
        }

    @Test
    fun afternoonReadingsCannotJustifyMorningGapFillsEvenFromMultipleDevices() =
        runTest {
            val noon = energyStart.plus(Duration.ofHours(12))
            val end = energyStart.plus(Duration.ofDays(1))
            val first = HealthIntervalSample(noon, end, 782.25, "example.first")
            val second = first.copy(value = 800.0, dataOrigin = "example.second")
            for (basal in listOf(true, false)) {
                for (samples in listOf(listOf(first), listOf(first, second))) {
                    val backend = FakeHealthBackend(nativeAggregation = true)
                    if (basal) {
                        backend.summed["basal_calories"] = samples
                    } else {
                        backend.summed["total_calories"] = samples
                        backend.summed["active_energy"] = listOf(first.copy(value = 0.0))
                    }
                    for (native in listOf(32397804.272, 1564.5, 0.0, 782.25, 800.0)) {
                        val row = if (basal) energyValues(null, null, native) else energyValues(native, 0.0, null)
                        val result = energySummary(backend, row, listOf(row)).getJSONObject("resting_energy")
                        val day = result.getJSONArray("series").getJSONObject(0)
                        if (samples.any { it.value == native }) {
                            assertEquals(native, result.getDouble("total"), 0.001)
                            assertEquals(native, day.getDouble("value"), 0.001)
                        } else {
                            assertTrue("basal=$basal devices=${samples.size} value=$native", result.isNull("total"))
                            assertTrue(day.isNull("value"))
                        }
                    }
                }
            }
        }

    @Test
    fun lazyBasalFailureLeavesThePrimaryBatchAndMeasuredDaysAvailable() =
        runTest {
            for (gap in listOf(false, true)) {
                val backend = FakeHealthBackend(nativeAggregation = true)
                backend.failBasalBatch = true
                val first = energyValues(2000.0, 500.0, 1100.0)
                val second = if (gap) energyValues(null, 300.0, 1400.0) else first
                val days = listOf(first, second)
                backend.addEnergyRecords(days)
                val overall = energyValues(4000.0, 1000.0, 2500.0) + ("steps" to HealthAggregateResult(14200.0))
                val summary = energySummary(backend, overall, days, setOf("steps", "resting_energy"))
                val result = summary.getJSONObject("resting_energy")
                assertEquals(14200.0, summary.getJSONObject("steps").getDouble("total"), 0.001)
                assertEquals(1500.0, result.getJSONArray("series").getJSONObject(0).getDouble("value"), 0.001)
                assertFalse("basal_calories" in backend.batchAggregateCalls.first())
                if (gap) {
                    assertTrue(result.isNull("total"))
                    assertTrue(result.getJSONArray("series").getJSONObject(1).isNull("value"))
                    assertEquals(setOf("basal_calories"), backend.batchAggregateCalls.last())
                } else {
                    assertEquals(3000.0, result.getDouble("total"), 0.001)
                    assertFalse("basal_calories" in backend.readMetrics)
                    assertEquals(1, backend.batchAggregateCalls.size)
                }
            }
        }

    @Test
    fun nonFinitePlatformValuesAreNotOrdinaryGapsOrPublicNumbers() =
        runTest {
            for (bad in listOf(-10.0, Double.NaN, Double.POSITIVE_INFINITY)) {
                val backend = FakeHealthBackend(nativeAggregation = true)
                val day = mapOf("active_energy" to AndroidHealthConnectBackend.aggregateResult("active_energy", bad))
                val valid = mapOf("active_energy" to HealthAggregateResult(412.0))
                val result =
                    energySummary(backend, valid, listOf(day, valid), setOf("active_energy")).getJSONObject("active_energy")
                assertTrue(result.isNull("total"))
                assertTrue(result.getJSONArray("series").getJSONObject(0).isNull("value"))
                assertEquals(412.0, result.getJSONArray("series").getJSONObject(1).getDouble("value"), 0.001)
                assertTrue(backend.readMetrics.isEmpty())
            }
            assertEquals(null, AndroidHealthConnectBackend.aggregateResult("protein", Double.NaN).value)
            val valid = mapOf("active_energy" to HealthAggregateResult(0.0))
            val gap =
                energySummary(
                    FakeHealthBackend(nativeAggregation = true),
                    valid,
                    listOf(emptyMap(), valid),
                    setOf("active_energy"),
                ).getJSONObject("active_energy")
            assertEquals(0.0, gap.getDouble("total"), 0.001)
        }

    @Test
    fun invalidEnergyInvalidatesOnlyItsBucketAndTheTotal() =
        runTest {
            for (metric in listOf("active_energy", "resting_energy")) {
                for (bad in listOf(-50.0, Double.NaN, Double.POSITIVE_INFINITY)) {
                    val backend = FakeHealthBackend()
                    val second = energyStart.plus(Duration.ofDays(1))
                    val first = HealthIntervalSample(energyStart, second, 100.0)
                    backend.summed[metric] =
                        listOf(first, first.copy(value = bad), HealthIntervalSample(second, second.plusSeconds(3600), 234.0))
                    val summary = energySummary(backend, emptyMap(), listOf(emptyMap(), emptyMap()), setOf(metric)).getJSONObject(metric)
                    assertTrue(summary.isNull("total"))
                    assertTrue(summary.getJSONArray("series").getJSONObject(0).isNull("value"))
                    assertEquals(234.0, summary.getJSONArray("series").getJSONObject(1).getDouble("value"), 0.001)
                }
            }
        }

    @Test
    fun aBasalResultFromADifferentPeriodCannotFillADay() =
        runTest {
            val backend = FakeHealthBackend(nativeAggregation = true)
            val end = energyStart.plus(Duration.ofDays(2))
            val combined = energyValues(4000.0, 1000.0, 3000.0)
            backend.addEnergyRecords(List(2) { energyValues(2000.0, 500.0, 1500.0) })
            for ((metric, value) in combined) backend.aggregates[Triple(metric, energyStart, end)] = value
            backend.groupedBuckets = listOf(HealthGroupedAggregateBucket(energyStart, end, combined))
            val summary =
                MobileHealthConnectExecutor(backend, fixedClock).executeWireSummary(
                    arguments =
                        JSONObject()
                            .put("start", energyStart.toString())
                            .put("end", end.toString())
                            .put("interval", "day")
                            .put("metrics", JSONArray(listOf("resting_energy", "active_energy"))),
                    allowedReadMetrics = setOf("resting_energy", "active_energy"),
                )
            assertTrue(summary.getJSONObject("metrics").getJSONObject("active_energy").isNull("total"))
            val resting = summary.getJSONObject("metrics").getJSONObject("resting_energy")
            assertTrue(resting.isNull("total"))
            assertTrue(resting.getJSONArray("series").getJSONObject(0).isNull("value"))
            assertTrue(resting.getJSONArray("series").getJSONObject(1).isNull("value"))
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

    @Test
    fun summaryDefaultsOmittedMetricsToSharedScopeOnlyAndEmitsBuckets() =
        runTest {
            val backend = FakeHealthBackend()
            backend.summed["steps"] =
                listOf(
                    HealthIntervalSample(
                        start = Instant.parse("2026-05-01T08:00:00Z"),
                        end = Instant.parse("2026-05-01T09:00:00Z"),
                        value = 2500.0,
                    ),
                )
            backend.measured["heart_rate"] =
                listOf(HealthPointSample(Instant.parse("2026-05-01T08:30:00Z"), 72.0))
            val executor = MobileHealthConnectExecutor(backend, fixedClock)

            // Upstream 2.0.4 allows omitting `metrics`: defaults ONLY to allowedReadMetrics (never unshared metrics).
            val result =
                executor.executeWireSummary(
                    arguments =
                        JSONObject()
                            .put("start", "2026-05-01T00:00:00Z")
                            .put("end", "2026-05-03T00:00:00Z"),
                    allowedReadMetrics = setOf("steps"),
                )
            val metrics = result.getJSONObject("metrics")
            assertTrue(metrics.has("steps"))
            assertFalse(metrics.has("heart_rate"))
            assertEquals(2500.0, metrics.getJSONObject("steps").getDouble("total"), 0.01)
            assertEquals(2, result.getJSONArray("buckets").length())

            // Empty allowedReadMetrics fails closed when metrics is omitted; empty or non-array `metrics` rejected.
            assertLogError<MobileHealthPermissionException> {
                executor.executeWireSummary(
                    arguments =
                        JSONObject()
                            .put("start", "2026-05-01T00:00:00Z")
                            .put("end", "2026-05-02T00:00:00Z"),
                    allowedReadMetrics = emptySet(),
                )
            }
            for (badMetrics in listOf<Any>(JSONArray(), "steps", 42)) {
                assertLogError<MobileHealthRequestException> {
                    executor.executeWireSummary(
                        arguments =
                            JSONObject()
                                .put("start", "2026-05-01T00:00:00Z")
                                .put("end", "2026-05-02T00:00:00Z")
                                .put("metrics", badMetrics),
                        allowedReadMetrics = setOf("steps"),
                    )
                }
            }
        }

    @Test
    fun healthLogAppliesUpstreamTopLevelDateAndFoodToNutritionEntriesAndValidatesBounds() =
        runTest {
            val backend = FakeHealthBackend()
            val executor = MobileHealthConnectExecutor(backend, fixedClock)

            // Upstream 2.0.4 schema places `date` and `food` at top level of `health.log` arguments.
            val topLevelArgs =
                JSONObject()
                    .put(
                        "entries",
                        JSONArray()
                            .put(JSONObject().put("metric", "dietary_energy").put("value", 320))
                            .put(JSONObject().put("metric", "protein").put("value", 24))
                            .put(JSONObject().put("metric", "water").put("value", 250)),
                    ).put("date", "2026-05-09T12:30:00+08:00")
                    .put("food", "Synthetic Oat Bowl")

            val result =
                executor.executeWireLog(
                    arguments = topLevelArgs,
                    allowedWriteMetrics = setOf("dietary_energy", "protein", "water"),
                )
            assertEquals(3, result.getInt("count"))
            assertEquals(3, backend.written.size)
            assertTrue(backend.written.all { it.date.toString() == "2026-05-09T12:30+08:00" })
            assertEquals("Synthetic Oat Bowl", backend.written[0].food)
            assertEquals("Synthetic Oat Bowl", backend.written[1].food)
            // Non-nutrition entries do not fabricate a food tag from top-level `food`.
            assertEquals(null, backend.written[2].food)

            // Invalid top-level date (>1y old, >24h future, non-string) or control-char food fail before writing.
            val writtenBefore = backend.written.size
            for (badArgs in listOf(
                JSONObject()
                    .put("entries", JSONArray().put(JSONObject().put("metric", "water").put("value", 200)))
                    .put("date", "2024-01-01T00:00:00Z"),
                JSONObject()
                    .put("entries", JSONArray().put(JSONObject().put("metric", "water").put("value", 200)))
                    .put("date", "2026-05-12T12:00:00Z"),
                JSONObject()
                    .put("entries", JSONArray().put(JSONObject().put("metric", "water").put("value", 200)))
                    .put("date", 12345),
                JSONObject()
                    .put("entries", JSONArray().put(JSONObject().put("metric", "protein").put("value", 10)))
                    .put("food", "bad\u0000food"),
            )) {
                assertLogError<MobileHealthRequestException> {
                    executor.executeWireLog(badArgs, setOf("water", "protein"))
                }
            }
            assertEquals(writtenBefore, backend.written.size)
        }

    @Test
    fun enforcesRealHealthConnectReadWriteBackgroundAndRestingEnergyPermissionsAtomically() =
        runTest {
            val summaryArgs =
                JSONObject()
                    .put("start", "2026-05-01T00:00:00Z")
                    .put("end", "2026-05-02T00:00:00Z")

            // 1. Read permission missing -> throws BEFORE reading (never masquerades as empty data).
            val readBackend = FakeHealthBackend(granted = mutableSetOf())
            val readExecutor = MobileHealthConnectExecutor(readBackend, fixedClock)
            for (metric in listOf("steps", "cycling_distance", "walking_heart_rate", "body_mass_index", "resting_energy")) {
                assertLogError<MobileHealthPermissionException> {
                    readExecutor.executeWireSummary(
                        JSONObject(summaryArgs.toString()).put("metrics", JSONArray(listOf(metric))),
                        allowedReadMetrics = setOf(metric),
                    )
                }
            }
            assertEquals(0, readBackend.readCalls)

            // 2. READ vs WRITE separation: write permission does NOT authorize read, read does NOT authorize write.
            val writeOnlyBackend =
                FakeHealthBackend(
                    granted = HealthConnectPermissionCatalog.requiredWritePermissions(listOf("weight")).toMutableSet(),
                )
            val writeOnlyExecutor = MobileHealthConnectExecutor(writeOnlyBackend, fixedClock)
            assertLogError<MobileHealthPermissionException> {
                writeOnlyExecutor.executeWireSummary(
                    JSONObject(summaryArgs.toString()).put("metrics", JSONArray(listOf("weight"))),
                    allowedReadMetrics = setOf("weight"),
                )
            }
            val readOnlyBackend =
                FakeHealthBackend(
                    granted = HealthConnectPermissionCatalog.requiredReadPermissions(listOf("weight")).toMutableSet(),
                )
            val readOnlyExecutor = MobileHealthConnectExecutor(readOnlyBackend, fixedClock)
            assertLogError<MobileHealthPermissionException> {
                readOnlyExecutor.executeWireLog(
                    JSONObject().put("entries", JSONArray().put(JSONObject().put("metric", "weight").put("value", 68.5))),
                    allowedWriteMetrics = setOf("weight"),
                )
            }
            assertEquals(0, readOnlyBackend.written.size)

            // 3. Multi-entry log fails atomically (0 writes) when ANY entry lacks OS write permission.
            val partialWriteBackend =
                FakeHealthBackend(
                    granted = HealthConnectPermissionCatalog.requiredWritePermissions(listOf("water")).toMutableSet(),
                )
            val partialWriteExecutor = MobileHealthConnectExecutor(partialWriteBackend, fixedClock)
            assertLogError<MobileHealthPermissionException> {
                partialWriteExecutor.executeWireLog(
                    JSONObject().put(
                        "entries",
                        JSONArray()
                            .put(JSONObject().put("metric", "water").put("value", 200))
                            .put(JSONObject().put("metric", "weight").put("value", 68.5)),
                    ),
                    allowedWriteMetrics = setOf("water", "weight"),
                )
            }
            assertEquals(0, partialWriteBackend.written.size)

            // 4. resting_energy succeeds with BMR-only permission without over-requiring Total+Active.
            val bmrOnlyBackend =
                FakeHealthBackend(
                    granted = mutableSetOf("android.permission.health.READ_BASAL_METABOLIC_RATE"),
                )
            val bmrExecutor = MobileHealthConnectExecutor(bmrOnlyBackend, fixedClock)
            val bmrSummary =
                bmrExecutor.executeWireSummary(
                    JSONObject(summaryArgs.toString()).put("metrics", JSONArray(listOf("resting_energy"))),
                    allowedReadMetrics = setOf("resting_energy"),
                )
            assertTrue(bmrSummary.getJSONObject("metrics").has("resting_energy"))

            // 5. Background summary requires PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND.
            val fgOnlyBackend =
                FakeHealthBackend(
                    granted = HealthConnectPermissionCatalog.requiredReadPermissions(listOf("steps")).toMutableSet(),
                )
            val fgOnlyExecutor = MobileHealthConnectExecutor(fgOnlyBackend, fixedClock)
            assertLogError<MobileHealthPermissionException> {
                fgOnlyExecutor.executeWireSummary(
                    JSONObject(summaryArgs.toString()).put("metrics", JSONArray(listOf("steps"))),
                    allowedReadMetrics = setOf("steps"),
                    inBackground = true,
                )
            }
            assertEquals(0, fgOnlyBackend.readCalls)
            fgOnlyBackend.granted.add(HealthConnectPermissionCatalog.backgroundReadPermission)
            val bgOk =
                fgOnlyExecutor.executeWireSummary(
                    JSONObject(summaryArgs.toString()).put("metrics", JSONArray(listOf("steps"))),
                    allowedReadMetrics = setOf("steps"),
                    inBackground = true,
                )
            assertTrue(bgOk.getJSONObject("metrics").has("steps"))
        }

    @Test
    fun nativeAggregationDeduplicatesBatchesIpcAndStripsPackageNamesFromAgentJson() =
        runTest {
            val d1s = Instant.parse("2026-05-01T00:00:00Z")
            val d1e = Instant.parse("2026-05-02T00:00:00Z")
            val d2e = Instant.parse("2026-05-03T00:00:00Z")
            val phone = "com.example.phone"
            val watch = "com.example.watch"
            val backend = FakeHealthBackend(nativeAggregation = true)

            // Batched overall + 1 grouped request across all priority & non-priority metrics.
            backend.aggregates[Triple("steps", d1s, d2e)] = HealthAggregateResult(8000.0, setOf(phone, watch))
            backend.aggregates[Triple("flights_climbed", d1s, d2e)] = HealthAggregateResult(12.0, setOf(watch))
            backend.aggregates[Triple("active_energy", d1s, d2e)] = HealthAggregateResult(420.0, setOf(phone, watch))
            backend.aggregates[Triple("exercise_minutes", d1s, d2e)] = HealthAggregateResult(45.0, setOf(watch))
            backend.aggregates[Triple("total_calories", d1s, d2e)] = HealthAggregateResult(2000.0, setOf(phone, watch))
            backend.aggregates[Triple("mindful_minutes", d1s, d2e)] = HealthAggregateResult(30.0, setOf(phone, watch))
            backend.aggregates[Triple("water", d1s, d2e)] = HealthAggregateResult(500.0, setOf(phone))
            backend.aggregates[Triple("protein", d1s, d2e)] = HealthAggregateResult(80.0, setOf(phone, watch))
            backend.aggregates[Triple("sleep", d1s, d2e)] = HealthAggregateResult(7.25, setOf(phone, watch))
            backend.groupedBuckets =
                listOf(
                    HealthGroupedAggregateBucket(
                        start = d1s,
                        end = d1e,
                        metrics =
                            mapOf(
                                "steps" to HealthAggregateResult(8000.0, setOf(phone, watch)),
                                "flights_climbed" to HealthAggregateResult(12.0, setOf(watch)),
                                "active_energy" to HealthAggregateResult(420.0, setOf(phone, watch)),
                                "exercise_minutes" to HealthAggregateResult(45.0, setOf(watch)),
                                "total_calories" to HealthAggregateResult(2000.0, setOf(phone, watch)),
                                "mindful_minutes" to HealthAggregateResult(30.0, setOf(phone, watch)),
                                "water" to HealthAggregateResult(500.0, setOf(phone)),
                                "protein" to HealthAggregateResult(80.0, setOf(phone, watch)),
                            ),
                    ),
                )
            backend.summed["active_energy"] = listOf(HealthIntervalSample(d1s, d1e, 420.0, watch))
            backend.summed["total_calories"] =
                listOf(
                    HealthIntervalSample(d1s, d1e, 2000.0, phone, ZoneOffset.ofHours(8), ZoneOffset.ofHours(8)),
                    HealthIntervalSample(d1s, d1e, 1950.0, watch, ZoneOffset.ofHours(8), ZoneOffset.ofHours(8)),
                )
            backend.mindfulness =
                listOf(
                    HealthIntervalSample(
                        Instant.parse("2026-05-01T07:00:00Z"),
                        Instant.parse("2026-05-01T07:15:00Z"),
                        15.0,
                        phone,
                    ),
                    HealthIntervalSample(
                        Instant.parse("2026-05-01T07:05:00Z"),
                        Instant.parse("2026-05-01T07:20:00Z"),
                        15.0,
                        watch,
                    ),
                )
            // Single-source water must NOT inherit multiple_sources from batched steps!
            backend.summed["water"] =
                listOf(
                    HealthIntervalSample(
                        Instant.parse("2026-05-01T09:00:00Z"),
                        Instant.parse("2026-05-01T09:05:00Z"),
                        500.0,
                        phone,
                    ),
                )
            backend.summed["protein"] =
                listOf(
                    HealthIntervalSample(
                        Instant.parse("2026-05-01T12:00:00Z"),
                        Instant.parse("2026-05-01T12:10:00Z"),
                        40.0,
                        phone,
                    ),
                    HealthIntervalSample(
                        Instant.parse("2026-05-01T12:00:00Z"),
                        Instant.parse("2026-05-01T12:10:00Z"),
                        40.0,
                        watch,
                    ),
                )
            backend.sleepNights =
                listOf(
                    HealthSleepNightRecord(
                        start = Instant.parse("2026-05-01T14:00:00Z"),
                        end = Instant.parse("2026-05-01T22:00:00Z"),
                        stages =
                            listOf(
                                HealthSleepStageSample(
                                    Instant.parse("2026-05-01T14:00:00Z"),
                                    Instant.parse("2026-05-01T19:00:00Z"),
                                    HealthSleepStage.Core,
                                ),
                                HealthSleepStageSample(
                                    Instant.parse("2026-05-01T19:00:00Z"),
                                    Instant.parse("2026-05-01T22:00:00Z"),
                                    HealthSleepStage.Deep,
                                ),
                            ),
                        dataOrigin = phone,
                        startZoneOffset = ZoneOffset.ofHours(8),
                        endZoneOffset = ZoneOffset.ofHours(8),
                    ),
                    HealthSleepNightRecord(
                        start = Instant.parse("2026-05-01T14:30:00Z"),
                        end = Instant.parse("2026-05-01T21:45:00Z"),
                        stages =
                            listOf(
                                HealthSleepStageSample(
                                    Instant.parse("2026-05-01T14:30:00Z"),
                                    Instant.parse("2026-05-01T19:45:00Z"),
                                    HealthSleepStage.Core,
                                ),
                                HealthSleepStageSample(
                                    Instant.parse("2026-05-01T19:45:00Z"),
                                    Instant.parse("2026-05-01T21:45:00Z"),
                                    HealthSleepStage.Rem,
                                ),
                            ),
                        dataOrigin = watch,
                        startZoneOffset = ZoneOffset.ofHours(-5),
                        endZoneOffset = ZoneOffset.UTC,
                    ),
                )

            val allMetrics =
                listOf(
                    "steps",
                    "flights_climbed",
                    "active_energy",
                    "exercise_minutes",
                    "resting_energy",
                    "mindful_minutes",
                    "water",
                    "protein",
                    "sleep",
                    "stand_minutes",
                )
            val executor = MobileHealthConnectExecutor(backend, fixedClock)
            val result =
                executor.executeWireSummary(
                    arguments =
                        JSONObject()
                            .put("start", "2026-05-01T00:00:00Z")
                            .put("end", "2026-05-03T00:00:00Z")
                            .put("metrics", JSONArray(allMetrics)),
                    allowedReadMetrics = allMetrics.toSet(),
                )
            val rawJson = result.toString()
            assertTrue(rawJson.toByteArray(Charsets.UTF_8).size <= UPSTREAM_MAX_RESULT_BYTES)
            // #1236-②: ZERO Android package names or internal implementation fields leaked to Agent JSON.
            for (forbidden in listOf(
                phone,
                watch,
                "data_origins",
                "\"sources\"",
                "overlapping_sources",
                "\"aggregation\"",
                "resting_method",
                "cycling_window_count",
                "cycling_windows_merged",
                "\"deduplicated\"",
            )) {
                assertFalse("Unexpected leak '$forbidden' in $rawJson", forbidden in rawJson)
            }

            // #1236-③: 1 overall batch + 1 grouped call across all metrics.
            assertEquals(1, backend.batchAggregateCalls.size)
            assertEquals(1, backend.groupedAggregateCalls.size)
            assertEquals(0, backend.aggregateCalls.size)
            // Only the requested resting-energy calculation needs the underlying calorie records.
            val priorityMetrics = setOf("steps", "flights_climbed", "exercise_minutes")
            assertTrue(backend.readMetrics.none { it in priorityMetrics })
            assertEquals(listOf("protein", "total_calories", "active_energy", "basal_calories", "water"), backend.readMetrics)

            val metrics = result.getJSONObject("metrics")
            val steps = metrics.getJSONObject("steps")
            assertEquals(8000.0, steps.getDouble("total"), 0.01)
            assertTrue(steps.getJSONArray("series").getJSONObject(1).isNull("value"))
            assertEquals(12.0, metrics.getJSONObject("flights_climbed").getDouble("total"), 0.01)
            assertEquals(420.0, metrics.getJSONObject("active_energy").getDouble("total"), 0.01)
            assertEquals(45.0, metrics.getJSONObject("exercise_minutes").getDouble("total"), 0.01)

            val resting = metrics.getJSONObject("resting_energy")
            assertEquals(1580.0, resting.getDouble("total"), 0.01)
            assertEquals(1580.0, resting.getJSONArray("series").getJSONObject(0).getDouble("value"), 0.01)
            assertTrue(resting.getJSONArray("series").getJSONObject(1).isNull("value"))
            assertTrue(resting.getBoolean("multiple_sources"))
            assertTrue(resting.getBoolean("source_overlap"))

            val mindful = metrics.getJSONObject("mindful_minutes")
            assertEquals(30.0, mindful.getDouble("total"), 0.01)
            assertTrue(mindful.getBoolean("multiple_sources"))
            assertTrue(mindful.getBoolean("source_overlap"))
            assertEquals(2, mindful.getInt("source_count"))

            val water = metrics.getJSONObject("water")
            assertEquals(500.0, water.getDouble("total"), 0.01)
            assertFalse(water.optBoolean("multiple_sources", false))
            assertFalse(water.optBoolean("source_overlap", false))

            val protein = metrics.getJSONObject("protein")
            assertTrue(protein.getBoolean("multiple_sources"))
            assertTrue(protein.getBoolean("source_overlap"))

            val sleep = metrics.getJSONObject("sleep")
            assertEquals(7.25, sleep.getDouble("asleep"), 0.01)
            assertTrue(sleep.isNull("in_bed"))
            assertTrue(sleep.isNull("awake"))
            assertTrue(sleep.getJSONObject("stages").isNull("core"))
            assertTrue(sleep.getBoolean("multiple_sources"))
            assertTrue(sleep.getBoolean("source_overlap"))
            val nights = sleep.getJSONArray("nights")
            assertEquals("+08:00", nights.getJSONObject(0).getString("start_zone_offset"))
            assertTrue(nights.getJSONObject(0).getString("start").endsWith("+08:00"))
            assertTrue(nights.getJSONObject(0).getBoolean("overlaps_other_source"))
            assertEquals("-05:00", nights.getJSONObject(1).getString("start_zone_offset"))
            assertEquals("Z", nights.getJSONObject(1).getString("end_zone_offset"))
            assertTrue(nights.getJSONObject(1).getString("start").endsWith("-05:00"))
            assertTrue(nights.getJSONObject(1).getString("end").endsWith("Z"))

            assertTrue(metrics.isNull("stand_minutes"))
            assertEquals("stand_minutes", result.getJSONArray("unavailable_metrics").getString(0))
        }

    @Test
    fun twoYearMultiMetricQueryUsesConstantGroupedIpcAndAbortsOnCheckActive() =
        runTest {
            val start = Instant.parse("2024-05-01T00:00:00Z")
            val end = Instant.parse("2026-05-01T00:00:00Z")
            val backend = FakeHealthBackend(nativeAggregation = true)
            backend.aggregates[Triple("steps", start, end)] = HealthAggregateResult(500_000.0, setOf("com.example.phone"))
            backend.aggregates[Triple("active_energy", start, end)] = HealthAggregateResult(40_000.0, setOf("com.example.phone"))
            backend.aggregates[Triple("distance", start, end)] = HealthAggregateResult(350_000.0, setOf("com.example.phone"))
            backend.groupedBuckets =
                (0 until 104).map { week ->
                    val ws = start.plus(Duration.ofDays(week.toLong() * 7))
                    val we = minOf(ws.plus(Duration.ofDays(7)), end)
                    HealthGroupedAggregateBucket(
                        start = ws,
                        end = we,
                        metrics =
                            mapOf(
                                "steps" to HealthAggregateResult(5_000.0, setOf("com.example.phone")),
                                "active_energy" to HealthAggregateResult(400.0, setOf("com.example.phone")),
                                "distance" to HealthAggregateResult(3_500.0, setOf("com.example.phone")),
                            ),
                    )
                }

            val executor = MobileHealthConnectExecutor(backend, fixedClock)
            val result =
                executor.executeWireSummary(
                    arguments =
                        JSONObject()
                            .put("start", "2024-05-01T00:00:00Z")
                            .put("end", "2026-05-01T00:00:00Z")
                            .put("interval", "week")
                            .put("metrics", JSONArray(listOf("steps", "active_energy", "walking_running_distance"))),
                    allowedReadMetrics = setOf("steps", "active_energy", "walking_running_distance"),
                )
            assertEquals(1, backend.batchAggregateCalls.size)
            assertEquals(1, backend.groupedAggregateCalls.size)
            assertEquals(0, backend.aggregateCalls.size)
            assertEquals(105, result.getJSONArray("buckets").length())
            assertTrue(
                result
                    .getJSONObject("metrics")
                    .getJSONObject("steps")
                    .getJSONArray("series")
                    .getJSONObject(104)
                    .isNull("value"),
            )

            // Revocation mid-loop via checkActive() aborts immediately.
            var ticks = 0
            try {
                executor.executeWireSummary(
                    arguments =
                        JSONObject()
                            .put("start", "2024-05-01T00:00:00Z")
                            .put("end", "2026-05-01T00:00:00Z")
                            .put("interval", "week")
                            .put("metrics", JSONArray(listOf("steps", "active_energy"))),
                    allowedReadMetrics = setOf("steps", "active_energy"),
                    checkActive = {
                        ticks++
                        if (ticks >= 12) throw IllegalStateException("revoked")
                    },
                )
                fail("Expected cancellation from checkActive")
            } catch (error: IllegalStateException) {
                assertEquals("revoked", error.message)
                assertEquals(12, ticks)
            }
        }

    @Test
    fun distancePartitionsOverlappingCyclingWindowsUsingMergedSinglePass() =
        runTest {
            val d1s = Instant.parse("2026-05-01T00:00:00Z")
            val d1e = Instant.parse("2026-05-02T00:00:00Z")
            val c1s = Instant.parse("2026-05-01T08:00:00Z")
            val c1e = Instant.parse("2026-05-01T09:00:00Z")
            val c2s = Instant.parse("2026-05-01T08:30:00Z")
            val c2e = Instant.parse("2026-05-01T09:30:00Z")
            val backend = FakeHealthBackend(nativeAggregation = true)
            backend.cyclingWindows =
                listOf(
                    HealthTimeWindow(c1s, c1e, "com.example.watch"),
                    HealthTimeWindow(c2s, c2e, "com.example.phone"),
                )
            // Total distance 20_000m; merged cycling [08:00, 09:30] = 15_000m -> walking/running = 5_000m.
            backend.aggregates[Triple("distance", d1s, d1e)] = HealthAggregateResult(20000.0, setOf("com.example.phone"))
            backend.aggregates[Triple("distance", c1s, c2e)] = HealthAggregateResult(15000.0, setOf("com.example.watch"))

            val executor = MobileHealthConnectExecutor(backend, fixedClock)
            val result =
                executor.executeWireSummary(
                    arguments =
                        JSONObject()
                            .put("start", "2026-05-01T00:00:00Z")
                            .put("end", "2026-05-02T00:00:00Z")
                            .put("metrics", JSONArray(listOf("walking_running_distance", "cycling_distance"))),
                    allowedReadMetrics = setOf("walking_running_distance", "cycling_distance"),
                )
            assertEquals(1, backend.batchAggregateCalls.size)
            assertEquals(1, backend.aggregateCalls.size)
            val metrics = result.getJSONObject("metrics")
            val walkRun = metrics.getJSONObject("walking_running_distance")
            val cycling = metrics.getJSONObject("cycling_distance")
            assertEquals(5000.0, walkRun.getDouble("total"), 0.01)
            assertEquals(15000.0, cycling.getDouble("total"), 0.01)
            assertTrue(walkRun.getBoolean("source_overlap"))
            assertTrue(cycling.getBoolean("source_overlap"))
            assertFalse("com.example.watch" in result.toString())
            assertFalse("com.example.phone" in result.toString())
        }

    @Test
    fun measuredPointsBpAndWorkoutsPreserveNativeZoneOffsetsWithoutLeakingPackageNames() =
        runTest {
            val phone = "com.example.phone"
            val watch = "com.example.watch"
            val backend = FakeHealthBackend(nativeAggregation = true)
            backend.measured["heart_rate"] =
                listOf(
                    HealthPointSample(Instant.parse("2026-05-01T08:00:00Z"), 72.0, phone, ZoneOffset.ofHours(8)),
                    HealthPointSample(Instant.parse("2026-05-01T08:00:00Z"), 74.0, watch, ZoneOffset.ofHours(-5)),
                )
            backend.bloodPressure =
                listOf(
                    HealthBloodPressureSample(
                        Instant.parse("2026-05-01T09:00:00Z"),
                        120.0,
                        80.0,
                        phone,
                        ZoneOffset.ofHours(8),
                    ),
                )
            backend.workouts =
                listOf(
                    HealthWorkoutRecord(
                        activityType = "running",
                        start = Instant.parse("2026-05-01T06:00:00Z"),
                        end = Instant.parse("2026-05-01T06:45:00Z"),
                        source = phone,
                        title = "Morning Run",
                        startZoneOffset = ZoneOffset.ofHours(8),
                        endZoneOffset = ZoneOffset.ofHours(8),
                    ),
                    HealthWorkoutRecord(
                        activityType = "running",
                        start = Instant.parse("2026-05-01T06:10:00Z"),
                        end = Instant.parse("2026-05-01T06:50:00Z"),
                        source = watch,
                        title = "Watch Run",
                        startZoneOffset = ZoneOffset.ofHours(-5),
                        endZoneOffset = ZoneOffset.UTC,
                    ),
                )

            val executor = MobileHealthConnectExecutor(backend, fixedClock)
            val result =
                executor.executeWireSummary(
                    arguments =
                        JSONObject()
                            .put("start", "2026-05-01T00:00:00Z")
                            .put("end", "2026-05-02T00:00:00Z")
                            .put("metrics", JSONArray(listOf("heart_rate", "blood_pressure", "workouts"))),
                    allowedReadMetrics = setOf("heart_rate", "blood_pressure", "workouts"),
                )
            val rawJson = result.toString()
            assertFalse(phone in rawJson)
            assertFalse(watch in rawJson)
            val metrics = result.getJSONObject("metrics")

            val hr = metrics.getJSONObject("heart_rate")
            assertTrue(hr.isNull("average"))
            assertTrue(hr.isNull("latest"))
            assertTrue(hr.getBoolean("multiple_sources"))
            assertEquals(2, hr.getInt("source_count"))
            assertTrue(hr.getBoolean("source_overlap"))

            val bpSysLatest =
                metrics
                    .getJSONObject("blood_pressure")
                    .getJSONObject("systolic")
                    .getJSONObject("latest")
            assertFalse(bpSysLatest.has("source"))
            assertEquals("+08:00", bpSysLatest.getString("zone_offset"))
            assertTrue(bpSysLatest.getString("date").endsWith("+08:00"))

            val workouts = metrics.getJSONArray("workouts")
            assertEquals(2, workouts.length())
            val w0 = workouts.getJSONObject(0)
            val w1 = workouts.getJSONObject(1)
            assertFalse(w0.has("source"))
            assertFalse(w0.has("overlapping_sources"))
            assertTrue(w0.getBoolean("overlaps_other_source"))
            assertTrue(w1.getBoolean("overlaps_other_source"))
            assertEquals("-05:00", w0.getString("start_zone_offset"))
            assertEquals("Z", w0.getString("end_zone_offset"))
            assertEquals("+08:00", w1.getString("start_zone_offset"))
            assertEquals("+08:00", w1.getString("end_zone_offset"))
        }

    @Test
    fun restingEnergyFallsBackToBmrWhenTotalUnavailableAndEnforcesByteBudget() =
        runTest {
            val d1s = Instant.parse("2026-05-01T00:00:00Z")
            val d1e = Instant.parse("2026-05-02T00:00:00Z")
            val bmrOnlyBackend =
                FakeHealthBackend(
                    granted = mutableSetOf("android.permission.health.READ_BASAL_METABOLIC_RATE"),
                    nativeAggregation = true,
                )
            bmrOnlyBackend.aggregates[Triple("basal_calories", d1s, d1e)] =
                HealthAggregateResult(1600.0, setOf("com.example.scale"))
            bmrOnlyBackend.summed["basal_calories"] =
                listOf(HealthIntervalSample(d1s, d1e, 1600.0, "com.example.scale"))
            val bmrExecutor = MobileHealthConnectExecutor(bmrOnlyBackend, fixedClock)
            val bmrResult =
                bmrExecutor.executeWireSummary(
                    arguments =
                        JSONObject()
                            .put("start", "2026-05-01T00:00:00Z")
                            .put("end", "2026-05-02T00:00:00Z")
                            .put("metrics", JSONArray(listOf("resting_energy"))),
                    allowedReadMetrics = setOf("resting_energy"),
                )
            val resting = bmrResult.getJSONObject("metrics").getJSONObject("resting_energy")
            assertEquals(1600.0, resting.getDouble("total"), 0.01)
            assertFalse("com.example.scale" in bmrResult.toString())

            // Large workouts payload stays strictly within UPSTREAM_MAX_RESULT_BYTES.
            val bigBackend = FakeHealthBackend(nativeAggregation = true)
            val start = Instant.parse("2026-05-01T00:00:00Z")
            bigBackend.workouts =
                (1..HEALTH_MAX_WORKOUTS).map { idx ->
                    val s = start.plus(Duration.ofMinutes(idx.toLong() * 10))
                    HealthWorkoutRecord(
                        activityType = "running",
                        start = s,
                        end = s.plus(Duration.ofMinutes(8)),
                        source = "com.example.watch",
                        notes = "n".repeat(2500),
                        laps =
                            (1..20).map { lap ->
                                HealthWorkoutLapRecord(s.plusSeconds(lap.toLong()), s.plusSeconds(lap.toLong() + 1), 400.0)
                            },
                    )
                }
            val bigExecutor = MobileHealthConnectExecutor(bigBackend, fixedClock)
            val bigResult =
                bigExecutor.executeWireSummary(
                    arguments =
                        JSONObject()
                            .put("start", "2026-05-01T00:00:00Z")
                            .put("end", "2026-05-02T00:00:00Z")
                            .put("metrics", JSONArray(listOf("workouts"))),
                    allowedReadMetrics = setOf("workouts"),
                )
            assertTrue(bigResult.toString().toByteArray(Charsets.UTF_8).size <= UPSTREAM_MAX_RESULT_BYTES)
            assertTrue(bigResult.getBoolean("truncated_details"))

            // Direct byte-budget check on nested blood_pressure systolic/diastolic series.
            val sysSeries = JSONArray()
            val diaSeries = JSONArray()
            val buckets = JSONArray()
            repeat(80) { idx ->
                val row =
                    JSONObject()
                        .put("start", "2026-05-01T00:00:00Z")
                        .put("end", "2026-05-02T00:00:00Z")
                        .put("pad", "$idx-" + "p".repeat(1200))
                sysSeries.put(JSONObject(row.toString()))
                diaSeries.put(JSONObject(row.toString()))
                buckets.put(JSONObject().put("start", "2026-05-01T00:00:00Z").put("end", "2026-05-02T00:00:00Z"))
            }
            val bpPayload =
                JSONObject()
                    .put("buckets", buckets)
                    .put(
                        "metrics",
                        JSONObject().put(
                            "blood_pressure",
                            JSONObject()
                                .put("systolic", JSONObject().put("series", sysSeries))
                                .put("diastolic", JSONObject().put("series", diaSeries)),
                        ),
                    )
            val trimmedBp = bigExecutor.enforceSummaryResultBudget(bpPayload, maxBytes = UPSTREAM_MAX_RESULT_BYTES)
            assertTrue(trimmedBp.toString().toByteArray(Charsets.UTF_8).size <= UPSTREAM_MAX_RESULT_BYTES)
            assertTrue(trimmedBp.getBoolean("truncated"))
            val bpJson = trimmedBp.getJSONObject("metrics").getJSONObject("blood_pressure")
            assertTrue(bpJson.getJSONObject("systolic").getBoolean("series_truncated"))
        }

    @Test
    fun fallbackRawAggregationRefusesToBlindlySumOverlappingSourcesAndLocalHelperStaysScoped() =
        runTest {
            val backend = FakeHealthBackend(nativeAggregation = false)
            backend.summed["steps"] =
                listOf(
                    HealthIntervalSample(
                        Instant.parse("2026-05-01T08:00:00Z"),
                        Instant.parse("2026-05-01T10:00:00Z"),
                        5000.0,
                        "com.example.phone",
                    ),
                    HealthIntervalSample(
                        Instant.parse("2026-05-01T09:00:00Z"),
                        Instant.parse("2026-05-01T11:00:00Z"),
                        4800.0,
                        "com.example.watch",
                    ),
                )
            val executor = MobileHealthConnectExecutor(backend, fixedClock)
            val result =
                executor.executeWireSummary(
                    arguments =
                        JSONObject()
                            .put("start", "2026-05-01T00:00:00Z")
                            .put("end", "2026-05-02T00:00:00Z")
                            .put("metrics", JSONArray(listOf("steps"))),
                    allowedReadMetrics = setOf("steps"),
                )
            val steps = result.getJSONObject("metrics").getJSONObject("steps")
            assertTrue(steps.isNull("total"))
            assertTrue(steps.getBoolean("multiple_sources"))
            assertTrue(steps.getBoolean("source_overlap"))
            assertFalse("com.example.phone" in result.toString())
            assertFalse("com.example.watch" in result.toString())

            // #1236-①: Local-only UI helper reads distinct origins strictly for granted metrics.
            val localBackend =
                FakeHealthBackend(
                    granted = HealthConnectPermissionCatalog.requiredReadPermissions(listOf("steps", "workouts")).toMutableSet(),
                    nativeAggregation = true,
                )
            val end = fixedClock.instant()
            val start = end.minus(Duration.ofDays(HEALTH_HISTORY_WINDOW_DAYS))
            localBackend.aggregates[Triple("steps", start, end)] =
                HealthAggregateResult(1000.0, setOf("com.example.phone"))
            localBackend.workouts =
                listOf(
                    HealthWorkoutRecord(
                        activityType = "running",
                        start = end.minus(Duration.ofHours(2)),
                        end = end.minus(Duration.ofHours(1)),
                        source = "com.example.watch",
                    ),
                )
            localBackend.bloodPressure =
                listOf(
                    HealthBloodPressureSample(
                        end.minus(Duration.ofHours(1)),
                        120.0,
                        80.0,
                        "com.example.ungranted",
                    ),
                )
            val selected = setOf("steps", "workouts", "blood_pressure")
            val localSources = readLocalConnectedHealthSources(localBackend, selected, clock = fixedClock)
            assertEquals(listOf("com.example.phone", "com.example.watch"), localSources)
            assertFalse("com.example.ungranted" in localSources)

            localBackend.availabilityState = HealthConnectAvailability.Unavailable
            assertTrue(readLocalConnectedHealthSources(localBackend, selected, clock = fixedClock).isEmpty())
        }

    @Test
    fun localSourcesNeverReadHeartRateWhenTheEditorOnlySelectedSteps() =
        runTest {
            val backend =
                FakeHealthBackend(
                    granted = HealthConnectPermissionCatalog.requiredReadPermissions(setOf("heart_rate")).toMutableSet(),
                    nativeAggregation = true,
                )
            val end = fixedClock.instant()
            val start = end.minus(Duration.ofDays(HEALTH_HISTORY_WINDOW_DAYS))
            backend.measured["heart_rate"] = listOf(HealthPointSample(end.minusSeconds(1), 80.0, "watch.synthetic"))

            suspend fun steps() = readLocalConnectedHealthSources(backend, setOf("steps"), clock = fixedClock)
            assertTrue(steps().isEmpty())
            assertTrue(backend.batchAggregateCalls.isEmpty())
            backend.granted.addAll(HealthConnectPermissionCatalog.requiredReadPermissions(setOf("steps")))
            assertTrue(steps().isEmpty())
            val key = Triple("steps", start, end)
            backend.aggregates[key] = HealthAggregateResult(null, setOf("stale.synthetic"))
            assertTrue(steps().isEmpty())
            backend.aggregates[key] = HealthAggregateResult(0.0, setOf("steps.synthetic"))
            assertEquals(listOf("steps.synthetic"), steps())
            assertEquals(0, backend.readCalls)
            assertEquals(List(3) { setOf("steps") }, backend.batchAggregateCalls)
            assertEquals(
                listOf("watch.synthetic"),
                readLocalConnectedHealthSources(backend, setOf("heart_rate"), clock = fixedClock),
            )
        }

    @Test
    fun aggregateSourcesBelongOnlyToACompleteBatchAndRefetchOnlyTheValidSubset() =
        runTest {
            val calls = mutableListOf<Set<String>>()
            val values = mutableMapOf("steps" to 1.0, "flights_climbed" to 0.0, "water" to Double.NaN)
            val backend =
                object : HealthConnectBackend by FakeHealthBackend(nativeAggregation = true) {
                    override suspend fun aggregateBatch(
                        metrics: Set<String>,
                        start: Instant,
                        end: Instant,
                    ): HealthAggregateBatch {
                        calls.add(metrics)
                        val batch =
                            AndroidHealthConnectBackend.batchWithOrigins(
                                metrics.associateWith { HealthAggregateResult(values[it]) },
                                metrics.mapTo(linkedSetOf()) { DataOrigin("$it.synthetic") },
                            )
                        assertTrue(batch.results.values.all { it.dataOrigins.isEmpty() })
                        return batch
                    }
                }
            val selected = values.keys.toSet()
            val valid = selected - "water"
            assertEquals(
                listOf("flights_climbed.synthetic", "steps.synthetic"),
                readLocalConnectedHealthSources(backend, selected, clock = fixedClock),
            )
            assertEquals(listOf(selected, valid), calls)
            calls.clear()
            values["water"] = 50.0
            assertEquals(3, readLocalConnectedHealthSources(backend, selected, clock = fixedClock).size)
            assertEquals(listOf(selected), calls)
            calls.clear()
            values.clear()
            assertTrue(readLocalConnectedHealthSources(backend, selected, clock = fixedClock).isEmpty())
            assertEquals(listOf(selected), calls)
        }

    @Test
    fun localSourcesRequireFinitePointsAndValidIntervalsWithinTheSameHalfOpenWindow() =
        runTest {
            val end = fixedClock.instant()
            val start = end.minus(Duration.ofDays(HEALTH_HISTORY_WINDOW_DAYS))
            val recent = end.minusSeconds(1)
            for (native in listOf(false, true)) {
                val backend = FakeHealthBackend(nativeAggregation = native)
                backend.measured["heart_rate"] =
                    listOf(
                        HealthPointSample(start, 78.0, "pulse.synthetic"),
                        HealthPointSample(end, 72.0, "end.synthetic"),
                        HealthPointSample(recent, Double.NaN, "nan.synthetic"),
                    )
                backend.bloodPressure =
                    listOf(
                        HealthBloodPressureSample(start, 120.0, 80.0, "pressure.synthetic"),
                        HealthBloodPressureSample(end, 120.0, 80.0, "end.synthetic"),
                        HealthBloodPressureSample(recent, Double.NEGATIVE_INFINITY, 80.0, "invalid.synthetic"),
                        HealthBloodPressureSample(recent, 120.0, Double.NaN, "invalid.synthetic"),
                    )
                backend.aggregates[Triple("active_energy", start, end)] = HealthAggregateResult(20.0, setOf("aggregate.synthetic"))
                backend.summed["active_energy"] =
                    listOf(
                        HealthIntervalSample(recent, end, -1.0, "invalid.synthetic"),
                        HealthIntervalSample(recent, end, Double.POSITIVE_INFINITY, "invalid.synthetic"),
                        HealthIntervalSample(recent, recent, 3.0, "empty.synthetic"),
                        HealthIntervalSample(recent, start, 3.0, "reversed.synthetic"),
                        HealthIntervalSample(start.minusSeconds(1), start, 1.0, "before.synthetic"),
                        HealthIntervalSample(end, end.plusSeconds(1), 1.0, "after.synthetic"),
                    )
                val selected = setOf("heart_rate", "blood_pressure", "active_energy")
                assertEquals(
                    listOf("pressure.synthetic", "pulse.synthetic"),
                    readLocalConnectedHealthSources(backend, selected, clock = fixedClock),
                )
                backend.summed["active_energy"] = listOf(HealthIntervalSample(recent, end, 0.0, "activity.synthetic"))
                assertEquals(
                    listOf("activity.synthetic"),
                    readLocalConnectedHealthSources(backend, setOf("active_energy"), clock = fixedClock),
                )
            }
        }

    @Test
    fun derivedMetricsUseTheirOwnRecentRecordsEvenWithSharedPermissions() =
        runTest {
            for (native in listOf(false, true)) {
                val backend = FakeHealthBackend(nativeAggregation = native)
                val end = fixedClock.instant()
                val recent = end.minusSeconds(60)
                val older = end.minus(Duration.ofDays(31))
                for ((metric, base) in listOf("walking_heart_rate" to "heart_rate", "body_mass_index" to "weight")) {
                    backend.measured[base] = listOf(HealthPointSample(recent, 72.0, "other.synthetic"))
                    backend.measured[metric] =
                        listOf(HealthPointSample(older, 55.0, "old.synthetic"), HealthPointSample(recent, 63.0, "metric.synthetic"))
                    assertEquals(
                        listOf("metric.synthetic"),
                        readLocalConnectedHealthSources(backend, setOf(metric), clock = fixedClock),
                    )
                }
                for (metric in listOf("cycling_distance", "walking_running_distance", "resting_energy")) {
                    backend.summed[metric] = listOf(HealthIntervalSample(recent, end, 6.0, metric))
                    assertEquals(listOf(metric), readLocalConnectedHealthSources(backend, setOf(metric), clock = fixedClock))
                }
                assertTrue(backend.batchAggregateCalls.isEmpty())
            }
        }

    @Test
    fun nativeNutritionTotalsAndBucketsRequireThatFieldToBeRecorded() =
        runTest {
            val start = Instant.parse("2026-05-01T00:00:00Z")

            fun day(n: Long) = start.plus(Duration.ofDays(n))

            val backend = FakeHealthBackend(nativeAggregation = true)
            val fields = setOf("dietary_energy", "protein", "carbohydrates", "fat", "sugar", "fiber", "sodium", "caffeine")

            suspend fun summary(interval: String) =
                MobileHealthConnectExecutor(backend, fixedClock)
                    .executeWireSummary(
                        JSONObject()
                            .put("start", start.toString())
                            .put("end", day(7).toString())
                            .put("interval", interval)
                            .put("metrics", JSONArray(fields)),
                        fields,
                    ).getJSONObject("metrics")

            // A sum of missing Android fields can be tiny in grams, scaled in mg, or underflow in kcal.
            val empty =
                fields.associateWith { field ->
                    val grams = 7 * Double.MIN_VALUE
                    HealthAggregateResult(
                        when (field) {
                            "dietary_energy" -> 0.0
                            "sodium", "caffeine" -> grams * 1000.0
                            else -> grams
                        },
                    )
                }
            for ((field, amount) in empty) {
                backend.aggregates[Triple(field, start, day(7))] = amount
            }
            val blank = summary("week")
            for (field in fields) {
                assertTrue(field, blank.getJSONObject(field).isNull("total"))
                assertTrue(
                    field,
                    blank
                        .getJSONObject(field)
                        .getJSONArray("series")
                        .getJSONObject(0)
                        .isNull("value"),
                )
            }

            for (field in fields) {
                backend.summed[field] = listOf(HealthIntervalSample(start, day(1), 0.0, "meal.synthetic"))
            }
            val zero = summary("week")
            for (field in fields) {
                assertEquals(field, 0.0, zero.getJSONObject(field).getDouble("total"), 0.0)
            }

            backend.summed["dietary_energy"] = listOf(HealthIntervalSample(day(1), day(2), 700.0, "food.synthetic"))
            backend.summed["protein"] =
                listOf(
                    HealthIntervalSample(start, day(1), 0.0, "first.synthetic"),
                    HealthIntervalSample(day(3).minusSeconds(10), day(3).plusSeconds(10), 20.0, "first.synthetic"),
                    HealthIntervalSample(day(3), day(4), 4.0, "second.synthetic"),
                )
            backend.aggregates[Triple("dietary_energy", start, day(7))] = HealthAggregateResult(700.0)
            backend.aggregates[Triple("protein", start, day(7))] = HealthAggregateResult(24.0)
            backend.groupedBuckets =
                (0L..6).map { i ->
                    val amounts = empty.toMutableMap()
                    if (i == 1L) amounts["dietary_energy"] = HealthAggregateResult(700.0)
                    if (i == 2L) amounts["protein"] = HealthAggregateResult(8.0)
                    if (i == 3L) amounts["protein"] = HealthAggregateResult(16.0)
                    HealthGroupedAggregateBucket(day(i), day(i + 1), amounts)
                }
            val daily = summary("day")
            val protein = daily.getJSONObject("protein")
            val series = protein.getJSONArray("series")
            assertEquals(24.0, protein.getDouble("total"), 0.0)
            assertEquals(0.0, series.getJSONObject(0).getDouble("value"), 0.0)
            assertTrue(series.getJSONObject(1).isNull("value"))
            assertEquals(8.0, series.getJSONObject(2).getDouble("value"), 0.0)
            assertEquals(16.0, series.getJSONObject(3).getDouble("value"), 0.0)
            assertTrue(series.getJSONObject(4).isNull("value"))
            assertEquals(2, protein.getInt("source_count"))
            assertTrue(protein.getBoolean("source_overlap"))
            assertFalse("synthetic" in daily.toString())
            assertEquals(
                700.0,
                daily
                    .getJSONObject("dietary_energy")
                    .getJSONArray("series")
                    .getJSONObject(1)
                    .getDouble("value"),
                0.0,
            )

            // Do not attribute an overlapping but longer SDK bucket to the requested day.
            backend.groupedBuckets = listOf(HealthGroupedAggregateBucket(day(2), day(4), mapOf("protein" to HealthAggregateResult(24.0))))
            val mismatched = summary("day").getJSONObject("protein")
            assertTrue(mismatched.getJSONArray("series").getJSONObject(2).isNull("value"))
            assertEquals(24.0, mismatched.getDouble("total"), 0.0)
        }

    @Test
    fun localNutritionSourcesOnlyIncludeSelectedFieldsEvenWhenTheBatchHasOrigins() =
        runTest {
            val end = fixedClock.instant()
            val start = end.minus(Duration.ofDays(HEALTH_HISTORY_WINDOW_DAYS))
            val backend = FakeHealthBackend(nativeAggregation = true)
            backend.aggregates[Triple("protein", start, end)] = HealthAggregateResult(0.0, setOf("meal.synthetic"))
            backend.summed["dietary_energy"] = listOf(HealthIntervalSample(start, end, 500.0, "meal.synthetic"))

            suspend fun sources() = readLocalConnectedHealthSources(backend, setOf("protein"), clock = fixedClock)
            assertTrue(sources().isEmpty())
            backend.summed["protein"] =
                listOf(
                    HealthIntervalSample(start, end, 0.0, "zero.synthetic"),
                    HealthIntervalSample(start, end, 1.0, "zero.synthetic"),
                    HealthIntervalSample(end, end.plusSeconds(1), 2.0, "outside.synthetic"),
                )
            assertEquals(listOf("zero.synthetic"), sources())
            assertEquals(listOf("protein", "protein"), backend.readMetrics)
            backend.granted.clear()
            assertTrue(sources().isEmpty())
            assertEquals(2, backend.readCalls)
        }

    @Test
    fun nutritionReadsOnlyTheSelectedFieldInItsWireUnit() {
        val start = fixedClock.instant()
        val end = start.plusSeconds(1)
        val meal =
            NutritionRecord(
                startTime = start,
                endTime = end,
                startZoneOffset = null,
                endZoneOffset = null,
                metadata = Metadata.manualEntry(),
                energy = Energy.kilocalories(42.0),
            )
        assertEquals(42.0, meal.nutritionSample("dietary_energy")!!.value, 0.0)
        val macros =
            NutritionRecord(
                startTime = start,
                endTime = end,
                startZoneOffset = null,
                endZoneOffset = null,
                metadata = Metadata.manualEntry(),
                protein = Mass.grams(0.0),
                totalCarbohydrate = Mass.grams(5.0),
                totalFat = Mass.grams(2.0),
                sugar = Mass.grams(3.0),
                dietaryFiber = Mass.grams(1.0),
                sodium = Mass.grams(0.012),
                caffeine = Mass.grams(0.015),
            )
        assertEquals(null, macros.nutritionSample("dietary_energy"))
        val fields =
            mapOf(
                "protein" to 0.0,
                "carbohydrates" to 5.0,
                "fat" to 2.0,
                "sugar" to 3.0,
                "fiber" to 1.0,
                "sodium" to 12.0,
                "caffeine" to 15.0,
            )
        for ((field, expected) in fields) {
            assertEquals(field, null, meal.nutritionSample(field))
            assertEquals(field, expected, macros.nutritionSample(field)!!.value, 1e-9)
        }
    }

    @Test
    fun nutritionReadsOnceWithinScopeAndPropagatesCancellationRevocationAndReadFailure() =
        runTest {
            val selected = setOf("protein", "sodium")
            val permissions = HealthConnectPermissionCatalog.requiredReadPermissions(selected)
            assertEquals(1, permissions.size)
            for (local in listOf(true, false)) {
                val base = FakeHealthBackend(granted = permissions.toMutableSet(), nativeAggregation = true)
                val calls = mutableListOf<Set<String>>()
                var afterRead: () -> Unit = {}
                var cancelled = false
                val backend =
                    object : HealthConnectBackend by base {
                        override suspend fun readNutritionIntervals(
                            metrics: Set<String>,
                            start: Instant,
                            end: Instant,
                            checkActive: () -> Unit,
                        ): Map<String, List<HealthIntervalSample>> {
                            calls.add(metrics)
                            afterRead()
                            return metrics.associateWith { listOf(HealthIntervalSample(start, end, 0.0, "meal.synthetic")) }
                        }
                    }

                suspend fun read() {
                    val active = { if (cancelled) throw CancellationException("stopped") }
                    if (local) {
                        readLocalConnectedHealthSources(backend, selected, clock = fixedClock, checkActive = active)
                    } else {
                        MobileHealthConnectExecutor(backend, fixedClock).executeWireSummary(
                            JSONObject()
                                .put("start", "2026-05-01T00:00:00Z")
                                .put("end", "2026-05-08T00:00:00Z")
                                .put("metrics", JSONArray(selected)),
                            allowedReadMetrics = selected,
                            checkActive = active,
                        )
                    }
                }

                read()
                afterRead = { cancelled = true }
                assertLogError<CancellationException> { read() }
                cancelled = false
                afterRead = { error("read failed") }
                assertLogError<IllegalStateException> { read() }
                afterRead = { base.granted.clear() }
                assertLogError<MobileHealthPermissionException> { read() }
                assertEquals(List(4) { selected }, calls)
                assertTrue(base.readMetrics.isEmpty())
            }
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
