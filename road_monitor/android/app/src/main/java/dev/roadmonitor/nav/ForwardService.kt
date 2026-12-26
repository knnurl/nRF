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
import android.os.Build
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
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val scheduler = NavScheduler()
    private lateinit var bleLink: BleLink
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
            onMessageWritten = { scheduler.onMessageWritten(SystemClock.elapsedRealtime()) }
        )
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
        bleLink.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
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

        val notification = buildNotification(status)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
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
