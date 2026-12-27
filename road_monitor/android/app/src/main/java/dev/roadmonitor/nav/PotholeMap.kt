package dev.roadmonitor.nav

import java.util.Locale

/**
 * One pothole: hits close together, riding the same way. Times are epoch ms.
 * [passes] counts separate detected passes, [marks] button presses.
 */
data class Spot(
    val id: Int,
    val lat: Double,
    val lon: Double,
    val accuracyM: Float,
    val course: Float?,
    val passes: Int,
    val marks: Int,
    val peakG: Float,
    val firstMs: Long,
    val lastMs: Long,
    val reportedMs: Long? = null
) {
    /** One hit can be a kerb or a drain cover: it takes a second pass, or the rider's word. */
    val confirmed: Boolean get() = passes >= 2 || marks > 0
}

/** The rider's pothole map. Pure; [toText] and [parse] keep it in one small file. */
class PotholeMap(initial: List<Spot> = emptyList()) {
    companion object {
        // Accuracy is the radius holding 68 % of fixes: two passes differ by up to ~2.5 times it.
        const val MERGE_PER_ACCURACY = 2.5
        const val MERGE_M = 8.0
        const val MERGE_MAX_M = 15.0
        const val SAME_WAY_DEG = 90f          // the other side of the road is another pothole
        const val NEW_PASS_MS = 600_000L
        private const val HEADER = "road_monitor potholes v1"

        /** Skips lines it can't read, so one bad line never loses the map. */
        fun parse(text: String): List<Spot> = text.lineSequence().drop(1).mapNotNull { line ->
            val f = line.split('\t')
            runCatching {
                Spot(
                    f[0].toInt(), f[1].toDouble(), f[2].toDouble(), f[3].toFloat(), f[4].toFloatOrNull(),
                    f[5].toInt(), f[6].toInt(), f[7].toFloat(), f[8].toLong(), f[9].toLong(), f[10].toLongOrNull()
                )
            }.getOrNull()
        }.toList()
    }

    private val list = initial.toMutableList()
    val spots: List<Spot> get() = list.toList()

    fun add(hit: PlacedHit, nowMs: Long): Spot {
        val i = list.indices
            .filter { sameWay(list[it].course, hit.course) }
            .map { it to Geo.distance(list[it].lat, list[it].lon, hit.lat, hit.lon) }
            .filter { (k, d) ->
                d <= (maxOf(list[k].accuracyM, hit.accuracyM) * MERGE_PER_ACCURACY).coerceIn(MERGE_M, MERGE_MAX_M)
            }
            .minByOrNull { it.second }?.first
        val mark = hit.kind == HitKind.BUTTON
        if (i == null) {
            val spot = Spot(
                (list.maxOfOrNull { it.id } ?: 0) + 1, hit.lat, hit.lon, hit.accuracyM, hit.course,
                if (mark) 0 else 1, if (mark) 1 else 0, hit.peakG, nowMs, nowMs
            )
            list += spot
            return spot
        }
        val s = list[i]
        val newPass = !mark && (s.passes == 0 || nowMs - s.lastMs >= NEW_PASS_MS)
        // A press only roughly says where: detected hits set the place, averaged over passes.
        val w = if (mark) 0.0 else 1.0 / (s.passes + 1)
        list[i] = s.copy(
            lat = s.lat + (hit.lat - s.lat) * w,
            lon = s.lon + (hit.lon - s.lon) * w,
            accuracyM = minOf(s.accuracyM, hit.accuracyM),
            course = s.course ?: hit.course,
            passes = s.passes + if (newPass) 1 else 0,
            marks = s.marks + if (mark) 1 else 0,
            peakG = maxOf(s.peakG, hit.peakG),
            lastMs = nowMs
        )
        return list[i]
    }

    fun remove(id: Int) {
        list.removeAll { it.id == id }
    }

    fun markReported(id: Int, nowMs: Long) {
        val i = list.indexOfFirst { it.id == id }
        if (i >= 0) list[i] = list[i].copy(reportedMs = nowMs)
    }

    fun toText(): String = buildString {
        append(HEADER).append('\n')
        for (s in list) {
            append(String.format(Locale.US, "%d\t%.7f\t%.7f\t%.1f\t", s.id, s.lat, s.lon, s.accuracyM))
            append(s.course?.let { String.format(Locale.US, "%.0f", it) } ?: "-")
            append(String.format(Locale.US, "\t%d\t%d\t%.2f\t%d\t%d\t", s.passes, s.marks, s.peakG, s.firstMs, s.lastMs))
            append(s.reportedMs ?: "-").append('\n')
        }
    }

    private fun sameWay(a: Float?, b: Float?) = a == null || b == null || Geo.angle(a, b) < SAME_WAY_DEG
}