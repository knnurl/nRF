package dev.roadmonitor.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HitPlacerTest {
    private val lat0 = 51.5
    private val lon0 = -0.1

    /** Riding north at [v] m/s from lat0 at t = 0. */
    private fun fix(t: Long, v: Double = 5.0, acc: Float = 4f) =
        Fix(t, lat0 + v * t / 1000 / 111_195.0, lon0, acc, v.toFloat(), 0f)

    private fun hit(kind: HitKind = HitKind.POTHOLE, age: Long = 100) = RoadHit(kind, 0, age, 3f)

    private fun metres(p: PlacedHit) = Geo.north(lat0, p.lat)

    @Test
    fun placesBetweenTheFixesOnceTheNextOneArrives() {
        val p = HitPlacer()
        p.onFix(fix(10_000))
        assertTrue(p.onHit(hit(age = 100), 10_500).isEmpty())
        val placed = p.onFix(fix(11_000))
        assertEquals(1, placed.size)
        assertEquals(5 * 10.4, metres(placed[0]), 0.05)
    }

    @Test
    fun placesHitsQueuedWhileDisconnected() {
        val p = HitPlacer()
        for (t in 0..60) p.onFix(fix(t * 1000L))
        val placed = p.onHit(hit(age = 40_000), 60_200)
        assertEquals(5 * 20.2, metres(placed.single()), 0.05)
    }

    @Test
    fun buttonIsPressedAfterTheImpact() {
        val p = HitPlacer()
        for (t in 0..10) p.onFix(fix(t * 1000L))
        assertEquals(5 * 8.0, metres(p.onHit(hit(HitKind.BUTTON, age = 500), 9_500).single()), 0.05)
    }

    @Test
    fun rejectsWhatIsNotAPotholeOnARide() {
        val p = HitPlacer()
        for (t in 0..10) p.onFix(fix(t * 1000L, v = 0.4))
        assertTrue(p.onHit(hit(), 9_500).isEmpty())                         // board handled, not ridden
        assertEquals(1, p.notRiding)
        assertEquals(1, p.onHit(hit(HitKind.BUTTON), 9_500).size)            // the rider's word counts
        assertTrue(p.onHit(hit(HitKind.LANDING), 9_500).isEmpty())
    }

    @Test
    fun rejectsHitsWithoutAGoodPosition() {
        val p = HitPlacer()
        assertTrue(p.onHit(hit(), 1_000).isEmpty())
        assertTrue(p.onFix(fix(2_000)).isEmpty())                            // nothing before the hit
        assertEquals(1, p.withoutPosition)
        p.onFix(fix(20_000))
        assertTrue(p.onHit(hit(), 10_000).isEmpty())                         // tunnel: 18 s gap
        assertEquals(2, p.withoutPosition)
        p.onFix(fix(21_000, acc = 60f))
        assertTrue(p.onHit(hit(), 20_600).isEmpty())
        assertEquals(3, p.withoutPosition)
    }
}