package dev.roadmonitor.nav

import java.net.URI
import java.net.URLDecoder
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PotholeExportTest {
    private val spot = Spot(7, 51.50335, -0.12768, 4f, 47f, 3, 1, 3.44f, 1_767_100_000_000, 1_768_100_000_000)

    @Test
    fun reportOpensTheFormAtThePlaceWithTheFacts() {
        val url = PotholeExport.reportUrl(spot)
        val query = URI(url).rawQuery.split("&").associate {
            it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), "UTF-8")
        }
        assertTrue(url.startsWith("https://www.fixmystreet.com/report/new?"))
        assertEquals("51.503350", query["latitude"])
        assertEquals("-0.127680", query["longitude"])
        assertEquals("Pothole", query["title"])
        val d = query.getValue("detail")
        assertTrue(d, "travelling north-east" in d && "3 separate passes" in d && "3.4 g" in d && "marked it" in d)
    }

    @Test
    fun singleHitClaimsNoMoreThanItHas() {
        val d = PotholeExport.describe(spot.copy(passes = 1, marks = 0, course = null, lastMs = spot.firstMs))
        assertTrue(d, "one pass on" in d)
        assertFalse(d, "travelling" in d || "marked" in d)
        assertFalse("jolt" in PotholeExport.describe(spot.copy(passes = 0)))
    }

    @Test
    fun filesUsePointsInAnyPhoneLanguage() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))       // decimal comma
            val g = PotholeExport.geoJson(listOf(spot, spot.copy(id = 8, course = null)))
            assertTrue(g, "[-0.127680,51.503350]" in g && "\"peak_g\":3.4" in g && "\"travelling\":null" in g)
            assertTrue("-0.127680,51.503350" in PotholeExport.kml(listOf(spot)))
            assertTrue("51.5033500" in PotholeMap(listOf(spot)).toText())
        } finally {
            Locale.setDefault(before)
        }
    }
}