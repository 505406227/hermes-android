package app.hermes.android

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.round

private val locationTimestamp = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT)
private val locationMaxAgeNanos = TimeUnit.MINUTES.toNanos(5)

internal data class PhoneLocationFix(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float?,
    val elapsedNanos: Long,
    val timestampMillis: Long,
) {
    fun isRecent(nowNanos: Long): Boolean =
        latitude in -90.0..90.0 &&
            longitude in -180.0..180.0 &&
            timestampMillis > 0 &&
            elapsedNanos > 0 &&
            elapsedNanos <= nowNanos &&
            nowNanos - elapsedNanos <= locationMaxAgeNanos

    fun coordinates(zone: ZoneId): String? {
        val meters = accuracyMeters?.takeIf { it.isFinite() && it > 0f } ?: return null
        val position = String.format(Locale.ROOT, "%.5f, %.5f", latitude, longitude)
        val timestamp = locationTimestamp.format(Instant.ofEpochMilli(timestampMillis).atZone(zone))
        return "手机位置 $position（纬度，经度），定位时间 $timestamp，估算水平误差约 ${ceil(meters.toDouble()).toLong()} 米"
    }
}

// A city lookup never needs fine coordinates, including when Android granted that capability.
internal fun cityLookupCoordinate(value: Double): Double = round(value * 50) / 50

internal fun cityName(
    province: String?,
    locality: String?,
    district: String?,
    cityOnly: Boolean = false,
): String? {
    fun name(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= 100 && it.none(Char::isISOControl) }
    val city = name(locality) ?: name(district.takeUnless { cityOnly }) ?: return null
    val region = name(province)?.takeUnless { it == city }
    return listOfNotNull(region, city).joinToString(" ")
}
