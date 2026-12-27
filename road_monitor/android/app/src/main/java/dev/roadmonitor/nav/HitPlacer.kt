package dev.roadmonitor.nav

/** A hit with the place it happened. */
data class PlacedHit(
    val kind: HitKind,
    val lat: Double,
    val lon: Double,
    val accuracyM: Float,
    val course: Float?,
    val peakG: Float
)

/**
 * Puts the board's hits on the phone's GPS track. A hit happened at (time received - age),
 * between two fixes, so it waits for the next fix and is interpolated. Pure; times are
 * phone uptime in ms.
 *
 * Not placed: hits without good fixes around them, detected hits below riding speed
 * (carrying the bike, tapping the board on a desk), and wheelie landings.
 */
class HitPlacer {
    companion object {
        const val TRACK_MS = 600_000L       // covers hits the board queued while disconnected
        const val MAX_GAP_MS = 5_000L       // between the fixes on either side
        const val MAX_ACCURACY_M = 25f
        const val MIN_SPEED = 1.5f          // m/s
        const val BUTTON_LAG_MS = 1_000L    // pressed 0.5-1.5 s after the impact
    }

    private class Pending(val hit: RoadHit, val atMs: Long)

    private val track = ArrayDeque<Fix>()
    private val pending = ArrayList<Pending>()

    var withoutPosition = 0
        private set
    var notRiding = 0
        private set

    fun onHit(hit: RoadHit, receivedMs: Long): List<PlacedHit> {
        if (hit.kind == HitKind.LANDING) return emptyList()
        val lag = if (hit.kind == HitKind.BUTTON) BUTTON_LAG_MS else 0L
        pending += Pending(hit, receivedMs - hit.ageMs - lag)
        return settle(receivedMs)
    }

    fun onFix(fix: Fix): List<PlacedHit> {
        if (track.isNotEmpty() && fix.timeMs <= track.last().timeMs) return emptyList()
        track.addLast(fix)
        while (fix.timeMs - track.first().timeMs > TRACK_MS) track.removeFirst()
        return settle(fix.timeMs)
    }

    private fun settle(nowMs: Long): List<PlacedHit> {
        val out = ArrayList<PlacedHit>()
        val iter = pending.iterator()
        while (iter.hasNext()) {
            val p = iter.next()
            val i = track.indexOfFirst { it.timeMs >= p.atMs }
            if (i < 0 && nowMs - p.atMs <= MAX_GAP_MS) continue      // the next fix may still come
            iter.remove()
            val a = track.getOrNull(i - 1)
            val b = track.getOrNull(i)
            if (a == null || b == null || b.timeMs - a.timeMs > MAX_GAP_MS ||
                maxOf(a.accuracyM, b.accuracyM) > MAX_ACCURACY_M
            ) {
                withoutPosition++
                continue
            }
            if (p.hit.kind == HitKind.POTHOLE && maxOf(a.speed, b.speed) < MIN_SPEED) {
                notRiding++
                continue
            }
            val k = (p.atMs - a.timeMs).toDouble() / (b.timeMs - a.timeMs)
            out += PlacedHit(
                kind = p.hit.kind,
                lat = a.lat + (b.lat - a.lat) * k,
                lon = a.lon + (b.lon - a.lon) * k,
                accuracyM = maxOf(a.accuracyM, b.accuracyM),
                course = a.course ?: b.course,
                peakG = p.hit.peakG
            )
        }
        return out
    }
}