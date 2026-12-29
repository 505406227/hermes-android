package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.ceil

internal interface MobileLocationSource {
    fun permission(): PhoneLocationPrecision?

    suspend fun sample(precision: PhoneLocationPrecision): MobilePlace?
}

/** Construct a fresh report only from what is visible for review. City mode never keeps a fix or coordinates. */
internal class MobilePlace private constructor(
    val precision: PhoneLocationPrecision,
    private val elapsed: Long,
    private val time: Long,
    private val fields: String,
    val description: String,
) {
    fun current(
        elapsedMs: Long,
        wallMs: Long,
    ): Boolean = elapsedMs - elapsed in 0L..300_000L && wallMs - time in -5_000L..300_000L

    fun isWallFresh(wallMs: Long): Boolean = wallMs - time in -5_000L..300_000L

    fun answer() = mobileResult("succeeded").put("data", JSONObject(fields))

    override fun toString() = "MobilePlace($precision)"

    companion object {
        private val formatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS XXX", Locale.ROOT)
        private val cityName = Regex("""[\p{L}\p{M}][\p{L}\p{M} ·.'’\-]{0,99}""")

        private fun create(
            fix: PhoneLocationFix,
            precision: PhoneLocationPrecision,
            data: JSONObject,
            title: String,
        ): MobilePlace? {
            if (!fix.isRecent(fix.elapsedNanos)) return null
            val sample = Instant.ofEpochMilli(fix.timestampMillis)
            val description = "$title\n采样时间 ${formatter.format(sample.atZone(ZoneId.systemDefault()))}"
            return MobilePlace(
                precision,
                fix.elapsedNanos / 1_000_000L,
                fix.timestampMillis,
                data.put("timestamp", sample.toString()).toString(),
                description,
            )
        }

        fun city(
            fix: PhoneLocationFix,
            name: String,
        ): MobilePlace? {
            val value = name.trim()
            if (!cityName.matches(value)) return null
            return create(
                fix,
                PhoneLocationPrecision.APPROXIMATE,
                JSONObject().put("precision", "city").put("city", value),
                "$value · 不含坐标",
            )
        }

        fun precise(fix: PhoneLocationFix): MobilePlace? {
            if (!fix.isRecent(fix.elapsedNanos)) return null
            val accuracy = fix.accuracyMeters?.takeIf { it.isFinite() && it > 0 && it.toDouble() <= Int.MAX_VALUE } ?: return null
            val meters = ceil(accuracy.toDouble()).toInt()
            val lat = String.format(Locale.ROOT, "%.5f", fix.latitude)
            val lon = String.format(Locale.ROOT, "%.5f", fix.longitude)
            return create(
                fix,
                PhoneLocationPrecision.PRECISE,
                JSONObject()
                    .put("precision", "precise")
                    .put("latitude", lat.toDouble())
                    .put("longitude", lon.toDouble())
                    .put("accuracy_m", meters),
                "纬度 $lat · 经度 $lon\n估算水平误差约 $meters 米",
            )
        }
    }
}

/** One foreground request. Selection, sampling and final review share one budget. */
internal class MobileLocationFlow(
    private val source: MobileLocationSource,
    private val clock: () -> Long,
    private val wall: () -> Long,
    private val choose: suspend (PhoneLocationPrecision, Long) -> PhoneLocationPrecision?,
    private val confirm: suspend (MobilePlace, Long) -> Boolean,
) {
    @Volatile private var approved: MobilePlace? = null

    fun permitted() = source.permission() != null

    private fun permits(precision: PhoneLocationPrecision): Boolean =
        when (source.permission()) {
            PhoneLocationPrecision.PRECISE -> true
            PhoneLocationPrecision.APPROXIMATE -> precision == PhoneLocationPrecision.APPROXIMATE
            null -> false
        }

    // Also called by the HTTP send guard, after profile verification and recording the receipt.
    fun checkTransfer() {
        val place = approved ?: return
        check(permits(place.precision) && place.current(clock(), wall()))
    }

    fun finish() {
        approved = null
    }

    suspend fun answer(
        deadline: Long,
        access: () -> Unit,
        beforeRead: suspend () -> Unit,
    ): JSONObject? {
        suspend fun active(): Boolean {
            currentCoroutineContext().ensureActive()
            access()
            return clock() < deadline
        }
        check(approved == null)
        val maximum = source.permission() ?: return null
        val precision = choose(maximum, deadline) ?: return null
        if (!active() ||
            !permits(precision) ||
            maximum == PhoneLocationPrecision.APPROXIMATE &&
            precision == PhoneLocationPrecision.PRECISE
        ) {
            return null
        }
        beforeRead()
        if (!active() || !permits(precision)) return null
        val place =
            try {
                source.sample(precision)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            } ?: return null
        if (!active() || place.precision != precision || !permits(precision) || !place.current(clock(), wall())) return null
        if (!confirm(place, deadline) || !active() || !permits(precision) || !place.current(clock(), wall())) return null
        approved = place
        return place.answer()
    }
}
