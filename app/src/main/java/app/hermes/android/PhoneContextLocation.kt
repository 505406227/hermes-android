package app.hermes.android

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.location.Location
import android.location.LocationManager
import android.location.LocationRequest
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.annotation.RequiresPermission
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId
import kotlin.coroutines.resume

internal fun Context.allowsPhoneLocation(
    settings: PhonePrompts,
    required: PhoneLocationPrecision,
): Boolean {
    val manager = getSystemService(LocationManager::class.java) ?: return false
    return runCatching {
        manager.isLocationEnabled &&
            settings.permitsSnapshot(
                required,
                coarse = checkSelfPermission(ACCESS_COARSE_LOCATION) == PERMISSION_GRANTED,
                fine = checkSelfPermission(ACCESS_FINE_LOCATION) == PERMISSION_GRANTED,
            )
    }.getOrDefault(false)
}

internal suspend fun readPhoneLocation(
    context: Context,
    precision: PhoneLocationPrecision,
    zone: ZoneId,
    preview: Boolean = false,
    fresh: Boolean = false,
    minutes: Int = 5,
): PhonePlace? =
    withContext(Dispatchers.Main.immediate) {
        val lifecycle =
            generateSequence(context) { (it as? ContextWrapper)?.baseContext?.takeUnless { base -> it === base } }
                .filterIsInstance<LifecycleOwner>()
                .firstOrNull()
                ?.lifecycle ?: return@withContext null
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@withContext null
        val reading =
            async(Dispatchers.IO) {
                withTimeoutOrNull(if (preview) 6_000L else 1_500L) {
                    try {
                        locationText(context, precision, zone, fresh || minutes == 0, minutes)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: RuntimeException) {
                        null
                    }
                }
            }
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) reading.cancel()
            }
        lifecycle.addObserver(observer)
        try {
            reading.await()
        } catch (_: CancellationException) {
            // Leaving this screen may stop the sample while the chat itself remains live.
            currentCoroutineContext().ensureActive()
            null
        } finally {
            lifecycle.removeObserver(observer)
        }
    }

private suspend fun locationText(
    context: Context,
    precision: PhoneLocationPrecision,
    zone: ZoneId,
    fresh: Boolean,
    minutes: Int,
): PhonePlace? {
    val manager = context.getSystemService(LocationManager::class.java) ?: return null
    val wantFine = precision == PhoneLocationPrecision.PRECISE && context.checkSelfPermission(ACCESS_FINE_LOCATION) == PERMISSION_GRANTED
    val sample = context.phoneLocationFix(wantFine, fresh, minutes) ?: return null
    if (wantFine &&
        runCatching { manager.isLocationEnabled }.getOrDefault(false) &&
        context.checkSelfPermission(ACCESS_FINE_LOCATION) == PERMISSION_GRANTED
    ) {
        return sample.coordinates(zone)
    }
    val city = lookupPhoneCity(context, sample) ?: return null
    return if (runCatching { manager.isLocationEnabled }.getOrDefault(false) &&
        context.checkSelfPermission(ACCESS_COARSE_LOCATION) == PERMISSION_GRANTED
    ) {
        sample.city(city, zone)
    } else {
        null
    }
}

/** The caller controls foreground lifetime and decides whether a coarser result is allowed. */
internal suspend fun Context.phoneLocationFix(
    fine: Boolean,
    fresh: Boolean = false,
    minutes: Int = 5,
): PhoneLocationFix? {
    if (checkSelfPermission(ACCESS_FINE_LOCATION) != PERMISSION_GRANTED &&
        (fine || checkSelfPermission(ACCESS_COARSE_LOCATION) != PERMISSION_GRANTED)
    ) {
        return null
    }
    val manager = getSystemService(LocationManager::class.java) ?: return null
    if (!manager.isLocationEnabled) return null
    return findLocationFix(manager, fine, fresh, minutes)
}

@RequiresPermission(anyOf = [ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION])
private suspend fun findLocationFix(
    manager: LocationManager,
    fine: Boolean,
    fresh: Boolean,
    minutes: Int,
): PhoneLocationFix? {
    val providers =
        buildList {
            add(LocationManager.FUSED_PROVIDER)
            if (fine) add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
        }.filter { provider -> runCatching { manager.isProviderEnabled(provider) }.getOrDefault(false) }

    fun usable(location: Location?): PhoneLocationFix? {
        if (location == null || (fine && !location.hasAccuracy())) return null
        val fix =
            PhoneLocationFix(
                latitude = location.latitude,
                longitude = location.longitude,
                accuracyMeters = location.accuracy.takeIf { location.hasAccuracy() },
                elapsedNanos = location.elapsedRealtimeNanos,
                timestampMillis = location.time,
            )
        return fix.takeIf { it.isRecent(SystemClock.elapsedRealtimeNanos(), minutes) }
    }
    if (fresh) return providers.firstNotNullOfOrNull { usable(currentFix(manager, it, fine)) }
    val candidates = if (fine) providers + LocationManager.PASSIVE_PROVIDER else providers
    val recent =
        candidates
            .mapNotNull { provider -> usable(runCatching { manager.getLastKnownLocation(provider) }.getOrNull()) }
            .maxByOrNull { it.elapsedNanos }
    return recent ?: providers.firstOrNull()?.let { usable(currentFix(manager, it, fine)) }
}

@RequiresPermission(anyOf = [ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION])
private suspend fun currentFix(
    manager: LocationManager,
    provider: String,
    fine: Boolean,
): Location? =
    suspendCancellableCoroutine { continuation ->
        val cancellation = CancellationSignal()
        continuation.invokeOnCancellation { cancellation.cancel() }
        val request =
            LocationRequest
                .Builder(0L)
                .setQuality(if (fine) LocationRequest.QUALITY_HIGH_ACCURACY else LocationRequest.QUALITY_LOW_POWER)
                .build()
        manager.getCurrentLocation(provider, request, cancellation, { it.run() }) { location ->
            continuation.resume(location)
        }
    }
