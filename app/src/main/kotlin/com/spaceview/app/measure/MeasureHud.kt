package com.spaceview.app.measure

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.spaceview.app.R
import com.spaceview.app.common.AddPointButton
import com.spaceview.app.common.CoachingCard
import com.spaceview.app.common.DimensionLabel
import com.spaceview.app.common.spokenLength
import com.spaceview.app.common.spokenText
import com.spaceview.app.smart.HandsFreeUi
import com.spaceview.app.ui.theme.SpaceViewTheme
import com.spaceview.ar.CalibrationCheck
import com.spaceview.ar.CommitFailure
import com.spaceview.ar.MeasureMode
import com.spaceview.ar.MeasureState
import com.spaceview.ar.Reading
import com.spaceview.ar.TrackingStatus
import com.spaceview.engine.FormattedLength
import com.spaceview.engine.ReferenceObject
import com.spaceview.engine.UnitPreference

/** All on-camera chrome of the measure screen. Recomposes only on throttled state (≤ 10 Hz). */
@Composable
internal fun MeasureHud(
    state: MeasureState,
    settings: MeasureUiSettings,
    calibration: CalibrationStep?,
    sessionFailed: Boolean,
    transient: TransientMessage?,
    onClose: () -> Unit,
    onModeChange: (MeasureMode) -> Unit,
    onAddPoint: () -> Unit,
    onUndo: () -> Unit,
    onFreeze: () -> Unit,
    onNew: () -> Unit,
    onSave: (Reading, String?) -> Unit,
    onStartOver: () -> Unit,
    onRetrySession: () -> Unit,
    onDismissSafety: () -> Unit,
    onChooseReference: (ReferenceObject?) -> Unit,
    onCancelCalibration: () -> Unit,
    onApplyCalibration: (CalibrationOutcome.Accepted) -> Unit,
    onRetryCalibration: () -> Unit,
    calibrationCheck: (ReferenceObject) -> CalibrationCheck?,
    knownLengthCheck: (Double, Double) -> CalibrationCheck?,
    handsFree: HandsFreeUi? = null,
    @androidx.annotation.StringRes rectHint: Int? = null,
    /** PLAN v4: the AR photo shutter; null hides it. */
    onCapture: (() -> Unit)? = null,
    /** PLAN v4 (gate v8): the units context the user sees, shared by the live value, the result card and the save. */
    unitContext: com.spaceview.engine.MeasureContext? = null,
) {
    val coaching = state.tracking == TrackingStatus.INITIALIZING || !state.sessionRunning
    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        // ---- top: close, modes (hidden while coaching: Apple HIG "hide unrelated UI"), calibrated chip
        Column(Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ChromeIconButton(onClick = if (calibration != null) onCancelCalibration else onClose, description = R.string.measure_close) { CloseGlyph(it) }
                Spacer(Modifier.weight(1f))
                if (calibration == null && !coaching) {
                    ModeSelector(state.mode, onModeChange)
                } else if (calibration is CalibrationStep.Measuring) {
                    ChromePill(stringResource(R.string.calib_title))
                }
                Spacer(Modifier.weight(1f))
                // Only when the reading on screen is calibrated (M2 review M3 / minor 17).
                if (calibration == null && state.reading?.calibrated == true) {
                    ChromePill(stringResource(R.string.measure_calibrated_chip))
                } else {
                    Spacer(Modifier.width(48.dp))
                }
            }
            Spacer(Modifier.height(8.dp))
            HintArea(state, settings, calibration, sessionFailed, transient, onStartOver, onRetrySession, onDismissSafety, rectHint)
            // W6: debug builds show how long surface finding took (R8 removes this from release: DEBUG is a constant).
            if (com.spaceview.app.BuildConfig.DEBUG) SurfaceDebugLine(state)
        }

        // ---- centre: reticle + live reading
        if (calibration != CalibrationStep.Choosing && !sessionFailed) {
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                Spacer(Modifier.height(64.dp))
                Reticle(state, handsFree?.let { it::progress } ?: NoDwell)
                Spacer(Modifier.height(8.dp))
                // Known-length calibration: no live length at all, only the target distance (gate R2).
                val knownLength = calibration is CalibrationStep.Measuring && calibration.reference == null
                LiveReadout(state, settings.units, showLength = !knownLength, unitContext = unitContext)
            }
        }

        // ---- right edge: AR photo shutter (Apple Measure), off while calibrating or coaching
        if (onCapture != null && calibration == null && !sessionFailed && !coaching && state.surfaceSeen) {
            Box(Modifier.align(Alignment.CenterEnd).padding(end = 12.dp)) {
                ChromeIconButton(onClick = onCapture, description = R.string.measure_photo) { ShutterGlyph(it) }
            }
        }

        // ---- bottom: results or controls
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            when {
                calibration == CalibrationStep.Choosing -> ReferencePicker(onChooseReference)
                calibration is CalibrationStep.Measuring && calibration.reference == null &&
                    state.isComplete && state.reading?.isLive == false -> KnownLengthCard(
                    unit = MeasureViewModel.knownLengthUnit(settings.units),
                    check = knownLengthCheck,
                    onApply = onApplyCalibration,
                    onRetry = onRetryCalibration,
                )
                calibration is CalibrationStep.Measuring && calibration.reference != null &&
                    state.isComplete && state.reading != null -> CalibrationResultCard(
                    reference = calibration.reference,
                    reading = state.reading!!,
                    check = calibrationCheck,
                    onApply = onApplyCalibration,
                    onRetry = onRetryCalibration,
                )
                calibration == null && state.isComplete && state.reading?.isLive == false -> ResultCard(
                    reading = state.reading!!,
                    unitContext = unitContext,
                    tip = state.tip,
                    units = settings.units,
                    calibrationDateMillis = if (state.reading!!.calibrated) settings.calibration?.calibratedAtMillis else null,
                    // Points not tracked: the numbers cannot be refreshed or trusted, so no Save (minor 2).
                    saveEnabled = state.pointsTracking,
                    onSave = onSave,
                    onNew = onNew,
                    onUndo = onUndo,
                )
                // A calibration must never use an unsettled scale: there, "+" waits for the warm-up sweep.
                !sessionFailed -> Controls(state, onAddPoint, onUndo, onFreeze, handsFree, waitForWarmUp = calibration is CalibrationStep.Measuring)
            }
        }
    }
}

// ---- hints -----------------------------------------------------------------------------------

@Composable
private fun HintArea(
    state: MeasureState,
    settings: MeasureUiSettings,
    calibration: CalibrationStep?,
    sessionFailed: Boolean,
    transient: TransientMessage?,
    onStartOver: () -> Unit,
    onRetrySession: () -> Unit,
    onDismissSafety: () -> Unit,
    @StringRes rectHint: Int? = null,
) {
    val guide = closeRangeHintRes(state)
    when {
        sessionFailed -> CoachingCard(
            message = stringResource(R.string.arcore_session_failed),
            actionLabel = stringResource(R.string.common_try_again), onAction = onRetrySession,
        )
        !settings.safetyNoticeShown -> CoachingCard(
            title = stringResource(R.string.measure_safety_title),
            message = stringResource(R.string.measure_safety_body),
            actionLabel = stringResource(R.string.measure_ok), onAction = onDismissSafety,
        )
        transient != null -> CoachingCard(message = stringResource(transient.messageRes()))
        state.pointCount > 0 && !state.pointsTracking -> CoachingCard(
            message = stringResource(R.string.measure_lost),
            actionLabel = stringResource(R.string.measure_start_over), onAction = onStartOver,
        )
        !state.sessionRunning || state.tracking == TrackingStatus.INITIALIZING -> CoachingCard(
            title = stringResource(R.string.measure_coach_title),
            message = stringResource(R.string.measure_coach_move),
        )
        state.tracking != TrackingStatus.GOOD -> CoachingCard(message = stringResource(state.tracking.messageRes()))
        calibration == CalibrationStep.Choosing -> Unit
        // Points placed before the warm-up sweep: the reading is provisional (wider ±) until the phone has moved.
        state.provisional && !state.pendingCommit -> CoachingCard(message = stringResource(R.string.measure_confirm_size))
        state.isComplete -> Unit
        state.pendingCommit -> CoachingCard(message = stringResource(R.string.measure_hold_steady))
        // W10: scale warm-up first, then the range guide (too close / move back / step back).
        guide != null -> CoachingCard(message = stringResource(guide))
        // W9: the rectangle finder's coaching while it searches and holds.
        rectHint != null -> CoachingCard(message = stringResource(rectHint))
        // W5: the height top is on the vertical plane through the base; past 75° grazing it is refused.
        state.aimTooSteep -> CoachingCard(message = stringResource(R.string.measure_height_too_steep))
        // W6: until the first surface point of the session, coach the motion that finds one.
        !state.hasSurface && !state.surfaceSeen -> CoachingCard(
            title = stringResource(R.string.measure_coach_title),
            message = stringResource(R.string.measure_coach_move),
        )
        !state.hasSurface -> CoachingCard(message = stringResource(R.string.measure_no_surface))
        else -> {
            val instruction = instructionRes(state.mode, state.pointCount)
            val extra = (calibration as? CalibrationStep.Measuring)?.let {
                stringResource(if (it.reference == null) R.string.calib_known_span_hint else R.string.calib_same_surface)
            }
            CoachingCard(message = if (extra != null) "${stringResource(instruction)} $extra" else stringResource(instruction))
        }
    }
}

@StringRes
private fun TransientMessage.messageRes(): Int = when (this) {
    is TransientMessage.Rejected -> when (reason) {
        CommitFailure.NOT_TRACKING -> R.string.measure_reject_not_tracking
        CommitFailure.NO_SURFACE -> R.string.measure_reject_no_surface
        CommitFailure.NOT_STEADY -> R.string.measure_reject_not_steady
        CommitFailure.SAME_SPOT -> R.string.measure_reject_same_spot
        CommitFailure.BOX_TOP_TOO_LOW -> R.string.scan_reject_box_top
        CommitFailure.TOO_CLOSE -> R.string.measure_reject_too_close
    }
    TransientMessage.FreezeUnavailable -> R.string.measure_freeze_unavailable
    TransientMessage.Saved -> R.string.measure_saved
    TransientMessage.CalibrationApplied -> R.string.calib_applied
    TransientMessage.StorageFailed -> R.string.measure_storage_failed
    TransientMessage.PhotoSaved -> R.string.measure_photo_saved
    TransientMessage.PhotoFailed -> R.string.measure_photo_failed
    TransientMessage.PhotoPermission -> R.string.measure_photo_permission
}

@StringRes
internal fun TrackingStatus.messageRes(): Int = when (this) {
    TrackingStatus.INITIALIZING -> R.string.measure_coach_move
    TrackingStatus.GOOD -> R.string.measure_aim_first
    TrackingStatus.TOO_FAST -> R.string.measure_too_fast
    TrackingStatus.TOO_DARK -> R.string.measure_too_dark
    TrackingStatus.LOW_TEXTURE -> R.string.measure_low_texture
    TrackingStatus.LOST -> R.string.measure_lost
    TrackingStatus.CAMERA_PROBLEM -> R.string.measure_camera_problem
}

@StringRes
internal fun instructionRes(mode: MeasureMode, pointCount: Int): Int = when (mode) {
    MeasureMode.DISTANCE -> if (pointCount == 0) R.string.measure_aim_first else R.string.measure_aim_end
    // W5 (review MINOR 4): the top is read on the vertical line above the base, so the base must be right below it.
    MeasureMode.HEIGHT -> if (pointCount == 0) R.string.measure_aim_base_below_top else R.string.measure_aim_top_above_base
    MeasureMode.RECTANGLE -> when (pointCount) {
        0 -> R.string.measure_aim_corner_1
        1 -> R.string.measure_aim_corner_2
        else -> R.string.measure_aim_corner_3
    }
    MeasureMode.BOX -> when (pointCount) {
        0 -> R.string.scan_aim_base_1
        1 -> R.string.scan_aim_base_2
        2 -> R.string.scan_aim_base_3
        else -> R.string.scan_aim_top
    }
}

// ---- reticle and live readout ---------------------------------------------------------------

/**
 * Fixed-size centre crosshair (two-tone so it reads on white walls and dark floors). The ring
 * fills as the point under it steadies; a filled centre dot means "steady, tap +". Without a
 * surface it is a dashed grey ring. With hands-free on, an outer white ring fills with
 * [dwellProgress] (0..1, read only while drawing: it changes every animation frame) and the point
 * drops when it closes (SM1a).
 */
@Composable
internal fun Reticle(state: MeasureState, dwellProgress: () -> Float = NoDwell) {
    val signal = SpaceViewTheme.colors.signal
    val dark = Color(0xFF16181B)
    val base = stringResource(if (state.locked) R.string.measure_reticle_locked else R.string.measure_reticle)
    val snapText = when (state.snap) {
        com.spaceview.engine.rect.SnapKind.EDGE -> stringResource(R.string.measure_snapped_edge)
        com.spaceview.engine.rect.SnapKind.CORNER -> stringResource(R.string.measure_snapped_corner)
        null -> null
    }
    val description = if (snapText != null) "$base. $snapText" else base
    // PLAN v4: a light tick when the aim snaps onto an edge or corner (Apple Measure).
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    androidx.compose.runtime.LaunchedEffect(state.snap) {
        if (state.snap != null) haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
    }
    Canvas(Modifier.size(64.dp).semantics { contentDescription = description }) {
        val c = center
        val r = 22.dp.toPx()
        val w = 2.dp.toPx()
        if (!state.hasSurface) {
            drawCircle(dark, r, c, style = Stroke(w * 2.2f))
            drawCircle(Color(0xFFA9AEB4), r, c, style = Stroke(w, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx()))))
            crosshair(c, r, dark, Color(0xFFA9AEB4))
            return@Canvas
        }
        drawCircle(dark, r, c, style = Stroke(w * 2.2f))
        drawCircle(Color.White.copy(alpha = 0.85f), r, c, style = Stroke(w))
        if (state.stability > 0f) {
            drawArc(
                color = signal, startAngle = -90f, sweepAngle = 360f * state.stability.coerceIn(0f, 1f), useCenter = false,
                topLeft = Offset(c.x - r, c.y - r), size = androidx.compose.ui.geometry.Size(2 * r, 2 * r),
                style = Stroke(w * 1.6f, cap = StrokeCap.Round),
            )
        }
        val dwell = dwellProgress()
        if (dwell > 0f) {
            val ro = r + 7.dp.toPx()
            drawCircle(dark, ro, c, style = Stroke(w * 2.6f))
            drawArc(
                color = Color.White, startAngle = -90f, sweepAngle = 360f * dwell.coerceIn(0f, 1f), useCenter = false,
                topLeft = Offset(c.x - ro, c.y - ro), size = androidx.compose.ui.geometry.Size(2 * ro, 2 * ro),
                style = Stroke(w * 1.6f, cap = StrokeCap.Round),
            )
        }
        crosshair(c, r, dark, signal)
        if (state.locked) {
            drawCircle(dark, 4.5.dp.toPx(), c)
            drawCircle(signal, 3.dp.toPx(), c)
        }
    }
}

/** No hands-free ring. */
internal val NoDwell: () -> Float = { 0f }

private fun DrawScope.crosshair(c: Offset, r: Float, outline: Color, fill: Color) {
    val gap = 5.dp.toPx()
    val len = r - 4.dp.toPx()
    val ow = 3.5.dp.toPx()
    val fw = 1.5.dp.toPx()
    val segs = listOf(
        Offset(c.x - len, c.y) to Offset(c.x - gap, c.y), Offset(c.x + gap, c.y) to Offset(c.x + len, c.y),
        Offset(c.x, c.y - len) to Offset(c.x, c.y - gap), Offset(c.x, c.y + gap) to Offset(c.x, c.y + len),
    )
    for ((a, b) in segs) drawLine(outline, a, b, ow, StrokeCap.Round)
    for ((a, b) in segs) drawLine(fill, a, b, fw, StrokeCap.Round)
}

/**
 * The live value under the reticle and the distance to the target. They change up to 10 times a second, so they are
 * not a live region: touch exploration reads them, and a separate polite node announces only the length once it
 * settles ([rememberThrottledAnnouncement]). Units and "±" are spoken in full.
 */
@Composable
internal fun LiveReadout(
    state: MeasureState,
    units: UnitPreference,
    showLength: Boolean,
    /** PLAN v4: the latched units context ([rememberShownContext]); null = the plain one. */
    unitContext: com.spaceview.engine.MeasureContext? = null,
) {
    val reading = liveReadingShown(state, showLength)
    // What is drawn: a single length, or a composite (rectangle / box) string.
    var single: FormattedLength? = null
    var composite: String? = null
    if (reading != null) {
        val ctx = unitContext ?: MeasureFormatter.contextFor(reading)
        val primary = MeasureFormatter.length(reading.primary, ctx, units).primary
        val secondary = reading.secondary
        val boxHeight = reading.boxHeight
        composite = when {
            secondary != null && boxHeight != null -> stringResource(
                R.string.scan_box_value, primary.text,
                MeasureFormatter.length(secondary, ctx, units).primary.text, MeasureFormatter.length(boxHeight, ctx, units).primary.text,
            )
            secondary != null -> stringResource(R.string.history_rect_value, primary.text, MeasureFormatter.length(secondary, ctx, units).primary.text)
            else -> null
        }
        if (composite == null) single = primary
    }
    val distance = state.targetDistanceCm?.takeIf { !state.isComplete }?.let {
        stringResource(R.string.measure_distance_to_target, MeasureFormatter.targetDistance(it, units))
    }
    val spokenLengthText = single?.let { spokenLength(it) } ?: composite?.let { spokenText(it) }
    val spokenAll = listOfNotNull(spokenLengthText, distance?.let { spokenText(it) }).joinToString(", ")
    // Spoken by itself only once the length settles (SM1 review MINOR 7). The distance to the target changes with
    // every hand movement, so it is never announced: it is there for touch exploration.
    val announced = rememberThrottledAnnouncement(spokenLengthText.orEmpty(), settleOnly = true)
    Box(Modifier.size(1.dp).semantics { liveRegion = LiveRegionMode.Polite; contentDescription = announced })
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.clearAndSetSemantics { if (spokenAll.isNotEmpty()) contentDescription = spokenAll },
    ) {
        single?.let { DimensionLabel(length = it, onDarkChrome = true) }
        composite?.let { DimensionLabel(value = it, onDarkChrome = true) }
        if (distance != null) {
            Spacer(Modifier.height(4.dp))
            ChromePill(distance, style = SpaceViewTheme.typography.caption)
        }
    }
}

// ---- controls -------------------------------------------------------------------------------

/**
 * Undo, "+" and Freeze. With [handsFree], a Hands-free switch above them: while it is on, a point drops by itself
 * when the reticle is held steady; turning it off, or Undo after a drop, is always one tap away.
 */
@Composable
internal fun Controls(
    state: MeasureState,
    onAddPoint: () -> Unit,
    onUndo: () -> Unit,
    onFreeze: () -> Unit,
    handsFree: HandsFreeUi? = null,
    /** "+" stays off until the scale warm-up sweep is done (calibration only; a normal tap is placed at once). */
    waitForWarmUp: Boolean = false,
) {
    if (handsFree != null) HandsFreeSwitch(handsFree)
    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            if (state.pointCount > 0) ChromeIconButton(onClick = onUndo, description = R.string.measure_undo) { UndoGlyph(it) }
        }
        AddPointButton(
            onClick = onAddPoint,
            enabled = state.sessionRunning && state.tracking != TrackingStatus.INITIALIZING && !state.pendingCommit &&
                !(waitForWarmUp && state.warmingUp),
        )
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            if (state.pointCount > 0) ChromeIconButton(onClick = onFreeze, description = R.string.measure_freeze) { FreezeGlyph(it) }
        }
    }
}

/** The HUD's hands-free switch: a graphite pill with a signal-yellow dot when on; TalkBack reads it as a switch. */
@Composable
private fun HandsFreeSwitch(ui: HandsFreeUi) {
    val on = ui.enabled
    val signal = SpaceViewTheme.colors.signal
    Surface(
        shape = MaterialTheme.shapes.large,
        color = SpaceViewTheme.colors.arChrome,
        modifier = Modifier
            .padding(bottom = 8.dp)
            .heightIn(min = 48.dp)
            .toggleable(value = on, role = Role.Switch, onValueChange = { ui.toggle() }),
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Canvas(Modifier.size(10.dp)) {
                if (on) drawCircle(signal) else drawCircle(Color(0xFFA9AEB4), style = Stroke(1.5.dp.toPx()))
            }
            Spacer(Modifier.width(8.dp))
            Text(
                stringResource(if (on) R.string.smart_hands_free_on else R.string.smart_hands_free_off),
                style = MaterialTheme.typography.labelLarge,
                color = SpaceViewTheme.colors.onArChrome,
            )
        }
    }
}

@Composable
private fun ModeSelector(mode: MeasureMode, onModeChange: (MeasureMode) -> Unit) {
    Surface(shape = MaterialTheme.shapes.medium, color = SpaceViewTheme.colors.arChrome) {
        Row(Modifier.selectableGroup().padding(4.dp)) {
            for ((m, label) in listOf(
                MeasureMode.DISTANCE to R.string.measure_mode_distance,
                MeasureMode.HEIGHT to R.string.measure_mode_height,
                MeasureMode.RECTANGLE to R.string.measure_mode_rectangle,
            )) {
                val selected = m == mode
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = if (selected) SpaceViewTheme.colors.signal else Color.Transparent,
                    // M5 a11y: every tab is at least 48 dp tall (and grows with the font).
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .selectable(selected = selected, role = Role.Tab, onClick = { onModeChange(m) }),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            stringResource(label),
                            style = MaterialTheme.typography.labelLarge,
                            color = if (selected) SpaceViewTheme.colors.onSignal else SpaceViewTheme.colors.onArChrome,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                        )
                    }
                }
            }
        }
    }
}

// ---- small chrome helpers ----------------------------------------------------------------------

/** Text on a solid graphite pill (never a blur), legible over any camera image. */
@Composable
internal fun ChromePill(
    text: String,
    style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.labelLarge,
    /** TalkBack text when the visible one has symbols or units (pass [spokenText]); null reads [text]. */
    spoken: String? = null,
    /** Announce changes of [text] (e.g. a step pill). */
    announce: Boolean = false,
) {
    val modifier = if (spoken == null && !announce) {
        Modifier
    } else {
        Modifier.clearAndSetSemantics {
            contentDescription = spoken ?: text
            if (announce) liveRegion = LiveRegionMode.Polite
        }
    }
    Surface(shape = MaterialTheme.shapes.small, color = SpaceViewTheme.colors.arChrome, modifier = modifier) {
        Text(
            text,
            style = style,
            color = SpaceViewTheme.colors.onArChrome,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }
}
@Composable
internal fun ChromeIconButton(onClick: () -> Unit, @StringRes description: Int, glyph: @Composable BoxScope.(Color) -> Unit) {
    val label = stringResource(description)
    Surface(shape = MaterialTheme.shapes.large, color = SpaceViewTheme.colors.arChrome, modifier = Modifier.size(48.dp)) {
        IconButton(onClick = onClick, modifier = Modifier.semantics { contentDescription = label }) {
            Box(Modifier.size(24.dp)) { glyph(SpaceViewTheme.colors.onArChrome) }
        }
    }
}

@Composable
internal fun BoxScope.CloseGlyph(color: Color) {
    Canvas(Modifier.matchParentSize()) {
        val s = 2.dp.toPx()
        val p = size.minDimension * 0.22f
        drawLine(color, Offset(p, p), Offset(size.width - p, size.height - p), s, StrokeCap.Square)
        drawLine(color, Offset(size.width - p, p), Offset(p, size.height - p), s, StrokeCap.Square)
    }
}

@Composable
internal fun BoxScope.UndoGlyph(color: Color) {
    Canvas(Modifier.matchParentSize()) {
        val s = 2.dp.toPx()
        val r = size.minDimension * 0.32f
        drawArc(color, 200f, 250f, false, Offset(center.x - r, center.y - r), androidx.compose.ui.geometry.Size(2 * r, 2 * r), style = Stroke(s))
        val tip = Offset(center.x - r * 0.94f, center.y - r * 0.34f)
        drawLine(color, tip, Offset(tip.x - 1.dp.toPx(), tip.y - 6.dp.toPx()), s, StrokeCap.Square)
        drawLine(color, tip, Offset(tip.x + 6.dp.toPx(), tip.y - 1.dp.toPx()), s, StrokeCap.Square)
    }
}

/** Camera-shutter glyph: a rounded body with a lens ring. */
@Composable
internal fun BoxScope.ShutterGlyph(color: Color) {
    Canvas(Modifier.matchParentSize()) {
        val s = 1.75.dp.toPx()
        val w = size.width * 0.8f
        val h = size.height * 0.58f
        val left = (size.width - w) / 2
        val top = (size.height - h) / 2 + 1.dp.toPx()
        drawRoundRect(
            color, Offset(left, top), androidx.compose.ui.geometry.Size(w, h),
            androidx.compose.ui.geometry.CornerRadius(3.dp.toPx()), style = Stroke(s),
        )
        drawLine(color, Offset(size.width * 0.38f, top), Offset(size.width * 0.44f, top - 3.dp.toPx()), s, StrokeCap.Square)
        drawLine(color, Offset(size.width * 0.44f, top - 3.dp.toPx()), Offset(size.width * 0.58f, top - 3.dp.toPx()), s, StrokeCap.Square)
        drawLine(color, Offset(size.width * 0.58f, top - 3.dp.toPx()), Offset(size.width * 0.64f, top), s, StrokeCap.Square)
        drawCircle(color, h * 0.3f, Offset(size.width / 2, top + h / 2), style = Stroke(s))
    }
}

/** Snowflake-like "freeze" glyph drawn as three crossing strokes with end ticks. */
@Composable
internal fun BoxScope.FreezeGlyph(color: Color) {
    Canvas(Modifier.matchParentSize()) {
        val s = 1.75.dp.toPx()
        val r = size.minDimension * 0.4f
        for (k in 0 until 3) {
            val a = Math.toRadians(90.0 + k * 60.0)
            val dx = (kotlin.math.cos(a) * r).toFloat()
            val dy = (kotlin.math.sin(a) * r).toFloat()
            drawLine(color, Offset(center.x - dx, center.y - dy), Offset(center.x + dx, center.y + dy), s, StrokeCap.Square)
        }
        drawCircle(color, 2.dp.toPx(), center)
    }
}

/**
 * W6 debug HUD line (debug builds only, never translated): time to tracking, to the first usable surface point and its
 * source, to the first steady point, the current source, depth on/off and the repeated SceneView frames skipped.
 */
@Composable
private fun SurfaceDebugLine(state: MeasureState) {
    val d = state.diagnostics ?: return
    Spacer(Modifier.height(4.dp))
    ChromePill(surfaceDebugText(d, state.surfaceKind, state.capabilities?.depthActive), style = SpaceViewTheme.typography.caption)
}

/** The text of [SurfaceDebugLine] (JVM-tested). */
internal fun surfaceDebugText(d: com.spaceview.ar.SurfaceDiagnostics, now: com.spaceview.ar.HitKind?, depthActive: Boolean?): String {
    fun s(ms: Long?) = ms?.let { String.format(java.util.Locale.ROOT, "%.1fs", it / 1000.0) } ?: "-"
    val depth = when (depthActive) {
        true -> "on"
        false -> "off"
        null -> "?"
    }
    return "dbg track ${s(d.trackingMs)} · hit ${s(d.firstHitMs)} ${d.firstHitKind ?: ""} · lock ${s(d.firstLockMs)} · " +
        "now ${now ?: "-"} · depth $depth · rep ${d.repeatedFrames}"
}

/**
 * W10 coaching from the AR state, shared by Measure and Scan: the scale warm-up sweep before the first point, then the
 * range guide (refuse < 25 cm, "move back" < 35 cm) and "step back" when a rectangle / box no longer fits. Null when
 * none applies (or once the measurement is complete).
 */
@StringRes
internal fun closeRangeHintRes(state: MeasureState): Int? = when {
    state.isComplete -> null
    state.warmingUp && state.pointCount == 0 -> R.string.measure_coach_move
    state.rangeAdvice == com.spaceview.ar.RangeAdvice.TOO_CLOSE -> R.string.measure_too_close
    state.rangeAdvice == com.spaceview.ar.RangeAdvice.STEP_BACK -> R.string.measure_step_back
    state.rangeAdvice == com.spaceview.ar.RangeAdvice.MOVE_BACK_HINT -> R.string.measure_move_back
    else -> null
}

/**
 * The reading the live readout may show (PLAN v4, 12-09 recording): none once complete (the result card has it), none
 * when the length is hidden, and none while there is no surface under the crosshair, so "Can't find a surface" never
 * sits next to a moving value.
 */
internal fun liveReadingShown(state: MeasureState, showLength: Boolean): Reading? =
    state.reading?.takeIf { showLength && !state.isComplete && state.hasSurface }

/** SceneView's plane dots ignore occlusion (they draw through objects): coaching only, until the first surface is found. */
internal fun showPlaneDots(frozen: Boolean, surfaceSeen: Boolean): Boolean = !frozen && !surfaceSeen

/**
 * Gate v8: the units context the user sees for [state]'s reading, latched with hysteresis ([ContextLatch]) and shared by
 * the live value, the result card, the freeze view, the photo label and the save, so they never disagree near a
 * threshold. The latch is updated in an effect (not during composition); null until the first reading (callers fall
 * back to the plain context).
 */
@Composable
internal fun rememberShownContext(state: MeasureState): com.spaceview.engine.MeasureContext? {
    val latch = androidx.compose.runtime.remember(state.mode) { ContextLatch() }
    val shown = androidx.compose.runtime.remember(latch) { androidx.compose.runtime.mutableStateOf<com.spaceview.engine.MeasureContext?>(null) }
    val reading = state.reading
    val points = state.pointCount
    androidx.compose.runtime.LaunchedEffect(latch, reading, points) {
        shown.value = nextShownContext(latch, reading, points)
    }
    return shown.value
}

/** One step of [rememberShownContext] (pure): the latched context of [reading], or null (reset when no points). */
internal fun nextShownContext(latch: ContextLatch, reading: Reading?, points: Int): com.spaceview.engine.MeasureContext? {
    if (reading == null) {
        if (points == 0) latch.reset()
        return null
    }
    return latch.update(MeasureFormatter.kindOf(reading.mode), reading.primary.value)
}
