package com.spaceview.app.lite

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.spaceview.app.R
import com.spaceview.app.appContainer
import com.spaceview.app.gallery.GalleryFormatter
import com.spaceview.app.ui.theme.SpaceViewTheme
import com.spaceview.engine.MeasureContext
import com.spaceview.engine.LengthUnit
import com.spaceview.engine.UnitPreference
import com.spaceview.engine.Units
import com.spaceview.engine.lite.Inclinometer
import com.spaceview.engine.lite.LevelCalibration
import com.spaceview.engine.lite.TiltRange
import kotlin.math.sqrt

/** One aim from the sensor window: mean depression (° below the horizon) and its spread. */
internal class AimSample(val depressionDeg: Double, val spreadDeg: Double, val count: Int) {
    val steady: Boolean get() = count >= Inclinometer.WINDOW / 2 && spreadDeg <= STEADY_SPREAD_DEG

    fun toAim() = TiltRange.Aim(depressionDeg, TiltRange.aimNoiseSigmaDeg(spreadDeg, count))

    companion object {
        /** Aiming by hand is shakier than a phone lying on a table. */
        const val STEADY_SPREAD_DEG = 0.3

        fun of(samples: UpSamples, cal: LevelCalibration): AimSample? {
            val d = samples.samples.mapNotNull { Inclinometer.corrected(it, cal) }.map { -Inclinometer.cameraElevationDeg(it) }
            if (d.isEmpty()) return null
            val mean = d.average()
            val spread = if (d.size < 2) 0.0 else sqrt(d.sumOf { (it - mean) * (it - mean) } / (d.size - 1))
            return AimSample(mean, spread, d.size)
        }
    }
}

/**
 * Distance and height by tilt (PLAN v4 Lite): aim the crosshair at the base for the distance, then at the top for
 * the height. Every result has its ±; shallow aims and too-uncertain results are refused with the reason.
 */
@Composable
fun TiltMeasureScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { LiteSettings(context) }
    var height by remember { mutableStateOf(settings.phoneHeight()) }
    var editingHeight by rememberSaveable { mutableStateOf(height == null) }
    val units by context.appContainer.appSettings.unitPreference.collectAsState(initial = UnitPreference.AUTO)

    LiteScaffold(R.string.lite_tilt_title, onBack) {
        val h = height
        if (editingHeight || h == null) {
            PhoneHeightForm(
                initial = h,
                onSave = { metres, measured ->
                    settings.setPhoneHeight(metres, measured)
                    height = metres to measured
                    editingHeight = false
                },
                onCancel = if (h != null) ({ editingHeight = false }) else null,
            )
        } else {
            // Gate V2: no Level calibration here (it only calibrates the flat x/y axes, not the upright elevation).
            CameraPermissionGate { TiltAiming(h, LevelCalibration.NONE, units, onEditHeight = { editingHeight = true }) }
        }
    }
}

@Composable
private fun TiltAiming(height: Pair<Double, Boolean>, cal: LevelCalibration, units: UnitPreference, onEditHeight: () -> Unit) {
    val up = rememberUpSamples()
    val live = AimSample.of(up, cal)
    var base by remember { mutableStateOf<TiltRange.Aim?>(null) }
    var top by remember { mutableStateOf<TiltRange.Aim?>(null) }
    val inputs = TiltRange.inputs(height.first, height.second)
    if (!up.hasSensor) {
        Text(stringResource(R.string.lite_no_sensor), style = MaterialTheme.typography.bodyLarge)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.fillMaxWidth().heightIn(min = 220.dp, max = 360.dp), contentAlignment = Alignment.Center) {
            CameraPreview(Modifier.fillMaxSize())
            val signal = SpaceViewTheme.colors.signal
            Canvas(Modifier.fillMaxSize()) {
                val c = Offset(size.width / 2, size.height / 2)
                val r = 18.dp.toPx(); val s = 2.dp.toPx()
                for (col in listOf(Color.Black.copy(alpha = 0.6f) to s * 2.5f, signal to s)) {
                    drawLine(col.first, Offset(c.x - r, c.y), Offset(c.x + r, c.y), col.second)
                    drawLine(col.first, Offset(c.x, c.y - r), Offset(c.x, c.y + r), col.second)
                }
            }
        }
        val b = base
        val t = top
        val liveText = live?.let { stringResource(R.string.lite_tilt_live, degrees(it.depressionDeg)) } ?: ""
        Text(liveText, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        when {
            b == null -> {
                Text(stringResource(R.string.lite_tilt_aim_base), style = MaterialTheme.typography.bodyLarge)
                MarkButton(live, R.string.lite_tilt_mark_base) { base = it }
            }
            else -> {
                val d = TiltRange.distance(inputs, b)
                ResultLine(R.string.lite_tilt_distance, d, units)
                if (d.value != null) {
                    if (t == null) {
                        Text(stringResource(R.string.lite_tilt_aim_top), style = MaterialTheme.typography.bodyMedium)
                        MarkButton(live, R.string.lite_tilt_mark_top) { top = it }
                    } else {
                        ResultLine(R.string.lite_tilt_height, TiltRange.height(inputs, b, t), units)
                    }
                }
                TextButton(onClick = { base = null; top = null }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.lite_start_again))
                }
            }
        }
        Text(
            stringResource(
                if (height.second) R.string.lite_tilt_height_measured else R.string.lite_tilt_height_estimated,
                Units.formatValueOnly(height.first, 0.01, if (units == UnitPreference.IMPERIAL) LengthUnit.FEET_INCHES else LengthUnit.CM),
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(stringResource(R.string.lite_tilt_assumptions), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = onEditHeight, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.lite_tilt_change_height)) }
    }
}

@Composable
private fun MarkButton(live: AimSample?, label: Int, onMark: (TiltRange.Aim) -> Unit) {
    val steady = live?.steady == true
    PrimaryButton(
        stringResource(if (steady) label else R.string.lite_hold_still),
        enabled = steady,
        onClick = { live?.let { onMark(it.toAim()) } },
    )
}

@Composable
private fun ResultLine(label: Int, r: TiltRange.Result, units: UnitPreference) {
    val v = r.value
    val text = if (v != null) {
        stringResource(label, Units.formatForContext(v, MeasureContext.ROOM, units).text)
    } else {
        stringResource(
            when (r.refusal) {
                TiltRange.Refusal.SHALLOW_AIM -> R.string.lite_tilt_refuse_shallow
                TiltRange.Refusal.NOT_BELOW_HORIZON -> R.string.lite_tilt_refuse_horizon
                TiltRange.Refusal.TOP_BELOW_BASE -> R.string.lite_tilt_refuse_top
                else -> R.string.lite_tilt_refuse_uncertain
            },
        )
    }
    Text(
        text,
        style = if (v != null) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.bodyLarge,
        fontWeight = if (v != null) FontWeight.SemiBold else null,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

/** Phone height: measured directly (smaller ±) or estimated from the user's height. cm or inches. */
@Composable
private fun PhoneHeightForm(initial: Pair<Double, Boolean>?, onSave: (Double, Boolean) -> Unit, onCancel: (() -> Unit)?) {
    var measured by rememberSaveable { mutableStateOf(initial?.second ?: false) }
    var unit by rememberSaveable { mutableStateOf(GalleryFormatter.EditUnit.CM) }
    var text by rememberSaveable { mutableStateOf("") }
    val metres = GalleryFormatter.parseLength(text, unit)
    val phoneHeight = metres?.let { if (measured) it else TiltRange.phoneHeightFromBodyHeight(it) }
    val valid = phoneHeight != null && phoneHeight in 0.5..2.5
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.lite_tilt_height_intro), style = MaterialTheme.typography.bodyLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = !measured, onClick = { measured = false }, label = { Text(stringResource(R.string.lite_tilt_my_height)) })
            FilterChip(selected = measured, onClick = { measured = true }, label = { Text(stringResource(R.string.lite_tilt_phone_height)) })
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (u in GalleryFormatter.EditUnit.entries) FilterChip(selected = unit == u, onClick = { unit = u }, label = { Text(u.symbol) })
        }
        OutlinedTextField(
            value = text,
            onValueChange = { text = it.take(12) },
            label = { Text(stringResource(if (measured) R.string.lite_tilt_phone_height else R.string.lite_tilt_my_height) + " (" + unit.symbol + ")") },
            singleLine = true,
            isError = text.isNotBlank() && !valid,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            stringResource(if (measured) R.string.lite_tilt_phone_height_hint else R.string.lite_tilt_my_height_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        PrimaryButton(stringResource(R.string.gallery_save), enabled = valid, onClick = { phoneHeight?.let { onSave(it, measured) } })
        if (onCancel != null) TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.gallery_cancel)) }
    }
}
