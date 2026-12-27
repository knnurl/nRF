package dev.roadmonitor.nav

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas as ComposeCanvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    RoadNavScreen()
                }
            }
        }
    }
}

@Composable
private fun RoadNavScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val instruction by NavRepository.instruction.collectAsState()
    val snapshot by NavRepository.latestSnapshot.collectAsState()
    val recording by NavRepository.recording.collectAsState()
    val captureCount by NavRepository.captureCount.collectAsState()
    val skippedCount by NavRepository.skippedCount.collectAsState()
    val captureNotice by NavRepository.captureNotice.collectAsState()
    val listenerConnected by NavRepository.listenerConnected.collectAsState()
    val bleState by NavRepository.bleState.collectAsState()

    var hasAccess by remember { mutableStateOf(isNotificationAccessGranted(context)) }
    var pendingServiceAction by remember { mutableStateOf<String?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val btGranted = hasRequiredBlePermissions(context)
        val action = pendingServiceAction
        pendingServiceAction = null
        if (btGranted && action != null) {
            sendForwardServiceAction(context, action)
        } else if (!btGranted) {
            Toast.makeText(
                context,
                "Bluetooth permissions are required for forwarding",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    fun startWithPermissions(action: String) {
        val toRequest = requestableBlePermissions().filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (hasRequiredBlePermissions(context) && toRequest.isEmpty()) {
            sendForwardServiceAction(context, action)
        } else if (hasRequiredBlePermissions(context)) {
            // Only POST_NOTIFICATIONS is missing; request it or forward anyway.
            pendingServiceAction = action
            permissionLauncher.launch(toRequest.toTypedArray())
        } else {
            pendingServiceAction = action
            permissionLauncher.launch(toRequest.toTypedArray())
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasAccess = isNotificationAccessGranted(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "Road Nav",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold
        )

        // BLE forwarding card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("BLE Board Forwarding", style = MaterialTheme.typography.titleMedium)

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            if (bleState.forwarding) {
                                sendForwardServiceAction(context, ForwardService.ACTION_STOP)
                            } else {
                                startWithPermissions(ForwardService.ACTION_START)
                            }
                        }
                    ) {
                        Text(if (bleState.forwarding) "Stop forwarding" else "Start forwarding")
                    }
                    OutlinedButton(
                        onClick = { startWithPermissions(ForwardService.ACTION_SEND_TEST) }
                    ) {
                        Text("Send test pattern")
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            if (bleState.forwarding) {
                                sendForwardServiceAction(context, ForwardService.ACTION_FORGET)
                            } else {
                                context.getSharedPreferences("road_nav_prefs", Context.MODE_PRIVATE)
                                    .edit()
                                    .remove("board_address")
                                    .apply()
                                NavRepository.updateBleState { it.copy(savedAddress = null) }
                            }
                            Toast.makeText(context, "Board address forgotten", Toast.LENGTH_SHORT).show()
                        }
                    ) {
                        Text("Forget board")
                    }
                    OutlinedButton(onClick = { openAppInfoSettings(context) }) {
                        Text("Battery: set Unrestricted")
                    }
                }
                Text(
                    text = "Hint: App info → Battery → Unrestricted (Samsung stops background apps otherwise).",
                    style = MaterialTheme.typography.bodySmall
                )

                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                MonoLine("state", bleState.connectionState)
                MonoLine("board", bleState.savedAddress ?: "not paired")
                MonoLine("mtu", "${bleState.mtu} (payload ${bleState.mtu - 3} B)")
                MonoLine(
                    "last msg",
                    if (bleState.lastMessageTimeMs > 0L) {
                        "${bleState.lastMessage} @ ${formatTime(bleState.lastMessageTimeMs)}"
                    } else {
                        bleState.lastMessage
                    }
                )
                MonoLine("bytes sent", "${bleState.bytesSent}   failed writes: ${bleState.failedWrites}")
            }
        }

        PotholeCard(forwarding = bleState.forwarding)

        // Notification access card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val statusText = when {
                    hasAccess && listenerConnected -> "Granted (listener connected)"
                    hasAccess -> "Granted (waiting for service bind)"
                    else -> "Not granted"
                }
                Text(
                    text = "Notification access: $statusText",
                    style = MaterialTheme.typography.titleMedium
                )
                Button(onClick = { openNotificationAccessSettings(context) }) {
                    Text("Grant notification access")
                }
                Text(
                    text = "If the switch is greyed out: App info → ⋮ → Allow restricted settings.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        // Capture controls card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Record captures", style = MaterialTheme.typography.titleMedium)
                    Switch(
                        checked = recording,
                        onCheckedChange = { enabled ->
                            NavRepository.setRecording(enabled)
                            if (enabled) {
                                CaptureStore.startNewSession(context)
                            } else {
                                CaptureStore.stopSession()
                            }
                        }
                    )
                }
                Text(
                    text = "Captured: $captureCount   Skipped duplicates: $skippedCount",
                    style = MaterialTheme.typography.bodyMedium
                )
                captureNotice?.let { notice ->
                    Text(
                        text = notice,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { exportCaptures(context) }) {
                        Text("Export")
                    }
                    OutlinedButton(onClick = {
                        CaptureStore.deleteAll(context) {
                            Toast.makeText(context, "Captures deleted", Toast.LENGTH_SHORT).show()
                        }
                    }) {
                        Text("Delete captures")
                    }
                }
            }
        }

        // Board preview card (240x240 scaled 2x with nearest-neighbour)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Board preview: nav view (240×240, 2×)", style = MaterialTheme.typography.titleMedium)
                BoardPreview(instruction = instruction)
            }
        }

        // Raw snapshot & parsed fields card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text("Last Maps snapshot", style = MaterialTheme.typography.titleMedium)
                if (snapshot == null) {
                    Text("No Google Maps notification received yet.", style = MaterialTheme.typography.bodySmall)
                } else {
                    val s = snapshot!!
                    MonoLine("title", s.title)
                    MonoLine("text", s.text)
                    MonoLine("subText", s.subText)
                    MonoLine("category", s.category)
                    MonoLine(
                        "flags",
                        "0x${s.flags.toString(16)} ${s.flagNames.joinToString(", ")}"
                    )
                    MonoLine("template", s.template)
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))

                Text("Parsed instruction", style = MaterialTheme.typography.titleMedium)
                if (instruction == null) {
                    Text("Not navigating", style = MaterialTheme.typography.bodySmall)
                } else {
                    val nav = instruction!!
                    MonoLine("distance", nav.distance)
                    MonoLine("instruction", nav.instruction)
                    MonoLine("eta", nav.eta)
                    MonoLine("arrow", if (nav.arrow != null) "${nav.arrow.w}×${nav.arrow.h}" else "none")
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
private fun MonoLine(label: String, value: String?) {
    Text(
        text = "$label: ${value ?: "null"}",
        style = MaterialTheme.typography.bodySmall,
        fontFamily = FontFamily.Monospace
    )
}

@Composable
private fun BoardPreview(instruction: NavInstruction?) {
    val context = LocalContext.current
    val montserrat = remember {
        ResourcesCompat.getFont(context, R.font.montserrat_medium) ?: Typeface.DEFAULT
    }
    val previewBitmap = remember(instruction) {
        renderBoardPreviewBitmap(instruction, montserrat)
    }
    val imageBitmap = remember(previewBitmap) { previewBitmap.asImageBitmap() }
    val sizeDp = with(LocalDensity.current) { 480.toDp() }

    ComposeCanvas(modifier = Modifier.size(sizeDp)) {
        drawImage(
            image = imageBitmap,
            dstOffset = IntOffset.Zero,
            dstSize = IntSize(size.width.toInt(), size.height.toInt()),
            filterQuality = FilterQuality.None
        )
    }
}

/*
 * The board's nav view (road_monitor/src/ui.c), for the 240x240 preview. Keep in step with
 * ui.c: ring 8 px; arrow centred 50 px above the middle; distance row centred 12 px below
 * it (number Montserrat 48, unit Montserrat 20, 6 px apart, on one baseline); text image
 * centred 62 px below. The road-class ring colour comes from the board, so a neutral track
 * is drawn here.
 */
private const val BOARD_TEXT = 0xFFF2F2F2.toInt()
private const val BOARD_DIM = 0xFF9AA0A6.toInt()
private const val BOARD_TRACK = 0xFF2A2D33.toInt()
private const val BOARD_RING_W = 8f
private const val NAV_ARROW_Y = -50
private const val NAV_DIST_Y = 12
private const val NAV_TEXT_Y = 62
private const val NUM_SIZE = 48f   // Montserrat 48: line height 52, baseline 9 from the bottom
private const val NUM_LINE_H = 52
private const val NUM_BASE = 9
private const val UNIT_SIZE = 20f
private const val DIST_GAP = 6f

/**
 * Renders the board's 240x240 nav view from the exact bytes sent over BLE: the arrow and
 * text masks and the distance after NavProtocol's ASCII cleaning, in the board's font.
 */
private fun renderBoardPreviewBitmap(instruction: NavInstruction?, font: Typeface): Bitmap {
    val bmp = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    canvas.drawColor(Color.TRANSPARENT)
    canvas.drawCircle(120f, 120f, 120f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK })
    canvas.drawCircle(120f, 120f, 120f - BOARD_RING_W / 2, Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = BOARD_TRACK
        style = Paint.Style.STROKE
        strokeWidth = BOARD_RING_W
    })

    if (instruction == null) {
        canvas.drawText("No active nav", 120f, 127f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = BOARD_DIM
            textSize = UNIT_SIZE
            textAlign = Paint.Align.CENTER
            typeface = font
        })
        return bmp
    }

    val arrowMask = Images.toAlphaMask(instruction.arrow, NavProtocol.ARROW_W, NavProtocol.ARROW_H)
    blitAlphaMask(bmp, arrowMask, 120 - arrowMask.w / 2, 120 + NAV_ARROW_Y - arrowMask.h / 2)
    val textMask = TextRender.renderText(instruction.instruction, NavProtocol.TEXT_W, NavProtocol.TEXT_H)
    blitAlphaMask(bmp, textMask, 120 - textMask.w / 2, 120 + NAV_TEXT_Y - textMask.h / 2)

    // The board splits the distance at its first space: "120 m" -> "120" large, "m" small.
    val msg = NavProtocol.encodeDistance(instruction.distance)
    val sent = String(msg, 1, msg.size - 1, Charsets.US_ASCII)
    val space = sent.indexOf(' ')
    val num = if (space >= 0) sent.substring(0, space) else sent
    val unit = if (space >= 0) sent.substring(space + 1) else ""
    val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = BOARD_TEXT
        textSize = NUM_SIZE
        typeface = font
    }
    val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = BOARD_DIM
        textSize = UNIT_SIZE
        typeface = font
    }
    val numW = numPaint.measureText(num)
    val unitW = unitPaint.measureText(unit)
    val left = 120f - (numW + DIST_GAP + unitW) / 2
    val baseline = (120 + NAV_DIST_Y + NUM_LINE_H / 2 - NUM_BASE).toFloat()
    canvas.drawText(num, left, baseline, numPaint)
    canvas.drawText(unit, left + numW + DIST_GAP, baseline, unitPaint)
    return bmp
}

/** Draws a mask as the board does: its alpha blended in the board's text colour on black. */
private fun blitAlphaMask(target: Bitmap, mask: AlphaImage, dstX: Int, dstY: Int) {
    for (y in 0 until mask.h) {
        val ty = dstY + y
        if (ty !in 0 until target.height) continue
        for (x in 0 until mask.w) {
            val tx = dstX + x
            if (tx !in 0 until target.width) continue
            val a = mask.getUnsigned(x, y)
            if (a > 0) {
                val v = 0xF2 * a / 255
                target.setPixel(tx, ty, (0xFF shl 24) or (v shl 16) or (v shl 8) or v)
            }
        }
    }
}

private fun hasRequiredBlePermissions(context: Context): Boolean {
    return ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
        PackageManager.PERMISSION_GRANTED &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
        PackageManager.PERMISSION_GRANTED
}

private fun requestableBlePermissions(): List<String> = buildList {
    add(Manifest.permission.BLUETOOTH_SCAN)
    add(Manifest.permission.BLUETOOTH_CONNECT)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        add(Manifest.permission.POST_NOTIFICATIONS)
    }
}

private fun sendForwardServiceAction(context: Context, action: String) {
    val intent = Intent(context, ForwardService::class.java).setAction(action)
    if (action == ForwardService.ACTION_STOP || action == ForwardService.ACTION_FORGET) {
        context.startService(intent)
    } else {
        ContextCompat.startForegroundService(context, intent)
    }
}

private fun isNotificationAccessGranted(context: Context): Boolean {
    val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
        ?: return false
    val cn = ComponentName(context, MapsListenerService::class.java)
    return flat.split(':').any { ComponentName.unflattenFromString(it) == cn }
}

private fun openNotificationAccessSettings(context: Context) {
    val cn = ComponentName(context, MapsListenerService::class.java)
    val detailIntent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).apply {
        putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, cn.flattenToString())
    }
    try {
        context.startActivity(detailIntent)
    } catch (_: Throwable) {
        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }
}

private fun openAppInfoSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null)
    )
    context.startActivity(intent)
}

private fun exportCaptures(context: Context) {
    CaptureStore.exportZipAsync(context) { zipFile ->
        if (zipFile == null) {
            Toast.makeText(context, "No captures to export", Toast.LENGTH_SHORT).show()
            return@exportZipAsync
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", zipFile)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(sendIntent, "Export Road Nav captures"))
    }
}

private fun formatTime(epochMs: Long): String {
    return SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(epochMs))
}
