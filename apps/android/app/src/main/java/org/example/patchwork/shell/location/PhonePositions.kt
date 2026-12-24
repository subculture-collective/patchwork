package org.example.patchwork.shell.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Build
import android.os.Looper
import androidx.core.location.LocationListenerCompat

/**
 * How often the phone looks. More often than [SEND_MILLIS], so that a good position is at hand when the next one is
 * due. The satellite receiver runs all the time at either rate.
 */
private const val LOOK_EVERY_MILLIS = 2000L

/** The phone's own location providers. It never asks them for the last position they knew. */
class PhonePositions(private val context: Context) : PositionSource {
    private fun may(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    override fun allowed() = when {
        may(Manifest.permission.ACCESS_FINE_LOCATION) -> Precision.EXACT
        may(Manifest.permission.ACCESS_COARSE_LOCATION) -> Precision.APPROXIMATE
        else -> Precision.NONE
    }

    @SuppressLint("MissingPermission") // [PositionSharing] checks first; a refusal is also caught below.
    override fun listen(found: (Position) -> Unit, off: () -> Unit): (() -> Unit)? {
        val manager = context.getSystemService(LocationManager::class.java)
        fun on(provider: String) = provider in manager.allProviders && manager.isProviderEnabled(provider)
        val fused = if (Build.VERSION.SDK_INT >= 31) listOf(LocationManager.FUSED_PROVIDER).filter(::on) else emptyList()
        // Indoors the satellites may give nothing, so both are asked where the phone does not combine them.
        val providers = fused.ifEmpty { listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).filter(::on) }
        if (!manager.isLocationEnabled || providers.isEmpty()) return null
        val listener = object : LocationListenerCompat {
            override fun onLocationChanged(location: Location) = found(Position(location.latitude, location.longitude,
                if (location.hasAccuracy()) location.accuracy else null, location.elapsedRealtimeNanos / 1_000_000, location.time))
            override fun onProviderDisabled(provider: String) { if (providers.none(::on)) off() }
        }
        try {
            for (provider in providers) {
                if (Build.VERSION.SDK_INT >= 31) manager.requestLocationUpdates(provider,
                    LocationRequest.Builder(LOOK_EVERY_MILLIS).setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
                        // The phone itself stops after a session's longest time, whatever happens to the app.
                        .setDurationMillis(SESSION_MILLIS).build(), context.mainExecutor, listener)
                else manager.requestLocationUpdates(provider, LOOK_EVERY_MILLIS, 0f, listener, Looper.getMainLooper())
            }
        } catch (_: SecurityException) {
            manager.removeUpdates(listener)
            return null
        }
        return { manager.removeUpdates(listener) }
    }
}
