# 2026-12-01: the "+" button and Place in room

The user asked for two things on 2026-12-01:
- Check Place in room's accuracy ("the 3D models"): "I want it accurate, I don't want it to give false data, I want it to be perfectly aligned with everything."
- Make the Measure "+" button work: "it should start measuring from there".

Nothing is pushed: the user asked to keep this round local.

## 1. The "+" button

**Found:**
1. The first tap after opening Measure was refused until the 20 cm warm-up sweep. The PLAN v3.1 W10 refusal made the button feel dead.
2. "+" greyed out for up to 2.5 s while it waited for a steady estimate.
3. The committed point was the first steady estimate **anywhere**: if the crosshair drifted, the point landed where it went, not where the user tapped.

**Built** (`ar/CloseRange.kt` `TapRules`, `ar/MeasureSession.kt`, `engine/Uncertainty.kt` `extraScaleSigmaRel`):
- **The tapped spot.** At the tap, the crosshair's surface point (the averaged estimate, or else the raw point) is the target. Only a steady estimate within max(5 mm, 1 % of range) of it is placed; otherwise the tap ends with "Hold the phone steady".
  - With no surface at the tap, the first surface point within 500 ms is adopted. After that the tap fails with "can't find a surface here".
- **No warm-up refusal.** A tap before the sweep is placed. Its reading is **provisional**: an extra 5 % relative scale σ while warming up, then a 1 % residual for any reading with an early point.
  - The HUD says "Move your phone slowly side to side to confirm the size".
  - The anchored points are refined by ARCore as tracking settles.
  - Hands-free drops, the rectangle finder and **calibration** still wait for the sweep: calibration must never use an unsettled scale.
- **Scan:** the outline carries the extra σ (`ScanOutline.extraScaleSigmaRel`) through Adjust corners and through process death (snapshot v2).

## 2. Place in room

**Audit** (independent agent, code read only):
- **Correct:** the quad is exactly W × H; the texture is neither stretched nor cropped; there is no auto-scaling; Adjust corners flows through; offsets and anchoring are right.
- **Wrong:** where the model is put, and what the screen claims.

**Fixed:**

| Audit | Fix |
|---|---|
| **M1.** The floor height was the raw crosshair hit: sunk a few cm on a glossy floor (mirrored points), floating on noise, and Floor accepted a table top. | A hit within 3 cm of the robust floor height snaps onto it. A hit 25 cm or more **above** it is furniture: nothing is previewed ("That isn't the floor… or choose Table"). Any other hit, and any hit below the estimate, is used as it is. |
| **M2.** The wall angle came from one feature point's normal (10° off leaves a 1.2 m TV 10 cm off the wall at one end). | The wall angle is taken only from a real ARCore wall plane; otherwise "can't tell the wall's angle" and the wall–floor line. The plane past its polygon is used only when a point hit agrees with it (as Measure does). |
| **M3.** Fit ignored the item's rotation and the surface the space was measured on. | The verdict compares the item **as placed** (spin applied; σ summed linearly, since the scale error is shared). A rectangle measured on the other kind of surface gives no verdict ("measure it again here"). |
| **M4.** A preset depth (frame 3 cm, TV 8 cm) was used as exact and labelled "typed". | A verdict resting on a preset side is capped at Tight, with "One of the sizes compared isn't measured". |
| **M5.** "1:1 True size" was shown with no ±. | The chip shows W × H (× D) and its ±, with "~" on edited or preset sides. The height readout is rounded and says "about". |
| **M6.** A box/other cutout is true size only at its front face. | Disclosed: "The front face is shown at true size. The depth isn't shown in the picture." |
| Minor: a wall item could be slid into the floor. | Clamped: the lowest the centre goes is the bottom edge on the floor; a warning when it is below. |
| Minor: the back of a standing cutout showed the photo mirrored. | GLB: single-sided front + a darkened back primitive (a dark silhouette). |
| Minor: an opaque rebuild of a transparent cutout became a black panel. | Flattened onto the panel colour before JPEG. |

## 3. Review of this round (independent, code read only)

**First pass: PASS WITH CONDITIONS.** Part A was sound. Part B had 2 MAJOR regressions, both fixed:
- **M1:** the floor rule refused the real floor when the floor estimate sat on furniture (a glossy floor ARCore never made a plane of) or in split-level rooms. Now only hits ≥ 25 cm above it are refused.
- **M2:** a lone extended plane placed items past a table edge, a wall's end or through a plain wall. Now it needs an agreeing point hit.

**Minors fixed:**
- σ mixing is linear;
- hands-free waits for the sweep for every point;
- Place's own measure step has the provisional coaching and a "+" guard;
- a surface-less tap adopts a surface only within 500 ms;
- the scan outline keeps the warm-up σ;
- the preset wording is neutral.

**Re-check: PASS.** One advisory point was fixed anyway:
- **Mirrored point on a polished floor:** just past the floor plane's outline, a point mirrored below a polished floor is now replaced by the floor plane, so an item never previews sunk. Past a table edge the floor point behind the table plane is still kept. Test: `aReflectionBelowAPolishedFloorIsNeverUsed`.
- **Surface-less tap:** it now fails as soon as the 500 ms adoption window closes.

**Left as is:**
- **Minor 2**, the floor gap direction: no worse than before; noted.
- **Minor 8:** the 5 % / 1 % warm-up σ are device-validated in TESTING §27 before release.

## 4. Verification

- **Tests:** engine 284, ar 193, data 70 (1 skip), app 360 (1 Windows skip), 0 failures.
- **Coverage:** `koverVerify` OK.
- **Lint:** `lintDebug` (ar, app) and `lintRelease` show 0 errors, with only the 5 existing app warnings.
- **New tests:**
  - `PlaceAccuracyTest` (floor snap / refusal / below-estimate, wall plane only, extended plane, below-floor clamp);
  - `PlaceAccuracyVerdictTest` (spin, surface mismatch, preset cap);
  - `CloseRangeTest` tap rules;
  - `UncertaintyTest` extra scale σ;
  - `CornerAdjustTest` provisional outline;
  - `CutoutFlattenTest`, plus the `CutoutTest` back face.
- **Device:** TESTING §27 (new) and the reworded §25 item 2.
