package com.spaceview.ar

import android.os.SystemClock
import androidx.annotation.MainThread
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.spaceview.engine.CaptureCamera
import com.spaceview.engine.Cov3
import com.spaceview.engine.DeviceTier
import com.spaceview.engine.EvidenceFrame
import com.spaceview.engine.Plane
import com.spaceview.engine.SupportPlane
import com.spaceview.engine.SupportTracker
import com.spaceview.engine.TrackingQuality
import com.spaceview.engine.UncertainPoint
import com.spaceview.engine.Vec3
import com.spaceview.engine.rect.GrayImage
import com.spaceview.engine.rect.QuadDetector
import com.spaceview.engine.rect.QuadEvidence
import com.spaceview.engine.rect.QuadLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max

/** What the rectangle finder tells the user (W9). */
enum class RectHint {
    /** Looking for a rectangle (none found yet, or it was lost). */
    SEARCHING,

    /** No surface under the crosshair yet: the rectangle cannot be lifted onto a plane. */
    NO_PLANE,

    /** Moving, blurred or refocusing: hold steady. */
    HOLD_STEADY,

    /** Viewed too obliquely for the lock (> 45°): face the object more. */
    TOO_STEEP,

    /** Found, holding: the outline is filling its ring. */
    HOLDING,

    /**
     * The points on the found rectangle do not lie on one flat surface parallel to the crosshair's surface (a box
     * across its edge, clutter, background through a frame): it is not lifted (PLAN v3.1 RC, `SupportPlane`).
     */
    NOT_FLAT,

    /**
     * Gate re-check N2: the finder had its head start ([FinderPriority.FALLBACK_MS]) without a lock and the hands-free
     * dwell is back: "aim at each corner". It keeps searching meanwhile, so a later lock still wins.
     */
    TIMED_OUT,
}

/**
 * Throttled state of the finder.
 *
 * @property outline the found quad in view pixels (x, y × 4), null when none; drawn by the HUD.
 * @property progress 0..1 steady frames towards the lock.
 */
class RectFinderState(
    val outline: FloatArray? = null,
    val progress: Float = 0f,
    val hint: RectHint = RectHint.SEARCHING,
    /** Gate V2: the hands-free dwell must wait while the finder has priority for the first corner. */
    val dwellSuspended: Boolean = false,
) {
    override fun equals(other: Any?): Boolean =
        other is RectFinderState && progress == other.progress && hint == other.hint && dwellSuspended == other.dwellSuspended &&
            outline.contentEquals(other.outline)
    override fun hashCode(): Int = (outline?.contentHashCode() ?: 0) * 31 + progress.hashCode() * 7 + hint.hashCode() + if (dwellSuspended) 1 else 0
}

/**
 * W9 smart hands-free rectangles: an [ArFrameListener] (ADR-001) placed **after** [session] in the host's list. While
 * [enabled] and the session is in [MeasureMode.RECTANGLE] with no point placed, it runs the pure-Kotlin
 * [QuadDetector] on the CPU image at most every [DETECT_INTERVAL_MS] (one at a time, on its own worker; Apple's Vision
 * guidance: ≤ 10 Hz, serial), only on frames that pass the blur and focus gate ([BlurGate.MAX_BLUR_DETECT_PX]).
 * Candidates are lifted onto the plane under the crosshair and the first metric rectangle that contains the crosshair
 * goes to a [QuadLock]. Before the lift, the depth and feature points **on the rectangle** ([QuadEvidence.inside])
 * check that plane ([SupportPlane.resolve], PLAN v3.1 RC): the plane itself for a thin sheet, the plane shifted by the
 * object's thickness for a padded menu or a TV on a bracket, and no lift at all when the points are not one flat
 * surface. When locked, its 4 fused corners are committed to the session ([MeasureSession.commitDetectedRectangle]):
 * the normal result card, Save, ± and badge follow.
 *
 * Main thread for the callbacks; detection on the worker. With [logTiming] (debug builds) every detection's time is
 * logged under [LOG_TAG].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RectangleFinder(private val session: MeasureSession, private val logTiming: Boolean = false) : ArFrameListener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val worker = Dispatchers.Default.limitedParallelism(1)
    private val detector = QuadDetector()
    private var lock = QuadLock(DeviceTier.NO_DEPTH)
    private val gate = TrackingGate()
    private var lastTs = Long.MIN_VALUE
    private var lastDetectMs = 0L
    private var busy = false
    private var closed = false
    private var committed = false
    private val priority = FinderPriority()

    // The lift-plane verdict of the rectangle being locked (RC review M3); replaced with [lock], so an in-flight detection
    // only ever touches its own. Between detections ([busy] false) the main thread may reset it.
    private var support = SupportTracker()

    /**
     * What the lock was made on (RC review m2, re-check R3): a retried commit uses this, never a later frame's camera,
     * plane or σ.
     */
    private class LockBasis(
        val camera: CaptureCamera,
        val plane: Plane,
        val planeSigma: Double,
        val pivot: Vec3,
        val normalSigmaRad: Double,
        val sigmaPx: Double,
    )
    private var lockBasis: LockBasis? = null

    // Evidence buffers, reused: only one detection runs at a time ([busy]), and it owns them until it ends.
    private val cloudBuf = FloatArray(3 * MAX_CLOUD_POINTS)
    private val depthBuf = FloatArray(3 * MAX_DEPTH_POINTS)
    private val cloudTs = LongArray(1)

    private val _state = MutableStateFlow(RectFinderState())
    val state: StateFlow<RectFinderState> = _state.asStateFlow()

    /** Hands-free rectangle mode is on (UI switch); off clears everything. */
    @Volatile var enabled: Boolean = false
        @MainThread set(value) {
            if (field == value) return
            field = value
            restart()
        }

    /** Starts a fresh search (after the measurement was cleared or saved). */
    @MainThread
    fun restart() {
        lock = QuadLock(session.state.value.capabilities?.tier ?: DeviceTier.NO_DEPTH)
        support = SupportTracker()
        lockBasis = null
        committed = false
        _state.value = RectFinderState()
    }

    override fun onSessionCreated(session: Session) = restartIfOpen()
    override fun onSessionPaused(session: Session) = restartIfOpen()

    private fun restartIfOpen() {
        if (!closed) restart()
    }

    override fun onFrame(session: Session, frame: Frame) {
        if (closed || !enabled || frame.timestamp == lastTs) return
        lastTs = frame.timestamp
        val st = this.session.state.value
        val active = st.mode == MeasureMode.RECTANGLE && !st.isFrozen
        val canSearch = DetectedRectangleRules.maySearch(st.warmingUp, this.session.latestCentreHit?.distance ?: Double.NaN)
        val suspend = priority.dwellSuspended(SystemClock.elapsedRealtime(), active, st.pointCount, canSearch)
        if (_state.value.dwellSuspended != suspend) {
            val c = _state.value
            _state.value = RectFinderState(c.outline, c.progress, c.hint, suspend)
        }
        if (!active || st.pointCount > 0) {
            if (st.pointCount == 0 && committed) restart() // the result was cleared or saved: look again
            if (_state.value.outline != null && st.pointCount > 0) _state.value = RectFinderState()
            return
        }
        val camera = frame.camera
        val tracking = FrameReaders.tracking(camera.trackingState)
        val pose = camera.pose.toEngine()
        val hit = this.session.latestCentreHit
        val optics = FrameReaders.optics(frame)
        val g = gate.update(frame.timestamp, tracking, FrameReaders.reason(camera.trackingFailureReason), pose, Float.NaN, optics, hit?.distance ?: Double.NaN)
        drawOutline()
        if (tracking != CameraTracking.TRACKING) return
        // Gate V1: never search too close or before the scale warm-up (the HUD shows the guide meanwhile).
        if (!DetectedRectangleRules.maySearch(st.warmingUp, hit?.distance ?: Double.NaN)) return
        val normal = hit?.let { snapNormal(it.kind, it.normal) }
        if (hit == null || normal == null) return publishHint(RectHint.NO_PLANE)
        val blurOk = optics == null || (!optics.lensMoving && !(g.blurPx > BlurGate.MAX_BLUR_DETECT_PX))
        if (g.sampleQuality != TrackingQuality.TRACKING || !blurOk) return publishHint(RectHint.HOLD_STEADY)
        val now = SystemClock.elapsedRealtime()
        if (busy || now - lastDetectMs < DETECT_INTERVAL_MS) return
        val image = FrameReaders.cpuLuma(frame) ?: return
        val cam = FrameReaders.cpuImageCamera(frame)?.scaledTo(image.width, image.height) ?: return
        val capture = CaptureCamera(pose, cam.intrinsics, image.width, image.height)
        val plane = Plane.fromPointNormal(hit.position, normal)
        val range = hit.distance
        val normalSigma = normalSigmaRad(hit.kind, hit.normal, normal)
        // Gate V4: the quad must contain the crosshair hit its plane was measured at.
        val inside = com.spaceview.engine.FaceReprojection.project(hit.position, capture)
            ?.let { com.spaceview.engine.Vec2(it[0], it[1]) } ?: return
        // Evidence for the lift plane, read while the frame is valid; back-projected and filtered on the worker.
        val cloudN = FrameReaders.pointCloud(frame, Long.MIN_VALUE, cloudBuf, cloudTs).coerceAtLeast(0)
        val depth = if (st.capabilities?.depthActive == true) FrameReaders.depthImage(frame) else null
        lastDetectMs = now
        busy = true
        val l = lock
        val tracker = support
        scope.launch {
            val result = withContext(worker) {
                runCatching {
                    val t0 = System.nanoTime()
                    val gray = GrayImage.fromLuma(image.bytes, image.width, image.height)
                    val q = QuadLock.detectRectangle(detector, gray, capture, plane, inside)
                    val support = q?.let { quad ->
                        val depthN = depth?.toWorldPoints(depthBuf) ?: 0
                        // This frame's points on (the whole of) its quad, kept for pooling …
                        val evidence = EvidenceFrame(
                            now,
                            QuadEvidence.inside(cloudBuf, cloudN, capture, quad.corners, inset = 0.0),
                            QuadEvidence.inside(depthBuf, depthN, capture, quad.corners, inset = 0.0),
                        )
                        // … and every pooled frame re-selected against the quad found now (RC re-check R2). Feature points
                        // are sharp, so they may come from the band just inside the edges (a TV's bezel, a sheet's own
                        // corners); depth is smoothed across edges and keeps the wider inset (RC review M1).
                        tracker.update(plane, evidence, capture.pose.translation, range) { f ->
                            QuadEvidence.inside(f.features, capture, quad.corners, QuadEvidence.FEATURE_INSET) +
                                QuadEvidence.inside(f.depth, capture, quad.corners, QuadEvidence.INSET)
                        }
                    }
                    if (logTiming) {
                        val ms = (System.nanoTime() - t0) / 1_000_000
                        val p = support?.let { " plane=${it.kind} offset=${(it.thicknessM * 1000).toInt()}mm" } ?: ""
                        android.util.Log.d(LOG_TAG, "detect ${image.width}x${image.height}: $ms ms, found=${q != null}$p")
                    }
                    if (q == null || support == null) null else q to support
                }.getOrNull()
            }
            busy = false
            if (closed || l !== lock || !enabled) return@launch
            if (result == null) {
                miss(l, tracker) // gate v6: consecutive frames only, and no ghost outline
                return@launch publishHint(RectHint.SEARCHING)
            }
            val (found, verdict) = result
            if (verdict.kind == SupportPlane.Kind.DISAGREES) {
                miss(l, tracker)
                return@launch publishHint(RectHint.NOT_FLAT)
            }
            // A thin sheet (or no evidence) is lifted onto the crosshair's plane; a thicker object onto its own top.
            val liftPlane = verdict.plane?.takeIf { verdict.kind == SupportPlane.Kind.SHIFTED } ?: plane
            val locked = l.offer(found.corners, found.sigmaPx.max(), capture, liftPlane, verdict.sigmaM)
            publishHint(if (l.lastReject == QuadLock.Reject.TOO_STEEP) RectHint.TOO_STEEP else RectHint.HOLDING)
            if (locked != null && lockBasis == null) {
                lockBasis = LockBasis(capture, liftPlane, verdict.sigmaM, hit.position, normalSigma, found.sigmaPx.max())
            }
            val basis = lockBasis
            if (locked != null && basis != null && !committed) commit(locked, basis)
        }
    }

    /** A frame without the rectangle; once its outline is gone (the rectangle is lost), its evidence goes too. */
    private fun miss(l: QuadLock, tracker: SupportTracker) {
        l.miss()
        if (l.lastCorners == null && l.locked == null) tracker.reset()
    }

    private fun commit(locked: QuadLock.Locked, basis: LockBasis) {
        val camera = basis.camera
        val plane = basis.plane
        val f = kotlin.math.sqrt(camera.intrinsics.fx * camera.intrinsics.fy)
        val origin = camera.pose.translation
        // Gate v11: corners in screen order (top-left first, clockwise as the user sees them), so W is the side that is
        // horizontal on the screen, not in the landscape sensor image.
        val vp = session.overlay.projection
        val view = vp?.let { p -> locked.corners.map { c -> p.project(c)?.let { com.spaceview.engine.Vec2(it.x.toDouble(), it.y.toDouble()) } } }
        val corners = if (view != null && view.all { it != null }) {
            val idx = QuadLock.orderIndices(view.map { it!! })
            List(4) { locked.corners[idx[it]] }
        } else {
            locked.corners
        }
        // The plane tilts about the crosshair hit; on a shifted plane, about the hit's foot on it.
        val pivotOnPlane = basis.pivot - plane.normal * plane.signedDistance(basis.pivot)
        val ends = corners.map { c ->
            val range = origin.distanceTo(c)
            // Placement (sub-pixel fit + corner definition) at its range, widened by the obliquity, plus the plane tilt (v10).
            val sigma = QuadEvidence.cornerSigma(c, origin, pivotOnPlane, plane, f, basis.sigmaPx, basis.normalSigmaRad)
            EndpointData(
                point = UncertainPoint(c, Cov3.isotropic(sigma), includesLocalisation = true),
                normal = plane.normal,
                kind = HitKind.DETECTED_CORNER,
                rangeM = range,
                planeBiasRel = basis.planeSigma / range,
            )
        }
        committed = session.commitDetectedRectangle(ends)
        if (committed) _state.value = RectFinderState()
    }

    private fun drawOutline() {
        val corners = lock.locked?.corners ?: lock.lastCorners
        val vp = session.overlay.projection
        val outline = if (corners != null && vp != null) {
            val pts = corners.map { vp.project(it) ?: return publishOutline(null) }
            FloatArray(8) { i -> if (i % 2 == 0) pts[i / 2].x else pts[i / 2].y }
        } else {
            null
        }
        publishOutline(outline)
    }

    private fun publishOutline(outline: FloatArray?) {
        val cur = _state.value
        val p = ((lock.progress * 10).toInt() / 10f)
        val next = RectFinderState(outline, p, cur.hint, cur.dwellSuspended)
        if (next != cur) _state.value = next
    }

    private fun publishHint(hint: RectHint) {
        val cur = _state.value
        // Gate re-check N2: once the head start is over, "searching" becomes "aim at each corner".
        val h = shownHint(hint, priority.timedOut(SystemClock.elapsedRealtime()))
        if (cur.hint != h) _state.value = RectFinderState(cur.outline, cur.progress, h, cur.dwellSuspended)
    }

    /** Releases the worker. Idempotent. */
    @MainThread
    fun close() {
        closed = true
        scope.cancel()
    }

    companion object {
        /**
         * The plane normal to lift onto (gate V4): an ARCore plane's own normal; a depth / feature point's noisy normal
         * only when it is within [SNAP_DEG] of horizontal or vertical, snapped exactly; otherwise none.
         */
        internal fun snapNormal(kind: HitKind, n: Vec3?): Vec3? {
            if (n == null) return null
            if (kind == HitKind.PLANE || kind == HitKind.FITTED_SURFACE) return n
            val up = abs(n dot Vec3.UP)
            val cosSnap = kotlin.math.cos(Math.toRadians(SNAP_DEG))
            return when {
                up >= cosSnap -> if (n.y >= 0) Vec3.UP else -Vec3.UP
                up <= kotlin.math.sin(Math.toRadians(SNAP_DEG)) -> Vec3(n.x, 0.0, n.z).normalized()
                else -> null
            }
        }

        /** The hint shown for [hint]: "searching" becomes "aim at each corner" once the finder's head start is over. */
        internal fun shownHint(hint: RectHint, timedOut: Boolean): RectHint =
            if (hint == RectHint.SEARCHING && timedOut) RectHint.TIMED_OUT else hint

        /**
         * 1σ (rad) of the lift plane's normal [used] (RC review m3): [QuadEvidence.NORMAL_SIGMA_DEG] for an ARCore plane or a
         * fitted surface; for a gravity-snapped point normal, at least the angle the snap moved the [raw] normal, since the
         * surface may really be tilted that much (a picture leaning on its wire).
         */
        internal fun normalSigmaRad(kind: HitKind, raw: Vec3?, used: Vec3): Double {
            val floor = Math.toRadians(QuadEvidence.NORMAL_SIGMA_DEG)
            if (kind == HitKind.PLANE || kind == HitKind.FITTED_SURFACE || raw == null) return floor
            val cos = (raw.normalized() dot used.normalized()).coerceIn(-1.0, 1.0)
            return max(floor, kotlin.math.acos(abs(cos)))
        }

        /** A point normal within this (deg) of horizontal / vertical is snapped; else no plane. */
        const val SNAP_DEG = 10.0

        /** Logcat tag of the per-detection timing (debug builds). */
        const val LOG_TAG = "SpaceViewRect"

        /** At most one detection per this interval (≤ 10 Hz). */
        const val DETECT_INTERVAL_MS = 100L

        /** Feature points read per detection (the cloud is usually a few hundred). */
        const val MAX_CLOUD_POINTS = 2_048

        /** Raw-depth points back-projected per detection: every sample [FrameReaders.depthImage] can copy. */
        const val MAX_DEPTH_POINTS = FrameReaders.DEPTH_IMAGE_MAX_SAMPLES
    }
}
