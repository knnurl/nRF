package dev.roadmonitor.nav

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The byte vectors are the ones in road_monitor/tests/nav_test.c. */
class RoadProtocolTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun decodesState() {
        assertEquals(
            RoadState(realModel = true, stopped = false, headingLocked = true, className = "gravel", potholes = 0x1234),
            RoadProtocol.decode(bytes(0x81, 0x05, 2, 0x34, 0x12))
        )
        val desk = RoadProtocol.decode(bytes(0x81, 0x02, 3, 0, 0)) as RoadState
        assertEquals("still", desk.className)
        assertEquals(false, desk.realModel)
        assertNull((RoadProtocol.decode(bytes(0x81, 0, 0xFF, 0, 0)) as RoadState).className)
        assertNull((RoadProtocol.decode(bytes(0x81, 1, 3, 0, 0)) as RoadState).className)   // only 3 road classes
    }

    @Test
    fun decodesHit() {
        assertEquals(
            RoadHit(HitKind.LANDING, 0x0102, 0x00020300L, 3.45f),
            RoadProtocol.decode(bytes(0x82, 2, 0x02, 0x01, 0x00, 0x03, 0x02, 0x00, 0x59, 0x01))
        )
    }

    @Test
    fun ignoresUnknownAndCutMessages() {
        assertNull(RoadProtocol.decode(bytes()))
        assertNull(RoadProtocol.decode(bytes(0x81, 1, 1)))
        assertNull(RoadProtocol.decode(bytes(0x82, 9, 0, 0, 0, 0, 0, 0, 0, 0)))
        assertNull(RoadProtocol.decode(bytes(0x83, 0, 0, 0, 0)))
    }

    @Test
    fun encodesHazard() {
        assertArrayEquals(bytes(0x04, 0x2C, 0x01), RoadProtocol.encodeHazard(300))
        assertArrayEquals(bytes(0x04, 0xFF, 0xFF), RoadProtocol.encodeHazard(null))
    }
}