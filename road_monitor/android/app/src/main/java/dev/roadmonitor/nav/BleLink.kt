package dev.roadmonitor.nav

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.UUID

/**
 * Thin Android BLE GATT client for Road Nav.
 *
 * - Before scanning, checks BluetoothManager.getConnectedDevices(GATT) for an already-connected
 *   "road_monitor" (e.g. held by a serial logger app) and connects directly.
 * - First connection scans up to 10 s for device name "road_monitor", saves its address,
 *   and connects with autoConnect=false.
 * - Subsequent connections use connectGatt(context, true, ..., TRANSPORT_LE).
 * - Requests MTU 247 then discovers services (with 10 s timeout); never touches other services,
 *   never bonds, and never requests HIGH connection priority.
 * - Turns on the board's road notifications (spec section 11), if it has them, before any write.
 * - Serializes writes in a single queue with one operation in flight, 1 s write watchdog,
 *   and image-chunk queue hygiene.
 */
@SuppressLint("MissingPermission")
class BleLink(
    private val context: Context,
    private val onReady: () -> Unit,
    private val onStatusChanged: (String) -> Unit,
    private val onMessageWritten: (ByteArray) -> Unit,
    private val onRoad: (RoadMessage) -> Unit
) {
    companion object {
        private const val TAG = "RoadNav"
        private const val BOARD_NAME = "road_monitor"
        private const val PREFS_NAME = "road_nav_prefs"
        private const val KEY_BOARD_ADDRESS = "board_address"

        private const val SCAN_TIMEOUT_MS = 10_000L
        private const val RESCAN_DELAY_MS = 5_000L
        private const val ERROR_RECONNECT_DELAY_MS = 1_000L
        private const val MTU_REQUEST = 247
        private const val MTU_FALLBACK_MS = 2_000L
        private const val DISCOVERY_TIMEOUT_MS = 10_000L
        private const val BUSY_RETRY_MS = 20L
        private const val MAX_BUSY_RETRIES = 25
        private const val WRITE_WATCHDOG_MS = 1_000L
        private val CCC_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // Normal disconnect statuses where autoConnect recovers cleanly:
        // 0 = success, 8 = supervision timeout, 19 = remote terminated, 22 = local host terminated
        private val NORMAL_DISCONNECT_STATUSES = setOf(0, 8, 19, 22)
    }

    private data class QueuedWrite(
        val msg: ScheduledMessage,
        var retries: Int = 0
    ) {
        val bytes: ByteArray get() = msg.bytes
        val label: String get() = msg.label
        val imageSlot: Int? get() = msg.imageSlot
        val imageId: Int? get() = msg.imageId
    }

    private val handler = Handler(Looper.getMainLooper())
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager.adapter

    private var started = false
    private var btReceiverRegistered = false
    private var scanning = false
    private var gatt: BluetoothGatt? = null
    private var navChar: BluetoothGattCharacteristic? = null
    private var pendingNavChar: BluetoothGattCharacteristic? = null   // until the link is set up
    private var usingAutoConnect = false
    private var servicesDiscoveryStarted = false

    private val queue = ArrayDeque<QueuedWrite>()
    private var inFlight: QueuedWrite? = null

    var currentMtu: Int = 23
        private set

    val isReady: Boolean
        get() = gatt != null && navChar != null

    val savedAddress: String?
        get() = prefs.getString(KEY_BOARD_ADDRESS, null)

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            handler.post {
                if (!started) return@post
                when (state) {
                    BluetoothAdapter.STATE_OFF,
                    BluetoothAdapter.STATE_TURNING_OFF -> {
                        Log.i(TAG, "Bluetooth turned off; closing GATT and clearing queue")
                        handler.removeCallbacks(rescanRunnable)
                        handler.removeCallbacks(errorReconnectRunnable)
                        stopScanInternal()
                        closeGattInternal()
                        updateState("Bluetooth off")
                    }

                    BluetoothAdapter.STATE_ON -> {
                        Log.i(TAG, "Bluetooth turned on; reconnecting")
                        connectOrScan()
                    }
                }
            }
        }
    }

    fun start() {
        handler.post {
            if (started) return@post
            started = true
            registerBtReceiver()
            NavRepository.updateBleState {
                it.copy(forwarding = true, savedAddress = savedAddress)
            }
            connectOrScan()
        }
    }

    fun stop() {
        handler.post {
            started = false
            unregisterBtReceiver()
            handler.removeCallbacksAndMessages(null)
            stopScanInternal()
            closeGattInternal()
            NavRepository.updateBleState { it.copy(forwarding = false) }
            updateState("Idle")
        }
    }

    fun forgetBoard() {
        handler.post {
            prefs.edit().remove(KEY_BOARD_ADDRESS).apply()
            handler.removeCallbacks(rescanRunnable)
            handler.removeCallbacks(errorReconnectRunnable)
            stopScanInternal()
            closeGattInternal()
            NavRepository.updateBleState { it.copy(savedAddress = null) }
            Log.i(TAG, "Forgot saved board address")
            if (started) {
                connectOrScan()
            } else {
                updateState("Idle")
            }
        }
    }

    fun enqueueAll(messages: List<ScheduledMessage>) {
        if (messages.isEmpty()) return
        handler.post {
            if (!isReady) return@post
            // Drop older queued chunks for any slot that has a newer image in this batch.
            val newSlotIds = HashMap<Int, Int>()
            for (msg in messages) {
                if (msg.imageSlot != null && msg.imageId != null) {
                    newSlotIds[msg.imageSlot] = msg.imageId
                }
            }
            if (newSlotIds.isNotEmpty()) {
                val iter = queue.iterator()
                while (iter.hasNext()) {
                    val existing = iter.next()
                    val slot = existing.imageSlot ?: continue
                    val incomingId = newSlotIds[slot] ?: continue
                    if (existing.imageId != incomingId) {
                        iter.remove()
                    }
                }
            }

            for (msg in messages) {
                queue.addLast(QueuedWrite(msg))
            }
            pumpQueue()
        }
    }

    /** Ahead of everything queued: a warning can't wait behind an image. Safe between chunks. */
    fun sendNow(bytes: ByteArray, label: String) {
        handler.post {
            if (!isReady) return@post
            queue.removeAll { it.bytes[0] == bytes[0] }
            queue.addFirst(QueuedWrite(ScheduledMessage(bytes, label)))
            pumpQueue()
        }
    }

    private fun registerBtReceiver() {
        if (btReceiverRegistered) return
        try {
            val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(btStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(btStateReceiver, filter)
            }
            btReceiverRegistered = true
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to register Bluetooth state receiver", t)
        }
    }

    private fun unregisterBtReceiver() {
        if (!btReceiverRegistered) return
        btReceiverRegistered = false
        try {
            context.unregisterReceiver(btStateReceiver)
        } catch (_: Throwable) {
        }
    }

    private val rescanRunnable = Runnable {
        if (started && savedAddress == null) {
            connectOrScan()
        }
    }

    private val errorReconnectRunnable = Runnable {
        if (started) {
            connectOrScan()
        }
    }

    private fun connectOrScan() {
        if (!started) return
        val bt = adapter
        if (bt == null || !bt.isEnabled) {
            updateState("Bluetooth off")
            return
        }

        val addr = savedAddress
        if (addr != null) {
            connectToAddress(bt, addr, autoConnect = true)
            return
        }

        // Check if another app (e.g. serial logger) is already connected to road_monitor.
        val alreadyConnected = findAlreadyConnectedBoard()
        if (alreadyConnected != null) {
            val foundAddr = alreadyConnected.address
            prefs.edit().putString(KEY_BOARD_ADDRESS, foundAddr).apply()
            NavRepository.updateBleState { it.copy(savedAddress = foundAddr) }
            Log.i(TAG, "Found already-connected $BOARD_NAME at $foundAddr")
            connectDevice(alreadyConnected, autoConnect = false)
            return
        }

        startScan(bt)
    }

    private fun findAlreadyConnectedBoard(): BluetoothDevice? {
        return try {
            btManager.getConnectedDevices(BluetoothProfile.GATT)
                .firstOrNull { it.name == BOARD_NAME }
        } catch (t: Throwable) {
            Log.w(TAG, "getConnectedDevices(GATT) failed", t)
            null
        }
    }

    private fun startScan(bt: BluetoothAdapter) {
        val scanner: BluetoothLeScanner? = bt.bluetoothLeScanner
        if (scanner == null) {
            updateState("BLE scanner unavailable")
            return
        }
        stopScanInternal()
        scanning = true
        updateState("Searching for $BOARD_NAME…")

        val filter = ScanFilter.Builder()
            .setDeviceName(BOARD_NAME)
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        try {
            scanner.startScan(listOf(filter), settings, scanCallback)
            handler.postDelayed(scanTimeoutRunnable, SCAN_TIMEOUT_MS)
            Log.i(TAG, "Started BLE scan for $BOARD_NAME")
        } catch (t: Throwable) {
            scanning = false
            Log.e(TAG, "Failed to start BLE scan", t)
            updateState("Scan failed: ${t.message}")
            scheduleRescan()
        }
    }

    private val scanTimeoutRunnable = Runnable {
        if (!scanning) return@Runnable
        stopScanInternal()
        updateState("Board not found; retrying…")
        scheduleRescan()
    }

    private fun scheduleRescan() {
        handler.removeCallbacks(rescanRunnable)
        if (started && savedAddress == null) {
            handler.postDelayed(rescanRunnable, RESCAN_DELAY_MS)
        }
    }

    private fun stopScanInternal() {
        handler.removeCallbacks(scanTimeoutRunnable)
        if (!scanning) return
        scanning = false
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Throwable) {
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            handler.post {
                if (!scanning || !started) return@post
                stopScanInternal()
                val addr = device.address
                prefs.edit().putString(KEY_BOARD_ADDRESS, addr).apply()
                NavRepository.updateBleState { it.copy(savedAddress = addr) }
                Log.i(TAG, "Found $BOARD_NAME at $addr")
                connectDevice(device, autoConnect = false)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            handler.post {
                scanning = false
                handler.removeCallbacks(scanTimeoutRunnable)
                Log.w(TAG, "BLE scan failed: errorCode=$errorCode; retrying in ${RESCAN_DELAY_MS}ms")
                updateState("Scan failed ($errorCode); retrying…")
                scheduleRescan()
            }
        }
    }

    private fun connectToAddress(bt: BluetoothAdapter, address: String, autoConnect: Boolean) {
        try {
            val device = bt.getRemoteDevice(address)
            connectDevice(device, autoConnect)
        } catch (t: Throwable) {
            Log.e(TAG, "Invalid saved address $address", t)
            prefs.edit().remove(KEY_BOARD_ADDRESS).apply()
            connectOrScan()
        }
    }

    private fun connectDevice(device: BluetoothDevice, autoConnect: Boolean) {
        closeGattInternal()
        usingAutoConnect = autoConnect
        updateState(if (autoConnect) "Waiting for board…" else "Connecting…")
        Log.i(TAG, "connectGatt(${device.address}, autoConnect=$autoConnect)")
        gatt = device.connectGatt(context, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun closeGattInternal() {
        handler.removeCallbacks(mtuFallbackRunnable)
        handler.removeCallbacks(discoveryTimeoutRunnable)
        handler.removeCallbacks(busyRetryRunnable)
        handler.removeCallbacks(writeWatchdogRunnable)
        queue.clear()
        inFlight = null
        navChar = null
        pendingNavChar = null
        servicesDiscoveryStarted = false
        currentMtu = 23
        try {
            gatt?.disconnect()
        } catch (_: Throwable) {
        }
        try {
            gatt?.close()
        } catch (_: Throwable) {
        }
        gatt = null
    }

    private val mtuFallbackRunnable = Runnable {
        val g = gatt ?: return@Runnable
        if (!servicesDiscoveryStarted) {
            Log.w(TAG, "MTU callback timed out; starting service discovery with MTU=$currentMtu")
            startServiceDiscovery(g)
        }
    }

    private val discoveryTimeoutRunnable = Runnable {
        if (gatt != null && navChar == null) {
            resetLink("service discovery timed out")
        }
    }

    private fun resetLink(reason: String) {
        Log.w(TAG, "Resetting BLE link: $reason")
        closeGattInternal()
        if (!started) {
            updateState("Idle")
            return
        }
        updateState("$reason; reconnecting…")
        handler.removeCallbacks(errorReconnectRunnable)
        handler.postDelayed(errorReconnectRunnable, ERROR_RECONNECT_DELAY_MS)
    }

    private fun startServiceDiscovery(g: BluetoothGatt) {
        servicesDiscoveryStarted = true
        updateState("Discovering services…")
        handler.removeCallbacks(discoveryTimeoutRunnable)
        handler.postDelayed(discoveryTimeoutRunnable, DISCOVERY_TIMEOUT_MS)
        if (!g.discoverServices()) {
            resetLink("discoverServices() returned false")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (g !== gatt) return@post
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        Log.i(TAG, "Connected to ${g.device.address} (status=$status)")
                        servicesDiscoveryStarted = false
                        currentMtu = 23
                        NavRepository.updateBleState { it.copy(mtu = 23) }
                        updateState("Negotiating MTU…")
                        val requested = g.requestMtu(MTU_REQUEST)
                        if (requested) {
                            handler.postDelayed(mtuFallbackRunnable, MTU_FALLBACK_MS)
                        } else {
                            startServiceDiscovery(g)
                        }
                    }

                    BluetoothProfile.STATE_DISCONNECTED -> {
                        Log.i(TAG, "Disconnected (status=$status)")
                        handler.removeCallbacks(mtuFallbackRunnable)
                        handler.removeCallbacks(discoveryTimeoutRunnable)
                        handler.removeCallbacks(busyRetryRunnable)
                        handler.removeCallbacks(writeWatchdogRunnable)
                        queue.clear()
                        inFlight = null
                        navChar = null
                        pendingNavChar = null
                        servicesDiscoveryStarted = false

                        if (!started) {
                            updateState("Idle")
                            return@post
                        }

                        if (status !in NORMAL_DISCONNECT_STATUSES) {
                            // Error disconnect (e.g. 133, 257): close GATT and reconnect after ~1 s.
                            resetLink("Disconnected (status=$status)")
                            return@post
                        }

                        if (!usingAutoConnect) {
                            val addr = savedAddress
                            closeGattInternal()
                            if (addr != null) {
                                adapter?.let { connectToAddress(it, addr, autoConnect = true) }
                            } else {
                                connectOrScan()
                            }
                        } else {
                            updateState("Disconnected (auto-reconnecting…)")
                        }
                    }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            handler.post {
                if (g !== gatt) return@post
                handler.removeCallbacks(mtuFallbackRunnable)
                currentMtu = if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) mtu else 23
                NavRepository.updateBleState { it.copy(mtu = currentMtu) }
                Log.i(TAG, "MTU changed to $currentMtu (status=$status)")
                if (!servicesDiscoveryStarted) {
                    startServiceDiscovery(g)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            handler.post {
                if (g !== gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    resetLink("service discovery failed ($status)")
                    return@post
                }
                val service = g.getService(NavProtocol.SERVICE_UUID)
                val ch = service?.getCharacteristic(NavProtocol.CHAR_UUID)
                if (ch == null) {
                    Log.w(TAG, "Nav service/characteristic missing on board")
                    handler.removeCallbacks(discoveryTimeoutRunnable)
                    navChar = null
                    updateState("board firmware has no nav service")
                    return@post
                }
                pendingNavChar = ch
                // One GATT operation at a time: writes start once the board has confirmed
                // the subscription. The discovery timeout still covers this step.
                val road = service.getCharacteristic(RoadProtocol.CHAR_UUID)
                if (road == null || !subscribe(g, road)) {
                    Log.i(TAG, "No road channel on this board firmware")
                    linkReady()
                }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            handler.post {
                if (g !== gatt || navChar != null) return@post
                Log.i(TAG, "Road notifications on (status=$status)")
                linkReady()
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) = received(g, characteristic, value)

        @Deprecated("Called on Android 12 only")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) =
            received(g, characteristic, characteristic.value ?: ByteArray(0))

        private fun received(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            if (ch.uuid != RoadProtocol.CHAR_UUID) return
            val message = RoadProtocol.decode(value.copyOf()) ?: return
            handler.post { if (g === gatt) onRoad(message) }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            handler.post {
                if (g !== gatt) return@post
                handler.removeCallbacks(writeWatchdogRunnable)
                handler.removeCallbacks(busyRetryRunnable)
                val finished = inFlight ?: return@post
                inFlight = null
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    val now = System.currentTimeMillis()
                    NavRepository.updateBleState {
                        it.copy(
                            lastMessage = finished.label,
                            lastMessageTimeMs = now,
                            bytesSent = it.bytesSent + finished.bytes.size
                        )
                    }
                    onMessageWritten(finished.bytes)
                } else {
                    Log.w(TAG, "Write failed: status=$status (${finished.label})")
                    onWriteFailed(finished)
                }
                pumpQueue()
            }
        }
    }

    private fun linkReady() {
        handler.removeCallbacks(discoveryTimeoutRunnable)
        navChar = pendingNavChar ?: return
        updateState("Connected")
        Log.i(TAG, "Nav characteristic ready (MTU=$currentMtu)")
        onReady()
    }

    @Suppress("DEPRECATION")
    private fun subscribe(g: BluetoothGatt, ch: BluetoothGattCharacteristic): Boolean {
        val ccc = ch.getDescriptor(CCC_UUID) ?: return false
        if (!g.setCharacteristicNotification(ch, true)) return false
        val on = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(ccc, on) == BluetoothStatusCodes.SUCCESS
        } else {
            ccc.value = on
            g.writeDescriptor(ccc)
        }
    }

    private val busyRetryRunnable = Runnable {
        val current = inFlight ?: return@Runnable
        inFlight = null
        queue.addFirst(current)
        pumpQueue()
    }

    private val writeWatchdogRunnable = Runnable {
        if (inFlight == null) return@Runnable
        NavRepository.updateBleState { it.copy(failedWrites = it.failedWrites + 1) }
        resetLink("write timed out")
    }

    private fun onWriteFailed(failed: QueuedWrite) {
        NavRepository.updateBleState { it.copy(failedWrites = it.failedWrites + 1) }
        val slot = failed.imageSlot
        val id = failed.imageId
        if (slot != null && id != null) {
            val remaining = queue.mapTo(ArrayList(queue.size)) { it.msg }
            NavScheduler.dropFailedImageRemainder(remaining, slot, id)
            queue.clear()
            for (m in remaining) {
                queue.addLast(QueuedWrite(m))
            }
        }
    }

    private fun pumpQueue() {
        if (inFlight != null) return
        val g = gatt ?: return
        val ch = navChar ?: return
        val next = queue.removeFirstOrNull() ?: return

        inFlight = next
        when (writeNow(g, ch, next.bytes)) {
            WriteResult.STARTED -> {
                handler.removeCallbacks(writeWatchdogRunnable)
                handler.postDelayed(writeWatchdogRunnable, WRITE_WATCHDOG_MS)
            }

            WriteResult.BUSY -> {
                if (next.retries < MAX_BUSY_RETRIES) {
                    next.retries += 1
                    handler.postDelayed(busyRetryRunnable, BUSY_RETRY_MS)
                } else {
                    Log.w(TAG, "Write busy retries exhausted (${next.label})")
                    inFlight = null
                    onWriteFailed(next)
                    pumpQueue()
                }
            }

            WriteResult.FAILED -> {
                Log.w(TAG, "Write start failed (${next.label})")
                inFlight = null
                onWriteFailed(next)
                pumpQueue()
            }
        }
    }

    private enum class WriteResult { STARTED, BUSY, FAILED }

    @Suppress("DEPRECATION")
    private fun writeNow(
        g: BluetoothGatt,
        ch: BluetoothGattCharacteristic,
        bytes: ByteArray
    ): WriteResult {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            when (val code = g.writeCharacteristic(
                ch,
                bytes,
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            )) {
                BluetoothStatusCodes.SUCCESS -> WriteResult.STARTED
                BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY -> WriteResult.BUSY
                else -> {
                    Log.w(TAG, "writeCharacteristic returned $code")
                    WriteResult.FAILED
                }
            }
        } else {
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            ch.value = bytes
            if (g.writeCharacteristic(ch)) WriteResult.STARTED else WriteResult.BUSY
        }
    }

    private fun updateState(status: String) {
        NavRepository.updateBleState { it.copy(connectionState = status) }
        onStatusChanged(status)
    }
}
