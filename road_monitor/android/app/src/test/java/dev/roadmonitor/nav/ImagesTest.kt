package dev.roadmonitor.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImagesTest {

    @Test
    fun whiteAndGreyShapeOnTransparentKeepsWhiteBrightAndGreyMidRange() {
        // 40x40 transparent background; left half of a 20x20 square is white, right half is mid-grey
        val w = 40
        val h = 40
        val pixels = IntArray(w * h) { 0x00000000 }
        for (y in 10 until 30) {
            for (x in 10 until 20) {
                pixels[y * w + x] = 0xFFFFFFFF.toInt()
            }
            for (x in 20 until 30) {
                pixels[y * w + x] = 0xFF808080.toInt()
            }
        }

        val mask = Images.toAlphaMask(ArgbImage(w, h, pixels))
        assertEquals(80, mask.w)
        assertEquals(80, mask.h)
        // Left half (white) -> ~255
        assertTrue("White part should be >= 250, got ${mask.getUnsigned(20, 40)}", mask.getUnsigned(20, 40) >= 250)
        // Right half (grey 0x80 = 128) -> roughly mid-range
        val grey = mask.getUnsigned(60, 40)
        assertTrue("Grey part should be mid-range (100..160), got $grey", grey in 100..160)
    }

    @Test
    fun blackArrowOnTransparentProducesNear255() {
        val w = 20
        val h = 20
        val pixels = IntArray(w * h) { 0x00000000 }
        for (y in 5 until 15) {
            for (x in 5 until 15) {
                pixels[y * w + x] = 0xFF000000.toInt()
            }
        }

        val mask = Images.toAlphaMask(ArgbImage(w, h, pixels))
        assertEquals(80, mask.w)
        assertEquals(80, mask.h)
        assertTrue(mask.getUnsigned(40, 40) >= 250)
        assertTrue(mask.getUnsigned(0, 0) >= 250)
    }

    @Test
    fun opaqueLightBackgroundInvertsLuminance() {
        val w = 40
        val h = 40
        val pixels = IntArray(w * h) { 0xFFFFFFFF.toInt() }
        for (y in 10 until 30) {
            for (x in 18 until 22) {
                pixels[y * w + x] = 0xFF000000.toInt()
            }
        }

        val mask = Images.toAlphaMask(ArgbImage(w, h, pixels))
        assertEquals(80, mask.w)
        assertEquals(80, mask.h)
        assertTrue(mask.getUnsigned(40, 40) > 200)
        assertEquals(0, mask.getUnsigned(0, 40))
        assertEquals(0, mask.getUnsigned(79, 40))
    }

    @Test
    fun preservesAspectRatioAndCentres() {
        val w = 40
        val h = 40
        val pixels = IntArray(w * h) { 0x00000000 }
        for (y in 15 until 25) {
            for (x in 10 until 30) {
                pixels[y * w + x] = 0xFFFFFFFF.toInt()
            }
        }

        val mask = Images.toAlphaMask(ArgbImage(w, h, pixels))
        assertEquals(80, mask.w)
        assertEquals(80, mask.h)
        assertEquals(0, mask.getUnsigned(40, 10))
        assertEquals(0, mask.getUnsigned(40, 70))
        assertTrue(mask.getUnsigned(40, 40) > 200)
        assertTrue(mask.getUnsigned(5, 40) > 200)
        assertTrue(mask.getUnsigned(74, 40) > 200)
    }

    @Test
    fun shrinkingUsesAreaAverageAndOutputs80x80() {
        val w = 160
        val h = 160
        val pixels = IntArray(w * h) { 0x00000000 }
        for (y in 40 until 120) {
            for (x in 0 until 160) {
                pixels[y * w + x] = 0xFFFFFFFF.toInt()
            }
        }

        val mask = Images.toAlphaMask(ArgbImage(w, h, pixels))
        assertEquals(80, mask.w)
        assertEquals(80, mask.h)
        assertEquals(0, mask.getUnsigned(40, 10))
        assertEquals(255, mask.getUnsigned(40, 40))
        assertEquals(0, mask.getUnsigned(40, 70))
    }

    @Test
    fun emptyOrNullInputGivesAllZeros() {
        val fromNull = Images.toAlphaMask(null)
        assertEquals(80, fromNull.w)
        assertEquals(80, fromNull.h)
        assertTrue(fromNull.alpha.all { it == 0.toByte() })

        val transparent = ArgbImage(16, 16, IntArray(16 * 16) { 0x00000000 })
        val fromTransparent = Images.toAlphaMask(transparent)
        assertEquals(80, fromTransparent.w)
        assertEquals(80, fromTransparent.h)
        assertTrue(fromTransparent.alpha.all { it == 0.toByte() })
    }
}
