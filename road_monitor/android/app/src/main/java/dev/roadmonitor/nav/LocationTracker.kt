package dev.roadmonitor.nav

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat

/** GPS once a second while the pothole map is on. Uses the phone's own GPS, no Google service. */
class LocationTracker(private val context: Context, private val onFix: (Fix) -> Unit) {
    companion object {
        private const val TAG = "RoadNav"

        fun allowed(context: Context) = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }

    private val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val courses = CourseSource()
    private var running = false

    private val listener = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            val timeMs = l.elapsedRealtimeNanos / 1_000_000
            onFix(
                Fix(
                    timeMs = timeMs,
                    lat = l.latitude,
                    lon = l.longitude,
                    accuracyM = if (l.hasAccuracy()) l.accuracy else 99f,
                    speed = if (l.hasSpeed()) l.speed else 0f,
                    course = courses.course(
                        timeMs, l.latitude, l.longitude,
                        if (l.hasBearing()) l.bearing else null,
                        if (l.hasBearingAccuracy()) l.bearingAccuracyDegrees else null
                    )
                )
            )
        }

        override fun onProviderDisabled(provider: String) = setGps("Location is off in the phone's settings")
        override fun onProviderEnabled(provider: String) = setGps("Waiting for GPS")
    }

    @SuppressLint("MissingPermission")      // checked by allowed()
    fun start() {
        if (running) return
        if (!allowed(context)) {
            setGps("No permission for precise location")
            return
        }
        try {
            manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, listener, Looper.getMainLooper())
            running = true
            setGps(
                if (manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) "Waiting for GPS"
                else "Location is off in the phone's settings"
            )
        } catch (t: Throwable) {
            Log.e(TAG, "GPS start failed", t)
            setGps("GPS not available")
        }
    }

    fun stop() {
        if (running) manager.removeUpdates(listener)
        running = false
        setGps("Off")
    }

    private fun setGps(text: String) = NavRepository.updateRoad { it.copy(gps = text) }
}