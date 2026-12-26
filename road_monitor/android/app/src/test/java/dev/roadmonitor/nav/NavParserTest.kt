package dev.roadmonitor.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class NavParserTest {

    @Test
    fun parsesNavigationCategoryNotification() {
        val icon = ArgbImage(2, 2, intArrayOf(0, -1, -1, 0))
        val snapshot = NavSnapshot(
            title = "120 m",
            text = "Turn left onto Atatürk Cd.",
            subText = "12 min · 3.4 km",
            bigText = "Fallback big text",
            category = "navigation",
            isOngoing = true,
            flags = 0x2,
            largeIcon = icon
        )

        val result = NavParser.parse(snapshot)
        assertNotNull(result)
        assertEquals("120 m", result!!.distance)
        assertEquals("Turn left onto Atatürk Cd.", result.instruction)
        assertEquals("12 min · 3.4 km", result.eta)
        assertEquals(icon, result.arrow)
    }

    @Test
    fun fallsBackToBigTextWhenTextMissing() {
        val icon = ArgbImage(1, 1, intArrayOf(-1))
        val snapshot = NavSnapshot(
            title = "50 m",
            text = "   ",
            subText = "5 min",
            bigText = "Take the 2nd exit",
            category = "navigation",
            isOngoing = true,
            flags = 0x2,
            largeIcon = icon
        )

        val result = NavParser.parse(snapshot)
        assertNotNull(result)
        assertEquals("50 m", result!!.distance)
        assertEquals("Take the 2nd exit", result.instruction)
        assertEquals("5 min", result.eta)
        assertEquals(icon, result.arrow)
    }

    @Test
    fun ignoresNonNavigationNotification() {
        val snapshot = NavSnapshot(
            title = "Review this place",
            text = "How was Coffee Shop?",
            subText = null,
            bigText = null,
            category = "recommendation",
            isOngoing = false,
            flags = 0,
            largeIcon = null
        )

        assertNull(NavParser.parse(snapshot))
    }

    @Test
    fun ignoresStartingNavigationPlaceholder() {
        // As captured: Maps' first post of a route, before the instruction is known
        val snapshot = NavSnapshot(
            title = "Starting navigation…",
            text = null,
            subText = null,
            bigText = null,
            category = "navigation",
            isOngoing = true,
            flags = 0x2,
            largeIcon = null
        )

        assertNull(NavParser.parse(snapshot))
    }

    @Test
    fun ignoresInstructionWithoutArrow() {
        val snapshot = NavSnapshot(
            title = "300 m",
            text = "Continue straight",
            subText = null,
            bigText = null,
            category = "navigation",
            isOngoing = true,
            flags = 0x2,
            largeIcon = null
        )

        assertNull(NavParser.parse(snapshot))
    }

    @Test
    fun ignoresOngoingNotificationOutsideNavigationCategory() {
        val snapshot = NavSnapshot(
            title = "Sharing location",
            text = "Your location is shared",
            subText = null,
            bigText = null,
            category = null,
            isOngoing = true,
            flags = 0x2,
            largeIcon = ArgbImage(1, 1, intArrayOf(-1))
        )

        assertNull(NavParser.parse(snapshot))
    }

    @Test
    fun ignoresArrowWithoutText() {
        val snapshot = NavSnapshot(
            title = "0 m",
            text = "",
            subText = null,
            bigText = "  ",
            category = "navigation",
            isOngoing = true,
            flags = 0x2,
            largeIcon = ArgbImage(1, 1, intArrayOf(-1))
        )

        assertNull(NavParser.parse(snapshot))
    }
}
