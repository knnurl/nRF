package dev.roadmonitor.nav

import java.util.UUID

/**
 * Pure BLE Protocol v1 encoder for Road Nav (app -> XIAO nRF52840 board).
 *
 * All multi-byte integers are little-endian. No Android dependencies.
 */
object NavProtocol {

    val SERVICE_UUID: UUID = UUID.fromString("96380001-d9a3-4efa-ab9b-09316d025c94")
    val CHAR_UUID: UUID = UUID.fromString("96380002-d9a3-4efa-ab9b-09316d025c94")

    const val TYPE_DISTANCE: Byte = 0x01
    const val TYPE_IMAGE_CHUNK: Byte = 0x02
    const val TYPE_END: Byte = 0x03

    const val SLOT_ARROW: Int = 0
    const val SLOT_TEXT: Int = 1

    const val ARROW_W: Int = 80
    const val ARROW_H: Int = 80
    const val TEXT_W: Int = 144
    const val TEXT_H: Int = 32

    const val IMAGE_HEADER_BYTES: Int = 7
    const val MAX_DISTANCE_BYTES: Int = 16

    fun nextId(currentId: Int): Int = (currentId + 1) and 0xFF

    /**
     * Encodes type 0x01 distance message: [0x01] + 1..16 bytes of printable ASCII (0x20..0x7E).
     * Unicode space characters (NBSP, figure space, narrow NBSP, etc.) map to ' '.
     * Other non-printable/non-ASCII chars are replaced with '?'; truncated to 16 bytes.
     */
    fun encodeDistance(distance: String): ByteArray {
        val raw = if (distance.isEmpty()) " " else distance
        val len = minOf(raw.length, MAX_DISTANCE_BYTES)
        val out = ByteArray(1 + len)
        out[0] = TYPE_DISTANCE
        for (i in 0 until len) {
            val ch = raw[i]
            val mapped = if (ch == '\u00A0' || ch == '\u2007' || ch == '\u202F' || Character.isSpaceChar(ch)) {
                ' '
            } else {
                ch
            }
            val code = mapped.code
            out[1 + i] = if (code in 0x20..0x7E) code.toByte() else '?'.code.toByte()
        }
        return out
    }

    /**
     * Encodes type 0x02 image chunks for [image] in [slot] with [id] (0..255),
     * fitting each chunk within (mtu - 3) bytes.
     */
    fun encodeImageChunks(
        slot: Int,
        id: Int,
        image: AlphaImage,
        mtu: Int
    ): List<ByteArray> {
        val maxPayload = mtu - 3
        val maxPixelsPerChunk = maxPayload - IMAGE_HEADER_BYTES
        require(maxPixelsPerChunk > 0) { "MTU too small for image chunk: $mtu" }

        val total = image.w * image.h
        require(image.alpha.size >= total) {
            "AlphaImage buffer too small: ${image.alpha.size} < $total"
        }

        val chunks = ArrayList<ByteArray>((total + maxPixelsPerChunk - 1) / maxPixelsPerChunk)
        var offset = 0
        while (offset < total) {
            val n = minOf(maxPixelsPerChunk, total - offset)
            val packet = ByteArray(IMAGE_HEADER_BYTES + n)
            packet[0] = TYPE_IMAGE_CHUNK
            packet[1] = (slot and 0xFF).toByte()
            packet[2] = (id and 0xFF).toByte()
            packet[3] = (image.w and 0xFF).toByte()
            packet[4] = (image.h and 0xFF).toByte()
            packet[5] = (offset and 0xFF).toByte()
            packet[6] = ((offset ushr 8) and 0xFF).toByte()
            System.arraycopy(image.alpha, offset, packet, IMAGE_HEADER_BYTES, n)
            chunks.add(packet)
            offset += n
        }
        return chunks
    }

    /**
     * Encodes type 0x03 navigation-ended message.
     */
    fun encodeEnd(): ByteArray = byteArrayOf(TYPE_END)

    /**
     * Draws a crisp 80x80 left-turn arrow alpha mask in pure Kotlin for the test pattern.
     */
    fun buildTestLeftArrow(): AlphaImage {
        val w = ARROW_W
        val h = ARROW_H
        val alpha = ByteArray(w * h)

        fun fillRect(x0: Int, y0: Int, x1: Int, y1: Int) {
            for (y in y0.coerceIn(0, h) until y1.coerceIn(0, h)) {
                val row = y * w
                for (x in x0.coerceIn(0, w) until x1.coerceIn(0, w)) {
                    alpha[row + x] = 0xFF.toByte()
                }
            }
        }

        // Vertical stem (bottom-right)
        fillRect(46, 26, 62, 72)
        // Horizontal arm going left
        fillRect(26, 26, 62, 42)
        // Left-pointing arrowhead centred at y = 34, tip at x = 8, base at x = 32
        val tipX = 8
        val baseX = 32
        val midY = 34
        val halfHeight = 22
        for (x in tipX..baseX) {
            val frac = (x - tipX).toDouble() / (baseX - tipX).toDouble()
            val span = (halfHeight * frac).toInt()
            for (y in (midY - span)..(midY + span)) {
                if (y in 0 until h && x in 0 until w) {
                    alpha[y * w + x] = 0xFF.toByte()
                }
            }
        }
        return AlphaImage(w, h, alpha)
    }
}
