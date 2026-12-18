package com.spaceview.app.lite

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit
import androidx.lifecycle.compose.LifecycleStartEffect
import com.spaceview.engine.Vec3
import java.io.File
import com.spaceview.engine.lite.Inclinometer
import com.spaceview.engine.lite.LevelCalibration

/**
 * Which sensor gives the "up" vector, best first. The rotation vectors are gyro-fused (smooth while moving); budget
 * phones without a gyroscope often have neither, and fall back to gravity or the raw accelerometer (fine at rest).
 */
internal val UP_SENSOR_TYPES = intArrayOf(
    Sensor.TYPE_GAME_ROTATION_VECTOR,
    Sensor.TYPE_ROTATION_VECTOR,
    Sensor.TYPE_GRAVITY,
    Sensor.TYPE_ACCELEROMETER,
)

/** The up vector in device axes from one event of [type] (see [Inclinometer]). */
internal fun upFromEvent(type: Int, values: FloatArray, rotation: FloatArray): Vec3 = when (type) {
    Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR -> {
        SensorManager.getRotationMatrixFromVector(rotation, values)
        // Row 3 of the device→world matrix: world Z (up) in device axes.
        Vec3(rotation[6].toDouble(), rotation[7].toDouble(), rotation[8].toDouble())
    }
    else -> Vec3(values[0].toDouble(), values[1].toDouble(), values[2].toDouble())
}

/** The last [Inclinometer.WINDOW] up vectors, newest last; empty while there is no sensor or no event yet. */
class UpSamples(val samples: List<Vec3>, val hasSensor: Boolean) {
    /** Mean of the window's normalised vectors (a calibration pose), null when empty. */
    fun mean(): Vec3? {
        if (samples.isEmpty()) return null
        var x = 0.0; var y = 0.0; var z = 0.0
        for (s in samples) {
            val l = s.length
            if (l > 0) { x += s.x / l; y += s.y / l; z += s.z / l }
        }
        return Vec3(x / samples.size, y / samples.size, z / samples.size)
    }
}

/**
 * Listens to the best "up" sensor while the screen is started (stops in the background: battery). Recomposes at the
 * sensor's game rate, which is what a live level needs.
 */
@Composable
fun rememberUpSamples(): UpSamples {
    val context = LocalContext.current
    val manager = remember { context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager }
    val sensor = remember(manager) { manager?.let { m -> UP_SENSOR_TYPES.asList().firstNotNullOfOrNull { t -> m.getDefaultSensor(t) } } }
    var state by remember { mutableStateOf(UpSamples(emptyList(), sensor != null)) }
    LifecycleStartEffect(sensor) {
        val rotation = FloatArray(9)
        val window = ArrayDeque<Vec3>(Inclinometer.WINDOW + 1)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                window.addLast(upFromEvent(event.sensor.type, event.values, rotation))
                while (window.size > Inclinometer.WINDOW) window.removeFirst()
                state = UpSamples(window.toList(), true)
            }

            override fun onAccuracyChanged(s: Sensor?, accuracy: Int) = Unit
        }
        if (sensor != null) manager?.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
        onStopOrDispose { manager?.unregisterListener(listener) }
    }
    return state
}

/**
 * Lite tool settings: the Level's flip calibration (this phone's sensor, so never backed up or moved to another
 * phone) and the phone height for tilt distance. A tiny SharedPreferences file outside the backed-up DataStore folder.
 */
class LiteSettings(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun levelCalibration(): LevelCalibration =
        if (!prefs.getBoolean(KEY_CAL, false)) LevelCalibration.NONE
        else LevelCalibration(prefs.getFloat(KEY_BX, 0f).toDouble(), prefs.getFloat(KEY_BY, 0f).toDouble(), calibrated = true)

    fun setLevelCalibration(cal: LevelCalibration) {
        prefs.edit { putBoolean(KEY_CAL, cal.calibrated).putFloat(KEY_BX, cal.biasX.toFloat()).putFloat(KEY_BY, cal.biasY.toFloat()) }
    }

    /** Phone height (m) and whether it was measured (true) or estimated from body height (false); null = not set. */
    fun phoneHeight(): Pair<Double, Boolean>? {
        val h = prefs.getFloat(KEY_H, -1f)
        return if (h > 0f) h.toDouble() to prefs.getBoolean(KEY_H_MEASURED, false) else null
    }

    fun setPhoneHeight(metres: Double, measured: Boolean) {
        prefs.edit { putFloat(KEY_H, metres.toFloat()).putBoolean(KEY_H_MEASURED, measured) }
    }

    /** Delete my data: the settings and the last camera photo (cache/lite). Throws if the prefs can't be written. */
    fun clearAll() {
        prefs.edit(commit = true) { clear() }
        check(prefs.all.isEmpty()) { "Lite settings not cleared" }
        File(appContext.cacheDir, "lite").deleteRecursively()
    }

    private companion object {
        const val FILE = "spaceview_lite"
        const val KEY_CAL = "level_calibrated"
        const val KEY_BX = "level_bias_x"
        const val KEY_BY = "level_bias_y"
        const val KEY_H = "phone_height_m"
        const val KEY_H_MEASURED = "phone_height_measured"
    }
}
