package dev.roadmonitor.nav

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot

/** One GPS fix. [timeMs] is the phone's uptime clock, as for hits. [course]: degrees from north. */
data class Fix(
    val timeMs: Long,
    val lat: Double,
    val lon: Double,
    val accuracyM: Float,
    val speed: Float,
    val course: Float?
)

/** Flat-earth geometry: exact to centimetres over the few hundred metres used here. */
object Geo {
    private const val M_PER_DEG = 111_195.0

    fun north(fromLat: Double, toLat: Double): Double = (toLat - fromLat) * M_PER_DEG

    fun east(atLat: Double, fromLon: Double, toLon: Double): Double =
        (toLon - fromLon) * M_PER_DEG * cos(atLat * PI / 180)

    fun distance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double =
        hypot(north(lat1, lat2), east(lat1, lon1, lon2))

    fun bearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val deg = atan2(east(lat1, lon1, lon2), north(lat1, lat2)) * 180 / PI
        return ((deg + 360) % 360).toFloat()
    }

    /** Smallest angle between two courses, 0..180. */
    fun angle(a: Float, b: Float): Float {
        val d = abs(a - b) % 360
        return if (d > 180) 360 - d else d
    }

    fun compass(course: Float): String =
        listOf("north", "north-east", "east", "south-east", "south", "south-west", "west", "north-west")[
            ((course + 22.5f) / 45f).toInt() % 8
        ]
}
/**
 * The direction of travel: the GPS's own when it is sure enough of it, otherwise from the
 * last seconds of movement; null while (nearly) standing still. Pure.
 */
class CourseSource {
    private companion object {
        const val MAX_ERROR_DEG = 20f
        const val WINDOW_MS = 5_000L
        const val MIN_MOVE_M = 8.0          // well above the jitter between fixes
    }

    private class Point(val timeMs: Long, val lat: Double, val lon: Double)

    private val recent = ArrayDeque<Point>()

    fun course(timeMs: Long, lat: Double, lon: Double, gpsCourse: Float?, gpsErrorDeg: Float?): Float? {
        while (recent.isNotEmpty() && timeMs - recent.first().timeMs > WINDOW_MS) recent.removeFirst()
        val from = recent.firstOrNull { Geo.distance(it.lat, it.lon, lat, lon) >= MIN_MOVE_M }
        recent.addLast(Point(timeMs, lat, lon))
        if (gpsCourse != null && (gpsErrorDeg == null || gpsErrorDeg <= MAX_ERROR_DEG)) return gpsCourse
        return from?.let { Geo.bearing(it.lat, it.lon, lat, lon) }
    }
}
