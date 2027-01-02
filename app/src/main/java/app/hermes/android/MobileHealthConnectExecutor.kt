package app.hermes.android

import android.content.Context
import android.content.res.Resources
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.aggregate.AggregateMetric
import androidx.health.connect.client.aggregate.AggregationResult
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
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.request.AggregateGroupByDurationRequest
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Percentage
import androidx.health.connect.client.units.Volume
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.Period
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

private val HEALTH_NUTRITION_METRICS: Set<String> =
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
    val dataOrigin: String? = null,
    val startZoneOffset: ZoneOffset? = null,
    val endZoneOffset: ZoneOffset? = null,
)

internal data class HealthPointSample(
    val time: Instant,
    val value: Double,
    val dataOrigin: String? = null,
    val zoneOffset: ZoneOffset? = null,
)

internal data class HealthBloodPressureSample(
    val time: Instant,
    val systolicMmHg: Double,
    val diastolicMmHg: Double,
    val dataOrigin: String? = null,
    val zoneOffset: ZoneOffset? = null,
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
    val dataOrigin: String? = null,
    val startZoneOffset: ZoneOffset? = null,
    val endZoneOffset: ZoneOffset? = null,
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
    val startZoneOffset: ZoneOffset? = null,
    val endZoneOffset: ZoneOffset? = null,
)

internal data class HealthAggregateResult(
    val value: Double?,
    val dataOrigins: Set<String> = emptySet(),
)

// Health Connect reports a single set of origins for the entire aggregation.
internal data class HealthAggregateBatch(
    val results: Map<String, HealthAggregateResult> = emptyMap(),
    val origins: Set<String> = results.values.flatMapTo(mutableSetOf()) { it.dataOrigins },
)

internal data class HealthGroupedAggregateBucket(
    val start: Instant,
    val end: Instant,
    val metrics: Map<String, HealthAggregateResult>,
)

internal data class HealthTimeWindow(
    val start: Instant,
    val end: Instant,
    val dataOrigin: String? = null,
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

    fun supportsNativeAggregation(): Boolean = false

    suspend fun aggregateMetric(
        metric: String,
        start: Instant,
        end: Instant,
    ): HealthAggregateResult? = null

    suspend fun aggregateMetrics(
        metrics: Set<String>,
        start: Instant,
        end: Instant,
    ): Map<String, HealthAggregateResult> =
        metrics
            .mapNotNull { metric ->
                aggregateMetric(metric, start, end)?.let { metric to it }
            }.toMap()

    suspend fun aggregateBatch(
        metrics: Set<String>,
        start: Instant,
        end: Instant,
    ): HealthAggregateBatch = HealthAggregateBatch(aggregateMetrics(metrics, start, end))

    suspend fun aggregateGrouped(
        metrics: Set<String>,
        start: OffsetDateTime,
        end: OffsetDateTime,
        interval: HealthSummaryInterval,
        checkActive: () -> Unit = {},
    ): List<HealthGroupedAggregateBucket>? = null

    suspend fun readCyclingWindows(
        start: Instant,
        end: Instant,
    ): List<HealthTimeWindow>? = null

    suspend fun readCyclingWindows(
        start: Instant,
        end: Instant,
        checkActive: () -> Unit,
    ): List<HealthTimeWindow>? {
        checkActive()
        return readCyclingWindows(start, end)
    }

    suspend fun grantedPermissions(): Set<String>

    suspend fun readSummedIntervals(
        metric: String,
        start: Instant,
        end: Instant,
    ): List<HealthIntervalSample>

    suspend fun readSummedIntervals(
        metric: String,
        start: Instant,
        end: Instant,
        checkActive: () -> Unit,
    ): List<HealthIntervalSample> {
        checkActive()
        return readSummedIntervals(metric, start, end)
    }

    suspend fun readNutritionIntervals(
        metrics: Set<String>,
        start: Instant,
        end: Instant,
        checkActive: () -> Unit,
    ): Map<String, List<HealthIntervalSample>> = metrics.associateWith { readSummedIntervals(it, start, end, checkActive) }

    suspend fun readMeasuredPoints(
        metric: String,
        start: Instant,
        end: Instant,
    ): List<HealthPointSample>

    suspend fun readMeasuredPoints(
        metric: String,
        start: Instant,
        end: Instant,
        checkActive: () -> Unit,
    ): List<HealthPointSample> {
        checkActive()
        return readMeasuredPoints(metric, start, end)
    }

    suspend fun readBloodPressure(
        start: Instant,
        end: Instant,
    ): List<HealthBloodPressureSample>

    suspend fun readBloodPressure(
        start: Instant,
        end: Instant,
        checkActive: () -> Unit,
    ): List<HealthBloodPressureSample> {
        checkActive()
        return readBloodPressure(start, end)
    }

    suspend fun readSleepNights(
        start: Instant,
        end: Instant,
    ): List<HealthSleepNightRecord>

    suspend fun readSleepNights(
        start: Instant,
        end: Instant,
        checkActive: () -> Unit,
    ): List<HealthSleepNightRecord> {
        checkActive()
        return readSleepNights(start, end)
    }

    suspend fun readMindfulnessIntervals(
        start: Instant,
        end: Instant,
    ): List<HealthIntervalSample>

    suspend fun readMindfulnessIntervals(
        start: Instant,
        end: Instant,
        checkActive: () -> Unit,
    ): List<HealthIntervalSample> {
        checkActive()
        return readMindfulnessIntervals(start, end)
    }

    suspend fun readWorkouts(
        start: Instant,
        end: Instant,
    ): List<HealthWorkoutRecord>

    suspend fun readWorkouts(
        start: Instant,
        end: Instant,
        checkActive: () -> Unit,
    ): List<HealthWorkoutRecord> {
        checkActive()
        return readWorkouts(start, end)
    }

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
            in HEALTH_NUTRITION_METRICS -> listOf(NutritionRecord::class)
            "water" -> listOf(HydrationRecord::class)
            else -> emptyList()
        }

    internal fun writeRecordClassForMetric(metric: String): KClass<out Record>? =
        when (metric) {
            "weight" -> WeightRecord::class
            "body_fat" -> BodyFatRecord::class
            in HEALTH_NUTRITION_METRICS -> NutritionRecord::class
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

internal fun formatHealthMetricsSummary(
    metrics: Collection<String>,
    locale: HermesLocale,
    resources: Resources,
): String {
    val labels = MobileGrantPolicyLabels(locale, resources)
    val rendered =
        metrics
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .map { metric -> labels.healthMetricLabel(metric) }
    return if (rendered.isEmpty()) {
        resources.getString(R.string.grants_health_metrics_current_allowed)
    } else {
        rendered.joinToString(labels.listSeparator)
    }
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
        val useNativeAggregate = backend.supportsNativeAggregation()
        val grantedPermissions = if (useNativeAggregate) backend.grantedPermissions() else emptySet()
        val nativePlan =
            if (useNativeAggregate) {
                prepareNativeBatchPlan(
                    requestedMetrics = requestedMetrics,
                    buckets = buckets,
                    start = start,
                    end = end,
                    interval = interval,
                    grantedPermissions = grantedPermissions,
                    checkActive = checkActive,
                )
            } else {
                null
            }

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
                    val summary =
                        if (nativePlan != null) {
                            aggregateSummedNative(
                                metric = metric,
                                unit = spec.unit,
                                buckets = buckets,
                                startInstant = startInstant,
                                endInstant = endInstant,
                                plan = nativePlan,
                                checkActive = checkActive,
                            )
                        } else {
                            val samples = backend.readSummedIntervals(metric, startInstant, endInstant, checkActive)
                            aggregateSummed(
                                spec.unit,
                                samples,
                                buckets,
                                checkActive,
                                energy = metric == "resting_energy" || metric == "active_energy",
                            )
                        }
                    metricsJson.put(metric, summary)
                }
                HealthMetricCategory.Measured -> {
                    val samples = backend.readMeasuredPoints(metric, startInstant, endInstant, checkActive)
                    metricsJson.put(
                        metric,
                        aggregateMeasured(spec.unit, samples, buckets, start.offset, checkActive),
                    )
                }
                HealthMetricCategory.BloodPressure -> {
                    val samples = backend.readBloodPressure(startInstant, endInstant, checkActive)
                    metricsJson.put(
                        metric,
                        aggregateBloodPressure(samples, buckets, start.offset, checkActive),
                    )
                }
                HealthMetricCategory.Sleep -> {
                    val sleepAggregate = nativePlan?.overall?.get("sleep")
                    val nights = backend.readSleepNights(startInstant, endInstant, checkActive)
                    metricsJson.put(
                        metric,
                        aggregateSleep(
                            nights = nights,
                            fallbackOffset = start.offset,
                            nativeSleepAggregate = sleepAggregate,
                            useNativeAggregate = useNativeAggregate,
                            checkActive = checkActive,
                        ),
                    )
                }
                HealthMetricCategory.Mindfulness -> {
                    val summary =
                        if (nativePlan != null) {
                            aggregateMindfulnessNative(buckets, startInstant, endInstant, nativePlan, checkActive)
                        } else {
                            val sessions = backend.readMindfulnessIntervals(startInstant, endInstant, checkActive)
                            aggregateMindfulness(sessions, buckets, checkActive)
                        }
                    metricsJson.put(metric, summary)
                }
                HealthMetricCategory.Workouts -> {
                    val workouts = backend.readWorkouts(startInstant, endInstant, checkActive)
                    metricsJson.put(metric, formatWorkouts(workouts, start.offset, checkActive))
                }
            }
        }

        val payload =
            JSONObject().apply {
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
        if (requestedMetrics.any { it in HEALTH_NUTRITION_METRICS }) {
            checkActive()
            if (missingReadPermissions(requestedMetrics, inBackground, usedHistory).isNotEmpty()) {
                throw MobileHealthPermissionException("Health Connect read permission changed during summary")
            }
            checkActive()
        }
        return enforceSummaryResultBudget(payload)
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
                entryFood ?: topLevelFood?.takeIf { metric in HEALTH_NUTRITION_METRICS }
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

    private suspend fun prepareNativeBatchPlan(
        requestedMetrics: List<String>,
        buckets: List<HealthTimeBucket>,
        start: OffsetDateTime,
        end: OffsetDateTime,
        interval: HealthSummaryInterval,
        grantedPermissions: Set<String>,
        checkActive: () -> Unit,
    ): NativeBatchPlan {
        val startInstant = start.toInstant()
        val endInstant = end.toInstant()
        val hasWalkRun = "walking_running_distance" in requestedMetrics
        val hasCycling = "cycling_distance" in requestedMetrics
        val mergedCycling =
            if (hasWalkRun || hasCycling) {
                val rawCycling = backend.readCyclingWindows(startInstant, endInstant, checkActive).orEmpty()
                mergeTimeWindows(rawCycling, startInstant, endInstant, checkActive)
            } else {
                null
            }
        val hasTotalAndActive =
            HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class) in grantedPermissions &&
                HealthPermission.getReadPermission(ActiveCaloriesBurnedRecord::class) in grantedPermissions
        val hasBmr = HealthPermission.getReadPermission(BasalMetabolicRateRecord::class) in grantedPermissions

        val groupableMetrics = linkedSetOf<String>()
        val overallMetrics = linkedSetOf<String>()
        for (metric in requestedMetrics) {
            checkActive()
            when (metric) {
                "steps",
                "flights_climbed",
                "active_energy",
                "exercise_minutes",
                "mindful_minutes",
                "water",
                in HEALTH_NUTRITION_METRICS,
                -> {
                    groupableMetrics.add(metric)
                    overallMetrics.add(metric)
                }
                "walking_running_distance" -> {
                    groupableMetrics.add("distance")
                    overallMetrics.add("distance")
                }
                "resting_energy" -> {
                    if (hasTotalAndActive) {
                        groupableMetrics.add("total_calories")
                        groupableMetrics.add("active_energy")
                        overallMetrics.add("total_calories")
                        overallMetrics.add("active_energy")
                    }
                }
                "sleep" -> overallMetrics.add("sleep")
            }
        }

        checkActive()
        val overall =
            if (overallMetrics.isNotEmpty()) {
                backend.aggregateMetrics(overallMetrics, startInstant, endInstant).toMutableMap()
            } else {
                mutableMapOf()
            }
        var energyPeriodMismatch = false
        val byBucket =
            loadGroupedBuckets(
                metrics = groupableMetrics,
                buckets = buckets,
                start = start,
                end = end,
                interval = interval,
                singleBucketFallback = overall,
                onEnergyPeriodMismatch = { energyPeriodMismatch = true },
                checkActive = checkActive,
            )

        val cyclingByBucket =
            if (mergedCycling != null && mergedCycling.windows.isNotEmpty()) {
                computeCyclingDistanceByBucket(buckets, mergedCycling.windows, checkActive)
            } else {
                emptyList()
            }
        val overallCyclingDistance =
            if (mergedCycling == null || mergedCycling.windows.isEmpty()) {
                null
            } else if (buckets.size == 1) {
                cyclingByBucket.firstOrNull()
            } else if (allWindowsInsideSingleBucket(mergedCycling.windows, buckets)) {
                cyclingByBucket.filterNotNull().takeIf { it.isNotEmpty() }?.sum()
            } else {
                computeDistanceSum(mergedCycling.windows, checkActive)
            }

        return NativeBatchPlan(
            nutrition = backend.selectedNutrition(requestedMetrics, startInstant, endInstant, checkActive),
            overall = overall,
            byBucket = byBucket,
            mergedCycling = mergedCycling,
            cyclingByBucket = cyclingByBucket,
            overallCyclingDistance = overallCyclingDistance,
            hasTotalAndActive = hasTotalAndActive,
            hasBmr = hasBmr,
            interval = interval,
            energyPeriodMismatch = energyPeriodMismatch,
        )
    }

    private suspend fun loadGroupedBuckets(
        metrics: Set<String>,
        buckets: List<HealthTimeBucket>,
        start: OffsetDateTime,
        end: OffsetDateTime,
        interval: HealthSummaryInterval,
        singleBucketFallback: Map<String, HealthAggregateResult>,
        onEnergyPeriodMismatch: () -> Unit,
        checkActive: () -> Unit,
    ): MutableList<Map<String, HealthAggregateResult>> {
        if (metrics.isEmpty()) {
            return MutableList(buckets.size) { emptyMap() }
        }
        if (buckets.size == 1) {
            return mutableListOf(singleBucketFallback)
        }
        checkActive()
        val grouped = backend.aggregateGrouped(metrics, start, end, interval, checkActive)
        if (grouped != null) {
            if ("active_energy" in metrics || "total_calories" in metrics || "basal_calories" in metrics) {
                val expected = buckets.associate { it.startInstant to it.endInstant }
                if (grouped.any { expected[it.start] != it.end }) onEnergyPeriodMismatch()
            }
            return matchGroupedBuckets(buckets, grouped, checkActive)
        }
        // Fallback for test fakes implementing aggregateMetric without aggregateGrouped.
        val result = mutableListOf<Map<String, HealthAggregateResult>>()
        for (bucket in buckets) {
            checkActive()
            result.add(backend.aggregateMetrics(metrics, bucket.startInstant, bucket.endInstant))
        }
        return result
    }

    private fun matchGroupedBuckets(
        buckets: List<HealthTimeBucket>,
        grouped: List<HealthGroupedAggregateBucket>,
        checkActive: () -> Unit,
    ): MutableList<Map<String, HealthAggregateResult>> {
        fun HealthGroupedAggregateBucket.forPeriod(bucket: HealthTimeBucket): Map<String, HealthAggregateResult> =
            if (start == bucket.startInstant && end == bucket.endInstant) {
                metrics
            } else {
                metrics - "total_calories" - "active_energy" - "basal_calories" - HEALTH_NUTRITION_METRICS
            }

        val byStart = grouped.associateBy { it.start }
        val sortedGrouped = grouped.sortedBy { it.start }
        var sweepIndex = 0
        val matched = MutableList<Map<String, HealthAggregateResult>>(buckets.size) { emptyMap() }
        for ((index, bucket) in buckets.withIndex()) {
            checkActive()
            val exact = byStart[bucket.startInstant]
            if (exact != null) {
                matched[index] = exact.forPeriod(bucket)
                continue
            }
            while (sweepIndex < sortedGrouped.size && sortedGrouped[sweepIndex].start.isBefore(bucket.startInstant)) {
                sweepIndex++
            }
            val candidate = sortedGrouped.getOrNull(sweepIndex)
            if (candidate != null && !candidate.start.isBefore(bucket.startInstant) && candidate.start.isBefore(bucket.endInstant)) {
                matched[index] = candidate.forPeriod(bucket)
            }
        }
        return matched
    }

    private suspend fun computeCyclingDistanceByBucket(
        buckets: List<HealthTimeBucket>,
        mergedCycling: List<Pair<Instant, Instant>>,
        checkActive: () -> Unit,
    ): List<Double?> {
        val values = MutableList<Double?>(buckets.size) { null }
        for ((index, bucket) in buckets.withIndex()) {
            checkActive()
            val clipped =
                mergedCycling.mapNotNull { (winStart, winEnd) ->
                    val s = maxOf(winStart, bucket.startInstant)
                    val e = minOf(winEnd, bucket.endInstant)
                    if (e.isAfter(s)) s to e else null
                }
            if (clipped.isNotEmpty()) {
                values[index] = computeDistanceSum(clipped, checkActive)
            }
        }
        return values
    }

    private suspend fun computeDistanceSum(
        subIntervals: List<Pair<Instant, Instant>>,
        checkActive: () -> Unit,
    ): Double? {
        var sum = 0.0
        var hasValue = false
        for ((subStart, subEnd) in subIntervals) {
            checkActive()
            if (!subEnd.isAfter(subStart)) continue
            val value = backend.aggregateMetric("distance", subStart, subEnd)?.value
            if (value != null && value.isFinite()) {
                sum += value
                hasValue = true
            }
        }
        return if (hasValue) sum else null
    }

    private fun allWindowsInsideSingleBucket(
        windows: List<Pair<Instant, Instant>>,
        buckets: List<HealthTimeBucket>,
    ): Boolean =
        windows.all { (winStart, winEnd) ->
            buckets.any { bucket -> !winStart.isBefore(bucket.startInstant) && !winEnd.isAfter(bucket.endInstant) }
        }

    private suspend fun aggregateSummedNative(
        metric: String,
        unit: String,
        buckets: List<HealthTimeBucket>,
        startInstant: Instant,
        endInstant: Instant,
        plan: NativeBatchPlan,
        checkActive: () -> Unit,
    ): JSONObject =
        when (metric) {
            "walking_running_distance",
            "cycling_distance",
            -> aggregateDistanceNative(metric, unit, buckets, startInstant, endInstant, plan, checkActive)
            "resting_energy" -> aggregateRestingEnergyNative(unit, buckets, startInstant, endInstant, plan, checkActive)
            "steps",
            "flights_climbed",
            "active_energy",
            "exercise_minutes",
            -> aggregatePrioritySummedNative(metric, unit, buckets, plan, checkActive)
            else -> aggregateNonPrioritySummedNative(metric, unit, buckets, startInstant, endInstant, plan, checkActive)
        }

    private fun aggregatePrioritySummedNative(
        metric: String,
        unit: String,
        buckets: List<HealthTimeBucket>,
        plan: NativeBatchPlan,
        checkActive: () -> Unit,
    ): JSONObject {
        fun valid(value: Double?) = if (metric == "active_energy") value.validEnergy() else value

        val series = JSONArray()
        var hasValue = false
        var invalid = plan.energyPeriodMismatch
        for ((index, bucket) in buckets.withIndex()) {
            checkActive()
            val raw = plan.byBucket[index][metric]?.value
            val value = valid(raw)
            if (value != null) hasValue = true
            if (raw != null && value == null) invalid = true
            series.put(
                JSONObject()
                    .put("start", bucket.start.toString())
                    .put("end", bucket.end.toString())
                    .put("value", value?.let(::roundHealthNumber) ?: JSONObject.NULL),
            )
        }
        val total = valid(plan.overall[metric]?.value).takeUnless { metric == "active_energy" && (!hasValue || invalid) }
        return JSONObject()
            .put("unit", unit)
            .put("total", total?.let(::roundHealthNumber) ?: JSONObject.NULL)
            .put("series", series)
    }

    private suspend fun aggregateNonPrioritySummedNative(
        metric: String,
        unit: String,
        buckets: List<HealthTimeBucket>,
        startInstant: Instant,
        endInstant: Instant,
        plan: NativeBatchPlan,
        checkActive: () -> Unit,
    ): JSONObject {
        val nutrition = metric in HEALTH_NUTRITION_METRICS
        val rawSamples =
            if (nutrition) plan.nutrition[metric].orEmpty() else backend.readSummedIntervals(metric, startInstant, endInstant, checkActive)

        // Android can sum default values for absent nutrients. Only a record with this
        // field in this period proves presence. Keep the platform total, including zero.
        fun amount(
            value: Double?,
            start: Instant,
            end: Instant,
        ): Double? {
            if (!nutrition) return value
            if (!value.validSourceAmount(metric)) return null
            return value.takeIf {
                rawSamples.any { sample ->
                    sample.start < sample.end && sample.start < end && sample.end > start && sample.value.validSourceAmount(metric)
                }
            }
        }

        val sourceStats = summarizeIntervalSources(rawSamples, startInstant, endInstant, checkActive)
        val series = JSONArray()

        for ((index, bucket) in buckets.withIndex()) {
            checkActive()
            val value = amount(plan.byBucket[index][metric]?.value, bucket.startInstant, bucket.endInstant)
            series.put(
                JSONObject()
                    .put("start", bucket.start.toString())
                    .put("end", bucket.end.toString())
                    .put("value", value?.let(::roundHealthNumber) ?: JSONObject.NULL),
            )
        }

        val multipleSources = sourceStats.sourceCount > 1
        return JSONObject().apply {
            put("unit", unit)
            put("total", amount(plan.overall[metric]?.value, startInstant, endInstant)?.let(::roundHealthNumber) ?: JSONObject.NULL)
            put("series", series)
            if (multipleSources) {
                put("multiple_sources", true)
                put("source_count", sourceStats.sourceCount)
            }
            if (sourceStats.hasCrossSourceOverlap) {
                put("source_overlap", true)
            }
        }
    }

    private fun aggregateDistanceNative(
        metric: String,
        unit: String,
        buckets: List<HealthTimeBucket>,
        startInstant: Instant,
        endInstant: Instant,
        plan: NativeBatchPlan,
        checkActive: () -> Unit,
    ): JSONObject {
        val mergedCycling = plan.mergedCycling ?: MergedTimeWindows(emptyList(), rawCount = 0, hasCrossSourceOverlap = false)
        val isCycling = metric == "cycling_distance"
        val series = JSONArray()

        for ((index, bucket) in buckets.withIndex()) {
            checkActive()
            val value: Double? =
                if (isCycling) {
                    plan.cyclingByBucket.getOrNull(index)
                } else {
                    val partition = partitionDisjointWindows(bucket.startInstant, bucket.endInstant, mergedCycling.windows)
                    val total = plan.byBucket[index]["distance"]?.value
                    if (partition.nonCycling.isEmpty() || total == null) {
                        null
                    } else {
                        val cycling = plan.cyclingByBucket.getOrNull(index) ?: 0.0
                        (total - cycling).coerceAtLeast(0.0)
                    }
                }
            series.put(
                JSONObject()
                    .put("start", bucket.start.toString())
                    .put("end", bucket.end.toString())
                    .put("value", value?.let(::roundHealthNumber) ?: JSONObject.NULL),
            )
        }

        val overallTotal: Double? =
            if (isCycling) {
                plan.overallCyclingDistance
            } else {
                val overallPartition = partitionDisjointWindows(startInstant, endInstant, mergedCycling.windows)
                val total = plan.overall["distance"]?.value
                if (overallPartition.nonCycling.isEmpty() || total == null) {
                    null
                } else {
                    (total - (plan.overallCyclingDistance ?: 0.0)).coerceAtLeast(0.0)
                }
            }

        return JSONObject().apply {
            put("unit", unit)
            put("total", overallTotal?.let(::roundHealthNumber) ?: JSONObject.NULL)
            put("series", series)
            if (mergedCycling.hasCrossSourceOverlap) {
                put("source_overlap", true)
            }
        }
    }

    private suspend fun aggregateRestingEnergyNative(
        unit: String,
        buckets: List<HealthTimeBucket>,
        startInstant: Instant,
        endInstant: Instant,
        plan: NativeBatchPlan,
        checkActive: () -> Unit,
    ): JSONObject {
        // Health Connect can synthesize both a total and a basal value without any energy records.
        // Read each authorized stream at most once for the range; never use aggregate origins as proof.
        suspend fun records(
            metric: String,
            guard: () -> Unit,
        ): List<List<HealthIntervalSample>> {
            guard()
            val samples = backend.readSummedIntervals(metric, startInstant, endInstant, guard).sortedBy { it.start }
            val grouped = List(buckets.size) { mutableListOf<HealthIntervalSample>() }
            var first = 0
            for (sample in samples) {
                guard()
                while (first < buckets.size && buckets[first].endInstant <= sample.start) first++
                var index = first
                while (index < buckets.size && sample.affects(buckets[index])) {
                    guard()
                    grouped[index++].add(sample)
                }
            }
            return grouped
        }

        val readPair =
            plan.hasTotalAndActive &&
                (plan.hasBmr || plan.byBucket.any { restingDifference(it["total_calories"]?.value, it["active_energy"]?.value) != null })
        val totals = if (readPair) records("total_calories", checkActive) else emptyList()
        val activity = if (readPair) records("active_energy", checkActive) else emptyList()
        val values = MutableList<Double?>(buckets.size) { null }
        val unresolved = BooleanArray(buckets.size)
        val invalid = BooleanArray(buckets.size)

        fun canSupplement(index: Int) = values[index] == null && !invalid[index]

        val usedTotals = EnergySources()
        val usedBasal = EnergySources()
        var measuredTotal = 0.0
        var measuredActive = 0.0

        for ((index, bucket) in buckets.withIndex()) {
            checkActive()
            val row = plan.byBucket[index]
            val total = row["total_calories"]?.value
            val active = row["active_energy"]?.value
            val burned = totals.getOrNull(index).orEmpty()
            val exercised = activity.getOrNull(index).orEmpty()
            if ((total != null && total.validEnergy() == null) ||
                (active != null && active.validEnergy() == null) ||
                burned.any { !it.validEnergyRecord() } ||
                exercised.any { !it.validEnergyRecord() }
            ) {
                invalid[index] = true
                unresolved[index] = true
                continue
            }
            val difference = restingDifference(total, active)
            if (difference != null &&
                bucket.supportsEnergy(total, burned, checkActive) &&
                bucket.supportsEnergy(active, exercised, checkActive) &&
                burned.eachOverlaps(exercised) &&
                exercised.eachOverlaps(burned)
            ) {
                values[index] = difference
                measuredTotal += requireNotNull(total)
                measuredActive += requireNotNull(active)
                usedTotals.record(burned, checkActive)
            } else {
                unresolved[index] = total != null || active != null || burned.isNotEmpty() || exercised.isNotEmpty()
            }
        }

        var invalidPeriod = plan.energyPeriodMismatch
        var overallBasal: Double? = null
        if (plan.hasBmr && buckets.indices.any(::canSupplement)) {
            // Keep the optional basal read out of the primary batch. A provider failure here
            // must not erase unrelated metrics, but cancellation and authorization still win.
            var checking = false

            fun guard() {
                checking = true
                checkActive()
                checking = false
            }
            try {
                guard()
                val raw = records("basal_calories", ::guard)
                if (buckets.indices.any { canSupplement(it) && raw[it].isNotEmpty() }) {
                    guard()
                    val metrics = setOf("basal_calories")
                    val overall = backend.aggregateMetrics(metrics, startInstant, endInstant)
                    val grouped =
                        loadGroupedBuckets(
                            metrics,
                            buckets,
                            buckets.first().start,
                            buckets.last().end,
                            plan.interval,
                            overall,
                            onEnergyPeriodMismatch = { invalidPeriod = true },
                            checkActive = ::guard,
                        )
                    overallBasal = overall["basal_calories"]?.value.validEnergy()
                    for ((index, bucket) in buckets.withIndex()) {
                        guard()
                        if (!canSupplement(index)) continue
                        val basal = grouped[index]["basal_calories"]?.value
                        val segments = raw[index]
                        if (bucket.supportsEnergy(basal, segments, ::guard)) {
                            values[index] = basal
                            unresolved[index] = false
                            usedBasal.record(segments, ::guard)
                        } else if (basal != null || segments.isNotEmpty()) {
                            unresolved[index] = true
                        }
                    }
                }
            } catch (failure: Exception) {
                if (checking ||
                    failure is CancellationException ||
                    failure is MobileHealthPermissionException ||
                    failure is SecurityException
                ) {
                    throw failure
                }
                checkActive()
                invalidPeriod = true
            }
        }
        val overall =
            when {
                invalidPeriod || unresolved.any { it } -> null
                usedTotals.used && usedBasal.used -> null
                usedTotals.used -> {
                    val total = plan.overall["total_calories"]?.value
                    val active = plan.overall["active_energy"]?.value
                    restingDifference(total, active)?.takeIf { total.agreesWith(measuredTotal) && active.agreesWith(measuredActive) }
                }
                usedBasal.used -> overallBasal?.takeIf { it.agreesWith(values.filterNotNull().sum()) }
                else -> null
            }

        val series = JSONArray()
        for ((index, bucket) in buckets.withIndex()) {
            checkActive()
            series.put(
                JSONObject()
                    .put("start", bucket.start.toString())
                    .put("end", bucket.end.toString())
                    .put("value", values[index]?.let(::roundHealthNumber) ?: JSONObject.NULL),
            )
        }
        val stats = listOf(usedTotals, usedBasal)
        val sourceCount = stats.maxOf { it.sourceCount }
        return JSONObject().apply {
            put("unit", unit)
            put("total", overall?.let(::roundHealthNumber) ?: JSONObject.NULL)
            put("series", series)
            if (sourceCount > 1) {
                put("multiple_sources", true)
                put("source_count", sourceCount)
            }
            if (stats.any { it.hasCrossSourceOverlap }) put("source_overlap", true)
        }
    }

    private fun HealthIntervalSample.affects(bucket: HealthTimeBucket): Boolean =
        if (end.isAfter(start)) {
            start < bucket.endInstant && end > bucket.startInstant
        } else {
            start >= bucket.startInstant && start < bucket.endInstant
        }

    /** Only count the route used in this bucket. Samples are already sorted by start. */
    private class EnergySources {
        private val origins = mutableSetOf<String>()
        val sourceCount get() = origins.size
        var used = false
            private set
        var hasCrossSourceOverlap = false
            private set

        fun record(
            samples: List<HealthIntervalSample>,
            checkActive: () -> Unit,
        ) {
            used = true
            var latest: HealthIntervalSample? = null
            for (sample in samples) {
                checkActive()
                val origin = sample.dataOrigin?.takeIf(String::isNotBlank) ?: continue
                origins.add(origin)
                if (latest != null && latest.dataOrigin != origin && latest.end > sample.start) hasCrossSourceOverlap = true
                if (latest == null || sample.end > latest.end) latest = sample
            }
        }
    }

    private fun Double?.agreesWith(measured: Double): Boolean = this != null && measured.isFinite() && abs(this - measured) < 0.001

    /** Both lists are sorted by start. Never offset one day's total with a different day's activity. */
    private fun List<HealthIntervalSample>.eachOverlaps(other: List<HealthIntervalSample>): Boolean {
        var index = 0
        for (sample in this) {
            while (index < other.size && other[index].end <= sample.start) index++
            if (index == other.size || other[index].start >= sample.end) return false
        }
        return true
    }

    /** Verify the platform result from the actual intervals, including partially recorded days. */
    private fun HealthTimeBucket.supportsEnergy(
        amount: Double?,
        samples: List<HealthIntervalSample>,
        checkActive: () -> Unit,
    ): Boolean {
        val native = amount.validEnergy() ?: return false
        if (samples.isEmpty()) return false
        var recorded = 0.0
        var lastEnd = startInstant
        var overlaps = false
        for (sample in samples) {
            checkActive()
            if (!sample.validEnergyRecord()) return false
            recorded += overlapContribution(sample, startInstant, endInstant) ?: return false
            if (sample.start < lastEnd && lastEnd > startInstant) overlaps = true
            lastEnd = maxOf(lastEnd, sample.end)
        }
        if (!overlaps) return native.agreesWith(recorded)

        // Priority can change at each boundary. Count a covered interval only once, at a
        // rate supported by its active devices. Uncovered time contributes no evidence.
        val byEnd = samples.sortedBy { it.end }
        val rates = sortedMapOf<Double, Int>()
        var minimum = 0.0
        var maximum = 0.0
        var startIndex = 0
        var endIndex = 0
        var at = startInstant
        while (at < endInstant) {
            checkActive()
            while (startIndex < samples.size && samples[startIndex].start <= at) {
                checkActive()
                val rate = samples[startIndex++].energyPerSecond()
                rates[rate] = (rates[rate] ?: 0) + 1
            }
            while (endIndex < byEnd.size && byEnd[endIndex].end <= at) {
                checkActive()
                val rate = byEnd[endIndex++].energyPerSecond()
                val count = rates.getValue(rate)
                if (count == 1) rates.remove(rate) else rates[rate] = count - 1
            }
            val next = minOf(endInstant, samples.getOrNull(startIndex)?.start ?: endInstant, byEnd.getOrNull(endIndex)?.end ?: endInstant)
            if (rates.isNotEmpty()) {
                val seconds = secondsBetween(at, next)
                minimum += rates.firstKey() * seconds
                maximum += rates.lastKey() * seconds
            }
            at = next
        }
        if (!minimum.isFinite() || !maximum.isFinite()) return false
        return (native >= minimum || native.agreesWith(minimum)) && (native <= maximum || native.agreesWith(maximum))
    }

    private fun aggregateSummed(
        unit: String,
        samples: List<HealthIntervalSample>,
        buckets: List<HealthTimeBucket>,
        checkActive: () -> Unit,
        energy: Boolean = false,
    ): JSONObject {
        val rangeStart = buckets.first().startInstant
        val rangeEnd = buckets.last().endInstant
        val sourceStats = summarizeIntervalSources(samples, rangeStart, rangeEnd, checkActive)
        val hasMultipleSources = sourceStats.sourceCount > 1
        val series = JSONArray()
        var overallTotal = 0.0
        var hasAnySample = false
        var invalidEnergy = false

        for (bucket in buckets) {
            checkActive()
            if (energy && samples.any { it.affects(bucket) && !it.validEnergyRecord() }) {
                invalidEnergy = true
                series.put(
                    JSONObject()
                        .put("start", bucket.start.toString())
                        .put("end", bucket.end.toString())
                        .put("value", JSONObject.NULL),
                )
                continue
            }
            var bucketSum = 0.0
            var bucketHasData = false
            val bucketOrigins = linkedSetOf<String>()
            for (sample in samples) {
                val contribution = overlapContribution(sample, bucket.startInstant, bucket.endInstant)
                if (contribution != null) {
                    bucketSum += contribution
                    bucketHasData = true
                    sample.dataOrigin?.takeIf(String::isNotBlank)?.let { bucketOrigins.add(it) }
                }
            }
            val row =
                JSONObject()
                    .put("start", bucket.start.toString())
                    .put("end", bucket.end.toString())
            if (energy && !bucketSum.isFinite()) {
                invalidEnergy = true
                row.put("value", JSONObject.NULL)
            } else if (hasMultipleSources && bucketOrigins.size > 1) {
                row.put("value", JSONObject.NULL)
                row.put("multiple_sources", true)
            } else {
                if (bucketHasData) {
                    overallTotal += bucketSum
                    hasAnySample = true
                }
                row.put("value", if (bucketHasData) roundHealthNumber(bucketSum) else JSONObject.NULL)
            }
            series.put(row)
        }

        return JSONObject().apply {
            put("unit", unit)
            val validTotal = hasAnySample && !hasMultipleSources && !invalidEnergy && overallTotal.isFinite()
            put("total", if (validTotal) roundHealthNumber(overallTotal) else JSONObject.NULL)
            put("series", series)
            if (hasMultipleSources) {
                put("multiple_sources", true)
                put("source_count", sourceStats.sourceCount)
            }
            if (sourceStats.hasCrossSourceOverlap) {
                put("source_overlap", true)
            }
        }
    }

    private fun aggregateMeasured(
        unit: String,
        samples: List<HealthPointSample>,
        buckets: List<HealthTimeBucket>,
        fallbackOffset: ZoneOffset,
        checkActive: () -> Unit,
    ): JSONObject {
        val stats = buildMeasuredStats(samples, buckets, fallbackOffset, checkActive)
        return stats.put("unit", unit)
    }

    private fun aggregateBloodPressure(
        samples: List<HealthBloodPressureSample>,
        buckets: List<HealthTimeBucket>,
        fallbackOffset: ZoneOffset,
        checkActive: () -> Unit,
    ): JSONObject {
        val systolicSamples =
            samples.map {
                HealthPointSample(it.time, it.systolicMmHg, it.dataOrigin, it.zoneOffset)
            }
        val diastolicSamples =
            samples.map {
                HealthPointSample(it.time, it.diastolicMmHg, it.dataOrigin, it.zoneOffset)
            }
        val originCount = samples.mapNotNull { it.dataOrigin?.takeIf(String::isNotBlank) }.distinct().size
        return JSONObject().apply {
            put("unit", "mmHg")
            put("systolic", buildMeasuredStats(systolicSamples, buckets, fallbackOffset, checkActive))
            put("diastolic", buildMeasuredStats(diastolicSamples, buckets, fallbackOffset, checkActive))
            if (originCount > 1) {
                put("multiple_sources", true)
                put("source_count", originCount)
            }
        }
    }

    private fun buildMeasuredStats(
        samples: List<HealthPointSample>,
        buckets: List<HealthTimeBucket>,
        fallbackOffset: ZoneOffset,
        checkActive: () -> Unit,
    ): JSONObject {
        val rangeStart = buckets.first().startInstant
        val rangeEnd = buckets.last().endInstant
        val inRange =
            samples.filter { sample ->
                !sample.time.isBefore(rangeStart) && sample.time.isBefore(rangeEnd) && sample.value.isFinite()
            }
        val originCount = inRange.mapNotNull { it.dataOrigin?.takeIf(String::isNotBlank) }.distinct().size
        val hasMultipleSources = originCount > 1
        val hasTimestampOverlap = hasCrossSourceTimestampOverlap(inRange, checkActive)
        val series = JSONArray()
        for (bucket in buckets) {
            checkActive()
            val bucketValues =
                inRange.filter { sample ->
                    !sample.time.isBefore(bucket.startInstant) && sample.time.isBefore(bucket.endInstant)
                }
            val bucketOriginCount =
                bucketValues.mapNotNull { it.dataOrigin?.takeIf(String::isNotBlank) }.distinct().size
            val row =
                JSONObject()
                    .put("start", bucket.start.toString())
                    .put("end", bucket.end.toString())
            if (bucketValues.isEmpty() || bucketOriginCount > 1) {
                row.put("average", JSONObject.NULL)
                row.put("minimum", JSONObject.NULL)
                row.put("maximum", JSONObject.NULL)
                if (bucketOriginCount > 1) {
                    row.put("multiple_sources", true)
                }
            } else {
                val values = bucketValues.map { it.value }
                row.put("average", roundHealthNumber(values.average()))
                row.put("minimum", roundHealthNumber(values.min()))
                row.put("maximum", roundHealthNumber(values.max()))
            }
            series.put(row)
        }

        val summary = JSONObject()
        if (inRange.isEmpty() || hasMultipleSources) {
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
            summary.put("latest", formatMeasuredLatest(latest, fallbackOffset))
        }
        if (hasMultipleSources) {
            summary.put("multiple_sources", true)
            summary.put("source_count", originCount)
        }
        if (hasTimestampOverlap) {
            summary.put("source_overlap", true)
        }
        summary.put("series", series)
        return summary
    }

    private fun formatMeasuredLatest(
        sample: HealthPointSample,
        fallbackOffset: ZoneOffset,
    ): JSONObject =
        JSONObject().apply {
            val effectiveOffset = sample.zoneOffset ?: fallbackOffset
            put("value", roundHealthNumber(sample.value))
            put("date", sample.time.atOffset(effectiveOffset).toString())
            if (sample.zoneOffset != null) put("zone_offset", sample.zoneOffset.toString())
        }

    private fun aggregateSleep(
        nights: List<HealthSleepNightRecord>,
        fallbackOffset: ZoneOffset,
        nativeSleepAggregate: HealthAggregateResult? = null,
        useNativeAggregate: Boolean = false,
        checkActive: () -> Unit = {},
    ): JSONObject {
        val originCount = nights.mapNotNull { it.dataOrigin?.takeIf(String::isNotBlank) }.distinct().size
        if (nights.isEmpty()) {
            val nativeHours = nativeSleepAggregate?.value?.let(::roundHealthNumber)
            return JSONObject()
                .put("unit", "hours")
                .put("asleep", nativeHours ?: JSONObject.NULL)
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

        val sortedNights = nights.sortedBy { it.start }
        val overlapFlags = BooleanArray(sortedNights.size)
        var hasCrossSourceOverlap = false
        for (i in sortedNights.indices) {
            checkActive()
            val a = sortedNights[i]
            for (j in i + 1 until sortedNights.size) {
                val b = sortedNights[j]
                if (!b.start.isBefore(a.end)) break
                val originA = a.dataOrigin?.takeIf(String::isNotBlank)
                val originB = b.dataOrigin?.takeIf(String::isNotBlank)
                if (originA != null && originB != null && originA != originB) {
                    overlapFlags[i] = true
                    overlapFlags[j] = true
                    hasCrossSourceOverlap = true
                }
            }
        }

        var totalAsleepHours = 0.0
        var totalInBedHours = 0.0
        var totalAwakeHours = 0.0
        var totalCoreHours = 0.0
        var totalDeepHours = 0.0
        var totalRemHours = 0.0
        var hasStageDetails = false
        val nightsJson = JSONArray()

        for ((index, night) in sortedNights.withIndex()) {
            checkActive()
            val stats = computeSleepNightStats(night)
            totalAsleepHours += stats.asleepHours
            totalInBedHours += stats.inBedHours
            totalAwakeHours += stats.awakeHours
            totalCoreHours += stats.coreHours
            totalDeepHours += stats.deepHours
            totalRemHours += stats.remHours
            if (stats.hasStageDetails) hasStageDetails = true

            val startOffset = night.startZoneOffset ?: fallbackOffset
            val endOffset = night.endZoneOffset ?: startOffset
            nightsJson.put(
                JSONObject().apply {
                    put("start", night.start.atOffset(startOffset).toString())
                    put("end", night.end.atOffset(endOffset).toString())
                    if (night.startZoneOffset != null) put("start_zone_offset", night.startZoneOffset.toString())
                    if (night.endZoneOffset != null) put("end_zone_offset", night.endZoneOffset.toString())
                    if (overlapFlags[index]) put("overlaps_other_source", true)
                    put("asleep", roundHealthNumber(stats.asleepHours))
                    put("in_bed", roundHealthNumber(stats.inBedHours))
                    put("awake", roundHealthNumber(stats.awakeHours))
                    put(
                        "stages",
                        JSONObject()
                            .put("core", if (stats.hasStageDetails) roundHealthNumber(stats.coreHours) else JSONObject.NULL)
                            .put("deep", if (stats.hasStageDetails) roundHealthNumber(stats.deepHours) else JSONObject.NULL)
                            .put("rem", if (stats.hasStageDetails) roundHealthNumber(stats.remHours) else JSONObject.NULL),
                    )
                },
            )
        }

        val asleepValue: Any =
            when {
                useNativeAggregate -> nativeSleepAggregate?.value?.let(::roundHealthNumber) ?: JSONObject.NULL
                hasCrossSourceOverlap -> JSONObject.NULL
                else -> roundHealthNumber(totalAsleepHours)
            }
        val stagesJson =
            if (hasCrossSourceOverlap) {
                JSONObject()
                    .put("core", JSONObject.NULL)
                    .put("deep", JSONObject.NULL)
                    .put("rem", JSONObject.NULL)
            } else {
                JSONObject()
                    .put("core", if (hasStageDetails) roundHealthNumber(totalCoreHours) else JSONObject.NULL)
                    .put("deep", if (hasStageDetails) roundHealthNumber(totalDeepHours) else JSONObject.NULL)
                    .put("rem", if (hasStageDetails) roundHealthNumber(totalRemHours) else JSONObject.NULL)
            }

        return JSONObject().apply {
            put("unit", "hours")
            put("asleep", asleepValue)
            put("in_bed", if (hasCrossSourceOverlap) JSONObject.NULL else roundHealthNumber(totalInBedHours))
            put("awake", if (hasCrossSourceOverlap) JSONObject.NULL else roundHealthNumber(totalAwakeHours))
            put("stages", stagesJson)
            put("nights", nightsJson)
            if (originCount > 1) {
                put("multiple_sources", true)
                put("source_count", originCount)
            }
            if (hasCrossSourceOverlap) {
                put("source_overlap", true)
            }
        }
    }

    private fun computeSleepNightStats(night: HealthSleepNightRecord): SleepNightStats {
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
                    HealthSleepStage.Core -> coreHours += hours
                    HealthSleepStage.Deep -> deepHours += hours
                    HealthSleepStage.Rem -> remHours += hours
                    HealthSleepStage.Awake -> awakeHours += hours
                    HealthSleepStage.Asleep -> unspecifiedAsleepHours += hours
                    HealthSleepStage.OutOfBed -> outOfBedHours += hours
                }
            }
        }
        val asleepHours = coreHours + deepHours + remHours + unspecifiedAsleepHours
        val inBedHours = (nightHours - outOfBedHours).coerceAtLeast(asleepHours + awakeHours)
        return SleepNightStats(
            asleepHours = asleepHours,
            inBedHours = inBedHours,
            awakeHours = awakeHours,
            coreHours = coreHours,
            deepHours = deepHours,
            remHours = remHours,
            hasStageDetails = coreHours > 0.0 || deepHours > 0.0 || remHours > 0.0,
        )
    }

    private suspend fun aggregateMindfulnessNative(
        buckets: List<HealthTimeBucket>,
        startInstant: Instant,
        endInstant: Instant,
        plan: NativeBatchPlan,
        checkActive: () -> Unit,
    ): JSONObject {
        val sessions = backend.readMindfulnessIntervals(startInstant, endInstant, checkActive)
        val sourceStats = summarizeIntervalSources(sessions, startInstant, endInstant, checkActive)
        val series = JSONArray()

        for ((index, bucket) in buckets.withIndex()) {
            checkActive()
            val value = plan.byBucket[index]["mindful_minutes"]?.value
            series.put(
                JSONObject()
                    .put("start", bucket.start.toString())
                    .put("end", bucket.end.toString())
                    .put("value", value?.let(::roundHealthNumber) ?: JSONObject.NULL),
            )
        }

        val sessionCount =
            sessions.count { session ->
                session.end.isAfter(startInstant) && session.start.isBefore(endInstant)
            }
        val multipleSources = sourceStats.sourceCount > 1
        return JSONObject().apply {
            put("unit", "minutes")
            put("total", plan.overall["mindful_minutes"]?.value?.let(::roundHealthNumber) ?: JSONObject.NULL)
            put("series", series)
            put("sessions", sessionCount)
            if (multipleSources) {
                put("multiple_sources", true)
                put("source_count", sourceStats.sourceCount)
            }
            if (sourceStats.hasCrossSourceOverlap) {
                put("source_overlap", true)
            }
        }
    }

    private fun aggregateMindfulness(
        sessions: List<HealthIntervalSample>,
        buckets: List<HealthTimeBucket>,
        checkActive: () -> Unit,
    ): JSONObject {
        val summed = aggregateSummed("minutes", sessions, buckets, checkActive)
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
        fallbackOffset: ZoneOffset,
        checkActive: () -> Unit,
    ): JSONArray {
        val overlapsOtherSource = BooleanArray(workouts.size)
        for (i in workouts.indices) {
            checkActive()
            val a = workouts[i]
            for (j in i + 1 until workouts.size) {
                val b = workouts[j]
                if (a.source != b.source && a.start.isBefore(b.end) && a.end.isAfter(b.start)) {
                    overlapsOtherSource[i] = true
                    overlapsOtherSource[j] = true
                }
            }
        }
        val indexedNewest =
            workouts
                .withIndex()
                .sortedByDescending { it.value.start }
                .take(HEALTH_MAX_WORKOUTS)
        val array = JSONArray()
        for ((originalIndex, workout) in indexedNewest) {
            checkActive()
            val startOffset = workout.startZoneOffset ?: fallbackOffset
            val endOffset = workout.endZoneOffset ?: startOffset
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
                        put("start", lap.start.atOffset(startOffset).toString())
                        put("end", lap.end.atOffset(endOffset).toString())
                        if (lap.lengthMeters != null && lap.lengthMeters.isFinite()) {
                            put("length_meters", roundHealthNumber(lap.lengthMeters))
                        }
                    },
                )
            }
            array.put(
                JSONObject().apply {
                    put("activity_type", workout.activityType)
                    put("start", workout.start.atOffset(startOffset).toString())
                    put("end", workout.end.atOffset(endOffset).toString())
                    if (workout.startZoneOffset != null) put("start_zone_offset", workout.startZoneOffset.toString())
                    if (workout.endZoneOffset != null) put("end_zone_offset", workout.endZoneOffset.toString())
                    put("duration_seconds", roundHealthNumber(durationSeconds))
                    if (overlapsOtherSource[originalIndex]) put("overlaps_other_source", true)
                    if (!workout.title.isNullOrBlank()) put("title", workout.title)
                    if (!workout.notes.isNullOrBlank()) put("notes", workout.notes)
                    put("statistics", statsJson)
                    put("laps", lapsJson)
                },
            )
        }
        return array
    }

    private fun summarizeIntervalSources(
        samples: List<HealthIntervalSample>,
        rangeStart: Instant,
        rangeEnd: Instant,
        checkActive: () -> Unit,
    ): IntervalSourceSummary {
        val byOrigin = linkedMapOf<String, MutableList<HealthIntervalSample>>()
        for (sample in samples) {
            checkActive()
            if (!sample.value.isFinite()) continue
            val inRange =
                if (!sample.end.isAfter(sample.start)) {
                    !sample.start.isBefore(rangeStart) && sample.start.isBefore(rangeEnd)
                } else {
                    sample.end.isAfter(rangeStart) && sample.start.isBefore(rangeEnd)
                }
            if (!inRange) continue
            val origin = sample.dataOrigin?.takeIf(String::isNotBlank) ?: continue
            byOrigin.getOrPut(origin) { mutableListOf() }.add(sample)
        }
        val origins = byOrigin.keys.toList()
        var hasCrossSourceOverlap = false
        for (i in origins.indices) {
            checkActive()
            val listA = byOrigin.getValue(origins[i])
            for (j in i + 1 until origins.size) {
                checkActive()
                val listB = byOrigin.getValue(origins[j])
                if (hasWindowListOverlap(listA, listB)) {
                    hasCrossSourceOverlap = true
                    break
                }
            }
            if (hasCrossSourceOverlap) break
        }
        return IntervalSourceSummary(
            sourceCount = origins.size,
            hasCrossSourceOverlap = hasCrossSourceOverlap,
        )
    }

    private fun hasWindowListOverlap(
        listA: List<HealthIntervalSample>,
        listB: List<HealthIntervalSample>,
    ): Boolean {
        for (a in listA) {
            for (b in listB) {
                val overlap =
                    if (!a.end.isAfter(a.start) && !b.end.isAfter(b.start)) {
                        a.start == b.start
                    } else if (!a.end.isAfter(a.start)) {
                        !a.start.isBefore(b.start) && a.start.isBefore(b.end)
                    } else if (!b.end.isAfter(b.start)) {
                        !b.start.isBefore(a.start) && b.start.isBefore(a.end)
                    } else {
                        a.start.isBefore(b.end) && a.end.isAfter(b.start)
                    }
                if (overlap) return true
            }
        }
        return false
    }

    private fun hasCrossSourceTimestampOverlap(
        samples: List<HealthPointSample>,
        checkActive: () -> Unit,
    ): Boolean {
        val originsByTime = mutableMapOf<Instant, MutableSet<String>>()
        for (sample in samples) {
            checkActive()
            val origin = sample.dataOrigin?.takeIf(String::isNotBlank) ?: continue
            val set = originsByTime.getOrPut(sample.time) { mutableSetOf() }
            set.add(origin)
            if (set.size > 1) return true
        }
        return false
    }

    internal fun enforceSummaryResultBudget(
        result: JSONObject,
        maxBytes: Int = UPSTREAM_MAX_RESULT_BYTES,
    ): JSONObject {
        if (result.utf8Size() <= maxBytes) return result
        val metrics = result.optJSONObject("metrics") ?: return result
        val workouts = metrics.optJSONArray("workouts")
        if (workouts != null) {
            for (i in 0 until workouts.length()) {
                val row = workouts.optJSONObject(i) ?: continue
                row.remove("laps")
                row.remove("notes")
            }
            result.put("truncated_details", true)
        }
        if (result.utf8Size() <= maxBytes) return result
        val sleep = metrics.optJSONObject("sleep")
        val nights = sleep?.optJSONArray("nights")
        if (nights != null) {
            trimJsonArrayBatched(nights, fromStart = true, result = result, maxBytes = maxBytes) {
                sleep.put("nights_truncated", true)
            }
        }
        if (workouts != null) {
            trimJsonArrayBatched(workouts, fromStart = false, result = result, maxBytes = maxBytes) {
                result.put("workouts_truncated", true)
            }
        }
        if (result.utf8Size() <= maxBytes) return result
        val containers = collectMetricContainers(metrics)
        for (container in containers) {
            val series = container.optJSONArray("series") ?: continue
            trimJsonArrayBatched(series, fromStart = true, result = result, maxBytes = maxBytes) {
                container.put("series_truncated", true)
                result.put("truncated", true)
            }
            if (result.utf8Size() <= maxBytes) return result
        }
        val buckets = result.optJSONArray("buckets")
        if (buckets != null) {
            trimJsonArrayBatched(buckets, fromStart = true, result = result, maxBytes = maxBytes) {
                result.put("truncated", true)
            }
        }
        return result
    }

    private fun collectMetricContainers(metrics: JSONObject): List<JSONObject> {
        val containers = mutableListOf<JSONObject>()
        for (key in metrics.keys().asSequence().toList()) {
            val obj = metrics.optJSONObject(key) ?: continue
            containers.add(obj)
            obj.optJSONObject("systolic")?.let(containers::add)
            obj.optJSONObject("diastolic")?.let(containers::add)
        }
        return containers
    }

    private fun trimJsonArrayBatched(
        array: JSONArray,
        fromStart: Boolean,
        result: JSONObject,
        maxBytes: Int,
        onTrim: () -> Unit,
    ) {
        if (array.length() == 0) return
        var currentBytes = result.utf8Size()
        if (currentBytes <= maxBytes) return
        onTrim()
        while (array.length() > 0 && currentBytes > maxBytes) {
            val arrayBytes = array.toString().toByteArray(Charsets.UTF_8).size
            val avgBytes = (arrayBytes / array.length()).coerceAtLeast(1)
            val excess = currentBytes - maxBytes
            val removeCount = ((excess + avgBytes - 1) / avgBytes).coerceIn(1, array.length())
            repeat(removeCount) {
                if (fromStart) {
                    array.remove(0)
                } else {
                    array.remove(array.length() - 1)
                }
            }
            currentBytes = result.utf8Size()
        }
    }

    private fun JSONObject.utf8Size(): Int = toString().toByteArray(Charsets.UTF_8).size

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

    override fun supportsNativeAggregation(): Boolean = true

    override suspend fun readCyclingWindows(
        start: Instant,
        end: Instant,
    ): List<HealthTimeWindow> = readCyclingWindows(start, end) {}

    override suspend fun readCyclingWindows(
        start: Instant,
        end: Instant,
        checkActive: () -> Unit,
    ): List<HealthTimeWindow> =
        wrapSecurity {
            checkActive()
            requireRecordReadPermission(ExerciseSessionRecord::class, "exercise")
            readCyclingWindowsRaw(start, end, checkActive)
        }

    override suspend fun aggregateMetric(
        metric: String,
        start: Instant,
        end: Instant,
    ): HealthAggregateResult? = aggregateMetrics(setOf(metric), start, end)[metric]

    override suspend fun aggregateMetrics(
        metrics: Set<String>,
        start: Instant,
        end: Instant,
    ): Map<String, HealthAggregateResult> = aggregateBatch(metrics, start, end).results

    override suspend fun aggregateBatch(
        metrics: Set<String>,
        start: Instant,
        end: Instant,
    ): HealthAggregateBatch =
        wrapSecurity {
            if (metrics.isEmpty()) return@wrapSecurity HealthAggregateBatch()
            val granted = grantedPermissions()
            val sdkByMetric = buildSdkAggregateMetricMap(metrics, granted)
            if (sdkByMetric.isEmpty()) return@wrapSecurity HealthAggregateBatch()
            val range = TimeRangeFilter.between(start, end)
            val res = client.aggregate(AggregateRequest(sdkByMetric.values.toSet(), range))
            batchWithOrigins(extractAggregateResults(sdkByMetric, res), res.dataOrigins)
        }

    override suspend fun aggregateGrouped(
        metrics: Set<String>,
        start: OffsetDateTime,
        end: OffsetDateTime,
        interval: HealthSummaryInterval,
        checkActive: () -> Unit,
    ): List<HealthGroupedAggregateBucket> =
        wrapSecurity {
            if (metrics.isEmpty()) return@wrapSecurity emptyList()
            checkActive()
            val granted = grantedPermissions()
            val sdkByMetric = buildSdkAggregateMetricMap(metrics, granted)
            if (sdkByMetric.isEmpty()) return@wrapSecurity emptyList()
            val sdkMetrics = sdkByMetric.values.toSet()
            checkActive()
            when (interval) {
                HealthSummaryInterval.Month -> {
                    val startLocal = start.toLocalDateTime()
                    val endLocal = end.withOffsetSameInstant(start.offset).toLocalDateTime()
                    val response =
                        client.aggregateGroupByPeriod(
                            AggregateGroupByPeriodRequest(
                                metrics = sdkMetrics,
                                timeRangeFilter = TimeRangeFilter.between(startLocal, endLocal),
                                timeRangeSlicer = Period.ofMonths(1),
                            ),
                        )
                    response.map { bucket ->
                        checkActive()
                        HealthGroupedAggregateBucket(
                            start = bucket.startTime.toInstant(start.offset),
                            end = bucket.endTime.toInstant(start.offset),
                            metrics = extractAggregateResults(sdkByMetric, bucket.result),
                        )
                    }
                }
                HealthSummaryInterval.Hour,
                HealthSummaryInterval.Day,
                HealthSummaryInterval.Week,
                -> {
                    val slicer =
                        when (interval) {
                            HealthSummaryInterval.Hour -> Duration.ofHours(1)
                            HealthSummaryInterval.Day -> Duration.ofDays(1)
                            else -> Duration.ofDays(7)
                        }
                    val response =
                        client.aggregateGroupByDuration(
                            AggregateGroupByDurationRequest(
                                metrics = sdkMetrics,
                                timeRangeFilter = TimeRangeFilter.between(start.toInstant(), end.toInstant()),
                                timeRangeSlicer = slicer,
                            ),
                        )
                    response.map { bucket ->
                        checkActive()
                        HealthGroupedAggregateBucket(
                            start = bucket.startTime,
                            end = bucket.endTime,
                            metrics = extractAggregateResults(sdkByMetric, bucket.result),
                        )
                    }
                }
            }
        }

    private fun buildSdkAggregateMetricMap(
        metrics: Set<String>,
        granted: Set<String>,
    ): Map<String, AggregateMetric<*>> {
        val sdkByMetric = linkedMapOf<String, AggregateMetric<*>>()
        for (metric in metrics) {
            val sdkMetric = toSdkAggregateMetric(metric) ?: continue
            val recordClass = aggregateRecordClassFor(metric) ?: continue
            if (HealthPermission.getReadPermission(recordClass) !in granted) {
                throw MobileHealthPermissionException("Missing Health Connect read permission for: $metric")
            }
            sdkByMetric[metric] = sdkMetric
        }
        return sdkByMetric
    }

    private fun toSdkAggregateMetric(metric: String): AggregateMetric<*>? =
        when (metric) {
            "steps" -> StepsRecord.COUNT_TOTAL
            "distance" -> DistanceRecord.DISTANCE_TOTAL
            "flights_climbed" -> FloorsClimbedRecord.FLOORS_CLIMBED_TOTAL
            "active_energy" -> ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL
            "total_calories" -> TotalCaloriesBurnedRecord.ENERGY_TOTAL
            "basal_calories" -> BasalMetabolicRateRecord.BASAL_CALORIES_TOTAL
            "exercise_minutes" -> ExerciseSessionRecord.EXERCISE_DURATION_TOTAL
            "sleep" -> SleepSessionRecord.SLEEP_DURATION_TOTAL
            "mindful_minutes" -> MindfulnessSessionRecord.MINDFULNESS_DURATION_TOTAL
            "water" -> HydrationRecord.VOLUME_TOTAL
            "dietary_energy" -> NutritionRecord.ENERGY_TOTAL
            "protein" -> NutritionRecord.PROTEIN_TOTAL
            "carbohydrates" -> NutritionRecord.TOTAL_CARBOHYDRATE_TOTAL
            "fat" -> NutritionRecord.TOTAL_FAT_TOTAL
            "sugar" -> NutritionRecord.SUGAR_TOTAL
            "fiber" -> NutritionRecord.DIETARY_FIBER_TOTAL
            "sodium" -> NutritionRecord.SODIUM_TOTAL
            "caffeine" -> NutritionRecord.CAFFEINE_TOTAL
            else -> null
        }

    private fun aggregateRecordClassFor(metric: String): KClass<out Record>? =
        when (metric) {
            "distance" -> DistanceRecord::class
            "total_calories" -> TotalCaloriesBurnedRecord::class
            "basal_calories" -> BasalMetabolicRateRecord::class
            else -> HealthConnectPermissionCatalog.readRecordClassesForMetric(metric).singleOrNull()
        }

    private fun extractAggregateResults(
        sdkByMetric: Map<String, AggregateMetric<*>>,
        res: AggregationResult,
    ): Map<String, HealthAggregateResult> {
        val out = linkedMapOf<String, HealthAggregateResult>()
        for (metric in sdkByMetric.keys) {
            val value =
                when (metric) {
                    "steps" -> res[StepsRecord.COUNT_TOTAL]?.toDouble()
                    "distance" -> res[DistanceRecord.DISTANCE_TOTAL]?.inMeters
                    "flights_climbed" -> res[FloorsClimbedRecord.FLOORS_CLIMBED_TOTAL]
                    "active_energy" -> res[ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL]?.inKilocalories
                    "total_calories" -> res[TotalCaloriesBurnedRecord.ENERGY_TOTAL]?.inKilocalories
                    "basal_calories" -> res[BasalMetabolicRateRecord.BASAL_CALORIES_TOTAL]?.inKilocalories
                    "exercise_minutes" -> res[ExerciseSessionRecord.EXERCISE_DURATION_TOTAL]?.let { it.toMillis() / 60_000.0 }
                    "sleep" -> res[SleepSessionRecord.SLEEP_DURATION_TOTAL]?.let { it.toMillis() / 3_600_000.0 }
                    "mindful_minutes" -> res[MindfulnessSessionRecord.MINDFULNESS_DURATION_TOTAL]?.let { it.toMillis() / 60_000.0 }
                    "water" -> res[HydrationRecord.VOLUME_TOTAL]?.inMilliliters
                    "dietary_energy" -> res[NutritionRecord.ENERGY_TOTAL]?.inKilocalories
                    "protein" -> res[NutritionRecord.PROTEIN_TOTAL]?.inGrams
                    "carbohydrates" -> res[NutritionRecord.TOTAL_CARBOHYDRATE_TOTAL]?.inGrams
                    "fat" -> res[NutritionRecord.TOTAL_FAT_TOTAL]?.inGrams
                    "sugar" -> res[NutritionRecord.SUGAR_TOTAL]?.inGrams
                    "fiber" -> res[NutritionRecord.DIETARY_FIBER_TOTAL]?.inGrams
                    "sodium" -> res[NutritionRecord.SODIUM_TOTAL]?.inMilligrams
                    "caffeine" -> res[NutritionRecord.CAFFEINE_TOTAL]?.inMilligrams
                    else -> null
                }
            out[metric] = aggregateResult(metric, value)
        }
        return out
    }

    override suspend fun readSummedIntervals(
        metric: String,
        start: Instant,
        end: Instant,
    ): List<HealthIntervalSample> = readSummedIntervals(metric, start, end) {}

    override suspend fun readSummedIntervals(
        metric: String,
        start: Instant,
        end: Instant,
        checkActive: () -> Unit,
    ): List<HealthIntervalSample> =
        wrapSecurity {
            checkActive()
            when (metric) {
                in HEALTH_NUTRITION_METRICS -> return@wrapSecurity readNutritionIntervals(
                    setOf(metric),
                    start,
                    end,
                    checkActive,
                ).getValue(metric)
                "total_calories" -> {
                    requireRecordReadPermission(TotalCaloriesBurnedRecord::class, "total_calories")
                    return@wrapSecurity readAll(TotalCaloriesBurnedRecord::class, start, end, checkActive).map {
                        HealthIntervalSample(
                            start = it.startTime,
                            end = it.endTime,
                            value = it.energy.inKilocalories,
                            dataOrigin = it.metadata.dataOrigin.packageName,
                            startZoneOffset = it.startZoneOffset,
                            endZoneOffset = it.endZoneOffset,
                        )
                    }
                }
                "basal_calories" -> {
                    requireRecordReadPermission(BasalMetabolicRateRecord::class, "basal_calories")
                    return@wrapSecurity readBmrSegments(start, end, checkActive)
                }
            }
            requireReadPermission(metric)
            when (metric) {
                "steps" ->
                    readAll(StepsRecord::class, start, end, checkActive).map {
                        HealthIntervalSample(
                            start = it.startTime,
                            end = it.endTime,
                            value = it.count.toDouble(),
                            dataOrigin = it.metadata.dataOrigin.packageName,
                            startZoneOffset = it.startZoneOffset,
                            endZoneOffset = it.endZoneOffset,
                        )
                    }
                "walking_running_distance" -> {
                    val distances = readAll(DistanceRecord::class, start, end, checkActive)
                    val cyclingWindows =
                        mergeTimeWindows(readCyclingWindowsRaw(start, end, checkActive), start, end, checkActive).windows
                    distances
                        .filter { record -> cyclingWindows.none { overlaps(record.startTime, record.endTime, it.first, it.second) } }
                        .map {
                            HealthIntervalSample(
                                start = it.startTime,
                                end = it.endTime,
                                value = it.distance.inMeters,
                                dataOrigin = it.metadata.dataOrigin.packageName,
                                startZoneOffset = it.startZoneOffset,
                                endZoneOffset = it.endZoneOffset,
                            )
                        }
                }
                "cycling_distance" -> {
                    val cyclingWindows =
                        mergeTimeWindows(readCyclingWindowsRaw(start, end, checkActive), start, end, checkActive).windows
                    if (cyclingWindows.isEmpty()) {
                        emptyList()
                    } else {
                        readAll(DistanceRecord::class, start, end, checkActive)
                            .filter { record ->
                                cyclingWindows.any { overlaps(record.startTime, record.endTime, it.first, it.second) }
                            }.map {
                                HealthIntervalSample(
                                    start = it.startTime,
                                    end = it.endTime,
                                    value = it.distance.inMeters,
                                    dataOrigin = it.metadata.dataOrigin.packageName,
                                    startZoneOffset = it.startZoneOffset,
                                    endZoneOffset = it.endZoneOffset,
                                )
                            }
                    }
                }
                "flights_climbed" ->
                    readAll(FloorsClimbedRecord::class, start, end, checkActive).map {
                        HealthIntervalSample(
                            start = it.startTime,
                            end = it.endTime,
                            value = it.floors,
                            dataOrigin = it.metadata.dataOrigin.packageName,
                            startZoneOffset = it.startZoneOffset,
                            endZoneOffset = it.endZoneOffset,
                        )
                    }
                "active_energy" ->
                    readAll(ActiveCaloriesBurnedRecord::class, start, end, checkActive).map {
                        HealthIntervalSample(
                            start = it.startTime,
                            end = it.endTime,
                            value = it.energy.inKilocalories,
                            dataOrigin = it.metadata.dataOrigin.packageName,
                            startZoneOffset = it.startZoneOffset,
                            endZoneOffset = it.endZoneOffset,
                        )
                    }
                "resting_energy" -> readRestingEnergy(start, end, checkActive)
                "exercise_minutes" ->
                    readAll(ExerciseSessionRecord::class, start, end, checkActive).map { session ->
                        val minutes =
                            Duration.between(session.startTime, session.endTime).toMillis().coerceAtLeast(0L) / 60_000.0
                        HealthIntervalSample(
                            start = session.startTime,
                            end = session.endTime,
                            value = minutes,
                            dataOrigin = session.metadata.dataOrigin.packageName,
                            startZoneOffset = session.startZoneOffset,
                            endZoneOffset = session.endZoneOffset,
                        )
                    }
                "water" ->
                    readAll(HydrationRecord::class, start, end, checkActive).map {
                        HealthIntervalSample(
                            start = it.startTime,
                            end = it.endTime,
                            value = it.volume.inMilliliters,
                            dataOrigin = it.metadata.dataOrigin.packageName,
                            startZoneOffset = it.startZoneOffset,
                            endZoneOffset = it.endZoneOffset,
                        )
                    }
                else -> emptyList()
            }
        }

    override suspend fun readMeasuredPoints(
        metric: String,
        start: Instant,
        end: Instant,
    ): List<HealthPointSample> = readMeasuredPoints(metric, start, end) {}

    override suspend fun readMeasuredPoints(
        metric: String,
        start: Instant,
        end: Instant,
        checkActive: () -> Unit,
    ): List<HealthPointSample> =
        wrapSecurity {
            checkActive()
            requireReadPermission(metric)
            when (metric) {
                "heart_rate" ->
                    readAll(HeartRateRecord::class, start, end, checkActive).flatMap { record ->
                        val origin = record.metadata.dataOrigin.packageName
                        val zoneOffset = record.startZoneOffset ?: record.endZoneOffset
                        record.samples.map { sample ->
                            HealthPointSample(sample.time, sample.beatsPerMinute.toDouble(), origin, zoneOffset)
                        }
                    }
                "resting_heart_rate" ->
                    readAll(RestingHeartRateRecord::class, start, end, checkActive).map {
                        HealthPointSample(
                            it.time,
                            it.beatsPerMinute.toDouble(),
                            it.metadata.dataOrigin.packageName,
                            it.zoneOffset,
                        )
                    }
                "walking_heart_rate" -> {
                    val walkingWindows =
                        mergeTimeWindows(
                            readAll(ExerciseSessionRecord::class, start, end, checkActive)
                                .filter { it.exerciseType == ExerciseSessionRecord.EXERCISE_TYPE_WALKING }
                                .map { HealthTimeWindow(it.startTime, it.endTime, it.metadata.dataOrigin.packageName) },
                            start,
                            end,
                            checkActive,
                        ).windows
                    if (walkingWindows.isEmpty()) {
                        emptyList()
                    } else {
                        readAll(HeartRateRecord::class, start, end, checkActive).flatMap { record ->
                            val origin = record.metadata.dataOrigin.packageName
                            val zoneOffset = record.startZoneOffset ?: record.endZoneOffset
                            record.samples
                                .filter { sample ->
                                    walkingWindows.any { !sample.time.isBefore(it.first) && !sample.time.isAfter(it.second) }
                                }.map { sample ->
                                    HealthPointSample(sample.time, sample.beatsPerMinute.toDouble(), origin, zoneOffset)
                                }
                        }
                    }
                }
                "heart_rate_variability" ->
                    readAll(HeartRateVariabilityRmssdRecord::class, start, end, checkActive).map {
                        HealthPointSample(
                            it.time,
                            it.heartRateVariabilityMillis,
                            it.metadata.dataOrigin.packageName,
                            it.zoneOffset,
                        )
                    }
                "vo2_max" ->
                    readAll(Vo2MaxRecord::class, start, end, checkActive).map {
                        HealthPointSample(
                            it.time,
                            it.vo2MillilitersPerMinuteKilogram,
                            it.metadata.dataOrigin.packageName,
                            it.zoneOffset,
                        )
                    }
                "respiratory_rate" ->
                    readAll(RespiratoryRateRecord::class, start, end, checkActive).map {
                        HealthPointSample(
                            it.time,
                            it.rate,
                            it.metadata.dataOrigin.packageName,
                            it.zoneOffset,
                        )
                    }
                "blood_oxygen" ->
                    readAll(OxygenSaturationRecord::class, start, end, checkActive).map {
                        HealthPointSample(
                            it.time,
                            it.percentage.value,
                            it.metadata.dataOrigin.packageName,
                            it.zoneOffset,
                        )
                    }
                "blood_glucose" ->
                    readAll(BloodGlucoseRecord::class, start, end, checkActive).map {
                        HealthPointSample(
                            it.time,
                            it.level.inMilligramsPerDeciliter,
                            it.metadata.dataOrigin.packageName,
                            it.zoneOffset,
                        )
                    }
                "wrist_temperature" ->
                    readAll(SkinTemperatureRecord::class, start, end, checkActive).flatMap(SkinTemperatureRecord::wristTemperaturePoints)
                "weight" ->
                    readAll(WeightRecord::class, start, end, checkActive).map {
                        HealthPointSample(
                            it.time,
                            it.weight.inKilograms,
                            it.metadata.dataOrigin.packageName,
                            it.zoneOffset,
                        )
                    }
                "body_fat" ->
                    readAll(BodyFatRecord::class, start, end, checkActive).map {
                        HealthPointSample(
                            it.time,
                            it.percentage.value,
                            it.metadata.dataOrigin.packageName,
                            it.zoneOffset,
                        )
                    }
                "lean_body_mass" ->
                    readAll(LeanBodyMassRecord::class, start, end, checkActive).map {
                        HealthPointSample(
                            it.time,
                            it.mass.inKilograms,
                            it.metadata.dataOrigin.packageName,
                            it.zoneOffset,
                        )
                    }
                "height" ->
                    readAll(HeightRecord::class, start, end, checkActive).map {
                        HealthPointSample(
                            it.time,
                            it.height.inMeters,
                            it.metadata.dataOrigin.packageName,
                            it.zoneOffset,
                        )
                    }
                "body_mass_index" -> readDerivedBmi(start, end, checkActive)
                else -> emptyList()
            }
        }

    override suspend fun readBloodPressure(
        start: Instant,
        end: Instant,
    ): List<HealthBloodPressureSample> = readBloodPressure(start, end) {}

    override suspend fun readBloodPressure(
        start: Instant,
        end: Instant,
        checkActive: () -> Unit,
    ): List<HealthBloodPressureSample> =
        wrapSecurity {
            checkActive()
            requireReadPermission("blood_pressure")
            readAll(BloodPressureRecord::class, start, end, checkActive).map {
                HealthBloodPressureSample(
                    time = it.time,
                    systolicMmHg = it.systolic.inMillimetersOfMercury,
                    diastolicMmHg = it.diastolic.inMillimetersOfMercury,
                    dataOrigin = it.metadata.dataOrigin.packageName,
                    zoneOffset = it.zoneOffset,
                )
            }
        }

    override suspend fun readSleepNights(
        start: Instant,
        end: Instant,
    ): List<HealthSleepNightRecord> = readSleepNights(start, end) {}

    override suspend fun readSleepNights(
        start: Instant,
        end: Instant,
        checkActive: () -> Unit,
    ): List<HealthSleepNightRecord> =
        wrapSecurity {
            checkActive()
            requireReadPermission("sleep")
            readAll(SleepSessionRecord::class, start, end, checkActive).map { session ->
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
                    dataOrigin = session.metadata.dataOrigin.packageName,
                    startZoneOffset = session.startZoneOffset,
                    endZoneOffset = session.endZoneOffset,
                )
            }
        }

    override suspend fun readMindfulnessIntervals(
        start: Instant,
        end: Instant,
    ): List<HealthIntervalSample> = readMindfulnessIntervals(start, end) {}

    override suspend fun readMindfulnessIntervals(
        start: Instant,
        end: Instant,
        checkActive: () -> Unit,
    ): List<HealthIntervalSample> =
        wrapSecurity {
            checkActive()
            requireReadPermission("mindful_minutes")
            readAll(MindfulnessSessionRecord::class, start, end, checkActive).map { session ->
                val minutes =
                    Duration.between(session.startTime, session.endTime).toMillis().coerceAtLeast(0L) / 60_000.0
                HealthIntervalSample(
                    start = session.startTime,
                    end = session.endTime,
                    value = minutes,
                    dataOrigin = session.metadata.dataOrigin.packageName,
                    startZoneOffset = session.startZoneOffset,
                    endZoneOffset = session.endZoneOffset,
                )
            }
        }

    override suspend fun readWorkouts(
        start: Instant,
        end: Instant,
    ): List<HealthWorkoutRecord> = readWorkouts(start, end) {}

    override suspend fun readWorkouts(
        start: Instant,
        end: Instant,
        checkActive: () -> Unit,
    ): List<HealthWorkoutRecord> =
        wrapSecurity {
            checkActive()
            requireReadPermission("workouts")
            readAll(ExerciseSessionRecord::class, start, end, checkActive).map { session ->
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
                    startZoneOffset = session.startZoneOffset,
                    endZoneOffset = session.endZoneOffset,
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

    private suspend fun requireRecordReadPermission(
        recordClass: KClass<out Record>,
        label: String,
    ) {
        val granted = grantedPermissions()
        if (HealthPermission.getReadPermission(recordClass) !in granted) {
            throw MobileHealthPermissionException("Missing Health Connect read permission for: $label")
        }
    }

    private suspend fun readBmrSegments(
        start: Instant,
        end: Instant,
        checkActive: () -> Unit = {},
    ): List<HealthIntervalSample> {
        val records = readAll(BasalMetabolicRateRecord::class, start, end, checkActive)
        return basalEnergyIntervals(records, start, end, checkActive)
    }

    private suspend fun readRestingEnergy(
        start: Instant,
        end: Instant,
        checkActive: () -> Unit = {},
    ): List<HealthIntervalSample> {
        val granted = grantedPermissions()
        val canReadTotalAndActive =
            HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class) in granted &&
                HealthPermission.getReadPermission(ActiveCaloriesBurnedRecord::class) in granted
        val canReadBmr = HealthPermission.getReadPermission(BasalMetabolicRateRecord::class) in granted
        if (!canReadTotalAndActive && !canReadBmr) {
            throw MobileHealthPermissionException("Missing Health Connect permission for resting_energy")
        }
        var derived = emptyList<HealthIntervalSample>()
        if (canReadTotalAndActive) {
            val totalIntervals =
                readAll(TotalCaloriesBurnedRecord::class, start, end, checkActive).map {
                    HealthIntervalSample(
                        start = it.startTime,
                        end = it.endTime,
                        value = it.energy.inKilocalories,
                        dataOrigin = it.metadata.dataOrigin.packageName,
                        startZoneOffset = it.startZoneOffset,
                        endZoneOffset = it.endZoneOffset,
                    )
                }
            val activeIntervals =
                readAll(ActiveCaloriesBurnedRecord::class, start, end, checkActive).map {
                    HealthIntervalSample(
                        start = it.startTime,
                        end = it.endTime,
                        value = it.energy.inKilocalories,
                        dataOrigin = it.metadata.dataOrigin.packageName,
                        startZoneOffset = it.startZoneOffset,
                        endZoneOffset = it.endZoneOffset,
                    )
                }
            derived = computeRestingEnergyIntervals(totalIntervals, activeIntervals, checkActive)
        }
        if (!canReadBmr) return derived
        return supplementRestingEnergy(derived, start, end, checkActive) { readBmrSegments(start, end, checkActive) }
    }

    private suspend fun readDerivedBmi(
        start: Instant,
        end: Instant,
        checkActive: () -> Unit = {},
    ): List<HealthPointSample> {
        val weights = readAll(WeightRecord::class, start, end, checkActive)
        if (weights.isEmpty()) return emptyList()
        val heights = readAll(HeightRecord::class, Instant.EPOCH, end, checkActive).sortedBy { it.time }
        if (heights.isEmpty()) return emptyList()
        return weights.mapNotNull { weight ->
            checkActive()
            val height =
                heights.minByOrNull { abs(Duration.between(it.time, weight.time).toSeconds()) }
                    ?: return@mapNotNull null
            val meters = height.height.inMeters
            if (meters <= 0.0) return@mapNotNull null
            val bmi = weight.weight.inKilograms / (meters * meters)
            HealthPointSample(
                time = weight.time,
                value = bmi,
                dataOrigin = weight.metadata.dataOrigin.packageName,
                zoneOffset = weight.zoneOffset,
            )
        }
    }

    private suspend fun readCyclingWindowsRaw(
        start: Instant,
        end: Instant,
        checkActive: () -> Unit = {},
    ): List<HealthTimeWindow> =
        readAll(ExerciseSessionRecord::class, start, end, checkActive)
            .filter {
                it.exerciseType == ExerciseSessionRecord.EXERCISE_TYPE_BIKING ||
                    it.exerciseType == ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY
            }.map {
                HealthTimeWindow(
                    start = it.startTime,
                    end = it.endTime,
                    dataOrigin = it.metadata.dataOrigin.packageName,
                )
            }

    override suspend fun readNutritionIntervals(
        metrics: Set<String>,
        start: Instant,
        end: Instant,
        checkActive: () -> Unit,
    ): Map<String, List<HealthIntervalSample>> =
        wrapSecurity {
            checkActive()
            requireRecordReadPermission(NutritionRecord::class, "nutrition")
            val records = readAll(NutritionRecord::class, start, end, checkActive)
            metrics.associateWith { metric ->
                checkActive()
                records.mapNotNull { it.nutritionSample(metric) }
            }
        }

    private suspend fun <T : Record> readAll(
        recordType: KClass<T>,
        start: Instant,
        end: Instant,
        checkActive: () -> Unit = {},
    ): List<T> {
        val collected = mutableListOf<T>()
        var token: String? = null
        val range = TimeRangeFilter.between(start, end)
        do {
            checkActive()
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

    companion object {
        // An invalid calorie reading invalidates the period. A missing reading is just a gap.
        internal fun aggregateResult(
            metric: String,
            value: Double?,
        ): HealthAggregateResult {
            val energy = metric == "active_energy" || metric == "total_calories" || metric == "basal_calories"
            return HealthAggregateResult(value = value?.takeIf { energy || it.isFinite() })
        }

        internal fun batchWithOrigins(
            results: Map<String, HealthAggregateResult>,
            origins: Set<DataOrigin>,
        ): HealthAggregateBatch = HealthAggregateBatch(results, origins.mapTo(linkedSetOf()) { it.packageName })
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

internal fun NutritionRecord.nutritionSample(metric: String): HealthIntervalSample? {
    val value =
        when (metric) {
            "dietary_energy" -> energy?.inKilocalories
            "protein" -> protein?.inGrams
            "carbohydrates" -> totalCarbohydrate?.inGrams
            "fat" -> totalFat?.inGrams
            "sugar" -> sugar?.inGrams
            "fiber" -> dietaryFiber?.inGrams
            "sodium" -> sodium?.inMilligrams
            "caffeine" -> caffeine?.inMilligrams
            else -> null
        } ?: return null
    return HealthIntervalSample(startTime, endTime, value, metadata.dataOrigin.packageName, startZoneOffset, endZoneOffset)
}

private suspend fun HealthConnectBackend.selectedNutrition(
    requested: Collection<String>,
    start: Instant,
    end: Instant,
    checkActive: () -> Unit,
): Map<String, List<HealthIntervalSample>> {
    val fields = requested.intersect(HEALTH_NUTRITION_METRICS)
    if (fields.isEmpty()) return emptyMap()
    checkActive()
    return readNutritionIntervals(fields, start, end, checkActive)
}

internal fun SkinTemperatureRecord.wristTemperaturePoints(): List<HealthPointSample> {
    if (measurementLocation != SkinTemperatureRecord.MEASUREMENT_LOCATION_WRIST) return emptyList()
    val baseline = this.baseline?.inCelsius
    val origin = metadata.dataOrigin.packageName
    val zoneOffset = startZoneOffset ?: endZoneOffset
    return deltas.mapNotNull { delta ->
        val absolute =
            computeSkinTemperatureCelsius(baseline, delta.delta.inCelsius)
                ?: return@mapNotNull null
        HealthPointSample(delta.time, absolute, origin, zoneOffset)
    }
}

private fun Double?.validEnergy(): Double? = this?.takeIf { it.isFinite() && it >= 0.0 }

private fun HealthIntervalSample.validEnergyRecord(): Boolean = end > start && value.validEnergy() != null && energyPerSecond().isFinite()

private fun HealthIntervalSample.energyPerSecond(): Double = value / secondsBetween(start, end)

private fun secondsBetween(
    start: Instant,
    end: Instant,
): Double = Duration.between(start, end).let { it.seconds + it.nano / 1_000_000_000.0 }

internal fun basalEnergyIntervals(
    bmrRecords: List<BasalMetabolicRateRecord>,
    start: Instant,
    end: Instant,
    checkActive: () -> Unit = {},
): List<HealthIntervalSample> {
    if (bmrRecords.isEmpty()) return emptyList()
    return bmrRecords
        .groupBy { it.metadata.dataOrigin.packageName }
        .flatMap { (origin, records) ->
            checkActive()
            val sorted = mutableListOf<BasalMetabolicRateRecord>()
            for (record in records.sortedBy { it.time }) {
                checkActive()
                val previous = sorted.lastOrNull()
                // A same-source update at the same instant supersedes the previous rate.
                // Keep a malformed reading visible to validation regardless of tie order.
                if (previous == null || previous.time != record.time) {
                    sorted.add(record)
                } else if (previous.basalMetabolicRate.inKilocaloriesPerDay.validEnergy() != null) {
                    sorted[sorted.lastIndex] = record
                }
            }
            sorted.mapIndexedNotNull { index, record ->
                checkActive()
                val segmentStart = maxOf(record.time, start)
                val segmentEnd = minOf(sorted.getOrNull(index + 1)?.time ?: end, end)
                if (segmentEnd <= segmentStart) return@mapIndexedNotNull null
                val rate = record.basalMetabolicRate.inKilocaloriesPerDay.validEnergy() ?: Double.NaN
                val fractionOfDay = secondsBetween(segmentStart, segmentEnd) / 86_400.0
                HealthIntervalSample(
                    start = segmentStart,
                    end = segmentEnd,
                    value = rate * fractionOfDay,
                    dataOrigin = origin,
                    startZoneOffset = record.zoneOffset,
                    endZoneOffset = record.zoneOffset,
                )
            }
        }
}

private fun restingDifference(
    total: Double?,
    active: Double?,
): Double? {
    val burned = total.validEnergy() ?: return null
    val activity = active.validEnergy() ?: return null
    return (burned - activity).validEnergy()
}

/** Raw BMR segments can span several total records. Fill only the still-unmeasured portions. */
internal suspend fun supplementRestingEnergy(
    measured: List<HealthIntervalSample>,
    start: Instant,
    end: Instant,
    checkActive: () -> Unit,
    readBasal: suspend () -> List<HealthIntervalSample>,
): List<HealthIntervalSample> {
    val windows = mergeTimeWindows(measured.map { HealthTimeWindow(it.start, it.end) }, start, end, checkActive)
    val gaps = partitionDisjointWindows(start, end, windows.windows).nonCycling
    if (gaps.isEmpty()) return measured
    checkActive()
    return buildList {
        addAll(measured)
        for (sample in readBasal()) {
            checkActive()
            if (sample.end <= sample.start) {
                if (gaps.any { (from, to) -> sample.start >= from && sample.start < to }) add(sample.copy(value = Double.NaN))
                continue
            }
            val valid = sample.validEnergyRecord()
            for ((from, to) in gaps) {
                checkActive()
                val left = maxOf(from, sample.start)
                val right = minOf(to, sample.end)
                if (right <= left) continue
                val fraction = secondsBetween(left, right) / secondsBetween(sample.start, sample.end)
                add(sample.copy(start = left, end = right, value = if (valid) sample.value * fraction else Double.NaN))
            }
        }
    }
}

/**
 * Computes per-record resting energy intervals by subtracting proportionally overlapping active
 * energy from each individual total-energy record, preserving empty days/hours instead of smearing
 * a single lump sum across a multi-day range.
 */
internal fun computeRestingEnergyIntervals(
    totalIntervals: List<HealthIntervalSample>,
    activeIntervals: List<HealthIntervalSample>,
    checkActive: () -> Unit = {},
): List<HealthIntervalSample> =
    buildList {
        // Keep malformed intervals as private markers. They block basal gap filling and
        // aggregateSummed emits null for the affected buckets instead of serializing NaN.
        val activeRecords =
            activeIntervals.filter {
                checkActive()
                val valid = it.validEnergyRecord()
                if (!valid) add(it.copy(value = Double.NaN))
                valid
            }
        for (total in totalIntervals) {
            checkActive()
            if (!total.validEnergyRecord()) {
                add(total.copy(value = Double.NaN))
                continue
            }
            var overlappingActive = 0.0
            var measured = false
            for (active in activeRecords) {
                checkActive()
                val overlapStart = maxOf(total.start, active.start)
                val overlapEnd = minOf(total.end, active.end)
                if (overlapEnd <= overlapStart) continue
                measured = true
                val fraction = secondsBetween(overlapStart, overlapEnd) / secondsBetween(active.start, active.end)
                overlappingActive += active.value * fraction
            }
            if (!measured) continue
            if (!overlappingActive.isFinite()) {
                add(total.copy(value = Double.NaN))
                continue
            }
            val resting = restingDifference(total.value, overlappingActive) ?: continue
            add(total.copy(value = resting))
        }
    }

private data class NativeBatchPlan(
    val nutrition: Map<String, List<HealthIntervalSample>>,
    val overall: MutableMap<String, HealthAggregateResult>,
    val byBucket: MutableList<Map<String, HealthAggregateResult>>,
    val mergedCycling: MergedTimeWindows?,
    val cyclingByBucket: List<Double?>,
    val overallCyclingDistance: Double?,
    val hasTotalAndActive: Boolean,
    val hasBmr: Boolean,
    val interval: HealthSummaryInterval,
    val energyPeriodMismatch: Boolean,
)

private data class IntervalSourceSummary(
    val sourceCount: Int,
    val hasCrossSourceOverlap: Boolean,
)

internal data class MergedTimeWindows(
    val windows: List<Pair<Instant, Instant>>,
    val rawCount: Int,
    val hasCrossSourceOverlap: Boolean,
)

internal data class DisjointWindowPartition(
    val cycling: List<Pair<Instant, Instant>>,
    val nonCycling: List<Pair<Instant, Instant>>,
)

private data class SleepNightStats(
    val asleepHours: Double,
    val inBedHours: Double,
    val awakeHours: Double,
    val coreHours: Double,
    val deepHours: Double,
    val remHours: Double,
    val hasStageDetails: Boolean,
)

/**
 * Read only selected, permitted metrics for the on-device editor. Never include source packages in tool responses.
 */
internal suspend fun readLocalConnectedHealthSources(
    backend: HealthConnectBackend,
    selectedReadMetrics: Set<String>,
    lookbackDays: Long = HEALTH_HISTORY_WINDOW_DAYS,
    clock: Clock = Clock.systemDefaultZone(),
    checkActive: () -> Unit = {},
): List<String> {
    val selected = selectedReadMetrics.intersect(HEALTH_ANDROID_SUPPORTED_METRICS)
    if (selected.isEmpty() || backend.availability() != HealthConnectAvailability.Available) return emptyList()
    checkActive()
    val granted = backend.grantedPermissions()
    val readable = selected.filter { HealthConnectPermissionCatalog.hasReadPermissionForMetric(it, granted) }
    if (readable.isEmpty()) return emptyList()
    val end = clock.instant()
    val start = end.minus(Duration.ofDays(lookbackDays.coerceIn(1L, HEALTH_HISTORY_WINDOW_DAYS)))
    val origins = sortedSetOf<String>()
    val aggregates = linkedSetOf<String>()
    val native = backend.supportsNativeAggregation()
    val nutrition = backend.selectedNutrition(readable, start, end, checkActive)

    fun addOrigin(origin: String?) {
        if (!origin.isNullOrBlank()) origins.add(origin)
    }

    fun overlaps(
        from: Instant,
        until: Instant,
    ): Boolean = from < until && from < end && until > start

    for (metric in readable) {
        checkActive()
        if (metric in HEALTH_NUTRITION_METRICS) {
            nutrition[metric].orEmpty().forEach {
                checkActive()
                if (overlaps(it.start, it.end) && it.value.validSourceAmount(metric)) addOrigin(it.dataOrigin)
            }
            continue
        }
        val category = healthMetricSpecs[metric]?.category ?: continue
        // A distance total cannot distinguish walking from cycling. A calorie component alone
        // does not establish resting energy. Check actual intervals for activity and rest.
        if (native &&
            metric !in setOf("walking_running_distance", "cycling_distance", "resting_energy", "active_energy") &&
            (
                category == HealthMetricCategory.Summed ||
                    category == HealthMetricCategory.Sleep ||
                    category == HealthMetricCategory.Mindfulness
            )
        ) {
            aggregates.add(metric)
            continue
        }
        when (category) {
            HealthMetricCategory.Measured ->
                backend.readMeasuredPoints(metric, start, end, checkActive).forEach {
                    if (it.time >= start && it.time < end && it.value.isFinite()) addOrigin(it.dataOrigin)
                }
            HealthMetricCategory.BloodPressure ->
                backend.readBloodPressure(start, end, checkActive).forEach {
                    if (it.time >= start && it.time < end && it.systolicMmHg.isFinite() && it.diastolicMmHg.isFinite()) {
                        addOrigin(it.dataOrigin)
                    }
                }
            HealthMetricCategory.Workouts ->
                backend.readWorkouts(start, end, checkActive).forEach {
                    if (overlaps(it.start, it.end)) addOrigin(it.source)
                }
            HealthMetricCategory.Summed ->
                backend.readSummedIntervals(metric, start, end, checkActive).forEach {
                    if (overlaps(it.start, it.end) && it.value.validSourceAmount(metric)) addOrigin(it.dataOrigin)
                }
            HealthMetricCategory.Sleep ->
                backend.readSleepNights(start, end, checkActive).forEach {
                    if (overlaps(it.start, it.end)) addOrigin(it.dataOrigin)
                }
            HealthMetricCategory.Mindfulness ->
                backend.readMindfulnessIntervals(start, end, checkActive).forEach {
                    if (overlaps(it.start, it.end) && it.value.isFinite() && it.value >= 0) addOrigin(it.dataOrigin)
                }
            HealthMetricCategory.UnavailableOnAndroid -> Unit
        }
    }
    // Only a wholly valid batch can identify the sources of its members as a group.
    // After an empty or invalid result, recheck the smaller set, never the discarded metrics.
    while (aggregates.isNotEmpty()) {
        checkActive()
        val batch = backend.aggregateBatch(aggregates.toSet(), start, end)
        if (!aggregates.removeAll { !batch.results[it]?.value.validSourceAmount(it) }) {
            batch.origins.forEach(::addOrigin)
            break
        }
    }
    checkActive()
    if (readable.any { it in HEALTH_NUTRITION_METRICS } &&
        HealthConnectPermissionCatalog.missingReadPermissions(readable, backend.grantedPermissions()).isNotEmpty()
    ) {
        throw MobileHealthPermissionException("Health Connect read permission changed while reading sources")
    }
    checkActive()
    return origins.toList()
}

private fun Double?.validSourceAmount(metric: String): Boolean =
    if (healthMetricSpecs[metric]?.unit == "kcal") validEnergy() != null else this != null && isFinite() && this >= 0.0

internal fun mergeTimeWindows(
    rawWindows: List<HealthTimeWindow>,
    rangeStart: Instant,
    rangeEnd: Instant,
    checkActive: () -> Unit = {},
): MergedTimeWindows {
    val clipped =
        rawWindows
            .mapNotNull { window ->
                checkActive()
                val start = maxOf(window.start, rangeStart)
                val end = minOf(window.end, rangeEnd)
                if (!end.isAfter(start)) return@mapNotNull null
                HealthTimeWindow(start, end, window.dataOrigin)
            }.sortedWith(compareBy<HealthTimeWindow> { it.start }.thenBy { it.end })
    if (clipped.isEmpty()) {
        return MergedTimeWindows(emptyList(), rawCount = 0, hasCrossSourceOverlap = false)
    }

    var hasCrossSourceOverlap = false
    for (i in clipped.indices) {
        checkActive()
        val a = clipped[i]
        for (j in i + 1 until clipped.size) {
            val b = clipped[j]
            if (!b.start.isBefore(a.end)) break
            val originA = a.dataOrigin?.takeIf(String::isNotBlank)
            val originB = b.dataOrigin?.takeIf(String::isNotBlank)
            if (originA != null && originB != null && originA != originB) {
                hasCrossSourceOverlap = true
                break
            }
        }
        if (hasCrossSourceOverlap) break
    }

    val merged = mutableListOf<Pair<Instant, Instant>>()
    var curStart = clipped.first().start
    var curEnd = clipped.first().end
    for (i in 1 until clipped.size) {
        checkActive()
        val next = clipped[i]
        if (!next.start.isAfter(curEnd)) {
            curEnd = maxOf(curEnd, next.end)
        } else {
            merged.add(curStart to curEnd)
            curStart = next.start
            curEnd = next.end
        }
    }
    merged.add(curStart to curEnd)
    return MergedTimeWindows(
        windows = merged,
        rawCount = clipped.size,
        hasCrossSourceOverlap = hasCrossSourceOverlap,
    )
}

internal fun partitionDisjointWindows(
    bucketStart: Instant,
    bucketEnd: Instant,
    mergedCyclingWindows: List<Pair<Instant, Instant>>,
): DisjointWindowPartition {
    if (!bucketEnd.isAfter(bucketStart)) {
        return DisjointWindowPartition(emptyList(), emptyList())
    }
    val cycling = mutableListOf<Pair<Instant, Instant>>()
    val nonCycling = mutableListOf<Pair<Instant, Instant>>()
    var cursor = bucketStart
    for ((winStart, winEnd) in mergedCyclingWindows) {
        val clippedStart = maxOf(winStart, bucketStart)
        val clippedEnd = minOf(winEnd, bucketEnd)
        if (!clippedEnd.isAfter(clippedStart)) continue
        if (clippedStart.isAfter(cursor)) {
            nonCycling.add(cursor to clippedStart)
        }
        cycling.add(clippedStart to clippedEnd)
        cursor = maxOf(cursor, clippedEnd)
    }
    if (cursor.isBefore(bucketEnd)) {
        nonCycling.add(cursor to bucketEnd)
    }
    return DisjointWindowPartition(cycling = cycling, nonCycling = nonCycling)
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
