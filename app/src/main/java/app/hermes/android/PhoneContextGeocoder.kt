package app.hermes.android

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.SystemClock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import kotlin.coroutines.resume

private data class CityLookup(
    val lat: Double,
    val lon: Double,
    val name: String,
    val atMillis: Long,
    val cityOnly: Boolean,
)

@Volatile private var lastCity: CityLookup? = null

internal fun clearPhoneCityCache() {
    lastCity = null
}

internal suspend fun lookupPhoneCity(
    context: Context,
    fix: PhoneLocationFix,
    cityOnly: Boolean = false,
): String? {
    currentCoroutineContext().ensureActive()
    val lat = cityLookupCoordinate(fix.latitude)
    val lon = cityLookupCoordinate(fix.longitude)
    val cached = lastCity
    if (cached != null &&
        cached.cityOnly == cityOnly &&
        cached.lat == lat &&
        cached.lon == lon &&
        SystemClock.elapsedRealtime() - cached.atMillis < 900_000L
    ) {
        return cached.name
    }
    if (!Geocoder.isPresent()) return null
    val coder = Geocoder(context.applicationContext, Locale.SIMPLIFIED_CHINESE)
    val result =
        suspendCancellableCoroutine<Address?> { continuation ->
            coder.getFromLocation(
                lat,
                lon,
                1,
                object : Geocoder.GeocodeListener {
                    override fun onGeocode(addresses: MutableList<Address>) {
                        continuation.resume(addresses.firstOrNull())
                    }

                    override fun onError(errorMessage: String?) {
                        continuation.resume(null)
                    }
                },
            )
        } ?: return null
    currentCoroutineContext().ensureActive()
    val name = cityName(result.adminArea, result.locality, result.subAdminArea, cityOnly) ?: return null
    lastCity = CityLookup(lat, lon, name, SystemClock.elapsedRealtime(), cityOnly)
    return name
}
