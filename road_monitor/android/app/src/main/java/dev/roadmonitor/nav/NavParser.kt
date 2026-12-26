package dev.roadmonitor.nav

/**
 * Pure snapshot of a Google Maps notification (no Android types).
 */
data class NavSnapshot(
    val title: String?,
    val text: String?,
    val subText: String?,
    val bigText: String?,
    val category: String?,
    val isOngoing: Boolean,
    val flags: Int,
    val largeIcon: ArgbImage?,
    val template: String? = null,
    val flagNames: List<String> = emptyList()
)

/**
 * Parsed turn-by-turn navigation instruction.
 */
data class NavInstruction(
    val distance: String,
    val instruction: String,
    val eta: String,
    val arrow: ArgbImage?
)

/**
 * Pure parser for Google Maps notifications.
 *
 * Field mapping, confirmed by a capture on the S24 (Android 14, 2026-12-26):
 * - Every navigation post has category "navigation" (channel "1_foreground_1" or "1_2").
 * - distance = title ("0 m", number and unit joined by U+00A0)
 * - instruction = text, else bigText
 * - eta = subText ("39 min · 2.8 km · 23:52 ETA")
 * - arrow = largeIcon (90×90 white on transparent)
 * A post without an arrow or without text is not an instruction: Maps first posts
 * "Starting navigation…" with neither. Returning null keeps the previous instruction
 * (NavRepository); only removing the notification ends navigation.
 */
object NavParser {
    fun parse(snapshot: NavSnapshot): NavInstruction? {
        if (snapshot.category != "navigation" || snapshot.largeIcon == null) return null

        val distance = snapshot.title?.trim().orEmpty()
        val instruction = snapshot.text?.trim().takeUnless { it.isNullOrEmpty() }
            ?: snapshot.bigText?.trim().orEmpty()
        if (instruction.isEmpty()) return null
        val eta = snapshot.subText?.trim().orEmpty()

        return NavInstruction(
            distance = distance,
            instruction = instruction,
            eta = eta,
            arrow = snapshot.largeIcon
        )
    }
}
