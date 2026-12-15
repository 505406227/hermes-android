package app.hermes.android

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.location.LocationManager
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Only used during foreground, user-approved mobile_location requests. No prompt preference is read. */
internal class LocalMobileLocationSource(
    private val context: Context,
) : MobileLocationSource {
    override fun permission(): PhoneLocationPrecision? {
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        return when {
            !runCatching { LocationManagerCompat.isLocationEnabled(manager) }.getOrDefault(false) -> null
            context.checkSelfPermission(ACCESS_FINE_LOCATION) == PERMISSION_GRANTED -> PhoneLocationPrecision.PRECISE
            context.checkSelfPermission(ACCESS_COARSE_LOCATION) == PERMISSION_GRANTED -> PhoneLocationPrecision.APPROXIMATE
            else -> null
        }
    }

    override suspend fun sample(precision: PhoneLocationPrecision): MobilePlace? =
        withContext(Dispatchers.IO) {
            val fine = precision == PhoneLocationPrecision.PRECISE
            val sample = context.phoneLocationFix(fine) ?: return@withContext null
            currentCoroutineContext().ensureActive()
            val granted = permission() ?: return@withContext null
            if (fine) {
                if (granted == precision) MobilePlace.precise(sample) else null
            } else {
                val city = lookupPhoneCity(context, sample, cityOnly = true) ?: return@withContext null
                MobilePlace.city(sample, city)
            }
        }
}
