package com.spaceview.app.lite

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.spaceview.app.R
import com.spaceview.app.ui.theme.SpaceViewTheme
import com.spaceview.engine.Vec3
import com.spaceview.engine.lite.Inclinometer
import com.spaceview.engine.lite.LevelCalibration
import com.spaceview.engine.lite.LevelMode
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/** Flip-calibration steps. */
private enum class CalStep { NONE, FIRST, SECOND, FAILED }

/**
 * The Level (PLAN v4): a bubble when the phone lies flat, an edge level when it stands on an edge. Every reading
 * shows its ± (sensor offset + hold noise); a two-tap flip calibration shrinks the offset term.
 */
@Composable
fun LevelScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { LiteSettings(context) }
    var cal by remember { mutableStateOf(settings.levelCalibration()) }
    var step by rememberSaveable { mutableStateOf(CalStep.NONE) }
    var first by remember { mutableStateOf<Vec3?>(null) }
    val up = rememberUpSamples()
    val reading = Inclinometer.reading(up.samples, cal)

    LiteScaffold(R.string.lite_level_title, onBack) {
        if (!up.hasSensor) {
            Text(stringResource(R.string.lite_no_sensor), style = MaterialTheme.typography.bodyLarge)
            return@LiteScaffold
        }
        val signal = SpaceViewTheme.colors.signal
        val good = SpaceViewTheme.colors.accuracyGood
        val ink = MaterialTheme.colorScheme.onBackground
        val hair = SpaceViewTheme.colors.hairline
        Canvas(Modifier.fillMaxWidth().aspectRatio(1.2f)) {
            val c = Offset(size.width / 2, size.height / 2)
            val r = min(size.width, size.height) * 0.42f
            val r0 = reading ?: return@Canvas
            val colour = if (r0.isLevel) good else signal
            if (r0.mode == LevelMode.FLAT) {
                drawCircle(hair, r, c, style = Stroke(2.dp.toPx()))
                drawCircle(hair, r * 0.12f, c, style = Stroke(1.dp.toPx()))
                // 10° at the rim; the bubble moves to the high side, like a real one.
                val k = r / 10f
                val bx = (r0.angleXDeg * k).toFloat().coerceIn(-r, r)
                val by = (-r0.angleYDeg * k).toFloat().coerceIn(-r, r)
                drawCircle(colour, r * 0.11f, Offset(c.x + bx, c.y + by))
            } else {
                rotate(degrees = (-r0.angleDeg).toFloat(), pivot = c) {
                    drawLine(colour, Offset(c.x - r, c.y), Offset(c.x + r, c.y), strokeWidth = 6.dp.toPx())
                }
                drawLine(hair, Offset(c.x - r, c.y), Offset(c.x + r, c.y), strokeWidth = 1.dp.toPx())
            }
            drawLine(ink.copy(alpha = 0.4f), Offset(c.x, c.y - 8.dp.toPx()), Offset(c.x, c.y + 8.dp.toPx()), 1.dp.toPx())
        }
        if (reading != null) {
            val main = stringResource(R.string.lite_level_reading, degrees(abs(reading.angleDeg)), degrees(reading.plusMinusDeg))
            Text(
                main,
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite; contentDescription = main },
            )
            Text(
                stringResource(
                    if (reading.isLevel) R.string.lite_level_is_level else R.string.lite_level_slope,
                    reading.mmPerMetre.roundToInt().toString(),
                ),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                stringResource(if (reading.mode == LevelMode.FLAT) R.string.lite_level_mode_flat else R.string.lite_level_mode_edge),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            stringResource(if (cal.calibrated) R.string.lite_level_calibrated else R.string.lite_level_uncalibrated),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        when (step) {
            CalStep.NONE -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { step = CalStep.FIRST }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.lite_level_calibrate))
                }
                if (cal.calibrated) {
                    TextButton(onClick = { cal = LevelCalibration.NONE; settings.setLevelCalibration(cal) }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.lite_level_reset))
                    }
                }
            }
            CalStep.FIRST, CalStep.SECOND, CalStep.FAILED -> {
                Text(
                    stringResource(
                        when (step) {
                            CalStep.FIRST -> R.string.lite_level_cal_step1
                            CalStep.SECOND -> R.string.lite_level_cal_step2
                            else -> R.string.lite_level_cal_failed
                        },
                    ),
                    style = MaterialTheme.typography.bodyLarge,
                )
                val steady = reading?.steady == true && reading.mode == LevelMode.FLAT
                PrimaryButton(
                    stringResource(if (steady) R.string.lite_level_cal_tap else R.string.lite_hold_still),
                    enabled = steady,
                    onClick = {
                        val pose = up.mean() ?: return@PrimaryButton
                        if (step == CalStep.SECOND) {
                            val result = first?.let { LevelCalibration.fromFlip(it, pose) }
                            if (result == null) {
                                step = CalStep.FAILED
                            } else {
                                cal = result; settings.setLevelCalibration(result); step = CalStep.NONE
                            }
                            first = null
                        } else {
                            first = pose; step = CalStep.SECOND
                        }
                    },
                )
                TextButton(onClick = { step = CalStep.NONE; first = null }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.gallery_cancel))
                }
            }
        }
    }
}
