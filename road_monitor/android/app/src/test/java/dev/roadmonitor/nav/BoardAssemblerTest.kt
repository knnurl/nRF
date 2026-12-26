package dev.roadmonitor.nav

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

/**
 * Verifies Protocol v1 image chunks against a Kotlin model of the board's reassembly rules:
 * - Offset 0 starts an image for a slot (unless that slot already completed the same id).
 * - Each subsequent chunk must continue at the expected offset with the same slot/id/w/h.
 * - Image completes at w * h bytes.
 * - Re-sending with the same id after completion is a no-op.
 */
class BoardAssemblerTest {

    private class BoardAssembler {
        data class CompletedImage(val id: Int, val w: Int, val h: Int, val pixels: ByteArray)

        private class InProgress(
            val id: Int,
            val w: Int,
            val h: Int,
            val buf: ByteArray,
            var offset: Int
        )

        private val inProgress = HashMap<Int, InProgress>()
        val completed = HashMap<Int, CompletedImage>()
        var completions: Int = 0
            private set

        fun resetForSilenceTimeout() {
            inProgress.clear()
            completed.clear()
        }

        fun feed(packet: ByteArray) {
            if (packet.size <= NavProtocol.IMAGE_HEADER_BYTES) return
            if (packet[0] != NavProtocol.TYPE_IMAGE_CHUNK) return

            val slot = packet[1].toInt() and 0xFF
            val id = packet[2].toInt() and 0xFF
            val w = packet[3].toInt() and 0xFF
            val h = packet[4].toInt() and 0xFF
            val offset = (packet[5].toInt() and 0xFF) or ((packet[6].toInt() and 0xFF) shl 8)
            val dataLen = packet.size - NavProtocol.IMAGE_HEADER_BYTES
            val total = w * h

            // Re-send with same id after completion is a no-op
            val existing = completed[slot]
            if (existing != null && existing.id == id) {
                return
            }

            if (offset == 0) {
                if (dataLen > total) {
                    inProgress.remove(slot)
                    return
                }
                val buf = ByteArray(total)
                System.arraycopy(packet, NavProtocol.IMAGE_HEADER_BYTES, buf, 0, dataLen)
                if (dataLen == total) {
                    inProgress.remove(slot)
                    completed[slot] = CompletedImage(id, w, h, buf)
                    completions++
                } else {
                    inProgress[slot] = InProgress(id, w, h, buf, dataLen)
                }
                return
            }

            val cur = inProgress[slot] ?: return
            if (cur.id != id || cur.w != w || cur.h != h || offset != cur.offset || offset + dataLen > cur.buf.size) {
                inProgress.remove(slot)
                return
            }

            System.arraycopy(packet, NavProtocol.IMAGE_HEADER_BYTES, cur.buf, offset, dataLen)
            cur.offset += dataLen
            if (cur.offset == cur.buf.size) {
                inProgress.remove(slot)
                completed[slot] = CompletedImage(id, w, h, cur.buf)
                completions++
            }
        }
    }

    @Test
    fun encodedChunksReassembleByteForByte() {
        val arrow = NavProtocol.buildTestLeftArrow()
        val textPixels = ByteArray(NavProtocol.TEXT_W * NavProtocol.TEXT_H) { ((it * 13 + 7) and 0xFF).toByte() }
        val text = AlphaImage(NavProtocol.TEXT_W, NavProtocol.TEXT_H, textPixels)

        val assembler = BoardAssembler()

        for (chunk in NavProtocol.encodeImageChunks(NavProtocol.SLOT_ARROW, 1, arrow, mtu = 247)) {
            assembler.feed(chunk)
        }
        for (chunk in NavProtocol.encodeImageChunks(NavProtocol.SLOT_TEXT, 2, text, mtu = 185)) {
            assembler.feed(chunk)
        }

        assertEquals(2, assembler.completions)
        assertArrayEquals(arrow.alpha, assembler.completed[NavProtocol.SLOT_ARROW]!!.pixels)
        assertArrayEquals(text.alpha, assembler.completed[NavProtocol.SLOT_TEXT]!!.pixels)
    }

    @Test
    fun droppingOneChunkLeavesImageIncomplete() {
        val arrow = NavProtocol.buildTestLeftArrow()
        val chunks = NavProtocol.encodeImageChunks(NavProtocol.SLOT_ARROW, 5, arrow, mtu = 185)
        val assembler = BoardAssembler()

        for (i in chunks.indices) {
            if (i == chunks.size / 2) continue // drop middle chunk
            assembler.feed(chunks[i])
        }

        assertEquals(0, assembler.completions)
        assertNull(assembler.completed[NavProtocol.SLOT_ARROW])
    }

    @Test
    fun resendingSameIdAfterCompletionChangesNothing() {
        val arrow = NavProtocol.buildTestLeftArrow()
        val chunks = NavProtocol.encodeImageChunks(NavProtocol.SLOT_ARROW, 9, arrow, mtu = 247)
        val assembler = BoardAssembler()

        chunks.forEach { assembler.feed(it) }
        assertEquals(1, assembler.completions)

        // Re-send exact same id (even with altered pixels) -> board ignores it
        val altered = AlphaImage(arrow.w, arrow.h, ByteArray(arrow.alpha.size) { 0x55 })
        NavProtocol.encodeImageChunks(NavProtocol.SLOT_ARROW, 9, altered, mtu = 247)
            .forEach { assembler.feed(it) }

        assertEquals(1, assembler.completions)
        assertArrayEquals(arrow.alpha, assembler.completed[NavProtocol.SLOT_ARROW]!!.pixels)
    }

    @Test
    fun schedulerOutputRecoversBothImagesAfter13sSilenceGap() {
        val scheduler = NavScheduler(Random(42))
        val arrow = NavProtocol.buildTestLeftArrow()
        val text = AlphaImage(
            NavProtocol.TEXT_W,
            NavProtocol.TEXT_H,
            ByteArray(NavProtocol.TEXT_W * NavProtocol.TEXT_H) { ((it * 17) and 0xFF).toByte() }
        )
        val assembler = BoardAssembler()

        val initial = scheduler.onInstructionUpdate(arrow, text, "200 m", nowMs = 1_000L, mtu = 247, linkReady = true)
        initial.forEach { assembler.feed(it.bytes) }
        scheduler.onMessageWritten(1_000L)
        assertEquals(2, assembler.completions)

        // Simulate board forgetting everything during a silence gap, then 13 s elapses (> 12 s threshold)
        assembler.resetForSilenceTimeout()
        val afterGap = scheduler.onTick(nowMs = 14_000L, mtu = 247, linkReady = true)
        afterGap.forEach { assembler.feed(it.bytes) }

        assertEquals(4, assembler.completions)
        assertArrayEquals(arrow.alpha, assembler.completed[NavProtocol.SLOT_ARROW]!!.pixels)
        assertArrayEquals(text.alpha, assembler.completed[NavProtocol.SLOT_TEXT]!!.pixels)
        assertEquals(NavProtocol.TYPE_DISTANCE, afterGap.last().bytes[0])
    }
}
