@file:Suppress("ExifInterface") // Platform ExifInterface on purpose (no new dependency); see LitePhotos.

package com.spaceview.app.lite

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import androidx.core.graphics.scale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Loading and annotating the Lite photo-measure picture. The platform ExifInterface is used on purpose (no new
 * dependency): only TAG_ORIENTATION is read, from a stream, which API 24+ supports.
 */
internal object LitePhotos {
    /** Long side of the working copy: plenty for tapping corners, small enough for 2 GB phones. */
    const val MAX_SIDE = 2048

    /** EXIF orientation → clockwise degrees and mirror (ExifInterface constants). */
    fun exifTransform(orientation: Int): Pair<Int, Boolean> = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90 to false
        ExifInterface.ORIENTATION_ROTATE_180 -> 180 to false
        ExifInterface.ORIENTATION_ROTATE_270 -> 270 to false
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> 0 to true
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180 to true
        ExifInterface.ORIENTATION_TRANSPOSE -> 90 to true
        ExifInterface.ORIENTATION_TRANSVERSE -> 270 to true
        else -> 0 to false
    }

    /** Power-of-two sample size so the long side is at most [maxSide] after decoding (never upscales). */
    fun sampleSize(width: Int, height: Int, maxSide: Int = MAX_SIDE): Int {
        var s = 1
        while (max(width, height) / s > maxSide) s *= 2
        return s
    }

    /**
     * Decodes [uri] upright (EXIF applied), long side ≤ [MAX_SIDE]. Null if unreadable. Blocking: call off the main
     * thread. The lens's own distortion is corrected by the phone's camera pipeline; nothing more is done here.
     */
    fun load(context: Context, uri: Uri): Bitmap? = runCatching {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, MAX_SIDE) }
        val raw = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val orientation = runCatching {
            resolver.openInputStream(uri)?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
        val (deg, mirror) = exifTransform(orientation)
        var out = raw
        if (deg != 0 || mirror) {
            val m = Matrix()
            if (mirror) m.postScale(-1f, 1f)
            if (deg != 0) m.postRotate(deg.toFloat())
            out = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
            if (out !== raw) raw.recycle()
        }
        if (max(out.width, out.height) > MAX_SIDE) {
            val s = MAX_SIDE.toFloat() / max(out.width, out.height)
            val scaled = out.scale((out.width * s).roundToInt(), (out.height * s).roundToInt())
            if (scaled !== out) out.recycle()
            out = scaled
        }
        out
    }.getOrNull()

    /**
     * A copy of [photo] with the reference outline and the measured segments drawn in, each labelled with its text
     * (photo pixel coordinates). For Save to Photos.
     */
    fun annotate(photo: Bitmap, reference: List<FloatArray>, segments: List<Pair<FloatArray, FloatArray>>, labels: List<String>): Bitmap {
        val out = photo.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(out)
        val stroke = max(3f, out.width / 300f)
        val refPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3FA9F5.toInt(); strokeWidth = stroke; style = Paint.Style.STROKE }
        val segPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFD400.toInt(); strokeWidth = stroke * 1.5f; style = Paint.Style.STROKE }
        val shadow = Paint(segPaint).apply { color = 0xAA000000.toInt(); strokeWidth = stroke * 3f }
        if (reference.size == 4) {
            for (i in 0 until 4) {
                val a = reference[i]; val b = reference[(i + 1) % 4]
                c.drawLine(a[0], a[1], b[0], b[1], refPaint)
            }
        }
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); textSize = max(28f, out.width / 28f); isFakeBoldText = true }
        val bg = Paint().apply { color = 0xCC16181B.toInt() }
        segments.forEachIndexed { i, (a, b) ->
            c.drawLine(a[0], a[1], b[0], b[1], shadow)
            c.drawLine(a[0], a[1], b[0], b[1], segPaint)
            val label = labels.getOrNull(i) ?: return@forEachIndexed
            val x = (a[0] + b[0]) / 2; val y = (a[1] + b[1]) / 2
            val w = text.measureText(label); val pad = text.textSize * 0.3f
            val left = (x - w / 2).coerceIn(pad, out.width - w - pad)
            val top = (y - text.textSize).coerceIn(pad, out.height - text.textSize * 1.4f)
            c.drawRect(left - pad, top - pad, left + w + pad, top + text.textSize * 1.2f + pad, bg)
            c.drawText(label, left, top + text.textSize, text)
        }
        return out
    }
}
