package org.example.patchwork.shell.discovery

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

// The web app's limits: a fix up to five minutes old, or a new one within fifteen seconds.
private const val RECENT_NANOS = 300_000_000_000L
private const val TIMEOUT_MILLIS = 15_000L

/** One approximate position from the phone's own providers, rounded before anything else sees it. */
@SuppressLint("MissingPermission") // The caller asks first; a refusal is also caught below.
internal suspend fun approximatePosition(context: Context): GeoPoint {
    val manager = context.getSystemService(LocationManager::class.java)
    if (!manager.isLocationEnabled) throw LocationFailure(LocationProblem.OFF)
    fun failure(problem: LocationProblem) = LocationFailure(
        if (Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0) LocationProblem.AIRPLANE
        else problem)
    // Before Android 12, approximate permission can use the network provider only.
    val providers = if (Build.VERSION.SDK_INT >= 31)
        listOf(LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
        else listOf(LocationManager.NETWORK_PROVIDER)
    try {
        val provider = providers.firstOrNull { it in manager.allProviders && manager.isProviderEnabled(it) }
            ?: throw failure(LocationProblem.UNAVAILABLE)
        val location = manager.getLastKnownLocation(provider)
            ?.takeIf { SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos < RECENT_NANOS }
            ?: withTimeoutOrNull(TIMEOUT_MILLIS) { nextLocation(manager, provider) }
            ?: throw failure(LocationProblem.TIMEOUT)
        return GeoPoint.coarse(location.latitude, location.longitude)
    } catch (_: SecurityException) {
        throw LocationFailure(LocationProblem.DENIED)
    }
}

@SuppressLint("MissingPermission")
private suspend fun nextLocation(manager: LocationManager, provider: String): Location =
    suspendCancellableCoroutine { continuation ->
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                manager.removeUpdates(this)
                if (continuation.isActive) continuation.resume(location)
            }
            // Android 10 has no default for these and calls them.
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = Unit
        }
        continuation.invokeOnCancellation { manager.removeUpdates(listener) }
        manager.requestLocationUpdates(provider, 0L, 0f, listener, Looper.getMainLooper())
    }
