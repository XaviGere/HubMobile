package com.modularhub.app.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

data class LocationFix(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float?,
)

interface LocationProvider {
    fun hasLocationPermission(): Boolean
    fun getLocation(timeoutMillis: Long): LocationFix?
}

interface LocationPermissionGateway {
    fun requestLocationPermission(): Boolean
}

class AndroidLocationProvider(context: Context) : LocationProvider {
    private val appContext = context.applicationContext

    override fun hasLocationPermission(): Boolean {
        val fine = appContext.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = appContext.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
        return fine == PackageManager.PERMISSION_GRANTED || coarse == PackageManager.PERMISSION_GRANTED
    }

    override fun getLocation(timeoutMillis: Long): LocationFix? {
        if (!hasLocationPermission()) return null
        val manager = appContext.getSystemService(LocationManager::class.java) ?: return null
        recentLastKnownLocation(manager)?.let { return it.toLocationFix() }

        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .filter { provider ->
                try {
                    manager.isProviderEnabled(provider)
                } catch (_: Exception) {
                    false
                }
            }
        if (providers.isEmpty()) return null

        val mainHandler = Handler(Looper.getMainLooper())
        val latch = CountDownLatch(1)
        val firstLocation = AtomicReference<Location?>()
        val requestedProviders = AtomicInteger(0)
        val listener = LocationListener { location ->
            if (firstLocation.compareAndSet(null, location)) {
                latch.countDown()
            }
        }

        mainHandler.post {
            for (provider in providers) {
                try {
                    @Suppress("DEPRECATION")
                    manager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                    requestedProviders.incrementAndGet()
                } catch (_: SecurityException) {
                    // Si el permiso desaparece entre la verificación y el pedido, no hay ubicación disponible.
                } catch (_: IllegalArgumentException) {
                    // Proveedor no disponible en este dispositivo.
                }
            }
        }

        latch.await(timeoutMillis, TimeUnit.MILLISECONDS)
        mainHandler.post {
            try {
                manager.removeUpdates(listener)
            } catch (_: SecurityException) {
                // La remoción falla sólo si el permiso fue revocado durante la espera.
            }
        }
        if (requestedProviders.get() == 0) return null
        return firstLocation.get()?.toLocationFix()
    }

    private fun recentLastKnownLocation(manager: LocationManager): Location? {
        val candidates = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .mapNotNull { provider ->
                try {
                    manager.getLastKnownLocation(provider)
                } catch (_: SecurityException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
        val now = System.currentTimeMillis()
        return candidates
            .filter { it.isRecent(now) }
            .maxWithOrNull(compareBy<Location> { it.time }.thenBy { it.accuracy })
    }

    private fun Location.isRecent(nowMillis: Long): Boolean {
        if (time <= 0L) return false
        val age = nowMillis - time
        return age in -RECENT_FUTURE_TOLERANCE_MS..RECENT_LOCATION_MAX_AGE_MS
    }

    private fun Location.toLocationFix(): LocationFix {
        return LocationFix(
            latitude = latitude,
            longitude = longitude,
            accuracyMeters = if (hasAccuracy()) accuracy else null,
        )
    }

    private companion object {
        const val RECENT_LOCATION_MAX_AGE_MS = 120_000L
        const val RECENT_FUTURE_TOLERANCE_MS = 10_000L
    }
}
