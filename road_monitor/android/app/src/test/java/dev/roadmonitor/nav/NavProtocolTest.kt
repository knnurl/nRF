package dev.roadmonitor.nav

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NavProtocolTest {

    @Test
    fun distanceMapsNbspAndNarrowNbspToSpace() {
        val nbsp = NavProtocol.encodeDistance("120\u00A0m")
        assertEquals("120 m", String(nbsp, 1, nbsp.size - 1, Charsets.US_ASCII))

        val narrowNbsp = NavProtocol.encodeDistance("1\u202F200\u202Fm")
        assertEquals("1 200 m", String(narrowNbsp, 1, narrowNbsp.size - 1, Charsets.US_ASCII))
    }

    @Test
    fun distanceReplacesNonAsciiAndTruncatesTo16Bytes() {
        val pkt = NavProtocol.encodeDistance("120\u00A0m → Atatürk Cd. 12345")
        assertEquals(NavProtocol.TYPE_DISTANCE, pkt[0])
        assertEquals(1 + 16, pkt.size)
        val ascii = String(pkt, 1, 16, Charsets.US_ASCII)
        // \u00A0 -> ' ', while → and ü are outside 0x20..0x7E -> '?'
        assertEquals("120 m ? Atat?rk ", ascii)
    }

    @Test
    fun distanceHandlesNormalAsciiAndEmpty() {
        val normal = NavProtocol.encodeDistance("120 m")
        assertEquals(1 + 5, normal.size)
        assertEquals("120 m", String(normal, 1, 5, Charsets.US_ASCII))

        val empty = NavProtocol.encodeDistance("")
        assertEquals(2, empty.size)
        assertEquals(NavProtocol.TYPE_DISTANCE, empty[0])
        assertEquals(' '.code.toByte(), empty[1])
    }

    @Test
    fun chunkingAtMtu23_185_247IsContiguousAndWithinMtu() {
        val w = NavProtocol.ARROW_W
        val h = NavProtocol.ARROW_H
        val pixels = ByteArray(w * h) { ((it * 37) and 0xFF).toByte() }
        val image = AlphaImage(w, h, pixels)

        for (mtu in listOf(23, 185, 247)) {
            val maxPayload = mtu - 3
            val chunks = NavProtocol.encodeImageChunks(
                slot = NavProtocol.SLOT_ARROW,
                id = 42,
                image = image,
                mtu = mtu
            )
            assertTrue(chunks.isNotEmpty())

            var expectedOffset = 0
            for (chunk in chunks) {
                assertTrue("Chunk exceeds MTU-3 at mtu=$mtu", chunk.size <= maxPayload)
                assertTrue(chunk.size > NavProtocol.IMAGE_HEADER_BYTES)

                assertEquals(NavProtocol.TYPE_IMAGE_CHUNK, chunk[0])
                assertEquals(NavProtocol.SLOT_ARROW, chunk[1].toInt() and 0xFF)
                assertEquals(42, chunk[2].toInt() and 0xFF)
                assertEquals(w, chunk[3].toInt() and 0xFF)
                assertEquals(h, chunk[4].toInt() and 0xFF)

                val offset = (chunk[5].toInt() and 0xFF) or ((chunk[6].toInt() and 0xFF) shl 8)
                assertEquals(expectedOffset, offset)

                val n = chunk.size - NavProtocol.IMAGE_HEADER_BYTES
                expectedOffset += n
            }
            assertEquals(w * h, expectedOffset)
        }
    }

    @Test
    fun idWrapsFrom255To0() {
        assertEquals(1, NavProtocol.nextId(0))
        assertEquals(255, NavProtocol.nextId(254))
        assertEquals(0, NavProtocol.nextId(255))
    }

    @Test
    fun endMessageIsSingleByte0x03() {
        assertArrayEquals(byteArrayOf(0x03), NavProtocol.encodeEnd())
    }
}
