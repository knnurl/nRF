package dev.roadmonitor.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PotholeMapTest {
    private val lat0 = 51.5
    private val lon0 = -0.1
    private val hour = 3_600_000L

    private fun hit(north: Double = 0.0, course: Float? = 0f, kind: HitKind = HitKind.POTHOLE, g: Float = 3f, acc: Float = 4f) =
        PlacedHit(kind, lat0 + north / 111_195.0, lon0, acc, course, g)

    @Test
    fun aSecondPassConfirms() {
        val m = PotholeMap()
        assertFalse(m.add(hit(), 0).confirmed)
        assertFalse(m.add(hit(1.0), 5_000).confirmed)          // the same pass (rear wheel, a second lap round the hole)
        val s = m.add(hit(6.0, g = 4f), hour)
        assertTrue(s.confirmed)
        assertEquals(2, s.passes)
        assertEquals(4f, s.peakG)
        assertEquals(1, m.spots.size)
    }

    @Test
    fun aButtonPressConfirmsButDoesNotMoveIt() {
        val m = PotholeMap()
        m.add(hit(), 0)
        val s = m.add(hit(7.0, kind = HitKind.BUTTON, g = 0f), 1_000)
        assertTrue(s.confirmed)
        assertEquals(1, s.passes)
        assertEquals(lat0, s.lat, 1e-9)
        assertEquals(3f, s.peakG)
    }

    @Test
    fun farApartOrTheOtherWayIsAnotherPothole() {
        val m = PotholeMap()
        m.add(hit(), 0)
        m.add(hit(12.0), hour)
        m.add(hit(1.0, course = 180f), 2 * hour)
        assertEquals(3, m.spots.size)
        m.add(hit(12.0, course = 20f), 3 * hour)
        assertEquals(3, m.spots.size)
    }

    @Test
    fun textRoundTripSurvivesABadLine() {
        val m = PotholeMap()
        m.add(hit(), 1_000)
        m.add(hit(50.0, course = null), hour)
        m.markReported(1, 2 * hour)
        val text = m.toText()
        val back = PotholeMap.parse(text)
        assertEquals(2, back.size)
        assertEquals(m.spots[0].copy(lat = back[0].lat, lon = back[0].lon), back[0])
        assertEquals(m.spots[0].lat, back[0].lat, 1e-6)
        assertEquals(null, back[1].course)
        assertEquals(1, PotholeMap.parse(text.replaceFirst("\t0\t", "\tx\t").replaceFirst("\n1\t", "\nbroken\t")).size)
        assertEquals(0, PotholeMap.parse("").size)
        assertEquals(3, PotholeMap(back).add(hit(200.0), hour).id)
    }
}