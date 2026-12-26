package dev.roadmonitor.nav

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure ARGB_8888 image representation (no Android dependencies).
 */
class ArgbImage(
    val w: Int,
    val h: Int,
    val pixels: IntArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ArgbImage) return false
        return w == other.w && h == other.h && pixels.contentEquals(other.pixels)
    }

    override fun hashCode(): Int {
        var result = w
        result = 31 * result + h
        result = 31 * result + pixels.contentHashCode()
        return result
    }
}

/**
 * Single-channel 8-bit alpha mask (0 = background, 255 = full colour), row-major.
 */
class AlphaImage(
    val w: Int,
    val h: Int,
    val alpha: ByteArray
) {
    fun getUnsigned(x: Int, y: Int): Int = alpha[y * w + x].toInt() and 0xFF

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AlphaImage) return false
        return w == other.w && h == other.h && alpha.contentEquals(other.alpha)
    }

    override fun hashCode(): Int {
        var result = w
        result = 31 * result + h
        result = 31 * result + alpha.contentHashCode()
        return result
    }
}

object Images {

    private const val OPAQUE_ALPHA_THRESHOLD = 250
    private const val MASK_CROP_THRESHOLD = 16

    /**
     * Converts an ARGB image into a centred, aspect-ratio-preserving alpha mask of size
     * [outW] x [outH].
     *
     * Rules:
     * - If at least 5 % of pixels have alpha < 250 (icon on a transparent background):
     *   mask = alpha * L / 255, where L = luminance if opaque pixels' mean luminance >= 128
     *   (light icon), or 255 - luminance if < 128 (dark icon).
     * - Otherwise (opaque image): luminance, inverted when the mean luminance is > 128.
     * - Cropped to the bounding box of mask > 16, scaled (area-average when shrinking,
     *   bilinear when enlarging), and centred in [outW] x [outH] padded with 0.
     */
    fun toAlphaMask(src: ArgbImage?, outW: Int = 80, outH: Int = 80): AlphaImage {
        val empty = AlphaImage(outW, outH, ByteArray(outW * outH))
        if (src == null || src.w <= 0 || src.h <= 0 || src.pixels.size < src.w * src.h) {
            return empty
        }
        if (outW <= 0 || outH <= 0) {
            return AlphaImage(max(0, outW), max(0, outH), ByteArray(0))
        }

        val count = src.w * src.h
        var transparentCount = 0
        var opaqueCount = 0
        var opaqueLumSum = 0.0
        var allLumSum = 0.0

        for (i in 0 until count) {
            val px = src.pixels[i]
            val a = (px ushr 24) and 0xFF
            val lum = luminance(px)
            allLumSum += lum
            if (a < OPAQUE_ALPHA_THRESHOLD) {
                transparentCount++
            } else {
                opaqueCount++
                opaqueLumSum += lum
            }
        }

        val hasTransparentBg = transparentCount * 20 >= count
        val opaqueMeanLum = if (opaqueCount > 0) opaqueLumSum / opaqueCount else 255.0
        val lightIcon = opaqueMeanLum >= 128.0
        val invertOpaque = (allLumSum / count) > 128.0

        val mask = IntArray(count)
        var minX = src.w
        var minY = src.h
        var maxX = -1
        var maxY = -1

        for (y in 0 until src.h) {
            val row = y * src.w
            for (x in 0 until src.w) {
                val px = src.pixels[row + x]
                val a = (px ushr 24) and 0xFF
                val lum = luminance(px)
                val m = if (hasTransparentBg) {
                    val l = if (lightIcon) lum else 255.0 - lum
                    ((a * l) / 255.0).roundToInt().coerceIn(0, 255)
                } else {
                    val li = lum.roundToInt().coerceIn(0, 255)
                    if (invertOpaque) 255 - li else li
                }
                mask[row + x] = m
                if (m > MASK_CROP_THRESHOLD) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }

        if (maxX < minX || maxY < minY) {
            return empty
        }

        val cropW = maxX - minX + 1
        val cropH = maxY - minY + 1
        val scale = min(outW.toDouble() / cropW.toDouble(), outH.toDouble() / cropH.toDouble())
        val dstW = (cropW * scale).roundToInt().coerceIn(1, outW)
        val dstH = (cropH * scale).roundToInt().coerceIn(1, outH)

        val resized = if (dstW < cropW || dstH < cropH) {
            resizeAreaAverage(mask, src.w, minX, minY, cropW, cropH, dstW, dstH)
        } else {
            resizeBilinear(mask, src.w, minX, minY, cropW, cropH, dstW, dstH)
        }

        val out = ByteArray(outW * outH)
        val offX = (outW - dstW) / 2
        val offY = (outH - dstH) / 2
        for (y in 0 until dstH) {
            val dstRow = (offY + y) * outW + offX
            val srcRow = y * dstW
            for (x in 0 until dstW) {
                out[dstRow + x] = resized[srcRow + x].coerceIn(0, 255).toByte()
            }
        }
        return AlphaImage(outW, outH, out)
    }

    private fun luminance(argb: Int): Double {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return 0.299 * r + 0.587 * g + 0.114 * b
    }

    private fun resizeAreaAverage(
        src: IntArray,
        srcStride: Int,
        cropX: Int,
        cropY: Int,
        cropW: Int,
        cropH: Int,
        dstW: Int,
        dstH: Int
    ): IntArray {
        val dst = IntArray(dstW * dstH)
        val scaleX = cropW.toDouble() / dstW.toDouble()
        val scaleY = cropH.toDouble() / dstH.toDouble()

        for (dy in 0 until dstH) {
            val sy0 = dy * scaleY
            val sy1 = (dy + 1) * scaleY
            val iy0 = floor(sy0).toInt().coerceIn(0, cropH - 1)
            val iy1 = (ceil(sy1).toInt() - 1).coerceIn(iy0, cropH - 1)

            for (dx in 0 until dstW) {
                val sx0 = dx * scaleX
                val sx1 = (dx + 1) * scaleX
                val ix0 = floor(sx0).toInt().coerceIn(0, cropW - 1)
                val ix1 = (ceil(sx1).toInt() - 1).coerceIn(ix0, cropW - 1)

                var sum = 0.0
                var weightSum = 0.0
                for (sy in iy0..iy1) {
                    val wy = min(sy + 1.0, sy1) - max(sy.toDouble(), sy0)
                    val rowOff = (cropY + sy) * srcStride + cropX
                    for (sx in ix0..ix1) {
                        val wx = min(sx + 1.0, sx1) - max(sx.toDouble(), sx0)
                        val w = wx * wy
                        sum += src[rowOff + sx] * w
                        weightSum += w
                    }
                }
                dst[dy * dstW + dx] = if (weightSum > 0.0) (sum / weightSum).roundToInt() else 0
            }
        }
        return dst
    }

    private fun resizeBilinear(
        src: IntArray,
        srcStride: Int,
        cropX: Int,
        cropY: Int,
        cropW: Int,
        cropH: Int,
        dstW: Int,
        dstH: Int
    ): IntArray {
        val dst = IntArray(dstW * dstH)
        for (dy in 0 until dstH) {
            val fy = ((dy + 0.5) * cropH / dstH - 0.5).coerceIn(0.0, (cropH - 1).toDouble())
            val y0 = floor(fy).toInt()
            val y1 = min(y0 + 1, cropH - 1)
            val ty = fy - y0

            val row0 = (cropY + y0) * srcStride + cropX
            val row1 = (cropY + y1) * srcStride + cropX

            for (dx in 0 until dstW) {
                val fx = ((dx + 0.5) * cropW / dstW - 0.5).coerceIn(0.0, (cropW - 1).toDouble())
                val x0 = floor(fx).toInt()
                val x1 = min(x0 + 1, cropW - 1)
                val tx = fx - x0

                val v00 = src[row0 + x0]
                val v10 = src[row0 + x1]
                val v01 = src[row1 + x0]
                val v11 = src[row1 + x1]

                val top = v00 + (v10 - v00) * tx
                val bottom = v01 + (v11 - v01) * tx
                dst[dy * dstW + dx] = (top + (bottom - top) * ty).roundToInt()
            }
        }
        return dst
    }
}
