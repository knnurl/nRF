package dev.roadmonitor.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CourseSourceTest {
    private fun ride(c: CourseSource, gps: Float?, error: Float?, metresPerS: Double): Float? {
        var last: Float? = null
        for (t in 0..6) {                                        // due east
            last = c.course(t * 1000L, 51.5, -0.1 + t * metresPerS / 69_220.0, gps, error)
        }
        return last
    }

    @Test
    fun trustsASureGps() {
        assertEquals(80f, ride(CourseSource(), 80f, 5f, 5.0))
        assertEquals(80f, ride(CourseSource(), 80f, null, 5.0))
    }

    @Test
    fun usesTheMovementWhenTheGpsIsUnsureOrSilent() {
        assertEquals(90f, ride(CourseSource(), 0f, 30f, 5.0)!!, 1f)
        assertEquals(90f, ride(CourseSource(), null, null, 5.0)!!, 1f)
    }

    @Test
    fun hasNoCourseWhenStandingStill() {
        assertNull(ride(CourseSource(), 0f, 180f, 0.3))
    }
}
