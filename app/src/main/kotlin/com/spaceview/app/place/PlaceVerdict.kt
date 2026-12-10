package com.spaceview.app.place

import com.spaceview.data.gallery.Dimension
import com.spaceview.data.gallery.DimensionSource
import com.spaceview.data.gallery.ObjectKind
import com.spaceview.engine.Fit
import com.spaceview.engine.FitPolicy
import com.spaceview.engine.FitRotation
import com.spaceview.engine.FitVerdict
import com.spaceview.engine.Measurement
import com.spaceview.engine.UnitPreference
import com.spaceview.engine.Uncertainty
import kotlin.math.ceil
import kotlin.math.floor

/** What the user measured as the target space in Place. */
enum class SpaceKind {
    /** A gap (DISTANCE): only the item's width is compared. */
    GAP,

    /** A rectangle (RECTANGLE): W × H on a wall, W × D on a floor. */
    AREA,
}

/**
 * A space measurement taken on the Place screen, with its own ± (σ). For [SpaceKind.AREA], [primaryM] is the
 * horizontal side when [primaryHorizontal] (as measured from the rectangle's first edge), else the vertical one.
 * Stored in `SavedStateHandle` as plain numbers (a length survives a pause and process death, §3.6).
 */
data class SpaceReading(
    val kind: SpaceKind,
    val primaryM: Double,
    val primarySigma: Double,
    val secondaryM: Double? = null,
    val secondarySigma: Double? = null,
    val primaryHorizontal: Boolean = true,
    /**
     * [SpaceKind.AREA]: the rectangle was measured on a wall (true) or a horizontal surface (false), from its corners;
     * null when unknown (a gap, or a reading restored from an older build). A wall rectangle is never compared with a
     * floor item's footprint, nor the other way round (2026-12-01 Place audit M3).
     */
    val onWall: Boolean? = null,
)

/** The item axis that limits the fit. */
enum class FitAxis { WIDTH, HEIGHT, DEPTH }

/**
 * The verdict card's content.
 *
 * @property clearanceM space − item on the limiting axis (m); negative when too big.
 * @property bandM the combined 95% band on that axis (linear sum, ADR-002).
 * @property usedTypedSize a compared item side was typed by the user (σ = 0): "using your typed size".
 * @property usedPresetSize a compared item side is a typical preset, not measured (a frame's or TV's depth).
 * @property presetLimited the verdict was capped at TIGHT because it rested on a preset side (Place audit M4): an
 *   unmeasured depth can't make something "fit" or be "too big".
 * @property widthOnly a gap was measured: only the width was compared.
 * @property heightNotChecked the height was not compared (a gap, or a floor rectangle: W × D only; M4 review MINOR 3).
 * @property rotated the item fits only turned (portrait ↔ landscape, or W ↔ D on the floor).
 * @property boundingBox the item is a template whose footprint is not a box (an L-sofa): the overall box is used.
 */
data class PlaceFit(
    val fit: Fit,
    val limitingAxis: FitAxis,
    val clearanceM: Double,
    val bandM: Double,
    val usedTypedSize: Boolean,
    val usedPresetSize: Boolean = false,
    val presetLimited: Boolean = false,
    val widthOnly: Boolean,
    val heightNotChecked: Boolean,
    val rotated: Boolean,
    val boundingBox: Boolean,
)

/**
 * The Fits / Tight / Too big verdict for Place (§3.4 step 5). Pure; JVM-tested.
 *
 * - Item σ: bound95 / 1.96 for MEASURED sides (the stored bound95 is rounded **up**, so this is conservative);
 *   typed and preset sides are exact (σ = 0) and the card says so.
 * - Uncertainties combine linearly ([FitPolicy] default, decision D6). FITS and TOO_BIG are only shown outside the
 *   combined band; everything else is TIGHT.
 * - Rotation: a frame may be turned portrait ↔ landscape (ANY); a TV and other wall items never (NONE); a floor
 *   item may turn about the vertical, i.e. W ↔ D on a floor rectangle.
 * - **As placed (2026-12-01 Place audit M3):** the item's spin is applied first. A gap compares the item's horizontal
 *   extent as it stands now (W·|cos| + H·|sin| on a wall, W·|cos| + D·|sin| on a floor, the gap taken across the view
 *   as the item was dropped facing the camera); a wall rectangle compares the turned item's bounding box. A floor
 *   rectangle's own orientation is unknown, so its comparison does not use the spin (W ↔ D turns are offered instead).
 * - A rectangle measured on the other kind of surface gives no verdict (null).
 * - **Preset sides (audit M4):** a verdict resting on a preset side is capped at TIGHT ("depth not measured").
 */
object PlaceVerdict {

    fun evaluate(
        kind: ObjectKind,
        width: Dimension,
        height: Dimension,
        depth: Dimension,
        onWall: Boolean,
        space: SpaceReading,
        spinDeg: Int = 0,
    ): PlaceFit? {
        if (!space.primaryM.isFinite() || space.primaryM <= 0 || !space.primarySigma.isFinite() || space.primarySigma < 0) return null
        if (mismatch(onWall, space)) return null
        val spaceA = Measurement(space.primaryM, space.primarySigma)
        val spin = Math.toRadians(spinDeg.toDouble())
        val c = kotlin.math.abs(kotlin.math.cos(spin)).let { if (it < 1e-9) 0.0 else it }
        val s = kotlin.math.abs(kotlin.math.sin(spin)).let { if (it < 1e-9) 0.0 else it }
        val w = Side.of(width)
        val other = Side.of(if (onWall) height else depth)
        val (itemDims, spaceDims, axes, rotation) = when (space.kind) {
            // The horizontal extent as placed (the gap is across the view).
            SpaceKind.GAP -> Quad(listOf(Side.mix(w, other, c, s)), listOf(spaceA), listOf(FitAxis.WIDTH), FitRotation.NONE)
            SpaceKind.AREA -> {
                val sm = space.secondaryM ?: return null
                val ss = space.secondarySigma ?: return null
                if (!sm.isFinite() || sm <= 0 || !ss.isFinite() || ss < 0) return null
                val spaceB = Measurement(sm, ss)
                // Space as (horizontal, other): the rectangle's first edge may have been the vertical one.
                val ordered = if (space.primaryHorizontal) listOf(spaceA, spaceB) else listOf(spaceB, spaceA)
                if (onWall) {
                    // The turned item's bounding box: horizontal W·|cos| + H·|sin|, vertical W·|sin| + H·|cos|.
                    Quad(
                        listOf(Side.mix(w, other, c, s), Side.mix(other, w, c, s)), ordered, listOf(FitAxis.WIDTH, FitAxis.HEIGHT),
                        if (kind == ObjectKind.FRAME) FitRotation.ANY else FitRotation.NONE,
                    )
                } else {
                    // On a floor both rectangle sides are horizontal: turning the item swaps W and D.
                    Quad(listOf(w, other), ordered, listOf(FitAxis.WIDTH, FitAxis.DEPTH), FitRotation.ANY)
                }
            }
        }
        val result = FitVerdict.evaluate(itemDims.map { it.m }, spaceDims, FitPolicy(rotation = rotation))
        val limiting = result.limitingAxis
        val anyPreset = itemDims.any { it.preset }
        // Audit M4: "fits" needs every compared side measured or typed; "too big" needs the limiting side to be.
        val presetLimited = (result.fit == Fit.FITS && anyPreset) || (result.fit == Fit.TOO_BIG && itemDims[limiting.itemAxis].preset)
        return PlaceFit(
            fit = if (presetLimited) Fit.TIGHT else result.fit,
            limitingAxis = axes[limiting.itemAxis],
            clearanceM = limiting.clearance.value,
            bandM = limiting.clearance.bound95,
            usedTypedSize = itemDims.any { it.typed },
            usedPresetSize = anyPreset,
            presetLimited = presetLimited,
            widthOnly = space.kind == SpaceKind.GAP,
            heightNotChecked = space.kind == SpaceKind.GAP || !onWall,
            rotated = result.rotated,
            boundingBox = kind == ObjectKind.FURNITURE,
        )
    }

    /** Item side as a measurement: measured → σ = bound95 / 1.96; typed or preset → exact. */
    fun sigmaOf(d: Dimension): Measurement = Measurement(d.meters, if (d.isEstimate) 0.0 else d.bound95 / Uncertainty.K95)

    /** The space was a rectangle measured on the other kind of surface (wall vs floor) than the item is on. */
    fun mismatch(onWall: Boolean, space: SpaceReading): Boolean =
        space.kind == SpaceKind.AREA && space.onWall != null && space.onWall != onWall

    /** One compared item extent and where it came from (a mix of two sides when the item is turned). */
    private class Side(val m: Measurement, val typed: Boolean, val preset: Boolean) {
        companion object {
            fun of(d: Dimension) = Side(sigmaOf(d), d.source == DimensionSource.TYPED, d.source == DimensionSource.PRESET)

            /**
             * a·[c] + b·[s] (a side turned by an angle with |cos| [c], |sin| [s]); a weightless side drops out. The σ add
             * **linearly**: both sides share the fully correlated tracking scale error (ADR-002), so quadrature would
             * understate the band (by up to 29 % at 45°, re-review minor 1).
             */
            fun mix(a: Side, b: Side, c: Double, s: Double): Side {
                if (s == 0.0) return a
                if (c == 0.0) return b
                val value = a.m.value * c + b.m.value * s
                val sigma = c * a.m.sigma + s * b.m.sigma
                return Side(Measurement(value, sigma), a.typed || b.typed, a.preset || b.preset)
            }
        }
    }

    /**
     * A whole-unit amount for the card, rounded in the cautious direction: spare is rounded **down**, an overshoot
     * **up** ("Fits, 6 cm spare", "Too big by 4 cm"). Imperial uses whole inches; anything else whole centimetres.
     */
    fun amount(meters: Double, pref: UnitPreference, roundUp: Boolean): Amount {
        val m = kotlin.math.abs(meters)
        return if (pref == UnitPreference.IMPERIAL) {
            val inches = m / 0.0254
            Amount((if (roundUp) ceil(inches - 1e-9) else floor(inches + 1e-9)).toLong(), imperial = true)
        } else {
            val cm = m * 100
            Amount((if (roundUp) ceil(cm - 1e-9) else floor(cm + 1e-9)).toLong(), imperial = false)
        }
    }

    /** A whole number of centimetres or inches. */
    data class Amount(val value: Long, val imperial: Boolean)

    private data class Quad(val item: List<Side>, val space: List<Measurement>, val axes: List<FitAxis>, val rotation: FitRotation)
}
