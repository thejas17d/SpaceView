package com.spaceview.app.common

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import androidx.core.graphics.createBitmap
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * What a Save to Photos picture says (PLAN v4: "the picture carries its dimensions"). Every line is already
 * formatted with its ± by the caller (an estimate or typed value is marked as such there, never shown as measured).
 *
 * @property lines the dimensions, one per line ("Width  61.2 cm ± 1.3").
 * @property notes smaller lines under them (accuracy badge, "typed by you", plane-only disclaimer…).
 * @property footer date and the app's name.
 */
class PhotoCardSpec(
    val title: String,
    val lines: List<String>,
    val notes: List<String>,
    val footer: String,
)

/**
 * Renders a shareable card: the photo (if any) on top, then a white panel with the title, the dimensions with their
 * ±, notes and the footer. Pure Android graphics (no Compose), so it runs off the main thread.
 */
object PhotoCard {
    const val WIDTH = 1080
    private const val MAX_PHOTO_HEIGHT = 1440
    private const val PAD = 48f

    /**
     * @param transparentBackground the photo is a cutout with a transparent background (drawn on a light grey).
     */
    fun render(photo: Bitmap?, spec: PhotoCardSpec, transparentBackground: Boolean = false): Bitmap {
        val titlePaint = paint(52f, Typeface.DEFAULT_BOLD, 0xFF101418.toInt())
        val linePaint = paint(44f, Typeface.MONOSPACE, 0xFF101418.toInt())
        val notePaint = paint(32f, Typeface.DEFAULT, 0xFF4A5560.toInt())
        val footPaint = paint(28f, Typeface.DEFAULT, 0xFF6B7680.toInt())
        val textWidth = WIDTH - 2 * PAD

        val titleLines = wrap(spec.title, titlePaint, textWidth)
        val bodyLines = spec.lines.flatMap { wrap(it, linePaint, textWidth) }
        val noteLines = spec.notes.flatMap { wrap(it, notePaint, textWidth) }
        val footLines = wrap(spec.footer, footPaint, textWidth)

        val photoHeight = photo?.let { min(MAX_PHOTO_HEIGHT, (it.height.toFloat() * WIDTH / max(1, it.width)).roundToInt()) } ?: 0
        val panelHeight = (PAD + titleLines.size * lineHeight(titlePaint) + 16f + bodyLines.size * lineHeight(linePaint) +
            (if (noteLines.isEmpty()) 0f else 16f + noteLines.size * lineHeight(notePaint)) +
            24f + footLines.size * lineHeight(footPaint) + PAD).roundToInt()

        val out = createBitmap(WIDTH, photoHeight + panelHeight)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        if (photo != null && photoHeight > 0) {
            val dst = fitCentre(photo.width, photo.height, WIDTH, photoHeight)
            canvas.drawRect(0f, 0f, WIDTH.toFloat(), photoHeight.toFloat(), Paint().apply { color = if (transparentBackground) 0xFFE9ECEF.toInt() else Color.BLACK })
            canvas.drawBitmap(photo, Rect(0, 0, photo.width, photo.height), dst, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        var y = photoHeight + PAD
        fun draw(lines: List<String>, p: Paint) {
            for (l in lines) {
                y += -p.fontMetrics.ascent
                canvas.drawText(l, PAD, y, p)
                y += p.fontMetrics.descent + p.fontMetrics.leading + LINE_GAP
            }
        }
        draw(titleLines, titlePaint)
        y += 16f
        draw(bodyLines, linePaint)
        if (noteLines.isNotEmpty()) {
            y += 16f
            draw(noteLines, notePaint)
        }
        y += 24f
        draw(footLines, footPaint)
        return out
    }

    /**
     * Decodes a stored picture for a card, down-sampled so its width is about [targetWidth] (memory on 2 GB phones).
     * Null when the file is missing or unreadable.
     */
    fun decodeForCard(file: File?, targetWidth: Int = WIDTH): Bitmap? {
        if (file == null || !file.isFile) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= targetWidth) sample *= 2
            BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()
    }

    private const val LINE_GAP = 6f

    private fun paint(size: Float, face: Typeface, color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size
        typeface = face
        this.color = color
    }

    private fun lineHeight(p: Paint): Float = -p.fontMetrics.ascent + p.fontMetrics.descent + p.fontMetrics.leading + LINE_GAP

    private fun fitCentre(w: Int, h: Int, boxW: Int, boxH: Int): RectF {
        val s = min(boxW.toFloat() / w, boxH.toFloat() / h)
        val dw = w * s; val dh = h * s
        return RectF((boxW - dw) / 2, (boxH - dh) / 2, (boxW + dw) / 2, (boxH + dh) / 2)
    }

    /** Greedy word wrap; a single word wider than the line is broken by characters. */
    internal fun wrap(text: String, p: Paint, width: Float): List<String> {
        if (text.isEmpty()) return emptyList()
        val out = mutableListOf<String>()
        for (para in text.split('\n')) {
            var line = ""
            for (word in para.split(' ')) {
                val candidate = if (line.isEmpty()) word else "$line $word"
                if (p.measureText(candidate) <= width) {
                    line = candidate
                } else {
                    if (line.isNotEmpty()) out += line
                    var rest = word
                    while (p.measureText(rest) > width && rest.length > 1) {
                        val n = max(1, p.breakText(rest, true, width, null))
                        out += rest.substring(0, n)
                        rest = rest.substring(n)
                    }
                    line = rest
                }
            }
            out += line
        }
        return out
    }
}
