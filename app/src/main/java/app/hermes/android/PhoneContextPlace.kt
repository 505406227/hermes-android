package app.hermes.android

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.round

internal fun locationLifetime(minutes: Int): Long =
    if (minutes == 0) TimeUnit.SECONDS.toNanos(15) else TimeUnit.MINUTES.toNanos(minutes.coerceIn(1, 9).toLong())

internal class PhonePlace(val precision: PhoneLocationPrecision, val tag: String, val label: String, val sampledNanos: Long)

internal data class PhoneLocationFix(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float?,
    val elapsedNanos: Long,
    val timestampMillis: Long,
) {
    fun isRecent(nowNanos: Long, minutes: Int = 5): Boolean =
        latitude in -90.0..90.0 &&
            longitude in -180.0..180.0 &&
            timestampMillis > 0 &&
            elapsedNanos > 0 &&
            elapsedNanos <= nowNanos &&
            nowNanos - elapsedNanos <= locationLifetime(minutes)

    private fun sampledAt(zone: ZoneId) = Instant.ofEpochMilli(timestampMillis).atZone(zone)
    private fun clock(zone: ZoneId) = sampledAt(zone).format(DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT))

    fun city(name: String, zone: ZoneId) = PhonePlace(
        PhoneLocationPrecision.APPROXIMATE,
        phoneTag("location", "precision" to "city", "city" to name, "sampled_at" to Instant.ofEpochMilli(timestampMillis)),
        "$name · ${clock(zone)}", elapsedNanos,
    )

    fun coordinates(zone: ZoneId): PhonePlace? {
        val meters = accuracyMeters?.takeIf { it.isFinite() && it > 0f } ?: return null
        val lat = String.format(Locale.ROOT, "%.5f", latitude)
        val lon = String.format(Locale.ROOT, "%.5f", longitude)
        val error = ceil(meters.toDouble()).toLong()
        return PhonePlace(
            PhoneLocationPrecision.PRECISE,
            phoneTag("location", "precision" to "precise", "lat" to lat, "lon" to lon,
                "accuracy_m" to error, "sampled_at" to Instant.ofEpochMilli(timestampMillis)),
            "$lat, $lon · ±${error} 米 · ${clock(zone)}", elapsedNanos,
        )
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
