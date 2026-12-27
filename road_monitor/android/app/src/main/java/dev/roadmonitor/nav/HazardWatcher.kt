package dev.roadmonitor.nav

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Finds the confirmed pothole the rider is about to reach. Pure. */
object HazardWatcher {
    const val LEAD_S = 5f
    const val MIN_LEAD_M = 20f
    const val MAX_LEAD_M = 60f
    const val LANE_M = 8.0          // to either side of the course: GPS error, not the road's width
    const val SAME_WAY_DEG = 45f
    const val MIN_SPEED = 1.5f
    const val DELAY_S = 0.7f        // from the fix to the warning on the display

    /** Metres to it (in steps of 5), or null. */
    fun ahead(fix: Fix, spots: List<Spot>): Int? {
        val course = fix.course ?: return null
        if (fix.speed < MIN_SPEED || fix.accuracyM > HitPlacer.MAX_ACCURACY_M) return null
        val rad = course * PI / 180
        val lead = (fix.speed * LEAD_S).coerceIn(MIN_LEAD_M, MAX_LEAD_M)
        return spots.asSequence()
            .filter { it.confirmed && (it.course == null || Geo.angle(it.course, course) <= SAME_WAY_DEG) }
            .mapNotNull { s ->
                val n = Geo.north(fix.lat, s.lat)
                val e = Geo.east(fix.lat, fix.lon, s.lon)
                val along = n * cos(rad) + e * sin(rad) - fix.speed * DELAY_S
                val across = abs(e * cos(rad) - n * sin(rad))
                along.takeIf { it > 0 && it <= lead && across <= LANE_M }
            }
            .minOrNull()
            ?.let { ((it + 2.5) / 5).toInt() * 5 }
    }
}