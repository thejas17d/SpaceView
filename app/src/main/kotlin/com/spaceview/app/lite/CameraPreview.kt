package com.spaceview.app.lite

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleStartEffect
import kotlin.math.abs
import kotlin.math.max

/**
 * Gate V3: the camera's open/close bookkeeping, pure so every lifecycle order is unit-tested. Everything runs on the
 * main thread (the camera callbacks are delivered there), so there is no cross-thread state.
 *
 * The rule that fixes the leak: a device that finishes opening after [stop] (the user backed out while a slow phone
 * was still opening the camera) is closed in [onOpened]; it is never dropped.
 *
 * @param open asks the system to open the camera; returns false when it could not even ask.
 * @param close closes a device (and its session).
 */
internal class CameraOpenState<D : Any>(private val open: () -> Boolean, private val close: (D) -> Unit) {
    var wanted = false
        private set
    var opening = false
        private set
    var device: D? = null
        private set

    /** The screen started; [surfaceReady] = the preview surface exists already. */
    fun start(surfaceReady: Boolean) {
        wanted = true
        if (surfaceReady) openIfNeeded()
    }

    /** The preview surface became available. */
    fun surfaceReady() {
        if (wanted) openIfNeeded()
    }

    /** The screen stopped or went away, or the surface was destroyed: close now, or as soon as an open completes. */
    fun stop() {
        wanted = false
        device?.let(close)
        device = null
    }

    /** The surface is gone but the screen may come back: same as [stop] for the device. */
    fun surfaceDestroyed() {
        device?.let(close)
        device = null
    }

    /** The system opened [d]. Returns true when the preview should start on it (false: it was closed at once). */
    fun onOpened(d: D): Boolean {
        opening = false
        if (!wanted || device != null) {
            close(d)
            return false
        }
        device = d
        return true
    }

    /** The device was disconnected or failed (also after a late open). */
    fun onLost(d: D) {
        opening = false
        if (device === d) device = null
        close(d)
    }

    private fun openIfNeeded() {
        if (device == null && !opening) opening = open()
    }
}

/**
 * A plain back-camera preview (Camera2, no extra library: PLAN v4 keeps the size budget) for aiming the tilt tools.
 * Only the centre matters (the crosshair is the optical axis), so the preview is centre-cropped to fill the view.
 * The screen is held in portrait while the preview shows (gate v10: one orientation, which the camera framework
 * already rotates upright for any sensor mount). The camera opens while the screen is started. CAMERA must be granted.
 */
@SuppressLint("SourceLockedOrientationActivity") // Only while this aiming preview shows; restored on dispose.
@Composable
internal fun CameraPreview(modifier: Modifier = Modifier) {
    val activity = LocalActivity.current
    DisposableEffect(activity) {
        val before = activity?.requestedOrientation
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        onDispose { if (before != null) activity.requestedOrientation = before }
    }
    val holder = remember { PreviewHolder() }
    AndroidView(factory = { ctx -> TextureView(ctx).also { holder.attach(it) } }, modifier = modifier)
    LifecycleStartEffect(holder) {
        holder.start()
        onStopOrDispose { holder.stop() }
    }
    DisposableEffect(holder) { onDispose { holder.stop() } }
}

/** Camera2 plumbing around [CameraOpenState]; every callback runs on the main looper. */
private class PreviewHolder {
    private val main = Handler(Looper.getMainLooper())
    private var view: TextureView? = null
    private var session: CameraCaptureSession? = null
    private var chars: CameraCharacteristics? = null
    private var size: Size? = null

    private val state = CameraOpenState<CameraDevice>(open = ::openCamera, close = { d ->
        runCatching { session?.close() }
        session = null
        runCatching { d.close() }
    })

    fun attach(v: TextureView) {
        view = v
        v.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = state.surfaceReady()
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                val s = size; val c = chars
                if (s != null && c != null) applyTransform(v, s, c)
            }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { state.surfaceDestroyed(); return true }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
        }
    }

    fun start() = state.start(view?.isAvailable == true)

    fun stop() = state.stop()

    @SuppressLint("MissingPermission") // CameraPermissionGate composes this only with the permission granted.
    private fun openCamera(): Boolean {
        val v = view ?: return false
        val manager = v.context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return false
        val id = runCatching {
            manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
        }.getOrNull() ?: return false
        val c = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: return false
        val s = chooseSize(c, v.width, v.height) ?: return false
        chars = c
        size = s
        return runCatching {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(cd: CameraDevice) {
                    if (state.onOpened(cd)) startSession(cd, v, s, c)
                }
                override fun onDisconnected(cd: CameraDevice) = state.onLost(cd)
                override fun onError(cd: CameraDevice, error: Int) = state.onLost(cd)
            }, main)
            true
        }.getOrDefault(false)
    }

    @Suppress("DEPRECATION") // createCaptureSession(List, …) is the API 24 form.
    private fun startSession(cd: CameraDevice, v: TextureView, size: Size, chars: CameraCharacteristics) {
        val st = v.surfaceTexture ?: return
        st.setDefaultBufferSize(size.width, size.height)
        val surface = Surface(st)
        applyTransform(v, size, chars)
        runCatching {
            cd.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (state.device !== cd) { s.close(); return }
                    session = s
                    runCatching {
                        val req = cd.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(surface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        }
                        s.setRepeatingRequest(req.build(), null, main)
                    }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) = Unit
            }, main)
        }
    }

    /** The largest preview size up to 1920 px whose aspect is closest to the view's. */
    private fun chooseSize(chars: CameraCharacteristics, viewW: Int, viewH: Int): Size? {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val sizes = map.getOutputSizes(SurfaceTexture::class.java)?.filter { max(it.width, it.height) <= 1920 } ?: return null
        val target = if (viewW > 0 && viewH > 0) max(viewW, viewH).toFloat() / minOf(viewW, viewH) else 4f / 3f
        return sizes.minWithOrNull(compareBy<Size> { abs(it.width.toFloat() / it.height - target) }.thenByDescending { it.width * it.height })
    }

    /**
     * Centre-crops the preview to fill the portrait view, aspect preserved. In the natural (portrait) orientation the
     * camera framework already rotates the buffer upright for the sensor's mount (90° or 270°); the sensor orientation
     * decides whether the buffer's width and height swap on screen (gate v10).
     */
    private fun applyTransform(v: TextureView, size: Size, chars: CameraCharacteristics) {
        val vw = v.width.toFloat(); val vh = v.height.toFloat()
        if (vw <= 0 || vh <= 0) return
        val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val m = previewMatrixScale(size.width, size.height, sensor, vw, vh)
        v.setTransform(Matrix().apply { setScale(m.first, m.second, vw / 2, vh / 2) })
    }
}

/**
 * Scale factors (x, y about the view centre) that undo TextureView's stretch of the upright buffer and cover the view.
 * The upright buffer is [bufW] × [bufH] for a 0°/180° sensor mount and swapped for 90°/270°.
 */
internal fun previewMatrixScale(bufW: Int, bufH: Int, sensorOrientation: Int, viewW: Float, viewH: Float): Pair<Float, Float> {
    val swap = ((sensorOrientation % 360) + 360) % 180 != 0
    val bw = (if (swap) bufH else bufW).toFloat()
    val bh = (if (swap) bufW else bufH).toFloat()
    val cover = max(viewW / bw, viewH / bh)
    return (bw * cover / viewW) to (bh * cover / viewH)
}
