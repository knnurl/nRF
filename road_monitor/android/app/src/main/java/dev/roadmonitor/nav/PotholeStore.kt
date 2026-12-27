package dev.roadmonitor.nav

import android.content.Context
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class PotholeUiState(
    val mapping: Boolean = false,
    val warnings: Boolean = false,
    val spots: List<Spot> = emptyList()
)

/**
 * The pothole map and its two switches, kept in the app's private storage (excluded from
 * backups: it says where the rider goes). Main thread only; files are written on their own.
 */
object PotholeStore {
    private const val TAG = "RoadNav"
    private const val FILE = "potholes.tsv"
    private const val PREFS = "road_nav_prefs"
    private const val KEY_MAPPING = "map_potholes"
    private const val KEY_WARNINGS = "warn_potholes"

    private val io = Executors.newSingleThreadExecutor()
    private var map: PotholeMap? = null
    private val _state = MutableStateFlow(PotholeUiState())
    val state: StateFlow<PotholeUiState> = _state.asStateFlow()

    fun init(context: Context) {
        if (map != null) return
        val file = File(context.filesDir, FILE)
        val spots = try {
            if (file.exists()) PotholeMap.parse(file.readText()) else emptyList()
        } catch (t: Throwable) {
            Log.e(TAG, "Can't read the pothole map; keeping a copy", t)
            file.copyTo(File(context.filesDir, "$FILE.unreadable"), overwrite = true)
            emptyList()
        }
        map = PotholeMap(spots)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _state.value = PotholeUiState(
            mapping = prefs.getBoolean(KEY_MAPPING, false),
            warnings = prefs.getBoolean(KEY_WARNINGS, false),
            spots = spots
        )
    }

    fun setMapping(context: Context, on: Boolean) = setSwitch(context, KEY_MAPPING, on) { it.copy(mapping = on) }

    fun setWarnings(context: Context, on: Boolean) = setSwitch(context, KEY_WARNINGS, on) { it.copy(warnings = on) }

    fun add(context: Context, hits: List<PlacedHit>) = change(context) { m ->
        hits.forEach { m.add(it, System.currentTimeMillis()) }
    }

    fun remove(context: Context, id: Int) = change(context) { it.remove(id) }

    fun markReported(context: Context, id: Int) = change(context) { it.markReported(id, System.currentTimeMillis()) }

    private fun setSwitch(context: Context, key: String, on: Boolean, update: (PotholeUiState) -> PotholeUiState) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(key, on).apply()
        _state.value = update(_state.value)
    }

    private fun change(context: Context, edit: (PotholeMap) -> Unit) {
        val m = map ?: return
        edit(m)
        _state.value = _state.value.copy(spots = m.spots)
        val text = m.toText()
        val dir = context.filesDir
        io.execute {
            try {                                       // whole file or nothing
                val tmp = File(dir, "$FILE.tmp")
                tmp.writeText(text)
                if (!tmp.renameTo(File(dir, FILE))) Log.e(TAG, "Can't save the pothole map")
            } catch (t: Throwable) {
                Log.e(TAG, "Can't save the pothole map", t)
            }
        }
    }
}