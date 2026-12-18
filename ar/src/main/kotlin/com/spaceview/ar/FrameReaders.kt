package com.spaceview.ar

import android.graphics.ImageFormat
import android.media.Image
import com.google.ar.core.Coordinates2d
import com.google.ar.core.DepthPoint
import com.google.ar.core.Frame
import android.hardware.camera2.CameraMetadata
import com.google.ar.core.ImageMetadata
import com.google.ar.core.InstantPlacementPoint
import com.google.ar.core.Plane
import com.google.ar.core.Point
import com.google.ar.core.Trackable
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import com.spaceview.engine.Vec3
import kotlin.math.max
import kotlin.math.roundToInt

/** [best] hit under the reticle, plus a plane hit outside its polygon ([extendedPlane]) when no in-polygon plane was hit. */
internal class CentreHits(val best: ArHit?, val extendedPlane: ArHit?)

/** Best surface under the reticle in one frame (main-thread only: holds an ARCore trackable). */
internal class ArHit(
    val position: Vec3,
    val normal: Vec3?,
    val kind: HitKind,
    val distance: Double,
    val trackable: Trackable?,
)

/**
 * Reads ARCore frame data on the frame (main) thread. Each function does only the minimum native
 * work and copies data out; every acquired image / point cloud is closed before returning.
 */
internal object FrameReaders {

    fun tracking(state: TrackingState): CameraTracking = when (state) {
        TrackingState.TRACKING -> CameraTracking.TRACKING
        TrackingState.PAUSED -> CameraTracking.PAUSED
        TrackingState.STOPPED -> CameraTracking.STOPPED
    }

    fun reason(r: TrackingFailureReason?): FailureReason = when (r) {
        TrackingFailureReason.BAD_STATE -> FailureReason.BAD_STATE
        TrackingFailureReason.INSUFFICIENT_LIGHT -> FailureReason.INSUFFICIENT_LIGHT
        TrackingFailureReason.EXCESSIVE_MOTION -> FailureReason.EXCESSIVE_MOTION
        TrackingFailureReason.INSUFFICIENT_FEATURES -> FailureReason.INSUFFICIENT_FEATURES
        TrackingFailureReason.CAMERA_UNAVAILABLE -> FailureReason.CAMERA_UNAVAILABLE
        TrackingFailureReason.NONE, null -> FailureReason.NONE
    }

    /**
     * Hit test at view pixel ([x], [y]) with SpaceView's priority (research §2 item 2):
     * a tracked, non-subsumed plane hit inside its polygon is preferred, **unless** a depth or
     * feature-point hit is clearly nearer (then the plane lies behind the real surface, e.g. the
     * floor under a box). Instant Placement points are never used.
     */
    fun centreHit(frame: Frame, x: Float, y: Float): ArHit? = centreHits(frame, x, y)?.best

    /**
     * [centreHit] plus the first tracked plane hit **outside** its polygon (W10, research C6: ARKit's "existing plane,
     * infinite"). When the object fills the view, the table polygon may not reach under it yet; the caller may use
     * that infinite-plane hit when a depth / feature hit agrees with it ([SurfaceChooser.choose]).
     */
    fun centreHits(frame: Frame, x: Float, y: Float): CentreHits? {
        val hits = try { frame.hitTest(x, y) } catch (e: Exception) { return null }
        var extended: ArHit? = null
        var plane: ArHit? = null
        var depth: ArHit? = null
        var feature: ArHit? = null
        for (hit in hits) {
            val pose = hit.hitPose
            when (val t = hit.trackable) {
                is Plane -> if (t.trackingState == TrackingState.TRACKING && t.subsumedBy == null) {
                    if (t.isPoseInPolygon(pose)) {
                        if (plane == null) plane = ArHit(pose.position(), pose.yAxisVec(), HitKind.PLANE, hit.distance.toDouble(), t)
                    } else if (extended == null) {
                        extended = ArHit(pose.position(), pose.yAxisVec(), HitKind.PLANE, hit.distance.toDouble(), t)
                    }
                }
                is DepthPoint -> if (depth == null && t.trackingState == TrackingState.TRACKING) {
                    depth = ArHit(pose.position(), pose.yAxisVec(), HitKind.DEPTH_POINT, hit.distance.toDouble(), t)
                }
                is InstantPlacementPoint -> Unit
                is Point -> if (feature == null && t.trackingState == TrackingState.TRACKING &&
                    t.orientationMode == Point.OrientationMode.ESTIMATED_SURFACE_NORMAL
                ) {
                    feature = ArHit(pose.position(), pose.yAxisVec(), HitKind.FEATURE_POINT, hit.distance.toDouble(), t)
                }
                else -> Unit
            }
        }
        val nonPlane = depth ?: feature
        val best = when {
            plane == null -> nonPlane
            nonPlane == null -> plane
            else -> if (nonPlaneWins(plane.distance, nonPlane.distance)) nonPlane else plane
        }
        return CentreHits(best, extended.takeIf { plane == null })
    }

    /**
     * This frame's optics from `ImageMetadata` (W10, research §2.1): exposure time, lens / autofocus state and the
     * frame's own CPU-image focal length. Any missing key degrades gracefully (exposure null, lens assumed settled).
     */
    fun optics(frame: Frame): OpticsSample? {
        val focal = imageIntrinsics(frame)?.focalPx ?: return null
        val meta = try { frame.imageMetadata } catch (e: Exception) { null }
        val exposure = meta?.let { m -> runCatching { m.getLong(ImageMetadata.SENSOR_EXPOSURE_TIME) }.getOrNull() }
        val lens = meta?.let { m -> runCatching { m.getByte(ImageMetadata.LENS_STATE).toInt() }.getOrNull() }
        val af = meta?.let { m -> runCatching { m.getByte(ImageMetadata.CONTROL_AF_STATE).toInt() }.getOrNull() }
        val moving = lens == CameraMetadata.LENS_STATE_MOVING ||
            af == CameraMetadata.CONTROL_AF_STATE_PASSIVE_SCAN || af == CameraMetadata.CONTROL_AF_STATE_ACTIVE_SCAN
        return OpticsSample(exposure?.takeIf { it > 0 }, focal, moving)
    }

    /**
     * True when a depth / feature hit at [otherDistance] is clearly nearer than the plane hit at [planeDistance]: the
     * plane lies behind the real surface (a box on the floor, a padded menu on a table). Nearer by
     * max([NEARER_ABS_M], 1.5 % × range) below 1 m, 3 % from 1 m (W10, gate v5: a ≥ 1 cm thick object wins at 0.4–0.6 m;
     * a thinner sheet is measured on the plane under it, a bias the ± covers).
     */
    fun nonPlaneWins(planeDistance: Double, otherDistance: Double): Boolean {
        // Gate v5: 1.5 % of range below 1 m (so a ≥ 1 cm padded menu wins at 0.4–0.6 m), 3 % from 1 m on as before.
        val rel = if (planeDistance < NEARER_CLOSE_M) NEARER_REL_CLOSE else NEARER_REL
        return otherDistance < planeDistance - max(NEARER_ABS_M, rel * planeDistance)
    }

    /**
     * Offers the centre of every tracked, upward-facing ARCore plane to [floor] as an on-plane vote (W4 / W5: the
     * camera's height above the floor). Call about once a second: `getAllTrackables` allocates.
     */
    fun feedFloorPlanes(session: com.google.ar.core.Session, floor: FloorEstimator, timestampNs: Long) {
        try {
            for (p in session.getAllTrackables(Plane::class.java)) {
                if (p.trackingState != TrackingState.TRACKING || p.subsumedBy != null || p.type != Plane.Type.HORIZONTAL_UPWARD_FACING) continue
                val c = p.centerPose
                floor.add(c.tx().toDouble(), c.ty().toDouble(), c.tz().toDouble(), true, timestampNs)
            }
        } catch (e: Exception) {
            // Session paused / closed between frames: no vote this time.
        }
    }

    /**
     * Copies the point cloud (x, y, z per point, confidence >= [minConfidence]) into [out] when its
     * timestamp differs from [lastTimestamp]. Returns the number of points copied and stores the cloud's
     * timestamp in `timestampOut[0]`, or returns -1 when the cloud is unchanged or unreadable. Allocation-free
     * (R3): no Pair, no copy of [out].
     */
    fun pointCloud(frame: Frame, lastTimestamp: Long, out: FloatArray, timestampOut: LongArray, minConfidence: Float = 0.2f): Int {
        return try {
            frame.acquirePointCloud().use { cloud ->
                val ts = cloud.timestamp
                if (ts == lastTimestamp) return -1
                val buf = cloud.points
                val n = buf.remaining() / 4
                var k = 0
                val cap = out.size / 3
                for (i in 0 until n) {
                    if (k >= cap) break
                    val px = buf.get(i * 4); val py = buf.get(i * 4 + 1); val pz = buf.get(i * 4 + 2); val c = buf.get(i * 4 + 3)
                    if (c < minConfidence) continue
                    out[k * 3] = px; out[k * 3 + 1] = py; out[k * 3 + 2] = pz
                    k++
                }
                timestampOut[0] = ts
                k
            }
        } catch (e: Exception) {
            -1
        }
    }

    /**
     * Copies a window of raw depth around view pixel ([x], [y]) when the raw depth image belongs to
     * this very frame (an older depth image would not match the current camera pose).
     */
    fun depthPatch(frame: Frame, x: Float, y: Float): DepthPatch? {
        return try {
            frame.acquireRawDepthImage16Bits().use { depth ->
                if (depth.timestamp != frame.timestamp) return null
                frame.acquireRawDepthConfidenceImage().use { conf -> copyPatch(frame, depth, conf, x, y) }
            }
        } catch (e: NotYetAvailableException) {
            null
        } catch (e: IllegalStateException) {
            null // depth not enabled
        } catch (e: Exception) {
            null
        }
    }

    /**
     * The **whole** raw depth image of this very frame (PLAN v3.1 RC: the rectangle finder's evidence that the object
     * lies on its lift plane), or null when depth is off, not ready, or from an older frame. Raw depth is usually
     * 160 × 120, but some devices give up to 640 × 480: those are sampled with a stride so at most about
     * [DEPTH_IMAGE_MAX_SAMPLES] samples are copied on the main thread (RC review m1).
     */
    fun depthImage(frame: Frame): DepthPatch? {
        return try {
            frame.acquireRawDepthImage16Bits().use { depth ->
                if (depth.timestamp != frame.timestamp) return null
                val step = depthStride(depth.width, depth.height)
                frame.acquireRawDepthConfidenceImage().use { conf ->
                    copyRect(frame, depth, conf, 0, 0, depth.width - 1, depth.height - 1, step)
                }
            }
        } catch (e: NotYetAvailableException) {
            null
        } catch (e: IllegalStateException) {
            null // depth not enabled
        } catch (e: Exception) {
            null
        }
    }

    private fun copyPatch(frame: Frame, depth: Image, conf: Image, x: Float, y: Float): DepthPatch? {
        val dw = depth.width
        val dh = depth.height
        val norm = FloatArray(2)
        frame.transformCoordinates2d(Coordinates2d.VIEW, floatArrayOf(x, y), Coordinates2d.TEXTURE_NORMALIZED, norm)
        val cxPix = (norm[0] * dw).roundToInt()
        val cyPix = (norm[1] * dh).roundToInt()
        val half = max(4, (PATCH_HALF_AT_160 * dw / 160f).roundToInt())
        val x0 = (cxPix - half).coerceIn(0, dw - 1)
        val y0 = (cyPix - half).coerceIn(0, dh - 1)
        val x1 = (cxPix + half).coerceIn(0, dw - 1)
        val y1 = (cyPix + half).coerceIn(0, dh - 1)
        return copyRect(frame, depth, conf, x0, y0, x1, y1)
    }

    /** Sampling stride for a whole [width] × [height] depth image: ≤ [DEPTH_IMAGE_MAX_SAMPLES] samples (1 up to 160 × 120). */
    internal fun depthStride(width: Int, height: Int): Int {
        var step = 1
        while (((width + step - 1) / step) * ((height + step - 1) / step) > DEPTH_IMAGE_MAX_SAMPLES) step++
        return step
    }

    /**
     * Copies depth-image pixels [x0]..[x1] × [y0]..[y1] (inclusive), every [step]-th in both directions, with the depth
     * camera's intrinsics and pose.
     */
    private fun copyRect(frame: Frame, depth: Image, conf: Image, x0: Int, y0: Int, x1: Int, y1: Int, step: Int = 1): DepthPatch? {
        val dw = depth.width
        val dh = depth.height
        val w = (x1 - x0) / step + 1
        val h = (y1 - y0) / step + 1
        if (w < 2 || h < 2) return null

        val dPlane = depth.planes[0]
        val dBuf = dPlane.buffer
        val dRow = dPlane.rowStride
        val dPix = dPlane.pixelStride
        val cPlane = conf.planes[0]
        val cBuf = cPlane.buffer
        val cRow = cPlane.rowStride
        val cPix = cPlane.pixelStride
        val mm = ShortArray(w * h)
        val cf = ByteArray(w * h)
        val order = java.nio.ByteOrder.nativeOrder()
        dBuf.order(order)
        for (r in 0 until h) for (c in 0 until w) {
            val y = y0 + r * step
            val x = x0 + c * step
            mm[r * w + c] = dBuf.getShort(y * dRow + x * dPix)
            cf[r * w + c] = cBuf.get(y * cRow + x * cPix)
        }

        val intr = frame.camera.textureIntrinsics
        val f = intr.focalLength
        val pp = intr.principalPoint
        val dims = intr.imageDimensions
        val sx = dw.toDouble() / dims[0]
        val sy = dh.toDouble() / dims[1]
        return DepthPatch(
            width = w, height = h, x0 = x0, y0 = y0, depthMm = mm, confidence = cf,
            fx = f[0] * sx, fy = f[1] * sy, cx = pp[0] * sx, cy = pp[1] * sy,
            sensorPose = frame.camera.pose.toEngine(),
            step = step,
        )
    }

    /**
     * Intrinsics of the CPU camera image (`Camera.getImageIntrinsics()`), the pixels the aim and
     * freeze-frame errors are defined in (M2 review B1). Null when ARCore cannot provide them.
     */
    fun imageIntrinsics(frame: Frame): ImageIntrinsics? = try {
        val intr = frame.camera.imageIntrinsics
        val f = intr.focalLength
        val dims = intr.imageDimensions
        val focal = (f[0].toDouble() + f[1].toDouble()) / 2
        if (focal.isFinite() && focal > 0 && dims[0] > 0 && dims[1] > 0) ImageIntrinsics(focal, dims[0], dims[1]) else null
    } catch (e: Exception) {
        null
    }

    /**
     * Full intrinsics and size of the CPU camera image (sensor orientation), for projecting the scanned
     * face into the front photo. Null when ARCore cannot provide them.
     */
    fun cpuImageCamera(frame: Frame): CpuImageCamera? = try {
        val intr = frame.camera.imageIntrinsics
        val f = intr.focalLength
        val pp = intr.principalPoint
        val dims = intr.imageDimensions
        if (f[0] > 0 && f[1] > 0 && dims[0] > 0 && dims[1] > 0) {
            CpuImageCamera(
                com.spaceview.engine.CameraIntrinsics(f[0].toDouble(), f[1].toDouble(), pp[0].toDouble(), pp[1].toDouble()),
                dims[0], dims[1],
            )
        } else {
            null
        }
    } catch (e: Exception) {
        null
    }

    /** Copies the CPU camera image as NV21 (closed before returning); null on any failure. */
    /**
     * Only the Y (luma) plane of the CPU image, row by row honouring rowStride (gate v13: the finder needs no chroma,
     * and skipping the NV21 interleave keeps the main-thread cost to one ~0.9 MB copy). Null on any failure.
     */
    fun cpuLuma(frame: Frame): LumaImage? = try {
        frame.acquireCameraImage().use { img ->
            if (img.format != ImageFormat.YUV_420_888) {
                null
            } else {
                val y = img.planes[0]
                val w = img.width
                val h = img.height
                val out = ByteArray(w * h)
                val buf = y.buffer
                val stride = y.rowStride
                val pix = y.pixelStride
                for (r in 0 until h) {
                    if (pix == 1) {
                        buf.position(r * stride)
                        buf.get(out, r * w, w)
                    } else {
                        for (c in 0 until w) out[r * w + c] = buf.get(r * stride + c * pix)
                    }
                }
                LumaImage(out, w, h)
            }
        }
    } catch (e: Exception) {
        null
    }

    /**
     * PLAN v4 snapping: a small window of the CPU image's luma around view pixel ([x], [y]) (about ±[halfPx] image
     * pixels; a few KB, not the 0.9 MB of [cpuLuma]) and the local view → image mapping there. Null on any failure.
     */
    fun lumaCrop(frame: Frame, x: Float, y: Float, halfPx: Int): LumaCrop? = try {
        val view = floatArrayOf(x, y, x + JACOBIAN_STEP, y, x, y + JACOBIAN_STEP)
        val img = FloatArray(6)
        frame.transformCoordinates2d(Coordinates2d.VIEW, view, Coordinates2d.IMAGE_PIXELS, img)
        frame.acquireCameraImage().use { image ->
            if (image.format != ImageFormat.YUV_420_888) {
                null
            } else {
                val w = image.width
                val h = image.height
                val x0 = (img[0] - halfPx).toInt().coerceIn(0, w - 1)
                val y0 = (img[1] - halfPx).toInt().coerceIn(0, h - 1)
                val x1 = (img[0] + halfPx).toInt().coerceIn(0, w - 1)
                val y1 = (img[1] + halfPx).toInt().coerceIn(0, h - 1)
                val cw = x1 - x0 + 1
                val ch = y1 - y0 + 1
                if (cw < 8 || ch < 8) {
                    null
                } else {
                    val plane = image.planes[0]
                    val buf = plane.buffer
                    val stride = plane.rowStride
                    val pix = plane.pixelStride
                    val px = FloatArray(cw * ch)
                    for (r in 0 until ch) for (c in 0 until cw) {
                        px[r * cw + c] = (buf.get((y0 + r) * stride + (x0 + c) * pix).toInt() and 0xFF).toFloat()
                    }
                    LumaCrop(
                        com.spaceview.engine.rect.GrayImage(cw, ch, px), x0, y0,
                        img[0].toDouble(), img[1].toDouble(),
                        (img[2] - img[0]).toDouble() / JACOBIAN_STEP, (img[4] - img[0]).toDouble() / JACOBIAN_STEP,
                        (img[3] - img[1]).toDouble() / JACOBIAN_STEP, (img[5] - img[1]).toDouble() / JACOBIAN_STEP,
                    )
                }
            }
        }
    } catch (e: Exception) {
        null
    }

    fun cpuImage(frame: Frame): Nv21Image? = try {
        frame.acquireCameraImage().use { img ->
            if (img.format != ImageFormat.YUV_420_888) null else Nv21Image(toNv21(img), img.width, img.height)
        }
    } catch (e: Exception) {
        null
    }

    /**
     * Copies the CPU camera image as NV21 and the mapping from image pixels to view pixels
     * (3 view corners → image), for the freeze-frame. The image is closed before returning. Any
     * failure (conversion, coordinate transform) returns null and never escapes into SceneView's
     * frame callback (M2 review minor 7).
     */
    fun captureStill(frame: Frame, viewW: Int, viewH: Int): StillCapture? = try {
        frame.acquireCameraImage().use { img ->
            if (img.format != ImageFormat.YUV_420_888) {
                null
            } else {
                val nv21 = toNv21(img)
                val view = floatArrayOf(0f, 0f, viewW.toFloat(), 0f, 0f, viewH.toFloat())
                val imagePts = FloatArray(6)
                frame.transformCoordinates2d(Coordinates2d.VIEW, view, Coordinates2d.IMAGE_PIXELS, imagePts)
                // View pixels per still pixel along the view's top edge.
                val dx = (imagePts[2] - imagePts[0]).toDouble()
                val dy = (imagePts[3] - imagePts[1]).toDouble()
                val imageSpan = kotlin.math.sqrt(dx * dx + dy * dy)
                val scale = if (imageSpan > 0) viewW / imageSpan else Double.POSITIVE_INFINITY
                StillCapture(nv21, img.width, img.height, imagePts, view, imageIntrinsics(frame), scale)
            }
        }
    } catch (e: Exception) {
        null
    }

    private fun toNv21(image: Image): ByteArray {
        val y = image.planes[0]
        val u = image.planes[1]
        val v = image.planes[2]
        return Nv21.fromPlanes(
            image.width, image.height,
            y.buffer, y.rowStride, y.pixelStride,
            u.buffer, u.rowStride, u.pixelStride,
            v.buffer, v.rowStride, v.pixelStride,
        )
    }

    /** A depth / feature hit this much nearer than a plane hit wins over it. */
    /** W10 (research C4): was 3 cm, so a 5–10 mm thick menu always lost to the table plane at 0.3 m. */
    internal const val NEARER_ABS_M = 0.008
    private const val NEARER_REL = 0.03
    internal const val NEARER_REL_CLOSE = 0.015
    internal const val NEARER_CLOSE_M = 1.0

    /** Depth window half-size, in pixels of a 160-px-wide depth image (≈ ±5° around the reticle). */
    private const val PATCH_HALF_AT_160 = 10f

    /** View-pixel step of [lumaCrop]'s finite-difference view → image mapping. */
    private const val JACOBIAN_STEP = 10f

    /** Most samples [depthImage] copies (160 × 120: the common raw depth size, copied whole). */
    const val DEPTH_IMAGE_MAX_SAMPLES = 160 * 120

}

/** CPU camera still for the freeze-frame: NV21 bytes plus image-pixel ↔ view-pixel mapping. */
class StillCapture(
    val nv21: ByteArray,
    val width: Int,
    val height: Int,
    /** Image-pixel coordinates of the view corners (0,0), (W,0), (0,H), packed x, y. */
    val imagePoints: FloatArray,
    /** The same three view corners in view pixels. */
    val viewPoints: FloatArray,
    /** Intrinsics of this still (it is the CPU image), for the placement error; null if unknown. */
    val intrinsics: ImageIntrinsics? = null,
    /** View pixels per still pixel as drawn (≈3–4 for a VGA still on a phone). */
    val viewPxPerImagePx: Double = Double.POSITIVE_INFINITY,
)

/** The luma (Y) plane of a CPU camera image, tightly packed ([width] bytes per row). */
class LumaImage(val bytes: ByteArray, val width: Int, val height: Int)

/**
 * A small luma window of the CPU image ([image], whose pixel (0, 0) is image pixel ([x0], [y0])) around the image point
 * ([aimX], [aimY]) that view pixel (vx, vy) maps to, with the local view → image Jacobian
 * [[jxx] [jxy]; [jyx] [jyy]] (image px per view px), so a snapped image point maps back to view pixels. Pure.
 */
class LumaCrop(
    val image: com.spaceview.engine.rect.GrayImage,
    val x0: Int,
    val y0: Int,
    val aimX: Double,
    val aimY: Double,
    val jxx: Double,
    val jxy: Double,
    val jyx: Double,
    val jyy: Double,
) {
    /** The aim point in [image] coordinates. */
    val aimInCrop: com.spaceview.engine.Vec2 get() = com.spaceview.engine.Vec2(aimX - x0, aimY - y0)

    /** View-pixel offset (dx, dy) from the aim to crop point [p], or null if the mapping is singular. */
    fun viewOffset(p: com.spaceview.engine.Vec2): com.spaceview.engine.Vec2? = viewVector(p.x + x0 - aimX, p.y + y0 - aimY)

    /** An image-pixel vector ([ix], [iy]) as a view-pixel vector (the inverse Jacobian), or null if singular. */
    fun viewVector(ix: Double, iy: Double): com.spaceview.engine.Vec2? {
        val det = jxx * jyy - jxy * jyx
        if (kotlin.math.abs(det) < 1e-9) return null
        return com.spaceview.engine.Vec2((jyy * ix - jxy * iy) / det, (-jyx * ix + jxx * iy) / det)
    }

    /** Image pixels per view pixel (mean scale of the Jacobian). */
    val imagePxPerViewPx: Double get() = kotlin.math.sqrt(kotlin.math.abs(jxx * jyy - jxy * jyx))
}
