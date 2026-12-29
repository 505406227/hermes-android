package app.hermes.android

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.location.LocationManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Only used during foreground, user-approved mobile_location requests. No prompt preference is read. */
internal class LocalMobileLocationSource(
    private val context: Context,
) : MobileLocationSource {
    override fun permission(): PhoneLocationPrecision? {
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        return when {
            !runCatching { manager.isLocationEnabled }.getOrDefault(false) -> {
                clearPhoneCityCache()
                null
            }
            context.checkSelfPermission(ACCESS_FINE_LOCATION) == PERMISSION_GRANTED -> PhoneLocationPrecision.PRECISE
            context.checkSelfPermission(ACCESS_COARSE_LOCATION) == PERMISSION_GRANTED -> PhoneLocationPrecision.APPROXIMATE
            else -> {
                clearPhoneCityCache()
                null
            }
        }
    }

    override suspend fun sample(precision: PhoneLocationPrecision): MobilePlace? =
        withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            val fine = precision == PhoneLocationPrecision.PRECISE
            val sample = context.phoneLocationFix(fine) ?: return@withContext null
            currentCoroutineContext().ensureActive()
            val granted = permission() ?: return@withContext null
            if (fine) {
                if (granted == precision) MobilePlace.precise(sample) else null
            } else {
                val city =
                    withTimeoutOrNull(6_000L) {
                        lookupPhoneCity(context, sample, cityOnly = true)
                    } ?: return@withContext null
                currentCoroutineContext().ensureActive()
                if (permission() == null) return@withContext null
                MobilePlace.city(sample, city)
            }
        }
}
