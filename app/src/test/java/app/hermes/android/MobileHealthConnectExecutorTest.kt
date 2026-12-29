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
            val priorityMetrics = setOf("steps", "flights_climbed", "active_energy", "exercise_minutes")
            assertTrue(backend.readMetrics.none { it in priorityMetrics })
            assertEquals(listOf("total_calories", "water", "protein"), backend.readMetrics)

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
            val localSources = readLocalConnectedHealthSources(localBackend, clock = fixedClock)
            assertEquals(listOf("com.example.phone", "com.example.watch"), localSources)
            assertFalse("com.example.ungranted" in localSources)

            localBackend.availabilityState = HealthConnectAvailability.Unavailable
            assertTrue(readLocalConnectedHealthSources(localBackend, clock = fixedClock).isEmpty())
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
