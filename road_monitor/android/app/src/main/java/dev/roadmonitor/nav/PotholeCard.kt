package dev.roadmonitor.nav

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val CONFIRMED = Color(0xFFF2B33D)       // the board's warning colour
private val CANDIDATE = Color(0xFF9AA0A6)
private val REPORTED = Color(0xFF3CCB7F)
private const val LIST_FIRST = 10

private fun colour(s: Spot) = if (s.reportedMs != null) REPORTED else if (s.confirmed) CONFIRMED else CANDIDATE

/** The rider's potholes: switches, overview, list, export, and the way to a council report. */
@Composable
fun PotholeCard(forwarding: Boolean) {
    val context = LocalContext.current
    PotholeStore.init(context.applicationContext)
    val map by PotholeStore.state.collectAsState()
    val road by NavRepository.road.collectAsState()
    var selected by rememberSaveable { mutableStateOf<Int?>(null) }
    var showAll by rememberSaveable { mutableStateOf(false) }
    var askReported by rememberSaveable { mutableStateOf<Int?>(null) }
    var askDelete by rememberSaveable { mutableStateOf<Int?>(null) }

    fun mapping(on: Boolean) {
        PotholeStore.setMapping(context, on)
        if (forwarding) {
            context.startService(
                Intent(context, ForwardService::class.java).setAction(ForwardService.ACTION_MAP_CHANGED)
            )
        }
    }

    val locationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (LocationTracker.allowed(context)) {
            mapping(true)
        } else {
            Toast.makeText(context, "The pothole map needs precise location", Toast.LENGTH_LONG).show()
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Potholes", style = MaterialTheme.typography.titleMedium)
            SwitchRow(
                "Map potholes on my rides",
                "Uses GPS while forwarding runs. Stays on this phone.",
                map.mapping
            ) { on ->
                if (on && !LocationTracker.allowed(context)) {
                    locationLauncher.launch(
                        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
                    )
                } else {
                    mapping(on)
                }
            }
            SwitchRow(
                "Warn me before known potholes",
                "On the board's display, about 5 seconds ahead. Needs the map switched on.",
                map.warnings && map.mapping,
                enabled = map.mapping
            ) { PotholeStore.setWarnings(context, it) }

            Text(
                "GPS: ${road.gps}\nRoad: ${roadText(road.board)}" +
                    (road.warningM?.let { "\nPothole ahead: $it m" } ?: "") +
                    (if (road.notRiding + road.withoutPosition > 0) {
                        "\nHits left out: ${road.notRiding} while not riding, ${road.withoutPosition} without good GPS"
                    } else ""),
                style = MaterialTheme.typography.bodySmall
            )

            val spots = map.spots.sortedWith(
                compareByDescending<Spot> { it.confirmed && it.reportedMs == null }
                    .thenByDescending { it.passes + it.marks }.thenByDescending { it.lastMs }
            )
            if (spots.isEmpty()) {
                Text(
                    "None yet. A pothole appears here after you hit it, and counts as confirmed after a " +
                        "second pass or a press of the board's button B.",
                    style = MaterialTheme.typography.bodySmall
                )
                return@Column
            }

            Overview(spots, selected) { selected = it }
            Text(
                "${spots.count { it.confirmed }} confirmed, ${spots.count { !it.confirmed }} seen once, " +
                    "${spots.count { it.reportedMs != null }} reported. Tap a dot.",
                style = MaterialTheme.typography.bodySmall
            )
            val chosen = spots.firstOrNull { it.id == selected }
            val listed = listOfNotNull(chosen) + spots.filter { it.id != selected }
                .take(if (showAll) spots.size else LIST_FIRST)
            for (s in listed) {
                HorizontalDivider()
                SpotRow(
                    s,
                    onShow = { open(context, "geo:0,0?q=${s.lat},${s.lon}(Pothole+${s.id})", "No map app found") },
                    onReport = {
                        if (open(context, PotholeExport.reportUrl(s), "No browser found")) askReported = s.id
                    },
                    onDelete = { askDelete = s.id }
                )
            }
            if (!showAll && spots.size > listed.size) {
                TextButton(onClick = { showAll = true }) { Text("Show all ${spots.size}") }
            }
            HorizontalDivider()
            Text("Share the map (places and dates, never your route)", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    share(context, "potholes.kml", "application/vnd.google-earth.kml+xml", PotholeExport.kml(spots))
                }) { Text("For Google My Maps") }
                OutlinedButton(onClick = {
                    share(context, "potholes.geojson", "application/geo+json", PotholeExport.geoJson(spots))
                }) { Text("GeoJSON") }
            }
        }
    }

    askReported?.let { id ->
        AlertDialog(
            onDismissRequest = { askReported = null },
            title = { Text("Did you send the report?") },
            text = { Text("It only reaches the council once you have submitted it on FixMyStreet and confirmed their email.") },
            confirmButton = {
                TextButton(onClick = { PotholeStore.markReported(context, id); askReported = null }) { Text("Yes, sent") }
            },
            dismissButton = { TextButton(onClick = { askReported = null }) { Text("Not yet") } }
        )
    }
    askDelete?.let { id ->
        AlertDialog(
            onDismissRequest = { askDelete = null },
            title = { Text("Delete pothole $id?") },
            text = { Text("For example when it has been repaired, or was a kerb.") },
            confirmButton = {
                TextButton(onClick = { PotholeStore.remove(context, id); askDelete = null }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { askDelete = null }) { Text("Keep") } }
        )
    }
}

private fun roadText(s: RoadState?): String = when {
    s == null -> "not connected"
    s.className == null -> "no class yet"
    s.realModel -> s.className + if (s.stopped) ", stopped" else ""
    else -> "${s.className} (desk stand-in, not a road condition)"
}

@Composable
private fun SwitchRow(title: String, note: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, enabled = enabled, onCheckedChange = onChange)
    }
}

@Composable
private fun SpotRow(s: Spot, onShow: () -> Unit, onReport: () -> Unit, onDelete: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        val state = when {
            s.reportedMs != null -> "reported ${day(s.reportedMs)}"
            s.confirmed -> "confirmed"
            else -> "seen once: may be a kerb or a drain cover"
        }
        Text("Pothole ${s.id}, $state", style = MaterialTheme.typography.bodyMedium, color = colour(s))
        val facts = listOfNotNull(
            if (s.passes > 0) "${s.passes} ${if (s.passes == 1) "pass" else "passes"}, up to ${String.format(Locale.US, "%.1f", s.peakG)} g" else null,
            if (s.marks > 0) "marked by you" else null,
            s.course?.let { "going ${Geo.compass(it)}" },
            "last ${day(s.lastMs)}"
        )
        Text(facts.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
        Row {
            TextButton(onClick = onShow) { Text("Show on map") }
            if (s.confirmed && s.reportedMs == null) TextButton(onClick = onReport) { Text("Report to council") }
            TextButton(onClick = onDelete) { Text("Delete") }
        }
    }
}

/** All potholes to scale, north up. Without streets: "Show on map" opens the place in Maps. */
@Composable
private fun Overview(spots: List<Spot>, selected: Int?, onSelect: (Int) -> Unit) {
    val measurer = rememberTextMeasurer()
    val lat0 = spots.map { it.lat }.average()
    val lon0 = spots.map { it.lon }.average()
    val points = spots.map { it to Offset(Geo.east(lat0, lon0, it.lon).toFloat(), -Geo.north(lat0, it.lat).toFloat()) }
    val minX = points.minOf { it.second.x }
    val maxX = points.maxOf { it.second.x }
    val minY = points.minOf { it.second.y }
    val maxY = points.maxOf { it.second.y }
    val middle = Offset((minX + maxX) / 2, (minY + maxY) / 2)

    // metres -> pixels, with a margin; at least 100 m across
    fun scale(size: Size) = minOf(
        size.width * 0.86f / maxOf(maxX - minX, 100f), size.height * 0.78f / maxOf(maxY - minY, 100f)
    )
    fun place(p: Offset, size: Size) = Offset(size.width / 2, size.height / 2) + (p - middle) * scale(size)

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(220.dp)
            .background(Color(0xFF101214), RoundedCornerShape(8.dp))
            .pointerInput(points) {
                detectTapGestures { tap ->
                    val sz = Size(size.width.toFloat(), size.height.toFloat())
                    points.minByOrNull { (place(it.second, sz) - tap).getDistanceSquared() }?.let { onSelect(it.first.id) }
                }
            }
    ) {
        for ((s, p) in points.sortedBy { it.first.confirmed }) {
            val at = place(p, size)
            if (s.confirmed) drawCircle(colour(s), 6.dp.toPx(), at) else drawCircle(colour(s), 5.dp.toPx(), at, style = Stroke(2.dp.toPx()))
            if (s.id == selected) drawCircle(Color.White, 10.dp.toPx(), at, style = Stroke(2.dp.toPx()))
        }
        val k = scale(size)
        val bar = listOf(20, 50, 100, 200, 500, 1000, 2000, 5000, 10_000, 20_000, 50_000).lastOrNull { it * k < size.width / 3 } ?: 20
        val y = size.height - 10.dp.toPx()
        drawLine(CANDIDATE, Offset(12.dp.toPx(), y), Offset(12.dp.toPx() + bar * k, y), 2.dp.toPx())
        val style = TextStyle(color = CANDIDATE, fontSize = 11.sp)
        drawText(measurer, if (bar < 1000) "$bar m" else "${bar / 1000} km", Offset(12.dp.toPx(), y - 18.dp.toPx()), style)
        drawText(measurer, "N ↑", Offset(size.width - 34.dp.toPx(), 8.dp.toPx()), style)
    }
}

private fun day(ms: Long) = SimpleDateFormat("d MMM yyyy", Locale.getDefault()).format(Date(ms))

private fun open(context: Context, uri: String, failed: String): Boolean = try {
    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
    true
} catch (_: Throwable) {
    Toast.makeText(context, failed, Toast.LENGTH_LONG).show()
    false
}

private fun share(context: Context, name: String, type: String, text: String) {
    val file = File(context.cacheDir, "exports/$name")
    file.parentFile?.mkdirs()
    file.writeText(text)
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val send = Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, "Share potholes"))
}