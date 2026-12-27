package dev.roadmonitor.nav

import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Files and texts made from the map. Only potholes leave the phone, never the ride. Pure. */
object PotholeExport {
    private fun day(ms: Long) = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ms))
    private fun deg(v: Double) = String.format(Locale.US, "%.6f", v)

    /** What the rider's own data supports, and no more. */
    fun describe(s: Spot): String = buildString {
        append("Pothole at ${deg(s.lat)}, ${deg(s.lon)} (GPS, within about ${s.accuracyM.toInt().coerceAtLeast(3)} m)")
        s.course?.let { append(", on the side travelling ${Geo.compass(it)}") }
        append(".")
        if (s.passes > 0) {
            append(" The motion sensor on my bicycle recorded a hard jolt here on ")
            append(if (s.passes == 1) "one pass" else "${s.passes} separate passes")
            append(if (day(s.firstMs) == day(s.lastMs)) " on ${day(s.lastMs)}" else " between ${day(s.firstMs)} and ${day(s.lastMs)}")
            append(String.format(Locale.US, ", up to %.1f g.", s.peakG))
        }
        if (s.marks > 0) append(" I also marked it while riding.")
    }

    /**
     * FixMyStreet's report form, filled in, for the browser: it finds the council, shows
     * reports already made there, and takes a photo. The rider checks and submits it there.
     */
    fun reportUrl(s: Spot): String {
        val detail = URLEncoder.encode(describe(s), "UTF-8")
        return "https://www.fixmystreet.com/report/new?latitude=${deg(s.lat)}&longitude=${deg(s.lon)}" +
            "&title=Pothole&detail=$detail"
    }

    fun geoJson(spots: List<Spot>): String = spots.joinToString(
        ",\n", "{\"type\":\"FeatureCollection\",\"features\":[\n", "\n]}\n"
    ) { s ->
        "{\"type\":\"Feature\",\"geometry\":{\"type\":\"Point\",\"coordinates\":[${deg(s.lon)},${deg(s.lat)}]}," +
            "\"properties\":{\"confirmed\":${s.confirmed},\"passes\":${s.passes},\"marked_by_rider\":${s.marks}," +
            "\"peak_g\":${String.format(Locale.US, "%.1f", s.peakG)}," +
            "\"travelling\":${s.course?.let { "\"${Geo.compass(it)}\"" } ?: "null"}," +
            "\"accuracy_m\":${s.accuracyM.toInt()},\"first\":\"${day(s.firstMs)}\",\"last\":\"${day(s.lastMs)}\"," +
            "\"reported\":${s.reportedMs?.let { "\"${day(it)}\"" } ?: "null"}}}"
    }

    /** For Google My Maps and Google Earth. */
    fun kml(spots: List<Spot>): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<kml xmlns=\"http://www.opengis.net/kml/2.2\"><Document>")
        append("<name>Potholes</name>\n")
        for (s in spots) {
            append("<Placemark><name>${if (s.confirmed) "Pothole" else "Possible pothole"} ${s.id}</name>")
            append("<description>${describe(s)}</description>")
            append("<Point><coordinates>${deg(s.lon)},${deg(s.lat)}</coordinates></Point></Placemark>\n")
        }
        append("</Document></kml>\n")
    }
}