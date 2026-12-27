package dev.roadmonitor.nav

import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The whole chain on simulated rides: hits with GPS errors -> map -> warnings, against
 * the true pothole places. The route goes 600 m north-east, then 400 m east; 5 m between
 * the two directions of travel.
 */
class RideSimulationTest {
    private val lat0 = 51.5
    private val lon0 = -0.1
    private val length = 1000.0
    private val day = 86_400_000L

    /** Position (m north, m east) and course [s] metres along the route; [back] = the other way. */
    private fun at(s: Double, back: Boolean): Triple<Double, Double, Float> {
        val d = if (back) length - s else s
        val c = if (d < 600) 45.0 else 90.0
        val n = if (d < 600) d * cos(PI / 4) else 600 * cos(PI / 4)
        val e = if (d < 600) d * sin(PI / 4) else 600 * sin(PI / 4) + (d - 600)
        val r = (c + if (back) 180 else 0) * PI / 180
        return Triple(n + 2.5 * sin(r), e - 2.5 * cos(r), ((c + if (back) 180 else 0) % 360).toFloat())  // keeps left
    }

    private fun lat(n: Double) = lat0 + n / 111_195.0
    private fun lon(e: Double) = lon0 + e / (111_195.0 * cos(lat0 * PI / 180))

    private class Warning(val along: Double, val metres: Int)

    /** One ride; potholes at [holes] metres along it. Returns the warnings the board was sent. */
    private fun ride(map: PotholeMap, seed: Long, startMs: Long, holes: List<Double>, back: Boolean = false): List<Warning> {
        val rnd = Random(seed)
        val v = 5.0 + rnd.nextDouble() * 2
        val biasN = rnd.nextGaussian() * 2                         // slow GPS error, new each ride
        val biasE = rnd.nextGaussian() * 2
        val placer = HitPlacer()
        val warnings = ArrayList<Warning>()
        var next = 0
        val seconds = (length / v).toInt()
        for (t in 0..seconds) {
            val now = t * 1000L
            while (next < holes.size && holes[next] / v * 1000 <= now) {   // reaches the phone 60 ms later
                val hitMs = (holes[next] / v * 1000).toLong()
                val placed = placer.onHit(RoadHit(HitKind.POTHOLE, next, 100, 3f), hitMs + 100)
                placed.forEach { map.add(it, startMs + now) }
                next++
            }
            val (n, e, c) = at(t * v, back)
            val fix = Fix(
                now, lat(n + biasN + rnd.nextGaussian()), lon(e + biasE + rnd.nextGaussian()), 4f, v.toFloat(),
                ((c + rnd.nextGaussian() * 4 + 360) % 360).toFloat()
            )
            placer.onFix(fix).forEach { map.add(it, startMs + now) }
            HazardWatcher.ahead(fix, map.spots)?.let { warnings += Warning(t * v, it) }
        }
        return warnings
    }

    @Test
    fun threeRidesMakeTheMapAndTheNextIsWarned() {
        val holes = listOf(150.0, 420.0, 700.0, 940.0)
        val otherSide = listOf(300.0)                             // beside the hole at 700 m
        val runs = 200
        var confirmed = 0
        var duplicates = 0
        var farOff = 0
        var warnedInTime = 0
        var falseWarnings = 0
        var wrongWay = 0
        for (seed in 0L until runs) {
            val map = PotholeMap()
            assertEquals(0, ride(map, seed * 10, 0, holes).size)   // nothing is known on the first ride
            ride(map, seed * 10 + 1, day, holes)
            ride(map, seed * 10 + 2, day * 2, otherSide, back = true)
            ride(map, seed * 10 + 3, day * 3, holes)

            for (h in holes) {
                val (n, e, _) = at(h, false)
                val near = map.spots.filter {
                    Geo.angle(it.course!!, at(h, false).third) < 90 && Geo.distance(lat(n), lon(e), it.lat, it.lon) < 25
                }
                if (near.any { it.confirmed }) confirmed++
                duplicates += near.size - 1
                if (near.minOf { Geo.distance(lat(n), lon(e), it.lat, it.lon) } > 6) farOff++
            }
            val warned = ride(map, seed * 10 + 4, day * 4, emptyList())
            for (h in holes) {
                if (warned.any { h - it.along in 12.0..45.0 }) warnedInTime++
            }
            falseWarnings += warned.count { w -> holes.none { it - w.along in -10.0..60.0 } }
            // riding back, only that side's own potholes may warn, and none is confirmed
            wrongWay += ride(PotholeMap(map.spots), seed * 10 + 5, day * 5, emptyList(), back = true).size
        }
        val n = runs * holes.size
        println("of $n potholes: confirmed $confirmed, over 6 m off $farOff, duplicates $duplicates, " +
            "warned 12-45 m ahead $warnedInTime; false warnings $falseWarnings, wrong direction $wrongWay")
        assertTrue("confirmed $confirmed of $n", confirmed >= 0.99 * n)
        assertTrue("$duplicates duplicates", duplicates <= 0.03 * n)
        assertTrue("$farOff far off", farOff <= 0.02 * n)
        assertTrue("warned for $warnedInTime of $n", warnedInTime >= 0.97 * n)
        assertEquals(0, falseWarnings)
        assertEquals(0, wrongWay)
    }
}
