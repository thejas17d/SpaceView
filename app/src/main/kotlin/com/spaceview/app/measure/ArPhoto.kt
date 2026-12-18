package com.spaceview.app.measure

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import com.spaceview.ar.MeasureMode
import com.spaceview.ar.OverlayFrame
import com.spaceview.ar.ScreenPoint
import com.spaceview.ar.ViewProjection
import com.spaceview.engine.Vec3
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** Overlay → bitmap: x' = [sx]·x + [tx], y' = [sy]·y + [ty]. */
internal class OverlayMapping(val sx: Float, val sy: Float, val tx: Float, val ty: Float)

/** The overlay as it was at the shutter tap (main thread copy: [OverlayFrame] changes every frame). */
internal class OverlaySnapshot(val projection: ViewProjection, val points: List<Vec3>, val live: Vec3?, val mode: MeasureMode)

/** A copy of what the live overlay draws now, or null when it draws nothing (hidden, points not tracked, no camera yet). */
internal fun OverlayFrame.snapshot(): OverlaySnapshot? {
    if (hidden || !pointsVisible) return null
    val vp = projection ?: return null
    return OverlaySnapshot(vp, ArrayList(points), live, mode)
}

/**
 * Pluggable save of a finished AR photo (PLAN v4). The Measure screen uses [GalleryExport][com.spaceview.app.common.GalleryExport]
 * through `rememberSaveToPhotos`; tests or other hosts may substitute their own.
 */
fun interface PhotoSaver {
    fun save(bitmap: Bitmap, displayName: String)
}

/**
 * AR photo capture (PLAN v4, Apple Measure's shutter): the rendered AR surface (camera image, as shown) copied with
 * [PixelCopy], then the measurement lines, endpoint dots and the value with its ± drawn onto it at full screen
 * resolution, plus a footer band that repeats the dimensions (the picture carries them even when the line is off
 * the edge). The AR thread is never blocked: PixelCopy is asynchronous, drawing runs on a worker.
 */
internal object ArPhoto {
    /** The AR renderer's surface under [root] (SceneView draws into a SurfaceView, or a TextureView when configured). */
    fun findRenderView(root: View): View? {
        if (root is SurfaceView || root is TextureView) return root.takeIf { it.width > 0 && it.height > 0 }
        if (root is ViewGroup) for (i in 0 until root.childCount) findRenderView(root.getChildAt(i))?.let { return it }
        return null
    }

    /** Main thread: copies [view]'s current pixels (display orientation), or null on failure. */
    suspend fun copy(view: View): Bitmap? {
        val w = view.width
        val h = view.height
        if (w <= 0 || h <= 0) return null
        if (view is TextureView) return runCatching { view.bitmap }.getOrNull()
        val surface = view as? SurfaceView ?: return null
        if (surface.holder.surface?.isValid != true) return null
        val bmp = runCatching { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }.getOrNull() ?: return null
        return suspendCancellableCoroutine { cont ->
            try {
                PixelCopy.request(surface, bmp, { result ->
                    if (result == PixelCopy.SUCCESS) {
                        cont.resume(bmp)
                    } else {
                        bmp.recycle()
                        cont.resume(null)
                    }
                }, Handler(Looper.getMainLooper()))
            } catch (e: Exception) {
                bmp.recycle()
                cont.resume(null)
            }
        }
    }

    /**
     * Gate v11: overlay-view pixels → bitmap pixels. The overlay's origin is at ([overlayX], [overlayY]) and the AR
     * surface's at ([surfaceX], [surfaceY]) in window pixels; the surface ([surfaceW] × [surfaceH]) was copied into a
     * [bitmapW] × [bitmapH] bitmap. bitmap = (overlay + overlayOrigin − surfaceOrigin) × scale.
     */
    fun mapping(
        overlayX: Float, overlayY: Float, surfaceX: Float, surfaceY: Float,
        surfaceW: Int, surfaceH: Int, bitmapW: Int, bitmapH: Int,
    ): OverlayMapping {
        val sx = if (surfaceW > 0) bitmapW.toFloat() / surfaceW else 1f
        val sy = if (surfaceH > 0) bitmapH.toFloat() / surfaceH else 1f
        return OverlayMapping(sx, sy, (overlayX - surfaceX) * sx, (overlayY - surfaceY) * sy)
    }

    /**
     * Where the value label goes, in overlay (view) pixels: the middle of the measured line for a distance / height,
     * else the centroid of the visible points. Null when no point projects onto the image.
     */
    fun labelAnchor(s: OverlaySnapshot): ScreenPoint? {
        val all = if (s.live != null) s.points + s.live else s.points
        val shown = all.mapNotNull { s.projection.project(it) }
        if (shown.isEmpty()) return null
        if ((s.mode == MeasureMode.DISTANCE || s.mode == MeasureMode.HEIGHT) && all.size >= 2) {
            val seg = s.projection.projectSegment(all[0], all[1])
            if (seg != null) return ScreenPoint((seg.first.x + seg.second.x) / 2, (seg.first.y + seg.second.y) / 2)
        }
        return ScreenPoint(shown.map { it.x }.average().toFloat(), shown.map { it.y }.average().toFloat())
    }

    /**
     * Draws [overlay] (lines, dots), [label] (the value with its ±) and a footer band ([label] again and [footer]) onto
     * a mutable copy of [camera]; [camera] is recycled. Worker thread. [density] is the screen density (dp → px).
     */
    fun burnIn(
        camera: Bitmap,
        overlay: OverlaySnapshot?,
        label: String?,
        footer: String,
        density: Float,
        mapping: OverlayMapping = OverlayMapping(1f, 1f, 0f, 0f),
    ): Bitmap {
        val out = if (camera.isMutable) camera else camera.copy(Bitmap.Config.ARGB_8888, true).also { camera.recycle() }
        val canvas = Canvas(out)
        if (overlay != null) {
            canvas.save()
            // Gate v11: overlay-view pixels → captured-surface pixels (the two views' window offset, then the copy scale).
            canvas.translate(mapping.tx, mapping.ty)
            canvas.scale(mapping.sx, mapping.sy)
            DimensionPainter(density).draw(canvas, overlay.projection, overlay.mode, overlay.points, overlay.live)
            if (label != null) labelAnchor(overlay)?.let { pill(canvas, label, it.x, it.y - 24 * density, density) }
            canvas.restore()
        }
        footerBand(canvas, out.width, out.height, label, footer, density)
        return out
    }

    private fun pill(canvas: Canvas, text: String, cx: Float, cy: Float, d: Float) {
        val p = textPaint(18 * d, Typeface.DEFAULT_BOLD, DimensionPainter.GRAPHITE)
        val tw = p.measureText(text)
        val padH = 10 * d
        val padV = 6 * d
        val h = -p.fontMetrics.ascent + p.fontMetrics.descent
        val maxX = canvas.width.toFloat()
        val left = (cx - tw / 2 - padH).coerceIn(4 * d, (maxX - tw - 2 * padH - 4 * d).coerceAtLeast(4 * d))
        val top = cy - h / 2 - padV
        val rect = RectF(left, top, left + tw + 2 * padH, top + h + 2 * padV)
        canvas.drawRoundRect(rect, 8 * d, 8 * d, fill(DimensionPainter.SIGNAL))
        canvas.drawRoundRect(rect, 8 * d, 8 * d, stroke(DimensionPainter.GRAPHITE, 1.5f * d))
        canvas.drawText(text, rect.left + padH, rect.top + padV - p.fontMetrics.ascent, p)
    }

    private fun footerBand(canvas: Canvas, w: Int, h: Int, label: String?, footer: String, d: Float) {
        val big = textPaint(20 * d, Typeface.DEFAULT_BOLD, DimensionPainter.PAPER)
        val small = textPaint(13 * d, Typeface.DEFAULT, DimensionPainter.PAPER)
        val pad = 16 * d
        val lh1 = -big.fontMetrics.ascent + big.fontMetrics.descent
        val lh2 = -small.fontMetrics.ascent + small.fontMetrics.descent
        val bandH = pad * 2 + (if (label != null) lh1 + 6 * d else 0f) + lh2
        val top = h - bandH
        canvas.drawRect(0f, top, w.toFloat(), h.toFloat(), fill((0xD9 shl 24) or (DimensionPainter.GRAPHITE and 0xFFFFFF)))
        var y = top + pad
        if (label != null) {
            canvas.drawText(ellipsize(label, big, w - 2 * pad), pad, y - big.fontMetrics.ascent, big)
            y += lh1 + 6 * d
        }
        canvas.drawText(ellipsize(footer, small, w - 2 * pad), pad, y - small.fontMetrics.ascent, small)
    }

    private fun ellipsize(text: String, p: Paint, width: Float): String {
        if (p.measureText(text) <= width) return text
        var end = text.length
        while (end > 1 && p.measureText(text, 0, end) + p.measureText("…") > width) end--
        return text.substring(0, end) + "…"
    }

    private fun textPaint(size: Float, face: Typeface, color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size; typeface = face; this.color = color
    }

    private fun fill(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.FILL }

    private fun stroke(color: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color; style = Paint.Style.STROKE; strokeWidth = width
    }
}

/** "Distance: 61.2 cm ± 1.3" (the value exactly as the HUD shows it, ± included), for the photo. */
internal fun photoLabel(
    context: android.content.Context,
    reading: com.spaceview.ar.Reading,
    units: com.spaceview.engine.UnitPreference,
    unitContext: com.spaceview.engine.MeasureContext? = null,
): String {
    val ctx = unitContext ?: MeasureFormatter.contextFor(reading)
    val primary = MeasureFormatter.length(reading.primary, ctx, units).primary.text
    val secondary = reading.secondary
    val boxHeight = reading.boxHeight
    return when {
        secondary != null && boxHeight != null -> context.getString(
            com.spaceview.app.R.string.scan_box_value, primary,
            MeasureFormatter.length(secondary, ctx, units).primary.text, MeasureFormatter.length(boxHeight, ctx, units).primary.text,
        )
        secondary != null -> context.getString(com.spaceview.app.R.string.history_rect_value, primary, MeasureFormatter.length(secondary, ctx, units).primary.text)
        else -> primary
    }
}

/**
 * The Measure screen's shutter: copies the AR view, burns in the overlay and the value with its ±, and saves it to
 * Photos (through [saver], by default [com.spaceview.app.common.rememberSaveToPhotos]). One capture at a time; the
 * outcome is reported through [onMessage]. The value is burned in only when it is on screen (same rule as the live
 * readout, or the finished result).
 */
@androidx.compose.runtime.Composable
internal fun rememberArPhotoCapture(
    session: com.spaceview.ar.MeasureSession,
    state: com.spaceview.ar.MeasureState,
    units: com.spaceview.engine.UnitPreference,
    /** Gate v8: the units context on screen (the photo shows the same unit). */
    unitContext: com.spaceview.engine.MeasureContext?,
    /** Gate v11: the overlay's (0, 0) in window pixels, kept current by the caller. */
    overlayInWindow: FloatArray,
    saver: PhotoSaver? = null,
    onMessage: (TransientMessage) -> Unit,
): () -> Unit {
    val view = androidx.compose.ui.platform.LocalView.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val resources = androidx.compose.ui.platform.LocalResources.current
    val density = androidx.compose.ui.platform.LocalDensity.current.density
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val busy = androidx.compose.runtime.remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val message = androidx.compose.runtime.rememberUpdatedState(onMessage)
    val latest = androidx.compose.runtime.rememberUpdatedState(state)
    val unitsNow = androidx.compose.runtime.rememberUpdatedState(units)
    val ctxNow = androidx.compose.runtime.rememberUpdatedState(unitContext)
    val gallery = com.spaceview.app.common.rememberSaveToPhotos { r ->
        busy.set(false)
        message.value(
            when (r) {
                is com.spaceview.app.common.GalleryExport.Result.Saved -> TransientMessage.PhotoSaved
                com.spaceview.app.common.GalleryExport.Result.PermissionNeeded -> TransientMessage.PhotoPermission
                is com.spaceview.app.common.GalleryExport.Result.Failed -> TransientMessage.PhotoFailed
            },
        )
    }
    val save = saver ?: PhotoSaver { bitmap, name -> gallery(bitmap, name) }
    return androidx.compose.runtime.remember(session, save) {
        {
            if (busy.compareAndSet(false, true)) {
                val st = latest.value
                val overlay = session.overlay.snapshot()
                val reading = st.reading?.takeIf { (st.isComplete && !it.isLive) || liveReadingShown(st, showLength = true) != null }
                val label = reading?.let { photoLabel(context, it, unitsNow.value, ctxNow.value) }
                val date = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date())
                val footer = resources.getString(com.spaceview.app.R.string.measure_photo_footer, date)
                val target = ArPhoto.findRenderView(view.rootView)
                if (target == null) {
                    busy.set(false)
                    message.value(TransientMessage.PhotoFailed)
                } else {
                    scope.launch {
                        val raw = ArPhoto.copy(target)
                        if (raw == null) {
                            busy.set(false)
                            message.value(TransientMessage.PhotoFailed)
                        } else {
                            val loc = IntArray(2).also { target.getLocationInWindow(it) }
                            val map = ArPhoto.mapping(
                                overlayInWindow[0], overlayInWindow[1], loc[0].toFloat(), loc[1].toFloat(),
                                target.width, target.height, raw.width, raw.height,
                            )
                            val photo = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                                runCatching { ArPhoto.burnIn(raw, overlay, label, footer, density, map) }.getOrNull()
                            }
                            if (photo == null) {
                                busy.set(false)
                                message.value(TransientMessage.PhotoFailed)
                            } else {
                                save.save(photo, com.spaceview.app.common.GalleryExport.fileName("Measure"))
                                // A custom saver reports nothing back: the shutter is free again at once.
                                if (saver != null) busy.set(false)
                            }
                        }
                    }
                }
            }
        }
    }
}
