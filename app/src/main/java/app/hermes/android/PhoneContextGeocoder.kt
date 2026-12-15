package app.hermes.android

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.util.Locale
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

private data class CityLookup(
    val lat: Double,
    val lon: Double,
    val name: String,
    val atMillis: Long,
    val cityOnly: Boolean,
)

@Volatile private var lastCity: CityLookup? = null

// Legacy synchronous geocoders can outlive an individual request. Never queue sends behind one.
private val legacyGeocoder =
    ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, SynchronousQueue()) { work ->
        Thread(work, "Hermes city lookup").apply { isDaemon = true }
    }

internal suspend fun lookupPhoneCity(
    context: Context,
    fix: PhoneLocationFix,
    cityOnly: Boolean = false,
): String? {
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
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
            } else {
                try {
                    legacyGeocoder.execute {
                        val address =
                            try {
                                coder.getFromLocation(lat, lon, 1)?.firstOrNull()
                            } catch (_: IOException) {
                                null
                            } catch (_: RuntimeException) {
                                null
                            }
                        continuation.resume(address)
                    }
                } catch (_: RejectedExecutionException) {
                    continuation.resume(null)
                }
            }
        } ?: return null
    val name = cityName(result.adminArea, result.locality, result.subAdminArea, cityOnly) ?: return null
    lastCity = CityLookup(lat, lon, name, SystemClock.elapsedRealtime(), cityOnly)
    return name
}
