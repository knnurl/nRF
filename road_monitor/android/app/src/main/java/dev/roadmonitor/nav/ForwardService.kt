package dev.roadmonitor.nav

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service that owns [BleLink] and [NavScheduler], collects [NavRepository.instruction],
 * keeps the pothole map ([LocationTracker], [HitPlacer], [PotholeStore]) while it is on,
 * and holds a renewable PARTIAL_WAKE_LOCK while navigating so the 5 s ticker keeps running
 * with the screen off.
 */
class ForwardService : Service() {

    companion object {
        private const val TAG = "RoadNav"
        private const val CHANNEL_ID = "road_nav_forwarding"
        private const val NOTIFICATION_ID = 1001

        private const val TICK_MS = 1_000L
        private const val WAKE_LOCK_TIMEOUT_MS = 60_000L

        const val ACTION_START = "dev.roadmonitor.nav.ACTION_START"
        const val ACTION_STOP = "dev.roadmonitor.nav.ACTION_STOP"
        const val ACTION_FORGET = "dev.roadmonitor.nav.ACTION_FORGET"
        const val ACTION_SEND_TEST = "dev.roadmonitor.nav.ACTION_SEND_TEST"
        /** The pothole map or its location permission was switched while forwarding. */
        const val ACTION_MAP_CHANGED = "dev.roadmonitor.nav.ACTION_MAP_CHANGED"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val scheduler = NavScheduler()
    private lateinit var bleLink: BleLink
    private lateinit var tracker: LocationTracker
    private var placer = HitPlacer()
    private var lastWarning: Int? = null
    private var status = "Searching"
    private var wakeLock: PowerManager.WakeLock? = null

    private var collectorJob: Job? = null
    private var tickerJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RoadNav:Forwarding").apply {
            setReferenceCounted(false)
        }
        bleLink = BleLink(
            context = applicationContext,
            onReady = { handleBleReady() },
            onStatusChanged = { status -> updateForegroundNotification(status) },
            onMessageWritten = { bytes ->
                // A warning doesn't keep the board's directions alive, so it doesn't count here.
                if (bytes[0] != RoadProtocol.TYPE_HAZARD) {
                    scheduler.onMessageWritten(SystemClock.elapsedRealtime())
                }
            },
            onRoad = { handleRoad(it) }
        )
        PotholeStore.init(applicationContext)
        tracker = LocationTracker(applicationContext) { handleFix(it) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Log.i(TAG, "ForwardService stopping")
                stopForwarding()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_FORGET -> {
                bleLink.forgetBoard()
                return START_STICKY
            }

            ACTION_MAP_CHANGED -> {
                if (collectorJob != null && ensureForeground(status)) applyMapping()
                return START_STICKY
            }

            ACTION_SEND_TEST -> {
                if (!ensureForeground("Forwarding test pattern")) {
                    return START_NOT_STICKY
                }
                startForwarding()
                sendTestPattern()
                return START_STICKY
            }

            else -> {
                if (!ensureForeground("Searching")) {
                    return START_NOT_STICKY
                }
                startForwarding()
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        stopForwarding()
        cancelForegroundNotification()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForwarding() {
        bleLink.start()
        applyMapping()
        if (collectorJob == null) {
            collectorJob = scope.launch {
                NavRepository.instruction.collect { instruction ->
                    handleInstructionUpdate(instruction)
                }
            }
        }
        if (tickerJob == null) {
            tickerJob = scope.launch {
                while (isActive) {
                    delay(TICK_MS)
                    onPeriodicTick()
                }
            }
        }
    }

    private fun stopForwarding() {
        NavRepository.updateBleState { it.copy(forwarding = false) }
        collectorJob?.cancel()
        collectorJob = null
        tickerJob?.cancel()
        tickerJob = null
        releaseWakeLock()
        tracker.stop()
        bleLink.stop()
        NavRepository.updateRoad { it.copy(board = null, warningM = null) }
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun applyMapping() {
        if (PotholeStore.state.value.mapping) tracker.start() else tracker.stop()
    }

    private fun handleRoad(message: RoadMessage) {
        when (message) {
            is RoadState -> NavRepository.updateRoad { it.copy(board = message) }
            is RoadHit -> {
                Log.i(TAG, "Hit #${message.seq} ${message.kind}, ${message.ageMs} ms ago")
                if (PotholeStore.state.value.mapping) {
                    keep(placer.onHit(message, SystemClock.elapsedRealtime()))
                }
            }
        }
    }

    private fun handleFix(fix: Fix) {
        keep(placer.onFix(fix))
        val map = PotholeStore.state.value
        val ahead = if (map.warnings) HazardWatcher.ahead(fix, map.spots) else null
        if (bleLink.isReady && (ahead != null || lastWarning != null)) {
            bleLink.sendNow(RoadProtocol.encodeHazard(ahead), "0x04 pothole ahead: ${ahead ?: "none"}")
        }
        lastWarning = ahead
        NavRepository.updateRoad {
            it.copy(gps = "Within ${fix.accuracyM.toInt()} m", warningM = ahead)
        }
    }

    private fun keep(placed: List<PlacedHit>) {
        if (placed.isNotEmpty()) PotholeStore.add(applicationContext, placed)
        NavRepository.updateRoad {
            it.copy(withoutPosition = placer.withoutPosition, notRiding = placer.notRiding)
        }
    }

    private fun handleBleReady() {
        val msgs = scheduler.onLinkReady(SystemClock.elapsedRealtime(), bleLink.currentMtu)
        if (msgs.isNotEmpty()) {
            Log.i(TAG, "BLE ready; sending full current state (${msgs.size} packets)")
            bleLink.enqueueAll(msgs)
            updateForegroundNotification("Forwarding")
        }
    }

    private fun handleInstructionUpdate(instruction: NavInstruction?) {
        if (instruction == null) {
            releaseWakeLock()
            val msgs = scheduler.onNavigationEnded(bleLink.isReady)
            if (msgs.isNotEmpty()) {
                bleLink.enqueueAll(msgs)
            }
            return
        }

        renewWakeLock()
        val arrowMask = Images.toAlphaMask(instruction.arrow, NavProtocol.ARROW_W, NavProtocol.ARROW_H)
        val textMask = TextRender.renderText(instruction.instruction, NavProtocol.TEXT_W, NavProtocol.TEXT_H)
        val msgs = scheduler.onInstructionUpdate(
            arrowMask = arrowMask,
            textMask = textMask,
            distance = instruction.distance,
            nowMs = SystemClock.elapsedRealtime(),
            mtu = bleLink.currentMtu,
            linkReady = bleLink.isReady
        )
        if (msgs.isNotEmpty()) {
            bleLink.enqueueAll(msgs)
            updateForegroundNotification("Forwarding")
        }
    }

    private fun onPeriodicTick() {
        if (scheduler.isNavigating) {
            renewWakeLock()
        } else {
            releaseWakeLock()
        }
        val msgs = scheduler.onTick(
            nowMs = SystemClock.elapsedRealtime(),
            mtu = bleLink.currentMtu,
            linkReady = bleLink.isReady
        )
        if (msgs.isNotEmpty()) {
            bleLink.enqueueAll(msgs)
        }
    }

    private fun sendTestPattern() {
        val arrowMask = NavProtocol.buildTestLeftArrow()
        val textMask = TextRender.renderText(
            "Test: turn left onto Test Road",
            NavProtocol.TEXT_W,
            NavProtocol.TEXT_H
        )
        val msgs = scheduler.onTestPattern(
            arrowMask = arrowMask,
            textMask = textMask,
            distance = "123 m",
            nowMs = SystemClock.elapsedRealtime(),
            mtu = bleLink.currentMtu,
            linkReady = bleLink.isReady
        )
        if (msgs.isNotEmpty()) {
            bleLink.enqueueAll(msgs)
            updateForegroundNotification("Forwarding")
        }
    }

    private fun renewWakeLock() {
        try {
            wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to acquire wake lock", t)
        }
    }

    private fun releaseWakeLock() {
        try {
            val wl = wakeLock
            if (wl != null && wl.isHeld) {
                wl.release()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to release wake lock", t)
        }
    }

    private fun ensureForeground(status: String): Boolean {
        val hasBtConnect = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasBtConnect) {
            Log.w(TAG, "Cannot start foreground service: BLUETOOTH_CONNECT not granted")
            NavRepository.updateBleState {
                it.copy(forwarding = false, connectionState = "Missing BLUETOOTH_CONNECT permission")
            }
            stopSelf()
            return false
        }

        this.status = status
        val notification = buildNotification(status)
        val link = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        return try {
            val map = PotholeStore.state.value.mapping && LocationTracker.allowed(this)
            try {
                startForeground(
                    NOTIFICATION_ID, notification,
                    if (map) link or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else link
                )
            } catch (e: SecurityException) {
                // Restarted by Android in the background: location isn't allowed from there.
                if (!map) throw e
                Log.w(TAG, "No location while restarted in the background", e)
                startForeground(NOTIFICATION_ID, notification, link)
            }
            true
        } catch (e: SecurityException) {
            Log.e(TAG, "startForeground failed (SecurityException)", e)
            NavRepository.updateBleState {
                it.copy(forwarding = false, connectionState = "Foreground start denied: ${e.message}")
            }
            stopSelf()
            false
        } catch (e: ForegroundServiceStartNotAllowedException) {
            Log.e(TAG, "startForeground not allowed in current state", e)
            NavRepository.updateBleState {
                it.copy(forwarding = false, connectionState = "Foreground start not allowed")
            }
            stopSelf()
            false
        }
    }

    private fun updateForegroundNotification(status: String) {
        this.status = status
        if (!NavRepository.bleState.value.forwarding) return
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(status))
    }

    private fun cancelForegroundNotification() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIFICATION_ID)
    }

    private fun buildNotification(status: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Road Nav: $status")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Road Nav BLE Forwarding",
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)
    }
}
