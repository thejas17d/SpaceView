# PLAN v3.1 RC round: review and gate

Date: 2026-11-30. The scope is the open RC items from `PLAN-v3.1-gate.md`:
- **V4 full fix:** wire `SupportPlane.resolve` into the rectangle finder.
- **v10:** detected-corner ± terms.
- **v14:** the drag scale in Adjust corners.
- **v16:** the warm-up docs and tracking jitter.
- **N2:** the fallback hint.

**Roles:**
- **Orchestrator:** implementation.
- **Reviewer:** an independent agent that read the code only.
- **Re-check:** the same reviewer, on the fix round.

## What was built

| Item | Change | Where | Covering tests |
|---|---|---|---|
| **V4 (full)** | Before a found quad is lifted, the depth points (the whole raw depth image) and feature points (the point cloud) that lie **on** the quad are checked against the crosshair's plane. A thin sheet is lifted onto the plane. A thicker object (a padded menu, a book, a TV on a bracket) is lifted onto the plane shifted by its thickness. When the points are not one flat surface, nothing is lifted and the hint says so. | `engine/SupportPlane.kt` (`resolve`, `SupportTracker`), `engine/rect/QuadEvidence.kt`, `ar/RectangleFinder.kt`, `ar/FrameReaders.depthImage` | `QuadEvidenceTest.aTvProudOfTheWallIsMeasuredOnItsOwnSurface`, `SupportPlaneTest.*` |
| **SupportPlane, noise-aware** | The research's 2 mm MAD limit is far below phone depth noise (1–2 % of range); wired in literally, it would have refused almost every real rectangle. Now: spread limit max(2 mm, 4 % range); the agreement band allows 2 standard errors of the median; a shift is capped at 25 % of range. | `SupportPlane.kt` | `realisticDepthNoiseStillAgreesOrShifts`, `backgroundShowingThroughOrAFarOffsetDisagrees` |
| **v10** | Corner σ = placement (fit σ ≥ 0.3 px ⊕ 0.5 px corner definition) × range / f / cos ⊕ plane tilt r·δ·tan(incidence). It is never below the old σ. | `QuadEvidence.cornerSigma` | `cornerSigmaKeepsThePlacementTermAndAddsDefinitionAndTilt` |
| **N2** | When the finder's 6 s head start ends without a lock, "searching" becomes "No rectangle found. Aim at each corner in turn and hold still." (EN + HI). It keeps searching. | `RectangleFinder.shownHint`, `strings_precision.xml` | `CloseRangeTest.theFallbackHintReplacesOnlySearching` |
| **v14** | A hand-placed corner's σ is the finger's error at the photo's real fit scale, not at the loupe's 3× zoom. It is carried through the saved state as the per-corner σ, so no new storage keys. | `CornerAdjust.fingerSigmaPx`, `CornerEditor.placementSigma` | `CornerAdjustTest.aHandPlacedCornerUsesTheFingerErrorAtTheRealScale` |
| **v16** | Path counts only moves of 1 cm or more from the last counted pose, so jitter of about 1 mm a frame adds nothing and slow real motion still counts. The KDoc now says what the code does (no reset on a tracking loss). | `ar/CloseRange.kt` `ScaleWarmUp` | `CloseRangeTest.trackingJitterIsNotTravelButSlowMotionIs` |

The orchestrator first tried a 2 mm step for v16, as the gate suggested. Its own test showed that 1 mm of i.i.d. jitter often exceeds 2 mm frame to frame, so the step is 1 cm.

## Review (independent, code only)

0 BLOCKER, 3 MAJOR, 3 MINOR, 3 NIT. All were accepted and fixed:

| # | Finding | Fix |
|---|---|---|
| **M1** | **No evidence brought back V4 scenario 2.** A black TV screen gives no depth and few features, so the quad was lifted onto the wall with a small σ (5 % wide against a ±0.5 % plane term). | Feature points use a 5 % inset, so bezel and corner features count; depth keeps 15 %. A lift with no evidence carries a stand-off σ: 1 % of range on a table, 3 % on a wall, where mounted objects stand off. Test: `anUnverifiedLiftOntoAWallCarriesAStandOffSigma` (1.96 σ covers the 5.6 % error). |
| **M2** | **AGREES dropped the offset it measured.** The widened band let a 4 mm menu "agree" with a base σ. | AGREES σ = √(base² + offset² + se²). Tests: `aThinSheetAgreesWithTheSupportPlane`, `anAgreeingOffsetStaysInTheSigma`. |
| **M3** | **The per-frame verdict undermined the lock.** AGREES/SHIFTED flicker at the band edge, depth-less frames falling back to the unverified plane, and DISAGREES at 2 % noise all reset the 8-frame lock. | `SupportTracker` pools the last 10 frames with evidence: empty frames neither add nor erase. Hysteresis: SHIFTED goes back to AGREES only inside the bare band. The standard error uses the largest single frame's count, since pooled frames are correlated. The spread limit is raised to 4 % (about 3× noise). Tests: `aShiftedObjectNeedsTheBareBandToAgreeAgain`, `theTrackerPoolsEvidenceAndKeepsItThroughEmptyFrames`, `pooledCorrelatedPointsDoNotShrinkTheStandardError`. |
| m1 | Raw depth larger than 160 × 120 was cut off at 20 000 points (top rows only) and copied whole on the main thread. | Whole-image depth is read with a stride, at most 160 × 120 samples. Test: `largeDepthImagesAreSampledWithAStride`. |
| m2 | A retried commit used a later frame's plane and σ. | `LockBasis` (plane, σ, pivot, normal σ, sigmaPx) is captured at the lock and used for every commit. |
| m3 | A gravity-snapped normal used δ = 1° even when the snap removed 5°. | δ = max(1°, the angle the snap removed). Test: `aSnappedNormalCarriesTheTiltTheSnapRemoved`. |
| n1–n3 | A stale comment, a tautological assertion, an idealised TV test. | Fixed; the black-screen TV test was added (M1). |

## Re-check (same reviewer, fix round)

**Verdict: PASS WITH CONDITIONS.** R1 and R2 had to be fixed before commit, because both brought M1 back. All three findings were fixed:

| # | Finding | Fix |
|---|---|---|
| **R1** | `MIN_POINTS` counted pooled duplicates. The point cloud returns the same features every frame, so 3–4 features made "30 points" and a confident AGREES. | The evidence minimum uses the independent count, min(pooled, largest single frame). Test: `repeatedFeaturesAreNotIndependentEvidence`. |
| **R2** | Evidence carried over to the next object. Panning from a poster to a black-screen TV kept the poster's pool, because the outline never cleared, and the TV was locked with the poster's verdict. | Each pooled frame keeps its own world points, and every update re-selects them against the quad found **now**. Frames age out after 1.5 s, and the previous verdict is forgotten when the evidence runs out. Test: `evidenceIsAlwaysAboutTheQuadFoundNow`. |
| R3 | A retried commit mixed the current camera with the lock-time corners. | `LockBasis` also keeps the lock-time `CaptureCamera`. |
| nit | `anAgreeingOffsetStaysInTheSigma` was tautological. | It now uses a deterministic point set and asserts the exact σ. |

**Checked and correct (re-check):**
- the thread safety of the tracker swap and reset;
- `LockBasis` lifetime;
- the hysteresis bands;
- the M1/M2 σ formulas;
- the depth stride;
- the snapped-normal δ;
- the determinism of every test.

## Verification

- **Local tests, after the review fixes and before R1–R3:** engine 280, ar 183, app 355 (1 Windows skip, as before), 0 failures.
- **Final run, after R1–R3:** engine 282, ar 183, app 355 (1 Windows skip), 0 failures. `koverVerify` passes; `lintDebug` (ar, app) and `lintRelease` report 0 errors (app: the 5 existing warnings).
- **Device:** TESTING §26 (new) and the reworded §25 item 2.

## Conditions carried forward

- **v10:** C13 (lowering the tier floor at 0.3–0.5 m) still needs a per-frame VIO jitter term for detected corners first.
- **Bench-tunable constants:** spread 4 %, unverified 1 % / 3 %, depth offset 0.3 %, normal δ 1°, corner definition 0.5 px, and the 1 cm warm-up step. Tune them from TESTING §26.
