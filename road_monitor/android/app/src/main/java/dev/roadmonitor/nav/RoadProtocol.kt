package dev.roadmonitor.nav

import java.util.UUID

/** Board -> app messages on the road channel, and the "pothole ahead" message back. */
sealed interface RoadMessage

/** [className] is null before the first class; [realModel] false = a desk stand-in state. */
data class RoadState(
    val realModel: Boolean,
    val stopped: Boolean,
    val headingLocked: Boolean,
    val className: String?,
    val potholes: Int
) : RoadMessage

enum class HitKind { POTHOLE, BUTTON, LANDING }

data class RoadHit(val kind: HitKind, val seq: Int, val ageMs: Long, val peakG: Float) : RoadMessage

/** Pure codec for spec section 11 (road_monitor/src/nav_proto.h). Little-endian. */
object RoadProtocol {
    val CHAR_UUID: UUID = UUID.fromString("96380003-d9a3-4efa-ab9b-09316d025c94")

    const val TYPE_HAZARD: Byte = 0x04
    private const val TYPE_STATE = 0x81
    private const val TYPE_HIT = 0x82
    private const val FLAG_REAL_MODEL = 1
    private const val FLAG_STOPPED = 2
    private const val FLAG_LOCKED = 4
    private val ROAD_CLASSES = listOf("smooth", "rough", "gravel")
    private val DESK_STATES = listOf("circle", "handheld", "shake", "still")

    /** Null for anything this version doesn't know. */
    fun decode(b: ByteArray): RoadMessage? {
        fun u8(i: Int) = b[i].toInt() and 0xFF
        fun u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
        return when {
            b.size == 5 && u8(0) == TYPE_STATE -> {
                val real = u8(1) and FLAG_REAL_MODEL != 0
                RoadState(
                    realModel = real,
                    stopped = u8(1) and FLAG_STOPPED != 0,
                    headingLocked = u8(1) and FLAG_LOCKED != 0,
                    className = (if (real) ROAD_CLASSES else DESK_STATES).getOrNull(u8(2)),
                    potholes = u16(3)
                )
            }
            b.size == 10 && u8(0) == TYPE_HIT -> HitKind.entries.getOrNull(u8(1))?.let { kind ->
                RoadHit(kind, u16(2), u16(4).toLong() or (u16(6).toLong() shl 16), u16(8) / 100f)
            }
            else -> null
        }
    }

    /** Metres to a known pothole ahead; null = none any more. */
    fun encodeHazard(metres: Int?): ByteArray {
        val v = metres?.coerceIn(0, 0xFFFE) ?: 0xFFFF
        return byteArrayOf(TYPE_HAZARD, v.toByte(), (v shr 8).toByte())
    }
}