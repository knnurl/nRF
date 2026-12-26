package dev.roadmonitor.nav

import kotlin.random.Random

/**
 * Pure protocol message ready to be enqueued onto [BleLink].
 *
 * [imageSlot] and [imageId] are non-null only for 0x02 image chunks so the BLE queue
 * can drop superseded or broken images without ever dropping distance or end messages.
 */
data class ScheduledMessage(
    val bytes: ByteArray,
    val label: String,
    val imageSlot: Int? = null,
    val imageId: Int? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ScheduledMessage) return false
        return bytes.contentEquals(other.bytes) &&
            label == other.label &&
            imageSlot == other.imageSlot &&
            imageId == other.imageId
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + label.hashCode()
        result = 31 * result + (imageSlot ?: 0)
        result = 31 * result + (imageId ?: 0)
        return result
    }
}

/**
 * Pure state machine implementing Protocol v1 timing and resend rules (no Android types).
 */
class NavScheduler(random: Random = Random.Default) {

    companion object {
        const val DISTANCE_KEEPALIVE_MS = 5_000L
        const val IMAGE_RESEND_MS = 30_000L
        const val SILENCE_RESEND_MS = 12_000L

        /**
         * Removes remaining queued chunks belonging to a failed image ([failedSlot], [failedId]),
         * stopping at the first queued offset-0 chunk of that same image so a subsequent full
         * resend is preserved. Distance, end, and other images are never removed.
         */
        fun dropFailedImageRemainder(
            queue: MutableCollection<ScheduledMessage>,
            failedSlot: Int,
            failedId: Int
        ) {
            val iter = queue.iterator()
            while (iter.hasNext()) {
                val item = iter.next()
                if (item.imageSlot == failedSlot && item.imageId == failedId) {
                    val isOffsetZero = item.bytes.size > 6 &&
                        item.bytes[0] == NavProtocol.TYPE_IMAGE_CHUNK &&
                        item.bytes[5] == 0.toByte() &&
                        item.bytes[6] == 0.toByte()
                    if (isOffsetZero) {
                        break
                    }
                    iter.remove()
                }
            }
        }
    }

    var arrowId: Int = random.nextInt(256)
        private set
    var textId: Int = random.nextInt(256)
        private set

    private var lastArrowMask: AlphaImage? = null
    private var lastTextMask: AlphaImage? = null
    private var lastDistance: String? = null

    var isNavigating: Boolean = false
        private set
    private var testPatternActive: Boolean = false
    private var pendingTestPattern: Boolean = false

    private var lastDistanceSentMs: Long = Long.MIN_VALUE
    private var lastImagesSentMs: Long = Long.MIN_VALUE
    private var lastWriteCompletedMs: Long = Long.MIN_VALUE

    fun onMessageWritten(nowMs: Long) {
        lastWriteCompletedMs = nowMs
    }

    fun onInstructionUpdate(
        arrowMask: AlphaImage,
        textMask: AlphaImage,
        distance: String,
        nowMs: Long,
        mtu: Int,
        linkReady: Boolean
    ): List<ScheduledMessage> {
        if (testPatternActive) {
            testPatternActive = false
            pendingTestPattern = false
            lastArrowMask = null
            lastTextMask = null
            lastImagesSentMs = Long.MIN_VALUE
        }

        val arrowChanged = lastArrowMask != arrowMask
        val textChanged = lastTextMask != textMask

        if (arrowChanged) {
            arrowId = NavProtocol.nextId(arrowId)
            lastArrowMask = arrowMask
        }
        if (textChanged) {
            textId = NavProtocol.nextId(textId)
            lastTextMask = textMask
        }

        lastDistance = distance
        isNavigating = true

        if (!linkReady) return emptyList()

        val out = mutableListOf<ScheduledMessage>()
        val needSilenceResend = isSilenceExpired(nowMs)
        if (needSilenceResend) {
            appendBothImages(out, mtu, "silence-sync")
            lastImagesSentMs = nowMs
        } else {
            if (arrowChanged) {
                appendSlotImage(out, NavProtocol.SLOT_ARROW, arrowId, arrowMask, mtu, "arrow")
            }
            if (textChanged) {
                appendSlotImage(out, NavProtocol.SLOT_TEXT, textId, textMask, mtu, "text")
            }
            if (arrowChanged || textChanged) {
                lastImagesSentMs = nowMs
            }
        }
        appendDistance(out, distance, nowMs)
        return out
    }

    fun onTick(nowMs: Long, mtu: Int, linkReady: Boolean): List<ScheduledMessage> {
        if (!isNavigating || !linkReady) return emptyList()
        val dist = lastDistance ?: return emptyList()

        val out = mutableListOf<ScheduledMessage>()
        val silenceExpired = isSilenceExpired(nowMs)
        val imageRefreshDue = lastImagesSentMs == Long.MIN_VALUE ||
            (nowMs - lastImagesSentMs) >= IMAGE_RESEND_MS
        val distDue = lastDistanceSentMs == Long.MIN_VALUE ||
            (nowMs - lastDistanceSentMs) >= DISTANCE_KEEPALIVE_MS

        if (silenceExpired || imageRefreshDue) {
            val tag = if (silenceExpired) "silence-sync" else "refresh"
            appendBothImages(out, mtu, tag)
            lastImagesSentMs = nowMs
            if (silenceExpired || distDue) {
                appendDistance(out, dist, nowMs)
            }
        } else if (distDue) {
            appendDistance(out, dist, nowMs)
        }
        return out
    }

    fun onNavigationEnded(linkReady: Boolean): List<ScheduledMessage> {
        val wasActive = isNavigating
        isNavigating = false
        testPatternActive = false
        pendingTestPattern = false
        lastArrowMask = null
        lastTextMask = null
        lastDistance = null
        lastImagesSentMs = Long.MIN_VALUE
        lastDistanceSentMs = Long.MIN_VALUE

        if (!wasActive || !linkReady) return emptyList()
        return listOf(ScheduledMessage(NavProtocol.encodeEnd(), "0x03 end"))
    }

    fun onLinkReady(nowMs: Long, mtu: Int): List<ScheduledMessage> {
        val dist = lastDistance ?: return emptyList()
        if (!isNavigating && !pendingTestPattern) return emptyList()

        pendingTestPattern = false
        val out = mutableListOf<ScheduledMessage>()
        appendBothImages(out, mtu, "sync")
        lastImagesSentMs = nowMs
        appendDistance(out, dist, nowMs)
        return out
    }

    fun onTestPattern(
        arrowMask: AlphaImage,
        textMask: AlphaImage,
        distance: String,
        nowMs: Long,
        mtu: Int,
        linkReady: Boolean
    ): List<ScheduledMessage> {
        arrowId = NavProtocol.nextId(arrowId)
        textId = NavProtocol.nextId(textId)
        lastArrowMask = arrowMask
        lastTextMask = textMask
        lastDistance = distance
        testPatternActive = true

        if (!linkReady) {
            pendingTestPattern = true
            return emptyList()
        }

        pendingTestPattern = false
        val out = mutableListOf<ScheduledMessage>()
        appendBothImages(out, mtu, "test")
        lastImagesSentMs = nowMs
        appendDistance(out, distance, nowMs)
        return out
    }

    private fun isSilenceExpired(nowMs: Long): Boolean {
        return lastWriteCompletedMs != Long.MIN_VALUE &&
            (nowMs - lastWriteCompletedMs) > SILENCE_RESEND_MS
    }

    private fun appendBothImages(out: MutableList<ScheduledMessage>, mtu: Int, tag: String) {
        lastArrowMask?.let {
            appendSlotImage(out, NavProtocol.SLOT_ARROW, arrowId, it, mtu, "arrow ($tag)")
        }
        lastTextMask?.let {
            appendSlotImage(out, NavProtocol.SLOT_TEXT, textId, it, mtu, "text ($tag)")
        }
    }

    private fun appendSlotImage(
        out: MutableList<ScheduledMessage>,
        slot: Int,
        id: Int,
        mask: AlphaImage,
        mtu: Int,
        name: String
    ) {
        val chunks = NavProtocol.encodeImageChunks(slot, id, mask, mtu)
        val label = "0x02 $name id=$id (${chunks.size} chunks)"
        for (chunk in chunks) {
            out.add(ScheduledMessage(chunk, label, imageSlot = slot, imageId = id))
        }
    }

    private fun appendDistance(out: MutableList<ScheduledMessage>, distance: String, nowMs: Long) {
        out.add(ScheduledMessage(NavProtocol.encodeDistance(distance), "0x01 \"$distance\""))
        lastDistanceSentMs = nowMs
    }
}
