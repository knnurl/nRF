package dev.roadmonitor.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class NavSchedulerTest {

    private class FixedRandom(private vararg val values: Int) : Random() {
        private var idx = 0
        override fun nextBits(bitCount: Int): Int = nextInt()
        override fun nextInt(until: Int): Int = values[idx++ % values.size] % until
    }

    private fun solidArrow(v: Int): AlphaImage =
        AlphaImage(NavProtocol.ARROW_W, NavProtocol.ARROW_H, ByteArray(NavProtocol.ARROW_W * NavProtocol.ARROW_H) { v.toByte() })

    private fun solidText(v: Int): AlphaImage =
        AlphaImage(NavProtocol.TEXT_W, NavProtocol.TEXT_H, ByteArray(NavProtocol.TEXT_W * NavProtocol.TEXT_H) { v.toByte() })

    private fun slotsPresent(msgs: List<ScheduledMessage>): Set<Int> =
        msgs.filter { it.bytes[0] == NavProtocol.TYPE_IMAGE_CHUNK }
            .map { it.bytes[1].toInt() and 0xFF }
            .toSet()

    @Test
    fun firstUpdateSendsBothImagesThenDistance() {
        val scheduler = NavScheduler(FixedRandom(10, 20))
        val msgs = scheduler.onInstructionUpdate(
            arrowMask = solidArrow(1),
            textMask = solidText(2),
            distance = "120 m",
            nowMs = 1_000L,
            mtu = 247,
            linkReady = true
        )

        assertEquals(setOf(NavProtocol.SLOT_ARROW, NavProtocol.SLOT_TEXT), slotsPresent(msgs))
        assertEquals(NavProtocol.TYPE_DISTANCE, msgs.last().bytes[0])
        assertEquals(11, scheduler.arrowId)
        assertEquals(21, scheduler.textId)
    }

    @Test
    fun unchangedUpdateSendsOnlyDistance() {
        val scheduler = NavScheduler(FixedRandom(10, 20))
        val arrow = solidArrow(1)
        val text = solidText(2)

        scheduler.onInstructionUpdate(arrow, text, "120 m", nowMs = 1_000L, mtu = 247, linkReady = true)
        scheduler.onMessageWritten(1_050L)

        val second = scheduler.onInstructionUpdate(arrow, text, "100 m", nowMs = 2_000L, mtu = 247, linkReady = true)
        assertEquals(1, second.size)
        assertEquals(NavProtocol.TYPE_DISTANCE, second[0].bytes[0])
    }

    @Test
    fun periodicKeepAliveSendsDistanceEvery5sAndImagesEvery30sWithSameIds() {
        val scheduler = NavScheduler(FixedRandom(5, 8))
        scheduler.onInstructionUpdate(solidArrow(1), solidText(2), "200 m", nowMs = 0L, mtu = 247, linkReady = true)
        scheduler.onMessageWritten(100L)
        val initialArrowId = scheduler.arrowId
        val initialTextId = scheduler.textId

        // At 4 s: nothing due
        assertTrue(scheduler.onTick(nowMs = 4_000L, mtu = 247, linkReady = true).isEmpty())

        // At 5 s: distance keep-alive only
        val at5s = scheduler.onTick(nowMs = 5_000L, mtu = 247, linkReady = true)
        assertEquals(1, at5s.size)
        assertEquals(NavProtocol.TYPE_DISTANCE, at5s[0].bytes[0])
        scheduler.onMessageWritten(5_050L)

        // Keep writes fresh so 12 s silence doesn't trigger before 30 s
        for (t in listOf(10_000L, 15_000L, 20_000L, 25_000L)) {
            val tick = scheduler.onTick(nowMs = t, mtu = 247, linkReady = true)
            assertEquals(1, tick.size)
            assertEquals(NavProtocol.TYPE_DISTANCE, tick[0].bytes[0])
            scheduler.onMessageWritten(t + 50L)
        }

        // At 30 s: both images re-sent with the SAME ids, plus distance
        val at30s = scheduler.onTick(nowMs = 30_000L, mtu = 247, linkReady = true)
        assertEquals(setOf(NavProtocol.SLOT_ARROW, NavProtocol.SLOT_TEXT), slotsPresent(at30s))
        assertEquals(initialArrowId, scheduler.arrowId)
        assertEquals(initialTextId, scheduler.textId)
        assertEquals(NavProtocol.TYPE_DISTANCE, at30s.last().bytes[0])
    }

    @Test
    fun endSends0x03AndClearsImagesSoNextRouteResendsIdenticalArrowWithNewId() {
        val scheduler = NavScheduler(FixedRandom(30, 40))
        val arrow = solidArrow(7)
        val text = solidText(9)

        scheduler.onInstructionUpdate(arrow, text, "50 m", nowMs = 1_000L, mtu = 247, linkReady = true)
        val firstArrowId = scheduler.arrowId
        val firstTextId = scheduler.textId

        val endMsgs = scheduler.onNavigationEnded(linkReady = true)
        assertEquals(1, endMsgs.size)
        assertEquals(NavProtocol.TYPE_END, endMsgs[0].bytes[0])

        val nextRoute = scheduler.onInstructionUpdate(arrow, text, "50 m", nowMs = 3_000L, mtu = 247, linkReady = true)
        assertEquals(setOf(NavProtocol.SLOT_ARROW, NavProtocol.SLOT_TEXT), slotsPresent(nextRoute))
        assertEquals(NavProtocol.nextId(firstArrowId), scheduler.arrowId)
        assertEquals(NavProtocol.nextId(firstTextId), scheduler.textId)
        assertEquals(NavProtocol.TYPE_DISTANCE, nextRoute.last().bytes[0])
    }

    @Test
    fun moreThan12sSinceLastWriteSendsImagesBeforeDistance() {
        val scheduler = NavScheduler(FixedRandom(1, 2))
        val arrow = solidArrow(3)
        val text = solidText(4)

        scheduler.onInstructionUpdate(arrow, text, "80 m", nowMs = 1_000L, mtu = 247, linkReady = true)
        scheduler.onMessageWritten(1_000L)

        // 13 s later with unchanged arrow & text -> must resend both images before distance
        val afterSilence = scheduler.onInstructionUpdate(arrow, text, "60 m", nowMs = 14_000L, mtu = 247, linkReady = true)
        assertEquals(setOf(NavProtocol.SLOT_ARROW, NavProtocol.SLOT_TEXT), slotsPresent(afterSilence))
        assertEquals(NavProtocol.TYPE_DISTANCE, afterSilence.last().bytes[0])
    }

    @Test
    fun linkReadySendsFullCurrentState() {
        val scheduler = NavScheduler(FixedRandom(12, 34))
        // Update arrives while link is disconnected -> queued nothing
        val whileDisconnected = scheduler.onInstructionUpdate(
            solidArrow(5), solidText(6), "300 m", nowMs = 1_000L, mtu = 247, linkReady = false
        )
        assertTrue(whileDisconnected.isEmpty())

        // Link connects -> sends both images then distance
        val onReady = scheduler.onLinkReady(nowMs = 2_000L, mtu = 247)
        assertEquals(setOf(NavProtocol.SLOT_ARROW, NavProtocol.SLOT_TEXT), slotsPresent(onReady))
        assertEquals(NavProtocol.TYPE_DISTANCE, onReady.last().bytes[0])
    }

    @Test
    fun testPatternFollowedByRouteSendsFreshRouteImages() {
        val scheduler = NavScheduler(FixedRandom(50, 60))
        val testArrow = NavProtocol.buildTestLeftArrow()
        val testText = solidText(11)

        val testMsgs = scheduler.onTestPattern(testArrow, testText, "123 m", nowMs = 1_000L, mtu = 247, linkReady = true)
        assertEquals(setOf(NavProtocol.SLOT_ARROW, NavProtocol.SLOT_TEXT), slotsPresent(testMsgs))
        assertEquals(NavProtocol.TYPE_DISTANCE, testMsgs.last().bytes[0])
        val testArrowId = scheduler.arrowId
        val testTextId = scheduler.textId
        scheduler.onMessageWritten(1_050L)

        // Even if the real route happens to have the same mask, superseding test pattern clears masks
        val routeMsgs = scheduler.onInstructionUpdate(testArrow, testText, "90 m", nowMs = 2_000L, mtu = 247, linkReady = true)
        assertEquals(setOf(NavProtocol.SLOT_ARROW, NavProtocol.SLOT_TEXT), slotsPresent(routeMsgs))
        assertEquals(NavProtocol.nextId(testArrowId), scheduler.arrowId)
        assertEquals(NavProtocol.nextId(testTextId), scheduler.textId)
    }

    @Test
    fun randomStartingIdsWrap255To0() {
        val scheduler = NavScheduler(FixedRandom(255, 255))
        assertEquals(255, scheduler.arrowId)
        assertEquals(255, scheduler.textId)

        scheduler.onInstructionUpdate(solidArrow(1), solidText(2), "10 m", nowMs = 0L, mtu = 247, linkReady = true)
        assertEquals(0, scheduler.arrowId)
        assertEquals(0, scheduler.textId)
    }

    @Test
    fun dropFailedImageRemainderStopsAtNextOffsetZeroAndPreservesOtherMessages() {
        val arrowChunks = NavProtocol.encodeImageChunks(NavProtocol.SLOT_ARROW, 7, solidArrow(1), mtu = 247)
        val textChunks = NavProtocol.encodeImageChunks(NavProtocol.SLOT_TEXT, 7, solidText(2), mtu = 247)
        assertTrue(arrowChunks.size >= 3)

        val dist = ScheduledMessage(NavProtocol.encodeDistance("120 m"), "dist")
        val end = ScheduledMessage(NavProtocol.encodeEnd(), "end")
        val otherArrowId = ScheduledMessage(
            NavProtocol.encodeImageChunks(NavProtocol.SLOT_ARROW, 8, solidArrow(3), mtu = 247)[0],
            "arrow id=8",
            imageSlot = NavProtocol.SLOT_ARROW,
            imageId = 8
        )
        val text0 = ScheduledMessage(textChunks[0], "text id=7", imageSlot = NavProtocol.SLOT_TEXT, imageId = 7)

        // Simulate chunk 0 of arrow id=7 failed; chunks 1 and 2 are queued, followed by a
        // distance, a text chunk (same id, different slot), another arrow id, an end message,
        // and then a fresh full resend of arrow id=7 starting at offset 0.
        val queue = mutableListOf(
            ScheduledMessage(arrowChunks[1], "failed-rem-1", imageSlot = NavProtocol.SLOT_ARROW, imageId = 7),
            dist,
            ScheduledMessage(arrowChunks[2], "failed-rem-2", imageSlot = NavProtocol.SLOT_ARROW, imageId = 7),
            text0,
            otherArrowId,
            end,
            ScheduledMessage(arrowChunks[0], "resend-0", imageSlot = NavProtocol.SLOT_ARROW, imageId = 7),
            ScheduledMessage(arrowChunks[1], "resend-1", imageSlot = NavProtocol.SLOT_ARROW, imageId = 7)
        )

        NavScheduler.dropFailedImageRemainder(queue, failedSlot = NavProtocol.SLOT_ARROW, failedId = 7)

        assertEquals(
            listOf("dist", "text id=7", "arrow id=8", "end", "resend-0", "resend-1"),
            queue.map { it.label }
        )
    }
}
