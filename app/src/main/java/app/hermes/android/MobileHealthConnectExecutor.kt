package app.hermes.android

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.feature.ExperimentalMindfulnessSessionApi
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.BloodGlucoseRecord
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.HeightRecord
import androidx.health.connect.client.records.HydrationRecord
import androidx.health.connect.client.records.LeanBodyMassRecord
import androidx.health.connect.client.records.MindfulnessSessionRecord
import androidx.health.connect.client.records.NutritionRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.Vo2MaxRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Percentage
import androidx.health.connect.client.units.Volume
import org.json.JSONArray
import org.json.JSONObject
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.reflect.KClass

internal const val HEALTH_MAX_WORKOUTS = 60
internal const val HEALTH_MAX_LOG_ENTRIES = 20
internal const val HEALTH_MAX_FOOD_LENGTH = 200
internal const val HEALTH_UNAVAILABLE_STAND_METRIC = "stand_minutes"
internal const val HEALTH_HISTORY_WINDOW_DAYS = 30L

private const val HEALTH_MAX_SPAN_DAYS = 731L
private const val HEALTH_MAX_HOUR_DAYS = 4L
private const val HEALTH_MAX_DAY_DAYS = 92L
private const val HEALTH_MAX_LOG_LOOKBACK_DAYS = 366L
private const val HEALTH_MAX_LOG_FUTURE_HOURS = 24L

internal val HEALTH_NUTRITION_WRITE_METRICS: Set<String> =
    setOf(
        "dietary_energy",
        "protein",
        "carbohydrates",
        "fat",
        "sugar",
        "fiber",
        "sodium",
        "caffeine",
    )

internal val HEALTH_ANDROID_UNSUPPORTED_METRICS: Set<String> =
    setOf(HEALTH_UNAVAILABLE_STAND_METRIC)

internal val HEALTH_ANDROID_SUPPORTED_METRICS: Set<String> =
    MOBILE_CONNECTOR_HEALTH_METRICS - HEALTH_ANDROID_UNSUPPORTED_METRICS

internal enum class HealthConnectAvailability {
    Available,
    ProviderUpdateRequired,
    Unavailable,
}

internal enum class HealthSummaryInterval(
    val wireName: String,
    val maxDays: Long,
) {
    Hour("hour", HEALTH_MAX_HOUR_DAYS),
    Day("day", HEALTH_MAX_DAY_DAYS),
    Week("week", HEALTH_MAX_SPAN_DAYS),
    Month("month", HEALTH_MAX_SPAN_DAYS),
    ;

    companion object {
        fun parse(raw: String): HealthSummaryInterval =
            entries.firstOrNull { it.wireName == raw }
                ?: throw MobileHealthRequestException("Unsupported health summary interval: $raw")
    }
}

internal open class MobileHealthException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

internal class MobileHealthUnavailableException(
    message: String,
    cause: Throwable? = null,
) : MobileHealthException(message, cause)

internal class MobileHealthPermissionException(
    message: String,
    cause: Throwable? = null,
) : MobileHealthException(message, cause)

internal class MobileHealthRequestException(
    message: String,
    cause: Throwable? = null,
) : MobileHealthException(message, cause)

internal data class HealthIntervalSample(
    val start: Instant,
    val end: Instant,
    val value: Double,
)

internal data class HealthPointSample(
    val time: Instant,
    val value: Double,
)

internal data class HealthBloodPressureSample(
    val time: Instant,
    val systolicMmHg: Double,
    val diastolicMmHg: Double,
)

internal data class HealthSleepStageSample(
    val start: Instant,
    val end: Instant,
    val stage: HealthSleepStage,
)

internal enum class HealthSleepStage {
    Core,
    Deep,
    Rem,
    Awake,
    Asleep,
    OutOfBed,
}

internal data class HealthSleepNightRecord(
    val start: Instant,
    val end: Instant,
    val stages: List<HealthSleepStageSample>,
)

internal data class HealthWorkoutLapRecord(
    val start: Instant,
    val end: Instant,
    val lengthMeters: Double? = null,
)

internal data class HealthWorkoutRecord(
    val activityType: String,
    val start: Instant,
    val end: Instant,
    val source: String,
    val title: String? = null,
    val notes: String? = null,
    val statistics: Map<String, Double> = emptyMap(),
    val laps: List<HealthWorkoutLapRecord> = emptyList(),
)

internal data class HealthLogEntry(
    val metric: String,
    val value: Double,
    val unit: String,
    val date: OffsetDateTime,
    val food: String? = null,
)

internal data class HealthLoggedRecord(
    val entry: HealthLogEntry,
    val recordId: String? = null,
)

internal interface HealthConnectBackend {
    fun availability(): HealthConnectAvailability

    suspend fun grantedPermissions(): Set<String>

    suspend fun readSummedIntervals(
        metric: String,
        start: Instant,
        end: Instant,
    ): List<HealthIntervalSample>

    suspend fun readMeasuredPoints(
        metric: String,
        start: Instant,
        end: Instant,
    ): List<HealthPointSample>

    suspend fun readBloodPressure(
        start: Instant,
        end: Instant,
    ): List<HealthBloodPressureSample>

    suspend fun readSleepNights(
        start: Instant,
        end: Instant,
    ): List<HealthSleepNightRecord>

    suspend fun readMindfulnessIntervals(
        start: Instant,
        end: Instant,
    ): List<HealthIntervalSample>

    suspend fun readWorkouts(
        start: Instant,
        end: Instant,
    ): List<HealthWorkoutRecord>

    suspend fun writeEntries(entries: List<HealthLogEntry>): List<HealthLoggedRecord>

    suspend fun writeEntries(
        entries: List<HealthLogEntry>,
        beforeCommit: () -> Unit,
    ): List<HealthLoggedRecord> {
        beforeCommit()
        return writeEntries(entries)
    }
}

@OptIn(ExperimentalMindfulnessSessionApi::class)
internal object HealthConnectPermissionCatalog {
    val backgroundReadPermission: String = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
    val historyReadPermission: String = HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY

    fun requiredReadPermissions(metrics: Collection<String>): Set<String> {
        val result = linkedSetOf<String>()
        for (metric in metrics) {
            for (recordClass in readRecordClassesForMetric(metric)) {
                result.add(HealthPermission.getReadPermission(recordClass))
            }
        }
        return result
    }

    fun requiredWritePermissions(writeMetrics: Collection<String>): Set<String> {
        val result = linkedSetOf<String>()
        for (metric in writeMetrics) {
            val recordClass = writeRecordClassForMetric(metric) ?: continue
            result.add(HealthPermission.getWritePermission(recordClass))
        }
        return result
    }

    fun hasReadPermissionForMetric(
        metric: String,
        grantedPermissions: Set<String>,
    ): Boolean =
        when (metric) {
            HEALTH_UNAVAILABLE_STAND_METRIC -> true
            "resting_energy" -> {
                val hasTotalAndActive =
                    HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class) in grantedPermissions &&
                        HealthPermission.getReadPermission(ActiveCaloriesBurnedRecord::class) in grantedPermissions
                val hasBmr =
                    HealthPermission.getReadPermission(BasalMetabolicRateRecord::class) in grantedPermissions
                hasTotalAndActive || hasBmr
            }
            else -> {
                val required = readRecordClassesForMetric(metric)
                required.isNotEmpty() &&
                    required.all { HealthPermission.getReadPermission(it) in grantedPermissions }
            }
        }

    fun hasWritePermissionForMetric(
        metric: String,
        grantedPermissions: Set<String>,
    ): Boolean {
        val recordClass = writeRecordClassForMetric(metric) ?: return false
        return HealthPermission.getWritePermission(recordClass) in grantedPermissions
    }

    fun missingReadPermissions(
        metrics: Collection<String>,
        grantedPermissions: Set<String>,
        inBackground: Boolean = false,
        requireHistory: Boolean = false,
    ): Set<String> {
        val missing = linkedSetOf<String>()
        for (metric in metrics) {
            if (metric == HEALTH_UNAVAILABLE_STAND_METRIC) continue
            if (hasReadPermissionForMetric(metric, grantedPermissions)) continue
            if (metric == "resting_energy") {
                missing.add(HealthPermission.getReadPermission(BasalMetabolicRateRecord::class))
            } else {
                for (recordClass in readRecordClassesForMetric(metric)) {
                    val permission = HealthPermission.getReadPermission(recordClass)
                    if (permission !in grantedPermissions) missing.add(permission)
                }
            }
        }
        if (inBackground && backgroundReadPermission !in grantedPermissions) {
            missing.add(backgroundReadPermission)
        }
        if (requireHistory && historyReadPermission !in grantedPermissions) {
            missing.add(historyReadPermission)
        }
        return missing
    }

    fun missingWritePermissions(
        writeMetrics: Collection<String>,
        grantedPermissions: Set<String>,
    ): Set<String> = requiredWritePermissions(writeMetrics).filterNotTo(linkedSetOf()) { it in grantedPermissions }

    internal fun readRecordClassesForMetric(metric: String): List<KClass<out Record>> =
        when (metric) {
            "steps" -> listOf(StepsRecord::class)
            "walking_running_distance" -> listOf(DistanceRecord::class, ExerciseSessionRecord::class)
            "cycling_distance" -> listOf(DistanceRecord::class, ExerciseSessionRecord::class)
            "flights_climbed" -> listOf(FloorsClimbedRecord::class)
            "active_energy" -> listOf(ActiveCaloriesBurnedRecord::class)
            "resting_energy" ->
                listOf(
                    BasalMetabolicRateRecord::class,
                    TotalCaloriesBurnedRecord::class,
                    ActiveCaloriesBurnedRecord::class,
                )
            "exercise_minutes" -> listOf(ExerciseSessionRecord::class)
            "stand_minutes" -> emptyList()
            "heart_rate" -> listOf(HeartRateRecord::class)
            "resting_heart_rate" -> listOf(RestingHeartRateRecord::class)
            "walking_heart_rate" -> listOf(HeartRateRecord::class, ExerciseSessionRecord::class)
            "heart_rate_variability" -> listOf(HeartRateVariabilityRmssdRecord::class)
            "vo2_max" -> listOf(Vo2MaxRecord::class)
            "respiratory_rate" -> listOf(RespiratoryRateRecord::class)
            "blood_oxygen" -> listOf(OxygenSaturationRecord::class)
            "blood_pressure" -> listOf(BloodPressureRecord::class)
            "blood_glucose" -> listOf(BloodGlucoseRecord::class)
            "wrist_temperature" -> listOf(SkinTemperatureRecord::class)
            "weight" -> listOf(WeightRecord::class)
            "body_fat" -> listOf(BodyFatRecord::class)
            "lean_body_mass" -> listOf(LeanBodyMassRecord::class)
            "body_mass_index" -> listOf(WeightRecord::class, HeightRecord::class)
            "height" -> listOf(HeightRecord::class)
            "sleep" -> listOf(SleepSessionRecord::class)
            "mindful_minutes" -> listOf(MindfulnessSessionRecord::class)
            "workouts" -> listOf(ExerciseSessionRecord::class)
            "dietary_energy",
            "protein",
            "carbohydrates",
            "fat",
            "sugar",
            "fiber",
            "sodium",
            "caffeine",
            -> listOf(NutritionRecord::class)
            "water" -> listOf(HydrationRecord::class)
            else -> emptyList()
        }

    internal fun writeRecordClassForMetric(metric: String): KClass<out Record>? =
        when (metric) {
            "weight" -> WeightRecord::class
            "body_fat" -> BodyFatRecord::class
            "dietary_energy",
            "protein",
            "carbohydrates",
            "fat",
            "sugar",
            "fiber",
            "sodium",
            "caffeine",
            -> NutritionRecord::class
            "water" -> HydrationRecord::class
            "mindful_minutes" -> MindfulnessSessionRecord::class
            else -> null
        }
}

private enum class HealthMetricCategory {
    Summed,
    Measured,
    BloodPressure,
    Sleep,
    Mindfulness,
    Workouts,
    UnavailableOnAndroid,
}

private data class HealthMetricSpec(
    val unit: String,
    val category: HealthMetricCategory,
)

private val healthMetricSpecs: Map<String, HealthMetricSpec> =
    mapOf(
        "steps" to HealthMetricSpec("count", HealthMetricCategory.Summed),
        "walking_running_distance" to HealthMetricSpec("meters", HealthMetricCategory.Summed),
        "cycling_distance" to HealthMetricSpec("meters", HealthMetricCategory.Summed),
        "flights_climbed" to HealthMetricSpec("count", HealthMetricCategory.Summed),
        "active_energy" to HealthMetricSpec("kcal", HealthMetricCategory.Summed),
        "resting_energy" to HealthMetricSpec("kcal", HealthMetricCategory.Summed),
        "exercise_minutes" to HealthMetricSpec("minutes", HealthMetricCategory.Summed),
        "stand_minutes" to HealthMetricSpec("minutes", HealthMetricCategory.UnavailableOnAndroid),
        "heart_rate" to HealthMetricSpec("bpm", HealthMetricCategory.Measured),
        "resting_heart_rate" to HealthMetricSpec("bpm", HealthMetricCategory.Measured),
        "walking_heart_rate" to HealthMetricSpec("bpm", HealthMetricCategory.Measured),
        "heart_rate_variability" to HealthMetricSpec("ms", HealthMetricCategory.Measured),
        "vo2_max" to HealthMetricSpec("mL/kg/min", HealthMetricCategory.Measured),
        "respiratory_rate" to HealthMetricSpec("breaths/min", HealthMetricCategory.Measured),
        "blood_oxygen" to HealthMetricSpec("%", HealthMetricCategory.Measured),
        "blood_pressure" to HealthMetricSpec("mmHg", HealthMetricCategory.BloodPressure),
        "blood_glucose" to HealthMetricSpec("mg/dL", HealthMetricCategory.Measured),
        "wrist_temperature" to HealthMetricSpec("degC", HealthMetricCategory.Measured),
        "weight" to HealthMetricSpec("kg", HealthMetricCategory.Measured),
        "body_fat" to HealthMetricSpec("%", HealthMetricCategory.Measured),
        "lean_body_mass" to HealthMetricSpec("kg", HealthMetricCategory.Measured),
        "body_mass_index" to HealthMetricSpec("kg/m^2", HealthMetricCategory.Measured),
        "height" to HealthMetricSpec("meters", HealthMetricCategory.Measured),
        "sleep" to HealthMetricSpec("hours", HealthMetricCategory.Sleep),
        "mindful_minutes" to HealthMetricSpec("minutes", HealthMetricCategory.Mindfulness),
        "workouts" to HealthMetricSpec("workouts", HealthMetricCategory.Workouts),
        "dietary_energy" to HealthMetricSpec("kcal", HealthMetricCategory.Summed),
        "protein" to HealthMetricSpec("grams", HealthMetricCategory.Summed),
        "carbohydrates" to HealthMetricSpec("grams", HealthMetricCategory.Summed),
        "fat" to HealthMetricSpec("grams", HealthMetricCategory.Summed),
        "sugar" to HealthMetricSpec("grams", HealthMetricCategory.Summed),
        "fiber" to HealthMetricSpec("grams", HealthMetricCategory.Summed),
        "sodium" to HealthMetricSpec("mg", HealthMetricCategory.Summed),
        "caffeine" to HealthMetricSpec("mg", HealthMetricCategory.Summed),
        "water" to HealthMetricSpec("ml", HealthMetricCategory.Summed),
    )

internal fun healthMetricUnit(metric: String): String? = healthMetricSpecs[metric.trim().lowercase()]?.unit

private data class HealthTimeBucket(
    val start: OffsetDateTime,
    val end: OffsetDateTime,
) {
    val startInstant: Instant = start.toInstant()
    val endInstant: Instant = end.toInstant()
}

internal data class ValidatedHealthSummaryRequest(
    val start: OffsetDateTime,
    val end: OffsetDateTime,
    val interval: HealthSummaryInterval,
    val metrics: List<String>,
)

internal fun resolveEffectiveHealthSummaryMetrics(
    requestedMetrics: Collection<String>,
    allowedReadMetrics: Set<String>,
): List<String> {
    val validAllowed = allowedReadMetrics.filter { it in MOBILE_CONNECTOR_HEALTH_METRICS }.sorted()
    if (requestedMetrics.isEmpty()) {
        return validAllowed
    }
    val result = mutableListOf<String>()
    val seen = mutableSetOf<String>()
    for (raw in requestedMetrics) {
        val metric = raw.trim()
        if (metric !in MOBILE_CONNECTOR_HEALTH_METRICS) continue
        if (metric !in allowedReadMetrics) continue
        if (seen.add(metric)) result.add(metric)
    }
    return result
}

internal fun formatHealthMetricsSummaryZh(metrics: Collection<String>): String {
    val labels =
        metrics
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .map(::healthMetricLabelZh)
    return if (labels.isEmpty()) "按当前授权指标" else labels.joinToString("、")
}

internal class MobileHealthConnectExecutor(
    private val backend: HealthConnectBackend,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val zoneProvider: () -> ZoneId = { clock.zone },
) {
    fun availability(): HealthConnectAvailability = backend.availability()

    suspend fun missingReadPermissions(
        metrics: Collection<String>,
        inBackground: Boolean = false,
        requireHistory: Boolean = false,
    ): Set<String> {
        requireAvailable()
        return HealthConnectPermissionCatalog.missingReadPermissions(
            metrics = metrics,
            grantedPermissions = backend.grantedPermissions(),
            inBackground = inBackground,
            requireHistory = requireHistory,
        )
    }

    suspend fun missingWritePermissions(writeMetrics: Collection<String>): Set<String> {
        requireAvailable()
        return HealthConnectPermissionCatalog.missingWritePermissions(
            writeMetrics = writeMetrics,
            grantedPermissions = backend.grantedPermissions(),
        )
    }

    suspend fun preflightSummary(
        arguments: JSONObject,
        allowedReadMetrics: Set<String>,
        inBackground: Boolean = false,
        requireHistoryPermission: Boolean = false,
    ): ValidatedHealthSummaryRequest {
        requireAvailable()
        val start = parseRequiredOffsetDateTime(arguments, "start")
        val end = parseRequiredOffsetDateTime(arguments, "end")
        val startInstant = start.toInstant()
        val endInstant = end.toInstant()
        if (!endInstant.isAfter(startInstant)) {
            throw MobileHealthRequestException("end must be after start")
        }
        val span = Duration.between(startInstant, endInstant)
        if (span > Duration.ofDays(HEALTH_MAX_SPAN_DAYS)) {
            throw MobileHealthRequestException("Health summary span cannot exceed 2 years")
        }
        val rawInterval =
            if (!arguments.has("interval") || arguments.isNull("interval")) {
                null
            } else {
                (arguments.opt("interval") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw MobileHealthRequestException("interval must be a string when provided")
            }
        val interval =
            if (rawInterval != null) {
                HealthSummaryInterval.parse(rawInterval)
            } else if (span <= Duration.ofDays(HEALTH_MAX_DAY_DAYS)) {
                HealthSummaryInterval.Day
            } else {
                HealthSummaryInterval.Week
            }
        if (span > Duration.ofDays(interval.maxDays)) {
            throw MobileHealthRequestException(
                "Interval '${interval.wireName}' allows at most ${interval.maxDays} days",
            )
        }
        val requestedMetrics = parseMetricsArray(arguments, allowedReadMetrics)
        val granted = backend.grantedPermissions()
        val needsHistory =
            requireHistoryPermission &&
                startInstant.isBefore(clock.instant().minus(Duration.ofDays(HEALTH_HISTORY_WINDOW_DAYS)))
        val missing =
            HealthConnectPermissionCatalog.missingReadPermissions(
                metrics = requestedMetrics,
                grantedPermissions = granted,
                inBackground = inBackground,
                requireHistory = needsHistory,
            )
        if (missing.isNotEmpty()) {
            val missingMetrics =
                requestedMetrics.filter { metric ->
                    metric != HEALTH_UNAVAILABLE_STAND_METRIC &&
                        !HealthConnectPermissionCatalog.hasReadPermissionForMetric(metric, granted)
                }
            val detail =
                when {
                    missingMetrics.isNotEmpty() ->
                        "Missing Health Connect read permission for: ${missingMetrics.joinToString(", ")}"
                    HealthConnectPermissionCatalog.backgroundReadPermission in missing ->
                        "Missing Health Connect background read permission"
                    else -> "Missing Health Connect history read permission"
                }
            throw MobileHealthPermissionException(detail)
        }
        return ValidatedHealthSummaryRequest(
            start = start,
            end = end,
            interval = interval,
            metrics = requestedMetrics,
        )
    }

    suspend fun executeWireSummary(
        arguments: JSONObject,
        allowedReadMetrics: Set<String>,
        inBackground: Boolean = false,
        requireHistoryPermission: Boolean = false,
        checkActive: () -> Unit = {},
        onValidated: (metrics: Set<String>, usedHistory: Boolean) -> Unit = { _, _ -> },
    ): JSONObject {
        val validated = preflightSummary(arguments, allowedReadMetrics, inBackground, requireHistoryPermission)
        val usedHistory =
            requireHistoryPermission &&
                validated.start.toInstant().isBefore(clock.instant().minus(Duration.ofDays(HEALTH_HISTORY_WINDOW_DAYS)))
        onValidated(validated.metrics.toSet(), usedHistory)
        checkActive()
        val start = validated.start
        val end = validated.end
        val startInstant = start.toInstant()
        val endInstant = end.toInstant()
        val interval = validated.interval
        val requestedMetrics = validated.metrics
        val buckets = buildBuckets(start, end, interval)
        val bucketsJson = JSONArray()
        for (bucket in buckets) {
            bucketsJson.put(
                JSONObject()
                    .put("start", bucket.start.toString())
                    .put("end", bucket.end.toString()),
            )
        }
        val metricsJson = JSONObject()
        val unavailableMetrics = mutableListOf<String>()
        val unavailableReasons = JSONObject()

        for (metric in requestedMetrics) {
            checkActive()
            val spec =
                healthMetricSpecs[metric]
                    ?: throw MobileHealthRequestException("Unknown health metric: $metric")
            when (spec.category) {
                HealthMetricCategory.UnavailableOnAndroid -> {
                    metricsJson.put(metric, JSONObject.NULL)
                    unavailableMetrics.add(metric)
                    unavailableReasons.put(
                        metric,
                        "Health Connect on Android does not provide a native stand_minutes record type",
                    )
                }
                HealthMetricCategory.Summed -> {
                    val samples = backend.readSummedIntervals(metric, startInstant, endInstant)
                    metricsJson.put(metric, aggregateSummed(spec.unit, samples, buckets))
                }
                HealthMetricCategory.Measured -> {
                    val samples = backend.readMeasuredPoints(metric, startInstant, endInstant)
                    metricsJson.put(
                        metric,
                        aggregateMeasured(spec.unit, samples, buckets, start.offset),
                    )
                }
                HealthMetricCategory.BloodPressure -> {
                    val samples = backend.readBloodPressure(startInstant, endInstant)
                    metricsJson.put(
                        metric,
                        aggregateBloodPressure(samples, buckets, start.offset),
                    )
                }
                HealthMetricCategory.Sleep -> {
                    val nights = backend.readSleepNights(startInstant, endInstant)
                    metricsJson.put(metric, aggregateSleep(nights, start.offset))
                }
                HealthMetricCategory.Mindfulness -> {
                    val sessions = backend.readMindfulnessIntervals(startInstant, endInstant)
                    metricsJson.put(metric, aggregateMindfulness(sessions, buckets))
                }
                HealthMetricCategory.Workouts -> {
                    val workouts = backend.readWorkouts(startInstant, endInstant)
                    metricsJson.put(metric, formatWorkouts(workouts, start.offset))
                }
            }
        }

        return JSONObject().apply {
            put("start", start.toString())
            put("end", end.toString())
            put("interval", interval.wireName)
            put("buckets", bucketsJson)
            put("metrics", metricsJson)
            if (unavailableMetrics.isNotEmpty()) {
                put("unavailable_metrics", JSONArray(unavailableMetrics))
                put("unavailable_reasons", unavailableReasons)
            }
        }
    }

    suspend fun preflightLog(
        arguments: JSONObject,
        allowedWriteMetrics: Set<String>,
    ): List<HealthLogEntry> {
        requireAvailable()
        val rawEntries =
            arguments.opt("entries") as? JSONArray
                ?: throw MobileHealthRequestException("entries array is required")
        if (rawEntries.length() !in 1..HEALTH_MAX_LOG_ENTRIES) {
            throw MobileHealthRequestException(
                "entries must contain between 1 and $HEALTH_MAX_LOG_ENTRIES items",
            )
        }
        val nowInstant = clock.instant()
        val defaultZone = zoneProvider()
        val earliestAllowed = nowInstant.minus(Duration.ofDays(HEALTH_MAX_LOG_LOOKBACK_DAYS))
        val latestAllowed = nowInstant.plus(Duration.ofHours(HEALTH_MAX_LOG_FUTURE_HOURS))

        val topLevelDate =
            parseOptionalLogDate(
                obj = arguments,
                fieldName = "date",
                earliestAllowed = earliestAllowed,
                latestAllowed = latestAllowed,
            )
        val topLevelFood = parseOptionalFood(arguments, "food")

        val parsedEntries = mutableListOf<HealthLogEntry>()
        for (index in 0 until rawEntries.length()) {
            val raw =
                rawEntries.optJSONObject(index)
                    ?: throw MobileHealthRequestException("entries[$index] must be an object")
            val metric =
                (raw.opt("metric") as? String)?.trim()
                    ?: throw MobileHealthRequestException("entries[$index].metric is required")
            if (metric !in MOBILE_CONNECTOR_HEALTH_WRITE_METRICS) {
                throw MobileHealthRequestException("Metric '$metric' is not writable")
            }
            if (metric !in allowedWriteMetrics) {
                throw MobileHealthPermissionException("Metric '$metric' is not enabled for health writes")
            }
            val valueNumber =
                raw.opt("value") as? Number
                    ?: throw MobileHealthRequestException("entries[$index].value must be a number")
            val value = valueNumber.toDouble()
            if (!value.isFinite() || value <= 0.0) {
                throw MobileHealthRequestException("entries[$index].value must be a positive number")
            }
            if (metric == "body_fat" && value > 100.0) {
                throw MobileHealthRequestException("body_fat value must be <= 100")
            }
            val date =
                parseOptionalLogDate(
                    obj = raw,
                    fieldName = "entries[$index].date",
                    earliestAllowed = earliestAllowed,
                    latestAllowed = latestAllowed,
                    key = "date",
                ) ?: topLevelDate ?: nowInstant.atZone(defaultZone).toOffsetDateTime()
            val entryFood = parseOptionalFood(raw, "entries[$index].food", key = "food")
            val food =
                entryFood ?: topLevelFood?.takeIf { metric in HEALTH_NUTRITION_WRITE_METRICS }
            val unit =
                healthMetricSpecs[metric]?.unit
                    ?: throw MobileHealthRequestException("Missing unit spec for $metric")
            parsedEntries.add(
                HealthLogEntry(
                    metric = metric,
                    value = value,
                    unit = unit,
                    date = date,
                    food = food,
                ),
            )
        }

        val granted = backend.grantedPermissions()
        val missingMetrics =
            parsedEntries
                .map { it.metric }
                .distinct()
                .filterNot { HealthConnectPermissionCatalog.hasWritePermissionForMetric(it, granted) }
        if (missingMetrics.isNotEmpty()) {
            throw MobileHealthPermissionException(
                "Missing Health Connect write permission for: ${missingMetrics.joinToString(", ")}",
            )
        }
        return parsedEntries
    }

    suspend fun executeWireLog(
        arguments: JSONObject,
        allowedWriteMetrics: Set<String>,
        beforeCommit: () -> Unit = {},
        onCommitted: () -> Unit = {},
        onValidated: (metrics: Set<String>) -> Unit = {},
    ): JSONObject {
        val parsedEntries = preflightLog(arguments, allowedWriteMetrics)
        onValidated(parsedEntries.mapTo(linkedSetOf()) { it.metric })

        val logged = backend.writeEntries(parsedEntries, beforeCommit)
        onCommitted()
        val loggedJson = JSONArray()
        for (item in logged) {
            loggedJson.put(
                JSONObject().apply {
                    put("metric", item.entry.metric)
                    put("value", roundHealthNumber(item.entry.value))
                    put("unit", item.entry.unit)
                    put("date", item.entry.date.toString())
                    if (item.entry.food != null) put("food", item.entry.food)
                    if (item.recordId != null) put("record_id", item.recordId)
                },
            )
        }
        return JSONObject()
            .put("count", logged.size)
            .put("logged", loggedJson)
    }

    private fun requireAvailable() {
        when (backend.availability()) {
            HealthConnectAvailability.Available -> Unit
            HealthConnectAvailability.ProviderUpdateRequired ->
                throw MobileHealthUnavailableException("Health Connect provider update is required")
            HealthConnectAvailability.Unavailable ->
                throw MobileHealthUnavailableException("Health Connect is unavailable on this device")
        }
    }

    private fun parseRequiredOffsetDateTime(
        obj: JSONObject,
        key: String,
    ): OffsetDateTime {
        val raw =
            (obj.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw MobileHealthRequestException("$key is required")
        return parseOffsetDateTimeValue(raw, key)
    }

    private fun parseOffsetDateTimeValue(
        raw: String,
        fieldName: String,
    ): OffsetDateTime =
        try {
            OffsetDateTime.parse(raw)
        } catch (error: DateTimeParseException) {
            throw MobileHealthRequestException(
                "$fieldName must be an ISO-8601 timestamp with timezone offset",
                error,
            )
        }

    private fun parseOptionalLogDate(
        obj: JSONObject,
        fieldName: String,
        earliestAllowed: Instant,
        latestAllowed: Instant,
        key: String = fieldName,
    ): OffsetDateTime? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val rawDate =
            obj.opt(key) as? String
                ?: throw MobileHealthRequestException("$fieldName must be ISO-8601 string")
        val date = parseOffsetDateTimeValue(rawDate, fieldName)
        val instant = date.toInstant()
        if (instant.isBefore(earliestAllowed)) {
            throw MobileHealthRequestException("$fieldName cannot be older than 1 year")
        }
        if (instant.isAfter(latestAllowed)) {
            throw MobileHealthRequestException("$fieldName cannot be more than 24 hours in the future")
        }
        return date
    }

    private fun parseOptionalFood(
        obj: JSONObject,
        fieldName: String,
        key: String = fieldName,
    ): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val foodRaw =
            obj.opt(key) as? String
                ?: throw MobileHealthRequestException("$fieldName must be a string")
        val trimmed = foodRaw.trim()
        if (trimmed.length > HEALTH_MAX_FOOD_LENGTH) {
            throw MobileHealthRequestException(
                "$fieldName exceeds $HEALTH_MAX_FOOD_LENGTH characters",
            )
        }
        if (trimmed.any(Char::isISOControl)) {
            throw MobileHealthRequestException("$fieldName contains invalid control characters")
        }
        return trimmed.takeIf { it.isNotEmpty() }
    }

    private fun parseMetricsArray(
        arguments: JSONObject,
        allowedReadMetrics: Set<String>,
    ): List<String> {
        if (!arguments.has("metrics") || arguments.isNull("metrics")) {
            val resolved = resolveEffectiveHealthSummaryMetrics(emptyList(), allowedReadMetrics)
            if (resolved.isEmpty()) {
                throw MobileHealthPermissionException("No health metrics are shared in device scope")
            }
            return resolved
        }
        val rawMetrics =
            arguments.opt("metrics") as? JSONArray
                ?: throw MobileHealthRequestException("metrics must be an array")
        if (rawMetrics.length() == 0) {
            throw MobileHealthRequestException("metrics must contain at least one metric")
        }
        val requested = mutableListOf<String>()
        for (index in 0 until rawMetrics.length()) {
            val metric =
                (rawMetrics.opt(index) as? String)?.trim()
                    ?: throw MobileHealthRequestException("metrics[$index] must be a string")
            if (metric !in MOBILE_CONNECTOR_HEALTH_METRICS) {
                throw MobileHealthRequestException("Unknown health metric: $metric")
            }
            if (metric !in allowedReadMetrics) {
                throw MobileHealthPermissionException("Health metric '$metric' is not shared in device scope")
            }
            requested.add(metric)
        }
        return resolveEffectiveHealthSummaryMetrics(requested, allowedReadMetrics)
    }

    private fun buildBuckets(
        start: OffsetDateTime,
        end: OffsetDateTime,
        interval: HealthSummaryInterval,
    ): List<HealthTimeBucket> {
        val buckets = mutableListOf<HealthTimeBucket>()
        var cursor = start
        val endInstant = end.toInstant()
        while (cursor.toInstant().isBefore(endInstant)) {
            val nextCandidate =
                when (interval) {
                    HealthSummaryInterval.Hour -> cursor.plusHours(1)
                    HealthSummaryInterval.Day -> cursor.plusDays(1)
                    HealthSummaryInterval.Week -> cursor.plusWeeks(1)
                    HealthSummaryInterval.Month -> cursor.plusMonths(1)
                }
            val bucketEnd =
                if (nextCandidate.toInstant().isAfter(endInstant)) {
                    end.withOffsetSameInstant(start.offset)
                } else {
                    nextCandidate
                }
            buckets.add(HealthTimeBucket(cursor, bucketEnd))
            cursor = bucketEnd
        }
        return buckets
    }

    private fun aggregateSummed(
        unit: String,
        samples: List<HealthIntervalSample>,
        buckets: List<HealthTimeBucket>,
    ): JSONObject {
        val series = JSONArray()
        var overallTotal = 0.0
        var hasAnySample = false

        for (bucket in buckets) {
            var bucketSum = 0.0
            var bucketHasData = false
            for (sample in samples) {
                val contribution = overlapContribution(sample, bucket.startInstant, bucket.endInstant)
                if (contribution != null) {
                    bucketSum += contribution
                    bucketHasData = true
                }
            }
            if (bucketHasData) {
                overallTotal += bucketSum
                hasAnySample = true
            }
            series.put(
                JSONObject()
                    .put("start", bucket.start.toString())
                    .put("end", bucket.end.toString())
                    .put("value", if (bucketHasData) roundHealthNumber(bucketSum) else JSONObject.NULL),
            )
        }

        return JSONObject()
            .put("unit", unit)
            .put("total", if (hasAnySample) roundHealthNumber(overallTotal) else JSONObject.NULL)
            .put("series", series)
    }

    private fun aggregateMeasured(
        unit: String,
        samples: List<HealthPointSample>,
        buckets: List<HealthTimeBucket>,
        offset: ZoneOffset,
    ): JSONObject {
        val stats = buildMeasuredStats(samples, buckets, offset)
        return stats.put("unit", unit)
    }

    private fun aggregateBloodPressure(
        samples: List<HealthBloodPressureSample>,
        buckets: List<HealthTimeBucket>,
        offset: ZoneOffset,
    ): JSONObject {
        val systolicSamples = samples.map { HealthPointSample(it.time, it.systolicMmHg) }
        val diastolicSamples = samples.map { HealthPointSample(it.time, it.diastolicMmHg) }
        return JSONObject()
            .put("unit", "mmHg")
            .put("systolic", buildMeasuredStats(systolicSamples, buckets, offset))
            .put("diastolic", buildMeasuredStats(diastolicSamples, buckets, offset))
    }

    private fun buildMeasuredStats(
        samples: List<HealthPointSample>,
        buckets: List<HealthTimeBucket>,
        offset: ZoneOffset,
    ): JSONObject {
        val rangeStart = buckets.first().startInstant
        val rangeEnd = buckets.last().endInstant
        val inRange =
            samples.filter { sample ->
                !sample.time.isBefore(rangeStart) && sample.time.isBefore(rangeEnd) && sample.value.isFinite()
            }
        val series = JSONArray()
        for (bucket in buckets) {
            val bucketValues =
                inRange.filter { sample ->
                    !sample.time.isBefore(bucket.startInstant) && sample.time.isBefore(bucket.endInstant)
                }
            val row =
                JSONObject()
                    .put("start", bucket.start.toString())
                    .put("end", bucket.end.toString())
            if (bucketValues.isEmpty()) {
                row.put("average", JSONObject.NULL)
                row.put("minimum", JSONObject.NULL)
                row.put("maximum", JSONObject.NULL)
            } else {
                val values = bucketValues.map { it.value }
                row.put("average", roundHealthNumber(values.average()))
                row.put("minimum", roundHealthNumber(values.min()))
                row.put("maximum", roundHealthNumber(values.max()))
            }
            series.put(row)
        }

        val summary = JSONObject()
        if (inRange.isEmpty()) {
            summary.put("average", JSONObject.NULL)
            summary.put("minimum", JSONObject.NULL)
            summary.put("maximum", JSONObject.NULL)
            summary.put("latest", JSONObject.NULL)
        } else {
            val values = inRange.map { it.value }
            val latest = inRange.maxBy { it.time }
            summary.put("average", roundHealthNumber(values.average()))
            summary.put("minimum", roundHealthNumber(values.min()))
            summary.put("maximum", roundHealthNumber(values.max()))
            summary.put(
                "latest",
                JSONObject()
                    .put("value", roundHealthNumber(latest.value))
                    .put("date", latest.time.atOffset(offset).toString()),
            )
        }
        summary.put("series", series)
        return summary
    }

    private fun aggregateSleep(
        nights: List<HealthSleepNightRecord>,
        offset: ZoneOffset,
    ): JSONObject {
        if (nights.isEmpty()) {
            return JSONObject()
                .put("unit", "hours")
                .put("asleep", JSONObject.NULL)
                .put("in_bed", JSONObject.NULL)
                .put("awake", JSONObject.NULL)
                .put(
                    "stages",
                    JSONObject()
                        .put("core", JSONObject.NULL)
                        .put("deep", JSONObject.NULL)
                        .put("rem", JSONObject.NULL),
                ).put("nights", JSONArray())
        }

        var totalAsleepHours = 0.0
        var totalInBedHours = 0.0
        var totalAwakeHours = 0.0
        var totalCoreHours = 0.0
        var totalDeepHours = 0.0
        var totalRemHours = 0.0
        var hasStageDetails = false
        val nightsJson = JSONArray()

        for (night in nights.sortedBy { it.start }) {
            val nightHours = durationHours(night.start, night.end)
            var coreHours = 0.0
            var deepHours = 0.0
            var remHours = 0.0
            var awakeHours = 0.0
            var unspecifiedAsleepHours = 0.0
            var outOfBedHours = 0.0

            if (night.stages.isEmpty()) {
                unspecifiedAsleepHours = nightHours
            } else {
                for (stage in night.stages) {
                    val hours = durationHours(stage.start, stage.end)
                    when (stage.stage) {
                        HealthSleepStage.Core -> {
                            coreHours += hours
                            hasStageDetails = true
                        }
                        HealthSleepStage.Deep -> {
                            deepHours += hours
                            hasStageDetails = true
                        }
                        HealthSleepStage.Rem -> {
                            remHours += hours
                            hasStageDetails = true
                        }
                        HealthSleepStage.Awake -> awakeHours += hours
                        HealthSleepStage.Asleep -> unspecifiedAsleepHours += hours
                        HealthSleepStage.OutOfBed -> outOfBedHours += hours
                    }
                }
            }
            val asleepHours = coreHours + deepHours + remHours + unspecifiedAsleepHours
            val inBedHours = (nightHours - outOfBedHours).coerceAtLeast(asleepHours + awakeHours)
            totalAsleepHours += asleepHours
            totalInBedHours += inBedHours
            totalAwakeHours += awakeHours
            totalCoreHours += coreHours
            totalDeepHours += deepHours
            totalRemHours += remHours

            val hasNightStages = coreHours > 0.0 || deepHours > 0.0 || remHours > 0.0
            nightsJson.put(
                JSONObject()
                    .put("start", night.start.atOffset(offset).toString())
                    .put("end", night.end.atOffset(offset).toString())
                    .put("asleep", roundHealthNumber(asleepHours))
                    .put("in_bed", roundHealthNumber(inBedHours))
                    .put("awake", roundHealthNumber(awakeHours))
                    .put(
                        "stages",
                        JSONObject()
                            .put("core", if (hasNightStages) roundHealthNumber(coreHours) else JSONObject.NULL)
                            .put("deep", if (hasNightStages) roundHealthNumber(deepHours) else JSONObject.NULL)
                            .put("rem", if (hasNightStages) roundHealthNumber(remHours) else JSONObject.NULL),
                    ),
            )
        }

        return JSONObject()
            .put("unit", "hours")
            .put("asleep", roundHealthNumber(totalAsleepHours))
            .put("in_bed", roundHealthNumber(totalInBedHours))
            .put("awake", roundHealthNumber(totalAwakeHours))
            .put(
                "stages",
                JSONObject()
                    .put("core", if (hasStageDetails) roundHealthNumber(totalCoreHours) else JSONObject.NULL)
                    .put("deep", if (hasStageDetails) roundHealthNumber(totalDeepHours) else JSONObject.NULL)
                    .put("rem", if (hasStageDetails) roundHealthNumber(totalRemHours) else JSONObject.NULL),
            ).put("nights", nightsJson)
    }

    private fun aggregateMindfulness(
        sessions: List<HealthIntervalSample>,
        buckets: List<HealthTimeBucket>,
    ): JSONObject {
        val summed = aggregateSummed("minutes", sessions, buckets)
        val rangeStart = buckets.first().startInstant
        val rangeEnd = buckets.last().endInstant
        val sessionCount =
            sessions.count { session ->
                session.end.isAfter(rangeStart) && session.start.isBefore(rangeEnd)
            }
        return summed.put("sessions", sessionCount)
    }

    private fun formatWorkouts(
        workouts: List<HealthWorkoutRecord>,
        offset: ZoneOffset,
    ): JSONArray {
        val newest = workouts.sortedByDescending { it.start }.take(HEALTH_MAX_WORKOUTS)
        val array = JSONArray()
        for (workout in newest) {
            val durationSeconds =
                Duration.between(workout.start, workout.end).toMillis().coerceAtLeast(0L) / 1000.0
            val statsJson = JSONObject()
            for ((key, value) in workout.statistics.toSortedMap()) {
                if (value.isFinite()) {
                    statsJson.put(key, roundHealthNumber(value))
                }
            }
            val lapsJson = JSONArray()
            for (lap in workout.laps) {
                lapsJson.put(
                    JSONObject().apply {
                        put("start", lap.start.atOffset(offset).toString())
                        put("end", lap.end.atOffset(offset).toString())
                        if (lap.lengthMeters != null && lap.lengthMeters.isFinite()) {
                            put("length_meters", roundHealthNumber(lap.lengthMeters))
                        }
                    },
                )
            }
            array.put(
                JSONObject().apply {
                    put("activity_type", workout.activityType)
                    put("start", workout.start.atOffset(offset).toString())
                    put("end", workout.end.atOffset(offset).toString())
                    put("duration_seconds", roundHealthNumber(durationSeconds))
                    put("source", workout.source)
                    if (!workout.title.isNullOrBlank()) put("title", workout.title)
                    if (!workout.notes.isNullOrBlank()) put("notes", workout.notes)
                    put("statistics", statsJson)
                    put("laps", lapsJson)
                },
            )
        }
        return array
    }

    private fun overlapContribution(
        sample: HealthIntervalSample,
        bucketStart: Instant,
        bucketEnd: Instant,
    ): Double? {
        if (!sample.value.isFinite()) return null
        if (!sample.end.isAfter(sample.start)) {
            val inside = !sample.start.isBefore(bucketStart) && sample.start.isBefore(bucketEnd)
            return if (inside) sample.value else null
        }
        val overlapStart = maxOf(sample.start, bucketStart)
        val overlapEnd = minOf(sample.end, bucketEnd)
        if (!overlapEnd.isAfter(overlapStart)) return null
        val totalMillis = Duration.between(sample.start, sample.end).toMillis()
        if (totalMillis <= 0L) return sample.value
        val overlapMillis = Duration.between(overlapStart, overlapEnd).toMillis()
        return sample.value * (overlapMillis.toDouble() / totalMillis.toDouble())
    }

    private fun durationHours(
        start: Instant,
        end: Instant,
    ): Double {
        val millis = Duration.between(start, end).toMillis().coerceAtLeast(0L)
        return millis / 3_600_000.0
    }
}

@OptIn(ExperimentalMindfulnessSessionApi::class)
internal class AndroidHealthConnectBackend(
    private val context: Context,
) : HealthConnectBackend {
    private val client: HealthConnectClient by lazy { HealthConnectClient.getOrCreate(context) }

    override fun availability(): HealthConnectAvailability =
        when (HealthConnectClient.getSdkStatus(context)) {
            HealthConnectClient.SDK_AVAILABLE -> HealthConnectAvailability.Available
            HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED ->
                HealthConnectAvailability.ProviderUpdateRequired
            else -> HealthConnectAvailability.Unavailable
        }

    override suspend fun grantedPermissions(): Set<String> =
        try {
            client.permissionController.getGrantedPermissions()
        } catch (error: SecurityException) {
            throw MobileHealthPermissionException("Health Connect permissions denied", error)
        }

    override suspend fun readSummedIntervals(
        metric: String,
        start: Instant,
        end: Instant,
    ): List<HealthIntervalSample> =
        wrapSecurity {
            requireReadPermission(metric)
            when (metric) {
                "steps" ->
                    readAll(StepsRecord::class, start, end).map {
                        HealthIntervalSample(it.startTime, it.endTime, it.count.toDouble())
                    }
                "walking_running_distance" -> {
                    val distances = readAll(DistanceRecord::class, start, end)
                    val cyclingWindows = readCyclingWindows(start, end)
                    distances
                        .filter { record -> cyclingWindows.none { overlaps(record.startTime, record.endTime, it.first, it.second) } }
                        .map { HealthIntervalSample(it.startTime, it.endTime, it.distance.inMeters) }
                }
                "cycling_distance" -> {
                    val cyclingWindows = readCyclingWindows(start, end)
                    if (cyclingWindows.isEmpty()) {
                        emptyList()
                    } else {
                        readAll(DistanceRecord::class, start, end)
                            .filter { record ->
                                cyclingWindows.any { overlaps(record.startTime, record.endTime, it.first, it.second) }
                            }.map { HealthIntervalSample(it.startTime, it.endTime, it.distance.inMeters) }
                    }
                }
                "flights_climbed" ->
                    readAll(FloorsClimbedRecord::class, start, end).map {
                        HealthIntervalSample(it.startTime, it.endTime, it.floors)
                    }
                "active_energy" ->
                    readAll(ActiveCaloriesBurnedRecord::class, start, end).map {
                        HealthIntervalSample(it.startTime, it.endTime, it.energy.inKilocalories)
                    }
                "resting_energy" -> readRestingEnergy(start, end)
                "exercise_minutes" ->
                    readAll(ExerciseSessionRecord::class, start, end).map { session ->
                        val minutes =
                            Duration.between(session.startTime, session.endTime).toMillis().coerceAtLeast(0L) / 60_000.0
                        HealthIntervalSample(session.startTime, session.endTime, minutes)
                    }
                "dietary_energy" -> readNutritionMetric(start, end) { it.energy?.inKilocalories }
                "protein" -> readNutritionMetric(start, end) { it.protein?.inGrams }
                "carbohydrates" -> readNutritionMetric(start, end) { it.totalCarbohydrate?.inGrams }
                "fat" -> readNutritionMetric(start, end) { it.totalFat?.inGrams }
                "sugar" -> readNutritionMetric(start, end) { it.sugar?.inGrams }
                "fiber" -> readNutritionMetric(start, end) { it.dietaryFiber?.inGrams }
                "sodium" -> readNutritionMetric(start, end) { it.sodium?.inMilligrams }
                "caffeine" -> readNutritionMetric(start, end) { it.caffeine?.inMilligrams }
                "water" ->
                    readAll(HydrationRecord::class, start, end).map {
                        HealthIntervalSample(it.startTime, it.endTime, it.volume.inMilliliters)
                    }
                else -> emptyList()
            }
        }

    override suspend fun readMeasuredPoints(
        metric: String,
        start: Instant,
        end: Instant,
    ): List<HealthPointSample> =
        wrapSecurity {
            requireReadPermission(metric)
            when (metric) {
                "heart_rate" ->
                    readAll(HeartRateRecord::class, start, end).flatMap { record ->
                        record.samples.map { sample ->
                            HealthPointSample(sample.time, sample.beatsPerMinute.toDouble())
                        }
                    }
                "resting_heart_rate" ->
                    readAll(RestingHeartRateRecord::class, start, end).map {
                        HealthPointSample(it.time, it.beatsPerMinute.toDouble())
                    }
                "walking_heart_rate" -> {
                    val walkingWindows =
                        readAll(ExerciseSessionRecord::class, start, end)
                            .filter { it.exerciseType == ExerciseSessionRecord.EXERCISE_TYPE_WALKING }
                            .map { it.startTime to it.endTime }
                    if (walkingWindows.isEmpty()) {
                        emptyList()
                    } else {
                        readAll(HeartRateRecord::class, start, end).flatMap { record ->
                            record.samples
                                .filter { sample ->
                                    walkingWindows.any { !sample.time.isBefore(it.first) && !sample.time.isAfter(it.second) }
                                }.map { sample ->
                                    HealthPointSample(sample.time, sample.beatsPerMinute.toDouble())
                                }
                        }
                    }
                }
                "heart_rate_variability" ->
                    readAll(HeartRateVariabilityRmssdRecord::class, start, end).map {
                        HealthPointSample(it.time, it.heartRateVariabilityMillis)
                    }
                "vo2_max" ->
                    readAll(Vo2MaxRecord::class, start, end).map {
                        HealthPointSample(it.time, it.vo2MillilitersPerMinuteKilogram)
                    }
                "respiratory_rate" ->
                    readAll(RespiratoryRateRecord::class, start, end).map {
                        HealthPointSample(it.time, it.rate)
                    }
                "blood_oxygen" ->
                    readAll(OxygenSaturationRecord::class, start, end).map {
                        HealthPointSample(it.time, it.percentage.value)
                    }
                "blood_glucose" ->
                    readAll(BloodGlucoseRecord::class, start, end).map {
                        HealthPointSample(it.time, it.level.inMilligramsPerDeciliter)
                    }
                "wrist_temperature" ->
                    readAll(SkinTemperatureRecord::class, start, end).flatMap { record ->
                        val baseline = record.baseline?.inCelsius
                        record.deltas.mapNotNull { delta ->
                            val absolute =
                                computeSkinTemperatureCelsius(baseline, delta.delta.inCelsius)
                                    ?: return@mapNotNull null
                            HealthPointSample(delta.time, absolute)
                        }
                    }
                "weight" ->
                    readAll(WeightRecord::class, start, end).map {
                        HealthPointSample(it.time, it.weight.inKilograms)
                    }
                "body_fat" ->
                    readAll(BodyFatRecord::class, start, end).map {
                        HealthPointSample(it.time, it.percentage.value)
                    }
                "lean_body_mass" ->
                    readAll(LeanBodyMassRecord::class, start, end).map {
                        HealthPointSample(it.time, it.mass.inKilograms)
                    }
                "height" ->
                    readAll(HeightRecord::class, start, end).map {
                        HealthPointSample(it.time, it.height.inMeters)
                    }
                "body_mass_index" -> readDerivedBmi(start, end)
                else -> emptyList()
            }
        }

    override suspend fun readBloodPressure(
        start: Instant,
        end: Instant,
    ): List<HealthBloodPressureSample> =
        wrapSecurity {
            requireReadPermission("blood_pressure")
            readAll(BloodPressureRecord::class, start, end).map {
                HealthBloodPressureSample(
                    time = it.time,
                    systolicMmHg = it.systolic.inMillimetersOfMercury,
                    diastolicMmHg = it.diastolic.inMillimetersOfMercury,
                )
            }
        }

    override suspend fun readSleepNights(
        start: Instant,
        end: Instant,
    ): List<HealthSleepNightRecord> =
        wrapSecurity {
            requireReadPermission("sleep")
            readAll(SleepSessionRecord::class, start, end).map { session ->
                HealthSleepNightRecord(
                    start = session.startTime,
                    end = session.endTime,
                    stages =
                        session.stages.map { stage ->
                            HealthSleepStageSample(
                                start = stage.startTime,
                                end = stage.endTime,
                                stage = mapSleepStage(stage.stage),
                            )
                        },
                )
            }
        }

    override suspend fun readMindfulnessIntervals(
        start: Instant,
        end: Instant,
    ): List<HealthIntervalSample> =
        wrapSecurity {
            requireReadPermission("mindful_minutes")
            readAll(MindfulnessSessionRecord::class, start, end).map { session ->
                val minutes =
                    Duration.between(session.startTime, session.endTime).toMillis().coerceAtLeast(0L) / 60_000.0
                HealthIntervalSample(session.startTime, session.endTime, minutes)
            }
        }

    override suspend fun readWorkouts(
        start: Instant,
        end: Instant,
    ): List<HealthWorkoutRecord> =
        wrapSecurity {
            requireReadPermission("workouts")
            readAll(ExerciseSessionRecord::class, start, end).map { session ->
                val typeName = healthConnectExerciseTypeName(session.exerciseType)
                HealthWorkoutRecord(
                    activityType = typeName,
                    start = session.startTime,
                    end = session.endTime,
                    source = session.metadata.dataOrigin.packageName,
                    title = session.title,
                    notes = session.notes,
                    laps =
                        session.laps.map { lap ->
                            HealthWorkoutLapRecord(
                                start = lap.startTime,
                                end = lap.endTime,
                                lengthMeters = lap.length?.inMeters,
                            )
                        },
                )
            }
        }

    override suspend fun writeEntries(entries: List<HealthLogEntry>): List<HealthLoggedRecord> = writeEntries(entries) {}

    override suspend fun writeEntries(
        entries: List<HealthLogEntry>,
        beforeCommit: () -> Unit,
    ): List<HealthLoggedRecord> =
        wrapSecurity {
            val granted = grantedPermissions()
            val missing =
                entries
                    .map { it.metric }
                    .distinct()
                    .filterNot { HealthConnectPermissionCatalog.hasWritePermissionForMetric(it, granted) }
            if (missing.isNotEmpty()) {
                throw MobileHealthPermissionException(
                    "Missing Health Connect write permission for: ${missing.joinToString(", ")}",
                )
            }
            val records = entries.map(::toHealthConnectRecord)
            beforeCommit()
            val response = client.insertRecords(records)
            val ids = response.recordIdsList
            entries.mapIndexed { index, entry ->
                HealthLoggedRecord(entry = entry, recordId = ids.getOrNull(index))
            }
        }

    private suspend fun requireReadPermission(metric: String) {
        val granted = grantedPermissions()
        if (!HealthConnectPermissionCatalog.hasReadPermissionForMetric(metric, granted)) {
            throw MobileHealthPermissionException("Missing Health Connect read permission for: $metric")
        }
    }

    private suspend fun readRestingEnergy(
        start: Instant,
        end: Instant,
    ): List<HealthIntervalSample> {
        val granted = grantedPermissions()
        val canReadTotalAndActive =
            HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class) in granted &&
                HealthPermission.getReadPermission(ActiveCaloriesBurnedRecord::class) in granted
        val canReadBmr = HealthPermission.getReadPermission(BasalMetabolicRateRecord::class) in granted
        if (!canReadTotalAndActive && !canReadBmr) {
            throw MobileHealthPermissionException("Missing Health Connect permission for resting_energy")
        }
        if (canReadTotalAndActive) {
            val totalIntervals =
                readAll(TotalCaloriesBurnedRecord::class, start, end).map {
                    HealthIntervalSample(it.startTime, it.endTime, it.energy.inKilocalories)
                }
            if (totalIntervals.isNotEmpty()) {
                val activeIntervals =
                    readAll(ActiveCaloriesBurnedRecord::class, start, end).map {
                        HealthIntervalSample(it.startTime, it.endTime, it.energy.inKilocalories)
                    }
                val perRecordResting = computeRestingEnergyIntervals(totalIntervals, activeIntervals)
                if (perRecordResting.isNotEmpty()) {
                    return perRecordResting
                }
            }
        }
        if (!canReadBmr) return emptyList()
        val bmrRecords = readAll(BasalMetabolicRateRecord::class, start, end).sortedBy { it.time }
        if (bmrRecords.isEmpty()) return emptyList()
        return bmrRecords.mapIndexed { index, record ->
            val segmentStart = maxOf(record.time, start)
            val segmentEnd = minOf(bmrRecords.getOrNull(index + 1)?.time ?: end, end)
            val fractionOfDay =
                Duration.between(segmentStart, segmentEnd).toMillis().coerceAtLeast(0L) / 86_400_000.0
            HealthIntervalSample(
                start = segmentStart,
                end = segmentEnd,
                value = record.basalMetabolicRate.inKilocaloriesPerDay * fractionOfDay,
            )
        }
    }

    private suspend fun readDerivedBmi(
        start: Instant,
        end: Instant,
    ): List<HealthPointSample> {
        val weights = readAll(WeightRecord::class, start, end)
        if (weights.isEmpty()) return emptyList()
        val heights = readAll(HeightRecord::class, Instant.EPOCH, end).sortedBy { it.time }
        if (heights.isEmpty()) return emptyList()
        return weights.mapNotNull { weight ->
            val height =
                heights.minByOrNull { abs(Duration.between(it.time, weight.time).toSeconds()) }
                    ?: return@mapNotNull null
            val meters = height.height.inMeters
            if (meters <= 0.0) return@mapNotNull null
            val bmi = weight.weight.inKilograms / (meters * meters)
            HealthPointSample(weight.time, bmi)
        }
    }

    private suspend fun readCyclingWindows(
        start: Instant,
        end: Instant,
    ): List<Pair<Instant, Instant>> =
        readAll(ExerciseSessionRecord::class, start, end)
            .filter {
                it.exerciseType == ExerciseSessionRecord.EXERCISE_TYPE_BIKING ||
                    it.exerciseType == ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY
            }.map { it.startTime to it.endTime }

    private suspend fun readNutritionMetric(
        start: Instant,
        end: Instant,
        extractor: (NutritionRecord) -> Double?,
    ): List<HealthIntervalSample> =
        readAll(NutritionRecord::class, start, end).mapNotNull { record ->
            val value = extractor(record) ?: return@mapNotNull null
            HealthIntervalSample(record.startTime, record.endTime, value)
        }

    private suspend fun <T : Record> readAll(
        recordType: KClass<T>,
        start: Instant,
        end: Instant,
    ): List<T> {
        val collected = mutableListOf<T>()
        var token: String? = null
        val range = TimeRangeFilter.between(start, end)
        do {
            val response =
                client.readRecords(
                    ReadRecordsRequest(
                        recordType = recordType,
                        timeRangeFilter = range,
                        pageToken = token,
                    ),
                )
            collected.addAll(response.records)
            token = response.pageToken
        } while (token != null)
        return collected
    }

    private fun toHealthConnectRecord(entry: HealthLogEntry): Record {
        val instant = entry.date.toInstant()
        val offset = entry.date.offset
        val metadata = Metadata.manualEntry()
        val endOneSecondLater = instant.plusSeconds(1)
        return when (entry.metric) {
            "weight" ->
                WeightRecord(
                    time = instant,
                    zoneOffset = offset,
                    weight = Mass.kilograms(entry.value),
                    metadata = metadata,
                )
            "body_fat" ->
                BodyFatRecord(
                    time = instant,
                    zoneOffset = offset,
                    percentage = Percentage(entry.value),
                    metadata = metadata,
                )
            "water" ->
                HydrationRecord(
                    startTime = instant,
                    startZoneOffset = offset,
                    endTime = endOneSecondLater,
                    endZoneOffset = offset,
                    volume = Volume.milliliters(entry.value),
                    metadata = metadata,
                )
            "mindful_minutes" -> {
                val seconds = (entry.value * 60.0).roundToLong().coerceAtLeast(1L)
                MindfulnessSessionRecord(
                    startTime = instant.minusSeconds(seconds),
                    startZoneOffset = offset,
                    endTime = instant,
                    endZoneOffset = offset,
                    metadata = metadata,
                    mindfulnessSessionType = MindfulnessSessionRecord.MINDFULNESS_SESSION_TYPE_MEDITATION,
                )
            }
            "dietary_energy" ->
                NutritionRecord(
                    startTime = instant,
                    startZoneOffset = offset,
                    endTime = endOneSecondLater,
                    endZoneOffset = offset,
                    metadata = metadata,
                    energy = Energy.kilocalories(entry.value),
                    name = entry.food,
                )
            "protein" ->
                NutritionRecord(
                    startTime = instant,
                    startZoneOffset = offset,
                    endTime = endOneSecondLater,
                    endZoneOffset = offset,
                    metadata = metadata,
                    protein = Mass.grams(entry.value),
                    name = entry.food,
                )
            "carbohydrates" ->
                NutritionRecord(
                    startTime = instant,
                    startZoneOffset = offset,
                    endTime = endOneSecondLater,
                    endZoneOffset = offset,
                    metadata = metadata,
                    totalCarbohydrate = Mass.grams(entry.value),
                    name = entry.food,
                )
            "fat" ->
                NutritionRecord(
                    startTime = instant,
                    startZoneOffset = offset,
                    endTime = endOneSecondLater,
                    endZoneOffset = offset,
                    metadata = metadata,
                    totalFat = Mass.grams(entry.value),
                    name = entry.food,
                )
            "sugar" ->
                NutritionRecord(
                    startTime = instant,
                    startZoneOffset = offset,
                    endTime = endOneSecondLater,
                    endZoneOffset = offset,
                    metadata = metadata,
                    sugar = Mass.grams(entry.value),
                    name = entry.food,
                )
            "fiber" ->
                NutritionRecord(
                    startTime = instant,
                    startZoneOffset = offset,
                    endTime = endOneSecondLater,
                    endZoneOffset = offset,
                    metadata = metadata,
                    dietaryFiber = Mass.grams(entry.value),
                    name = entry.food,
                )
            "sodium" ->
                NutritionRecord(
                    startTime = instant,
                    startZoneOffset = offset,
                    endTime = endOneSecondLater,
                    endZoneOffset = offset,
                    metadata = metadata,
                    sodium = Mass.milligrams(entry.value),
                    name = entry.food,
                )
            "caffeine" ->
                NutritionRecord(
                    startTime = instant,
                    startZoneOffset = offset,
                    endTime = endOneSecondLater,
                    endZoneOffset = offset,
                    metadata = metadata,
                    caffeine = Mass.milligrams(entry.value),
                    name = entry.food,
                )
            else -> throw MobileHealthRequestException("Unsupported write metric: ${entry.metric}")
        }
    }

    private fun mapSleepStage(stage: Int): HealthSleepStage =
        when (stage) {
            SleepSessionRecord.STAGE_TYPE_LIGHT -> HealthSleepStage.Core
            SleepSessionRecord.STAGE_TYPE_DEEP -> HealthSleepStage.Deep
            SleepSessionRecord.STAGE_TYPE_REM -> HealthSleepStage.Rem
            SleepSessionRecord.STAGE_TYPE_AWAKE,
            SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED,
            -> HealthSleepStage.Awake
            SleepSessionRecord.STAGE_TYPE_OUT_OF_BED -> HealthSleepStage.OutOfBed
            else -> HealthSleepStage.Asleep
        }

    private fun overlaps(
        startA: Instant,
        endA: Instant,
        startB: Instant,
        endB: Instant,
    ): Boolean = startA.isBefore(endB) && endA.isAfter(startB)

    private inline fun <T> wrapSecurity(block: () -> T): T =
        try {
            block()
        } catch (error: SecurityException) {
            throw MobileHealthPermissionException("Missing Health Connect permission", error)
        }
}

/**
 * Computes absolute skin temperature in Celsius only when [baselineCelsius] is present;
 * delta-only records without a baseline return `null` rather than fabricating `0.0 + delta`.
 */
internal fun computeSkinTemperatureCelsius(
    baselineCelsius: Double?,
    deltaCelsius: Double,
): Double? {
    if (baselineCelsius == null || !baselineCelsius.isFinite() || !deltaCelsius.isFinite()) return null
    return baselineCelsius + deltaCelsius
}

/**
 * Computes per-record resting energy intervals by subtracting proportionally overlapping active
 * energy from each individual total-energy record, preserving empty days/hours instead of smearing
 * a single lump sum across a multi-day range.
 */
internal fun computeRestingEnergyIntervals(
    totalIntervals: List<HealthIntervalSample>,
    activeIntervals: List<HealthIntervalSample>,
): List<HealthIntervalSample> =
    totalIntervals.mapNotNull { total ->
        if (!total.value.isFinite() || !total.end.isAfter(total.start)) return@mapNotNull null
        var overlappingActive = 0.0
        for (active in activeIntervals) {
            if (!active.value.isFinite() || !active.end.isAfter(active.start)) continue
            val overlapStart = maxOf(total.start, active.start)
            val overlapEnd = minOf(total.end, active.end)
            if (!overlapEnd.isAfter(overlapStart)) continue
            val activeDurationMs = Duration.between(active.start, active.end).toMillis()
            if (activeDurationMs <= 0L) continue
            val overlapMs = Duration.between(overlapStart, overlapEnd).toMillis()
            overlappingActive += active.value * (overlapMs.toDouble() / activeDurationMs.toDouble())
        }
        val resting = (total.value - overlappingActive).coerceAtLeast(0.0)
        HealthIntervalSample(total.start, total.end, resting)
    }

private fun roundHealthNumber(value: Double): Double = (value * 1000.0).roundToLong() / 1000.0

internal fun healthConnectExerciseTypeName(exerciseType: Int): String =
    when (exerciseType) {
        ExerciseSessionRecord.EXERCISE_TYPE_BADMINTON -> "badminton"
        ExerciseSessionRecord.EXERCISE_TYPE_BASEBALL -> "baseball"
        ExerciseSessionRecord.EXERCISE_TYPE_BASKETBALL -> "basketball"
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING -> "biking"
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY -> "biking_stationary"
        ExerciseSessionRecord.EXERCISE_TYPE_BOOT_CAMP -> "boot_camp"
        ExerciseSessionRecord.EXERCISE_TYPE_BOXING -> "boxing"
        ExerciseSessionRecord.EXERCISE_TYPE_CALISTHENICS -> "calisthenics"
        ExerciseSessionRecord.EXERCISE_TYPE_CRICKET -> "cricket"
        ExerciseSessionRecord.EXERCISE_TYPE_DANCING -> "dancing"
        ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL -> "elliptical"
        ExerciseSessionRecord.EXERCISE_TYPE_EXERCISE_CLASS -> "exercise_class"
        ExerciseSessionRecord.EXERCISE_TYPE_FENCING -> "fencing"
        ExerciseSessionRecord.EXERCISE_TYPE_FOOTBALL_AMERICAN -> "football_american"
        ExerciseSessionRecord.EXERCISE_TYPE_FOOTBALL_AUSTRALIAN -> "football_australian"
        ExerciseSessionRecord.EXERCISE_TYPE_FRISBEE_DISC -> "frisbee_disc"
        ExerciseSessionRecord.EXERCISE_TYPE_GOLF -> "golf"
        ExerciseSessionRecord.EXERCISE_TYPE_GUIDED_BREATHING -> "guided_breathing"
        ExerciseSessionRecord.EXERCISE_TYPE_GYMNASTICS -> "gymnastics"
        ExerciseSessionRecord.EXERCISE_TYPE_HANDBALL -> "handball"
        ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING ->
            "high_intensity_interval_training"
        ExerciseSessionRecord.EXERCISE_TYPE_HIKING -> "hiking"
        ExerciseSessionRecord.EXERCISE_TYPE_ICE_HOCKEY -> "ice_hockey"
        ExerciseSessionRecord.EXERCISE_TYPE_ICE_SKATING -> "ice_skating"
        ExerciseSessionRecord.EXERCISE_TYPE_MARTIAL_ARTS -> "martial_arts"
        ExerciseSessionRecord.EXERCISE_TYPE_PADDLING -> "paddling"
        ExerciseSessionRecord.EXERCISE_TYPE_PARAGLIDING -> "paragliding"
        ExerciseSessionRecord.EXERCISE_TYPE_PILATES -> "pilates"
        ExerciseSessionRecord.EXERCISE_TYPE_RACQUETBALL -> "racquetball"
        ExerciseSessionRecord.EXERCISE_TYPE_ROCK_CLIMBING -> "rock_climbing"
        ExerciseSessionRecord.EXERCISE_TYPE_ROLLER_HOCKEY -> "roller_hockey"
        ExerciseSessionRecord.EXERCISE_TYPE_ROWING -> "rowing"
        ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE -> "rowing_machine"
        ExerciseSessionRecord.EXERCISE_TYPE_RUGBY -> "rugby"
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING -> "running"
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL -> "running_treadmill"
        ExerciseSessionRecord.EXERCISE_TYPE_SAILING -> "sailing"
        ExerciseSessionRecord.EXERCISE_TYPE_SCUBA_DIVING -> "scuba_diving"
        ExerciseSessionRecord.EXERCISE_TYPE_SKATING -> "skating"
        ExerciseSessionRecord.EXERCISE_TYPE_SKIING -> "skiing"
        ExerciseSessionRecord.EXERCISE_TYPE_SNOWBOARDING -> "snowboarding"
        ExerciseSessionRecord.EXERCISE_TYPE_SNOWSHOEING -> "snowshoeing"
        ExerciseSessionRecord.EXERCISE_TYPE_SOCCER -> "soccer"
        ExerciseSessionRecord.EXERCISE_TYPE_SOFTBALL -> "softball"
        ExerciseSessionRecord.EXERCISE_TYPE_SQUASH -> "squash"
        ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING -> "stair_climbing"
        ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING_MACHINE -> "stair_climbing_machine"
        ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING -> "strength_training"
        ExerciseSessionRecord.EXERCISE_TYPE_STRETCHING -> "stretching"
        ExerciseSessionRecord.EXERCISE_TYPE_SURFING -> "surfing"
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER -> "swimming_open_water"
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL -> "swimming_pool"
        ExerciseSessionRecord.EXERCISE_TYPE_TABLE_TENNIS -> "table_tennis"
        ExerciseSessionRecord.EXERCISE_TYPE_TENNIS -> "tennis"
        ExerciseSessionRecord.EXERCISE_TYPE_VOLLEYBALL -> "volleyball"
        ExerciseSessionRecord.EXERCISE_TYPE_WALKING -> "walking"
        ExerciseSessionRecord.EXERCISE_TYPE_WATER_POLO -> "water_polo"
        ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING -> "weightlifting"
        ExerciseSessionRecord.EXERCISE_TYPE_WHEELCHAIR -> "wheelchair"
        ExerciseSessionRecord.EXERCISE_TYPE_YOGA -> "yoga"
        else -> "other_workout"
    }
