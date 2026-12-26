package dev.roadmonitor.nav

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils

object TextRender {

    private const val MAX_SIZE_PX = 24
    private const val MIN_SIZE_PX = 12
    private const val MAX_LINES = 2

    /**
     * Renders [text] in white anti-aliased medium-weight sans-serif, centred, into a
     * [w] x [h] alpha mask. Picks the largest font size from 24 px down to 12 px that fits
     * in at most 2 lines within [w] x [h]; at 12 px, ellipsizes the end of line 2.
     */
    fun renderText(text: String, w: Int = 144, h: Int = 32): AlphaImage {
        if (w <= 0 || h <= 0) {
            return AlphaImage(0, 0, ByteArray(0))
        }
        val clean = text.trim()
        if (clean.isEmpty()) {
            return AlphaImage(w, h, ByteArray(w * h))
        }

        val paint = TextPaint().apply {
            isAntiAlias = true
            color = Color.WHITE
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }

        var chosenLayout: StaticLayout? = null
        for (sizePx in MAX_SIZE_PX downTo MIN_SIZE_PX) {
            paint.textSize = sizePx.toFloat()
            val candidate = StaticLayout.Builder.obtain(clean, 0, clean.length, paint, w)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(false)
                .build()
            if (candidate.lineCount <= MAX_LINES && candidate.height <= h) {
                chosenLayout = candidate
                break
            }
        }

        val layout = chosenLayout ?: run {
            paint.textSize = MIN_SIZE_PX.toFloat()
            StaticLayout.Builder.obtain(clean, 0, clean.length, paint, w)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(false)
                .setMaxLines(MAX_LINES)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build()
        }

        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            val dy = ((h - layout.height) / 2f).coerceAtLeast(0f)
            canvas.save()
            canvas.translate(0f, dy)
            layout.draw(canvas)
            canvas.restore()

            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            val alpha = ByteArray(w * h)
            for (i in pixels.indices) {
                alpha[i] = ((pixels[i] ushr 24) and 0xFF).toByte()
            }
            return AlphaImage(w, h, alpha)
        } finally {
            bitmap.recycle()
        }
    }
}
