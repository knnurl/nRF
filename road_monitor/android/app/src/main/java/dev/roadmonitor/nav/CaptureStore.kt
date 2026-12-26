package dev.roadmonitor.nav

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.notification.StatusBarNotification
import android.util.Log
import android.view.View
import android.widget.FrameLayout
import android.widget.RemoteViews
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Records Google Maps notification events to private app storage under
 * filesDir/captures/<yyyyMMdd-HHmmss>/events.jsonl with deduplicated PNG images.
 *
 * All recording and export work runs on a single background executor so BLE writes and
 * notification parsing never wait for PNG encoding, SHA-1 hashing, or disk I/O.
 */
object CaptureStore {

    private const val TAG = "RoadNav"
    private const val MAX_VALUE_LEN = 500
    private const val CAPTURES_DIR = "captures"
    private const val EXPORTS_DIR = "exports"
    private const val MAX_SESSION_EVENTS = 2000
    private const val MAX_SESSION_BYTES = 50L * 1024L * 1024L

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "RoadNavCapture").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    private var sessionDir: File? = null
    private var lastPostedSignature: String? = null
    private val savedImageFiles = HashSet<String>()
    private var sessionEvents = 0
    private var sessionBytes = 0L

    private val knownFlagConstants: List<Pair<Int, String>> by lazy {
        val list = mutableListOf<Pair<Int, String>>()
        try {
            for (field in Notification::class.java.fields) {
                if (Modifier.isStatic(field.modifiers) &&
                    Modifier.isPublic(field.modifiers) &&
                    field.type == Int::class.javaPrimitiveType &&
                    field.name.startsWith("FLAG_")
                ) {
                    val value = field.getInt(null)
                    if (value != 0) {
                        list.add(value to field.name)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to inspect Notification FLAG_* constants", t)
        }
        list.sortedBy { it.first }
    }

    fun decodeFlagNames(flags: Int): List<String> {
        val names = mutableListOf<String>()
        for ((bit, name) in knownFlagConstants) {
            if ((flags and bit) == bit) {
                names.add(name)
            }
        }
        return names
    }

    fun startNewSession(context: Context) {
        val appCtx = context.applicationContext
        NavRepository.setCaptureNotice(null)
        executor.execute {
            startNewSessionInternal(appCtx)
        }
    }

    fun stopSession() {
        executor.execute {
            sessionDir = null
            lastPostedSignature = null
            sessionEvents = 0
            sessionBytes = 0L
        }
    }

    fun recordPosted(context: Context, sbn: StatusBarNotification) {
        val appCtx = context.applicationContext
        val (contentBmp, bigContentBmp) = renderRemoteViewsOnMainThread(appCtx, sbn.notification)
        executor.execute {
            try {
                if (!NavRepository.recording.value) return@execute
                val dir = ensureSessionDirInternal(appCtx)
                if (checkSessionCap()) return@execute

                val entry = buildEventJson(appCtx, dir, sbn, "posted", contentBmp, bigContentBmp)
                val dedupeKey = buildString {
                    append(entry.optJSONObject("extras")?.toString().orEmpty())
                    append('|')
                    append(entry.optJSONObject("images")?.toString().orEmpty())
                }
                if (dedupeKey == lastPostedSignature) {
                    NavRepository.incrementSkippedCount()
                    return@execute
                }
                lastPostedSignature = dedupeKey

                val writtenBytes = appendJsonLine(dir, entry)
                sessionEvents += 1
                sessionBytes += writtenBytes
                NavRepository.incrementCaptureCount()
                checkSessionCap()
            } finally {
                contentBmp?.recycle()
                bigContentBmp?.recycle()
            }
        }
    }

    fun recordRemoved(context: Context, sbn: StatusBarNotification) {
        val appCtx = context.applicationContext
        val (contentBmp, bigContentBmp) = renderRemoteViewsOnMainThread(appCtx, sbn.notification)
        executor.execute {
            try {
                if (!NavRepository.recording.value) return@execute
                val dir = ensureSessionDirInternal(appCtx)
                if (checkSessionCap()) return@execute

                val entry = buildEventJson(appCtx, dir, sbn, "removed", contentBmp, bigContentBmp)
                lastPostedSignature = null

                val writtenBytes = appendJsonLine(dir, entry)
                sessionEvents += 1
                sessionBytes += writtenBytes
                NavRepository.incrementCaptureCount()
                checkSessionCap()
            } finally {
                contentBmp?.recycle()
                bigContentBmp?.recycle()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun renderRemoteViewsOnMainThread(
        context: Context,
        notification: Notification
    ): Pair<Bitmap?, Bitmap?> {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            return null to null
        }
        val content = renderRemoteViewsBestEffort(context, notification.contentView)
        val bigContent = renderRemoteViewsBestEffort(context, notification.bigContentView)
        return content to bigContent
    }

    fun exportZipAsync(context: Context, onComplete: (File?) -> Unit) {
        val appCtx = context.applicationContext
        executor.execute {
            val result = try {
                exportZipInternal(appCtx)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to export captures", t)
                null
            }
            mainHandler.post { onComplete(result) }
        }
    }

    fun deleteAll(context: Context, onComplete: (() -> Unit)? = null) {
        val appCtx = context.applicationContext
        executor.execute {
            File(appCtx.filesDir, CAPTURES_DIR).deleteRecursively()
            File(appCtx.cacheDir, EXPORTS_DIR).deleteRecursively()
            sessionDir = null
            lastPostedSignature = null
            savedImageFiles.clear()
            sessionEvents = 0
            sessionBytes = 0L
            NavRepository.resetCounts()
            Log.i(TAG, "All captures deleted")
            if (onComplete != null) {
                mainHandler.post { onComplete() }
            }
        }
    }

    private fun startNewSessionInternal(context: Context) {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val dir = File(File(context.filesDir, CAPTURES_DIR), stamp)
        dir.mkdirs()
        sessionDir = dir
        lastPostedSignature = null
        savedImageFiles.clear()
        sessionEvents = 0
        sessionBytes = 0L
        Log.i(TAG, "Capture session started: ${dir.name}")
    }

    private fun ensureSessionDirInternal(context: Context): File {
        val existing = sessionDir
        if (existing != null && existing.exists()) return existing
        startNewSessionInternal(context)
        return sessionDir!!
    }

    private fun checkSessionCap(): Boolean {
        if (sessionEvents >= MAX_SESSION_EVENTS || sessionBytes >= MAX_SESSION_BYTES) {
            val reason = if (sessionEvents >= MAX_SESSION_EVENTS) {
                "Recording stopped: reached $MAX_SESSION_EVENTS-event session cap."
            } else {
                "Recording stopped: reached 50 MB session cap."
            }
            Log.w(TAG, reason)
            NavRepository.setRecording(false)
            NavRepository.setCaptureNotice(reason)
            sessionDir = null
            lastPostedSignature = null
            return true
        }
        return false
    }

    private fun exportZipInternal(context: Context): File? {
        val root = File(context.filesDir, CAPTURES_DIR)
        if (!root.exists() || root.listFiles().isNullOrEmpty()) {
            return null
        }
        val exports = File(context.cacheDir, EXPORTS_DIR)
        if (exports.exists()) {
            exports.listFiles()?.forEach { it.deleteRecursively() }
        }
        exports.mkdirs()

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val zipFile = File(exports, "road_nav_captures_$stamp.zip")

        ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile))).use { zos ->
            zipDirectory(root, root, zos)
        }
        return zipFile
    }

    private fun appendJsonLine(dir: File, obj: JSONObject): Long {
        return try {
            val line = obj.toString() + "\n"
            val bytes = line.toByteArray(Charsets.UTF_8)
            val file = File(dir, "events.jsonl")
            FileOutputStream(file, true).use { fos ->
                fos.write(bytes)
            }
            bytes.size.toLong()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to write capture event", t)
            0L
        }
    }

    private fun buildEventJson(
        context: Context,
        dir: File,
        sbn: StatusBarNotification,
        event: String,
        contentViewBitmap: Bitmap?,
        bigContentViewBitmap: Bitmap?
    ): JSONObject {
        val n = sbn.notification
        val extras = n.extras ?: Bundle.EMPTY
        val flagNames = decodeFlagNames(n.flags)

        val imagesObj = JSONObject()
        val extraImagesObj = JSONObject()

        iconToBitmap(context, n.getLargeIcon())?.let { bmp ->
            try {
                imagesObj.put("largeIcon", saveBitmapOnce(dir, bmp))
            } finally {
                bmp.recycle()
            }
        }
        iconToBitmap(context, n.smallIcon)?.let { bmp ->
            try {
                imagesObj.put("smallIcon", saveBitmapOnce(dir, bmp))
            } finally {
                bmp.recycle()
            }
        }

        val extrasObj = bundleToJson(context, dir, extras, depth = 0, extraImages = extraImagesObj)
        if (extraImagesObj.length() > 0) {
            imagesObj.put("extras", extraImagesObj)
        }

        contentViewBitmap?.let { bmp ->
            imagesObj.put("contentView", saveBitmapOnce(dir, bmp))
        }
        bigContentViewBitmap?.let { bmp ->
            imagesObj.put("bigContentView", saveBitmapOnce(dir, bmp))
        }

        val actionsArr = JSONArray()
        n.actions?.forEach { action ->
            actionsArr.put(action.title?.toString() ?: "")
        }

        val flagsObj = JSONObject().apply {
            put("raw", n.flags)
            put("names", JSONArray(flagNames))
        }

        return JSONObject().apply {
            put("t", System.currentTimeMillis())
            put("event", event)
            put("key", sbn.key)
            put("id", sbn.id)
            put("tag", sbn.tag ?: JSONObject.NULL)
            put("channelId", n.channelId ?: JSONObject.NULL)
            put("category", n.category ?: JSONObject.NULL)
            put("flags", flagsObj)
            put("isOngoing", sbn.isOngoing)
            put("when", n.`when`)
            put("template", extras.getString(Notification.EXTRA_TEMPLATE) ?: JSONObject.NULL)
            put("actions", actionsArr)
            put("extras", extrasObj)
            put("images", imagesObj)
        }
    }

    @Suppress("DEPRECATION")
    private fun bundleToJson(
        context: Context,
        dir: File,
        bundle: Bundle,
        depth: Int,
        extraImages: JSONObject?
    ): JSONObject {
        val out = JSONObject()
        val keys = bundle.keySet()?.sorted().orEmpty()
        for (key in keys) {
            val value = try {
                bundle.get(key)
            } catch (t: Throwable) {
                "error: ${t.message}"
            }
            val item = JSONObject()
            if (value == null) {
                item.put("type", "null")
                item.put("value", JSONObject.NULL)
            } else {
                item.put("type", value.javaClass.simpleName)
                when (value) {
                    is Bundle -> {
                        if (depth < 1) {
                            item.put("value", bundleToJson(context, dir, value, depth + 1, null))
                        } else {
                            item.put("value", truncate("Bundle(keys=${value.keySet().size})"))
                        }
                    }
                    is Bitmap -> {
                        val fileName = saveBitmapOnce(dir, value)
                        extraImages?.put(key, fileName)
                        item.put("value", fileName)
                    }
                    is Icon -> {
                        val bmp = iconToBitmap(context, value)
                        if (bmp != null) {
                            try {
                                val fileName = saveBitmapOnce(dir, bmp)
                                extraImages?.put(key, fileName)
                                item.put("value", fileName)
                            } finally {
                                bmp.recycle()
                            }
                        } else {
                            item.put("value", truncate(value.toString()))
                        }
                    }
                    is ByteArray -> item.put("value", "ByteArray(len=${value.size})")
                    is IntArray -> item.put("value", truncate(value.joinToString(",", "[", "]")))
                    is Array<*> -> item.put("value", truncate(value.joinToString(",", "[", "]")))
                    else -> item.put("value", truncate(value.toString()))
                }
            }
            out.put(key, item)
        }
        return out
    }

    private fun truncate(s: String): String {
        return if (s.length <= MAX_VALUE_LEN) s else s.substring(0, MAX_VALUE_LEN) + "…"
    }

    private fun saveBitmapOnce(dir: File, src: Bitmap): String {
        val argb = if (src.config == Bitmap.Config.ARGB_8888) {
            src
        } else {
            src.copy(Bitmap.Config.ARGB_8888, false)
        }
        try {
            val hash = sha1Hex8(argb)
            val fileName = "img_$hash.png"
            val file = File(dir, fileName)
            if (savedImageFiles.add(fileName) && !file.exists()) {
                FileOutputStream(file).use { fos ->
                    argb.compress(Bitmap.CompressFormat.PNG, 100, fos)
                }
                sessionBytes += file.length()
            }
            return fileName
        } finally {
            if (argb !== src) {
                argb.recycle()
            }
        }
    }

    private fun sha1Hex8(bitmap: Bitmap): String {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val buf = ByteBuffer.allocate(8 + pixels.size * 4)
        buf.putInt(bitmap.width)
        buf.putInt(bitmap.height)
        for (px in pixels) {
            buf.putInt(px)
        }
        val digest = MessageDigest.getInstance("SHA-1").digest(buf.array())
        return buildString(8) {
            for (i in 0 until 4) {
                append(String.format(Locale.US, "%02x", digest[i].toInt() and 0xFF))
            }
        }
    }

    fun iconToBitmap(context: Context, icon: Icon?): Bitmap? {
        if (icon == null) return null
        return try {
            val drawable = icon.loadDrawable(context) ?: return null
            val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: 96
            val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: 96
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, w, h)
            drawable.draw(canvas)
            bitmap
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to load Icon drawable", t)
            null
        }
    }

    private fun renderRemoteViewsBestEffort(context: Context, remoteViews: RemoteViews?): Bitmap? {
        if (remoteViews == null) return null
        return try {
            val density = context.resources.displayMetrics.density
            val widthPx = (400f * density).toInt().coerceAtLeast(1)
            val parent = FrameLayout(context)
            val view = remoteViews.apply(context, parent)
            val widthSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
            val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            view.measure(widthSpec, heightSpec)
            val h = view.measuredHeight.coerceIn(1, (800f * density).toInt())
            view.layout(0, 0, widthPx, h)
            val bmp = Bitmap.createBitmap(widthPx, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            view.draw(canvas)
            bmp
        } catch (_: Throwable) {
            null
        }
    }

    private fun zipDirectory(root: File, current: File, zos: ZipOutputStream) {
        val children = current.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory) {
                zipDirectory(root, child, zos)
            } else {
                val relPath = root.toURI().relativize(child.toURI()).path
                zos.putNextEntry(ZipEntry(relPath))
                FileInputStream(child).use { fis ->
                    fis.copyTo(zos)
                }
                zos.closeEntry()
            }
        }
    }
}
