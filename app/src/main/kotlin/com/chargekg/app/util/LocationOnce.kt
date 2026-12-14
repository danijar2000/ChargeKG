package com.chargekg.app.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** Как часто просим новую точку: реже — машина на карте ехала бы рывками. */
private const val UPDATE_MS = 1_000L

/** Пока спутники отвечали недавно, грубая точка по вышкам не нужна. */
private const val GPS_FRESH_MS = 10_000L

/**
 * Место в движении — пока поток собирают. Собирать только при открытом
 * приложении: в фоне GPS сажал бы батарею, и фонового доступа мы не просим.
 */
fun locationUpdates(context: Context): Flow<Location> = callbackFlow {
    val manager = ContextCompat.getSystemService(context, LocationManager::class.java)
    var gpsAt = 0L
    val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val now = SystemClock.elapsedRealtime()
            if (location.provider == LocationManager.GPS_PROVIDER) {
                gpsAt = now
            } else if (gpsAt != 0L && now - gpsAt < GPS_FRESH_MS) {
                // Точка по вышкам отбросила бы машину на соседнюю улицу.
                return
            }
            trySend(location)
        }

        // На API 26–28 эти методы абстрактные, см. requestFix.
        override fun onProviderDisabled(provider: String) = Unit
        override fun onProviderEnabled(provider: String) = Unit

        @Deprecated("Требуется на API < 29")
        override fun onStatusChanged(p: String?, s: Int, e: android.os.Bundle?) = Unit
    }
    for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
        try {
            if (manager != null && provider in manager.allProviders) {
                manager.requestLocationUpdates(provider, UPDATE_MS, 0f, listener, Looper.getMainLooper())
            }
        } catch (_: SecurityException) {
            // Дали только примерное место — спутники недоступны, вышки ответят.
        }
    }
    awaitClose { manager?.removeUpdates(listener) }
}.conflate()

/**
 * Разовое определение места — для запуска и кнопки «где я».
 *
 * play-services-location не используется: он тянет Google Play Services, а
 * APK должен ставиться на любой телефон.
 */
suspend fun getLocationOnce(context: Context): Location? {
    if (!hasLocationPermission(context)) return null
    val manager = ContextCompat.getSystemService(context, LocationManager::class.java)
        ?: return null

    val provider = when {
        manager.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
        manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
        else -> return lastKnown(manager)
    }

    // Спутники в помещении могут не найтись никогда: requestSingleUpdate на
    // Android 8–10 ждал бы вечно, держа GPS включённым. Через таймаут берём
    // последнее известное место — для поиска зарядки его точности хватает.
    return withTimeoutOrNull(LOCATION_TIMEOUT_MS) { requestFix(manager, provider, context) }
        ?: lastKnown(manager)
}

private const val LOCATION_TIMEOUT_MS = 15_000L

// Разрешение могут отозвать между проверкой и запросом — тогда SecurityException.
private suspend fun requestFix(manager: LocationManager, provider: String, context: Context): Location? = try {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        suspendCancellableCoroutine { cont ->
            val signal = android.os.CancellationSignal()
            cont.invokeOnCancellation { signal.cancel() }
            manager.getCurrentLocation(
                provider,
                signal,
                context.mainExecutor,
            ) { location -> cont.resume(location ?: lastKnown(manager)) }
        }
    } else {
        suspendCancellableCoroutine { cont ->
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    manager.removeUpdates(this)
                    if (cont.isActive) cont.resume(location)
                }

                // На API 26–28 эти методы абстрактные: без переопределения
                // приложение падает при выключении провайдера во время запроса.
                override fun onProviderDisabled(provider: String) = Unit
                override fun onProviderEnabled(provider: String) = Unit

                @Deprecated("Требуется на API < 29")
                override fun onStatusChanged(p: String?, s: Int, e: android.os.Bundle?) = Unit
            }
            cont.invokeOnCancellation { manager.removeUpdates(listener) }
            @Suppress("DEPRECATION")
            manager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
        }
    }
} catch (_: SecurityException) {
    null
}

private fun lastKnown(manager: LocationManager): Location? = try {
    listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        .mapNotNull { manager.getLastKnownLocation(it) }
        .maxByOrNull { it.time }
} catch (_: SecurityException) {
    null
}

/**
 * Последнее известное место без включения GPS — мгновенно. Нужно при запуске:
 * карта сразу встаёт над человеком, а свежая точка уточняет её позже.
 */
fun lastKnownLocation(context: Context): Location? {
    if (!hasLocationPermission(context)) return null
    val manager = ContextCompat.getSystemService(context, LocationManager::class.java)
        ?: return null
    return lastKnown(manager)
}

fun hasLocationPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
