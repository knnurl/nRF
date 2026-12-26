package dev.roadmonitor.nav

import android.app.Notification
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Icon
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * Listens for Google Maps notifications, records captures when enabled, and feeds parsed
 * instructions into [NavRepository].
 */
class MapsListenerService : NotificationListenerService() {

    companion object {
        private const val TAG = "RoadNav"
        private const val MAPS_PACKAGE = "com.google.android.apps.maps"
    }

    private var activeNavKey: String? = null

    override fun onListenerConnected() {
        super.onListenerConnected()
        NavRepository.setListenerConnected(true)
        Log.i(TAG, "Notification listener connected")
        var foundNav = false
        try {
            activeNotifications?.forEach { sbn ->
                if (sbn.packageName == MAPS_PACKAGE) {
                    if (handlePosted(sbn)) {
                        foundNav = true
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to read active notifications", t)
        }
        if (!foundNav) {
            activeNavKey = null
            NavRepository.clearNavigation()
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        NavRepository.setListenerConnected(false)
        Log.i(TAG, "Notification listener disconnected; requesting rebind")
        try {
            requestRebind(ComponentName(this, MapsListenerService::class.java))
        } catch (t: Throwable) {
            Log.w(TAG, "requestRebind failed", t)
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != MAPS_PACKAGE) return
        handlePosted(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != MAPS_PACKAGE) return
        if (NavRepository.recording.value) {
            CaptureStore.recordRemoved(applicationContext, sbn)
        }
        if (sbn.key == activeNavKey) {
            activeNavKey = null
            NavRepository.clearNavigation()
            Log.i(TAG, "Maps navigation notification removed")
        }
    }

    private fun handlePosted(sbn: StatusBarNotification): Boolean {
        if (NavRepository.recording.value) {
            CaptureStore.recordPosted(applicationContext, sbn)
        }
        val snapshot = toSnapshot(sbn)
        val parsed = NavParser.parse(snapshot)
        if (parsed != null) {
            activeNavKey = sbn.key
            Log.d(TAG, "Parsed nav: dist='${parsed.distance}' arrow=${parsed.arrow != null}")
        }
        NavRepository.updateSnapshot(snapshot, parsed)
        return parsed != null
    }

    private fun toSnapshot(sbn: StatusBarNotification): NavSnapshot {
        val n = sbn.notification
        val extras = n.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val subText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()
        val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val template = extras?.getString(Notification.EXTRA_TEMPLATE)
        val largeIcon = extractLargeIcon(n)

        return NavSnapshot(
            title = title,
            text = text,
            subText = subText,
            bigText = bigText,
            category = n.category,
            isOngoing = sbn.isOngoing,
            flags = n.flags,
            largeIcon = largeIcon,
            template = template,
            flagNames = CaptureStore.decodeFlagNames(n.flags)
        )
    }

    @Suppress("DEPRECATION")
    private fun extractLargeIcon(notification: Notification): ArgbImage? {
        val directIcon = notification.getLargeIcon()
        if (directIcon != null) {
            CaptureStore.iconToBitmap(applicationContext, directIcon)?.let { bmp ->
                try {
                    return bitmapToArgbImage(bmp)
                } finally {
                    bmp.recycle()
                }
            }
        }

        val extra = notification.extras?.get(Notification.EXTRA_LARGE_ICON) ?: return null
        return when (extra) {
            is Icon -> {
                CaptureStore.iconToBitmap(applicationContext, extra)?.let { bmp ->
                    try {
                        bitmapToArgbImage(bmp)
                    } finally {
                        bmp.recycle()
                    }
                }
            }
            is Bitmap -> bitmapToArgbImage(extra)
            else -> null
        }
    }

    private fun bitmapToArgbImage(src: Bitmap): ArgbImage? {
        if (src.width <= 0 || src.height <= 0) return null
        val argb = if (src.config == Bitmap.Config.ARGB_8888) {
            src
        } else {
            val copy = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
            Canvas(copy).drawBitmap(src, 0f, 0f, null)
            copy
        }
        try {
            val pixels = IntArray(argb.width * argb.height)
            argb.getPixels(pixels, 0, argb.width, 0, 0, argb.width, argb.height)
            return ArgbImage(argb.width, argb.height, pixels)
        } finally {
            if (argb !== src) {
                argb.recycle()
            }
        }
    }
}
