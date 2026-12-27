package dev.roadmonitor.nav

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class BleUiState(
    val forwarding: Boolean = false,
    val connectionState: String = "Idle",
    val savedAddress: String? = null,
    val mtu: Int = 23,
    val lastMessage: String = "—",
    val lastMessageTimeMs: Long = 0L,
    val bytesSent: Long = 0L,
    val failedWrites: Int = 0
)

/** Live road-channel and GPS status; the map itself is in [PotholeStore]. */
data class RoadUiState(
    val board: RoadState? = null,
    val gps: String = "Off",
    val withoutPosition: Int = 0,
    val notRiding: Int = 0,
    val warningM: Int? = null
)

/**
 * App-wide singleton holding the latest Google Maps navigation state, capture counters,
 * and BLE forwarding status.
 */
object NavRepository {
    private val _instruction = MutableStateFlow<NavInstruction?>(null)
    val instruction: StateFlow<NavInstruction?> = _instruction.asStateFlow()

    private val _latestSnapshot = MutableStateFlow<NavSnapshot?>(null)
    val latestSnapshot: StateFlow<NavSnapshot?> = _latestSnapshot.asStateFlow()

    private val _recording = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = _recording.asStateFlow()

    private val _captureCount = MutableStateFlow(0)
    val captureCount: StateFlow<Int> = _captureCount.asStateFlow()

    private val _skippedCount = MutableStateFlow(0)
    val skippedCount: StateFlow<Int> = _skippedCount.asStateFlow()

    private val _captureNotice = MutableStateFlow<String?>(null)
    val captureNotice: StateFlow<String?> = _captureNotice.asStateFlow()

    private val _listenerConnected = MutableStateFlow(false)
    val listenerConnected: StateFlow<Boolean> = _listenerConnected.asStateFlow()

    private val _bleState = MutableStateFlow(BleUiState())
    val bleState: StateFlow<BleUiState> = _bleState.asStateFlow()

    private val _road = MutableStateFlow(RoadUiState())
    val road: StateFlow<RoadUiState> = _road.asStateFlow()

    fun updateRoad(transform: (RoadUiState) -> RoadUiState) {
        _road.value = transform(_road.value)
    }

    fun updateSnapshot(snapshot: NavSnapshot, parsed: NavInstruction?) {
        _latestSnapshot.value = snapshot
        if (parsed != null) {
            _instruction.value = parsed
        }
    }

    fun clearNavigation() {
        _instruction.value = null
    }

    fun setRecording(enabled: Boolean) {
        _recording.value = enabled
    }

    fun incrementCaptureCount() {
        _captureCount.value += 1
    }

    fun incrementSkippedCount() {
        _skippedCount.value += 1
    }

    fun resetCounts() {
        _captureCount.value = 0
        _skippedCount.value = 0
        _captureNotice.value = null
    }

    fun setCaptureNotice(notice: String?) {
        _captureNotice.value = notice
    }

    fun setListenerConnected(connected: Boolean) {
        _listenerConnected.value = connected
    }

    fun updateBleState(transform: (BleUiState) -> BleUiState) {
        _bleState.value = transform(_bleState.value)
    }
}
