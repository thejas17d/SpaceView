# PLAN v4 gate: AR Optional + Lite mode, Save to Photos, 12-09 fixes, edge snapping, AR photo — combined Review + Final Judge

FRIDAY, 2026-12-18. Gate tree: the **uncommitted working tree** against **afc2eaa** (build 3, versionCode 3), i.e. `git diff afc2eaa -- . ':!SpaceView.html' ':!HANDOFF.md'` plus the untracked files.

I checked it against:
- `docs/PLAN-v4-compat.md` (§3 decisions, §5 acceptance);
- the builders' claims (the last ~20 lines of `HANDOFF.md`, Builder A and Builder B);
- the merged release manifest, plus `aapt2 dump permissions` / `dump badging` of the local `app-release.apk`, which I ran myself (read-only).

No source was edited and no Gradle task was run. The test, Kover, lint and release results are the orchestrator's: 0 failures, 0 errors. Its badging facts are: `camera.ar` not required, WRITE/READ_EXTERNAL_STORAGE maxSdk 28, release APK 20.45 MB, 0 debug-only strings. This file is the only write.

## Verdict: **FAIL for versionCode 4 as-is → PASS WITH CONDITIONS once R1–R4 land**

**No BLOCKER.** The part that matters most for the Redmi request holds:
- the merged manifest makes AR Optional;
- every AR entry point is gated;
- an unsupported phone can't compose SceneView or start an ARCore session, because ArGate does its own availability check before any session, even from a restored back stack.

There are **four MAJORs**. Two are about Lite maths honesty: a confident result can be far outside its ±. One is a Camera2 lifecycle leak. One is the privacy policy, which is now factually wrong. Each fix is small and comes with a JVM test (or a doc edit).

---

## 1. MAJOR findings

| # | Where | Problem and concrete failure scenario | Fix |
|---|---|---|---|
| **V1** | `engine/lite/PhotoMeasure.kt:72-87` (`orderedCorners` → `firstIsLong`), used by `planeHomography` and inside the ± function `f` (`:105-109`) | **The reference's long side is chosen by its apparent length in the photo, and perspective foreshortening can invert that.** When the reference's long side runs away from the camera, it looks shorter than the short side once the foreshortening drops below short/long. The thresholds are about 0.63 for a card (≈ 50° from straight-on), 0.71 for A4 (≈ 45°), and for a typed 30 × 25 cm custom reference 0.83 (≈ 34°, an ordinary handheld angle). The homography is then built with W and H swapped, so every length comes out stretched along one axis and squashed along the other, by up to ×1.41 (A4) or ×1.59 (card). The ± doesn't see it: the swap is a discrete choice, so the numerical Jacobian stays on the same branch and only measures tap noise. **Scenario:** A4 flat on a desk, photographed from a chair with its 297 mm side pointing away. A 200 mm line drawn along that axis reads about 141 mm ± 4 mm, a confident and wrong result, which PLAN §3 ("honest ± everywhere") forbids. `PhotoMeasureTest` covers only a 35° view with the long side across, so it can't catch this. | **(a)** Decide the orientation from the geometry rather than the apparent length. Take the two vanishing points of the tapped quad, estimate f assuming the principal point is at the image centre and the pixels are square (f² = −(v₁−c)·(v₂−c)), then compute the rectified aspect and pick the assignment closest to the reference's long/short. When the quad is nearly fronto-parallel (no finite vanishing point), the apparent ratio is reliable, so keep today's rule there. **(b)** When neither hypothesis is clearly better (e.g. the rectified aspects differ by < 10 %), show the reference outline with its long edge marked and a **Swap** button, or refuse with "Hold the phone more straight-on". **Test:** the synthetic camera at 55° with the card's long side along the depth axis gives the true 200 mm length inside the ±; a near-square typed reference at 40° either picks the right side or refuses, and never returns a swapped value. |
| **V2** | `app/lite/TiltMeasureScreen.kt:110`; `engine/lite/Inclinometer.kt:30` (`fromFlip`), `:84`, `:159` | **Tilt distance and height claim the calibrated σ (0.1°) for an axis the Level calibration never calibrates.** The flip calibration lies flat and estimates only the **x/y** offsets. The z offset disappears in the normalisation, because in that pose z ≈ g. The camera elevation is asin(−u.z), so when the phone is held upright to aim, the error is set almost entirely by the **uncalibrated z offset**. Even so, `sensorSigmaDeg` switches to `CALIBRATED_SIGMA_DEG` as soon as the Level has been calibrated. **Scenario:** h = 1.5 m, aiming at a base 5.6 m away (θ ≈ 15°), so ∂d/∂θ = h / sin²θ ≈ 22 m/rad. A real 0.5° z offset is then a 0.20 m bias, against a claimed sensor term of 0.04 m. The ±95 shrinks by about 2–3×, and `LiteMathsTest.calibrationShrinksTheDistancePlusMinus` asserts exactly this wrong behaviour. | Use `UNCALIBRATED_SIGMA_DEG` for the elevation in Tilt whatever the Level's calibration. Alternatively, add a separate **upright** two-position calibration: aim at a fixed mark, then turn the phone 180° about its optical axis, which cancels z. Only after that may Tilt use a smaller σ. Fix the test to match ("a flat-only calibration does not shrink the tilt ±"). |
| **V3** | `app/lite/CameraPreview.kt:71-127` (`open` / `onOpened` / `close`); `:46` (`device` written on the camera thread, read on main) | **The camera can be left open, with the privacy indicator stuck on.** `close()` calls `thread?.quitSafely()` straight away. If `stop()` runs while `openCamera` is still pending (the user backs out, the screen goes off, or the app goes to the background within the 0.3–0.8 s it takes a low-end Redmi to open the camera), `onOpened` is posted to a looper that has already quit. It is dropped, so the `if (!wanted) cd.close()` guard never runs. The `CameraDevice` stays open until the process dies: on Android 12+ the green camera dot stays lit in the background, and other apps (and the next Tilt visit) get CAMERA_IN_USE. `device`/`session` also race between the main and camera threads with no `@Volatile` or confinement. | Keep one handler thread for the holder's whole life, quitting it in `onDispose` only after the device is closed. Or deliver the `StateCallback` on `Handler(Looper.getMainLooper())`, which is cheap for a preview-only session, and confine all the state to main. Track an `opening` flag: in `close()`, if opening, let `onOpened` see `!wanted` and close. **Test:** a Robolectric or fake-CameraManager test, `stop()` before `onOpened` → `close()` is called on the device. |
| **V4** | `docs/privacy/index.html:26`, `:30`, `:31`, `:61`, `:71` (and any translated copy); the "Delete my data" confirmation text | **The privacy policy is now wrong**, and Play reviews it against app behaviour. It says photos "stay … only in the app's private storage", that Delete my data and uninstalling delete them, and that the camera is used only to "measure, scan … or place". v4 adds three things the policy doesn't cover: <br>(1) **Save to Photos** writes JPEGs, AR photos included, to shared `Pictures/SpaceView`. Other apps with media access can read them, and neither Delete my data nor uninstalling removes them. <br>(2) **Lite photo measure** reads a photo the user picks from their library and keeps the last capture in app cache (`cache/lite/`, cleared by Delete my data). <br>(3) **Android 7–9** ask for the storage permission, and the Lite tools use the motion sensors. | Add a "Saved to Photos" item: saved only when you tap Save to Photos, lives in your phone's Photos under SpaceView, isn't deleted by Delete my data or uninstall, so delete it in your Photos app. Add a "Photo measure" item: the picture you take or choose is used on the phone only, and the last one is kept in the app's cache until Delete my data. Add the storage permission (Android 7–9 only) and the motion sensors to the permissions list. Add one line to the Delete-my-data dialog: "Pictures you saved to Photos stay in Photos." The Data safety form needs no change, because nothing leaves the phone. |

---

## 2. MINOR findings

| # | Where | Problem / scenario | Fix |
|---|---|---|---|
| **v5** | `app/nav/AppNavHost.kt:131` (`LaunchedEffect(Unit)` → `refresh()`); `common/ArSupport.kt` | AR support is re-checked **once per Activity creation**. An UNKNOWN (offline first start) is retried only from the card. Separately, on a SUPPORTED phone where the user **declines** the Google Play Services for AR install in ArGate, Home hides photo and tilt measure, so they are left with only the Level. Before v4, AR Required made Play install ARCore together with the app. | Refresh on Home `ON_RESUME` (it is cheap and mutex-guarded). Show the Lite tools (photo, tilt) on every phone, or at least after ArGate reports DECLINED or UNSUPPORTED. |
| **v6** | `ar/LocalSurfaceModel.kt:222-286` (cone 5 %, margin 3 %); `ar/SurfaceChooser.kt:77`, `:94` | **Concave corners can trigger the occluder.** Aim at a wall within about 8 cm of the floor at about 2 m: the floor just in front of the wall falls inside the cone, is nearer by more than the margin and lies off the wall plane. The point then moves 5–10 cm forward, onto a median floor point, or becomes "Can't find a surface". The same can happen in Place when aiming at the floor beside furniture. There is no JVM test for that case. | Add `OcclusionTest`: wall plus floor, aim 5 cm above the junction → the wall plane stands. Consider requiring the occluders to lie **across** the ray (their perpendicular offset centred on it), not as a slab on one side, or narrow the cone to 3 %. Add to TESTING: Height base at a wall–floor junction, and Place near a sofa. |
| **v7** | `ar/src/test/.../M2ReviewArTest.kt:164` | The updated assertion is `choose(...)?.let { … }`, so a `null` result now passes silently. The test no longer pins which outcome is intended. | Assert the expected one explicitly (`assertNull`, or not-null at y = 0.4). |
| **v8** | `app/measure/MeasureHud.kt:371-377` vs `ArPhoto.kt:168`, `FreezeOverlay.kt:162/182`, the saved History row | The unit hysteresis applies to the **live HUD only**. Near a threshold, the HUD can show one unit (say m) while the burned-in photo label, the frozen result and History use the plain context and show the other (cm). `latch.update` also mutates state during composition. | Pass the latched context into the photo label and the freeze/save path, or latch in `MeasureSession` state. Move the mutation into a `remember`ed derivation. |
| **v9** | `common/GalleryExport.kt` (`rememberSaveToPhotos`) | API 24–28 with "Don't ask again": every tap shows "allow storage access when asked", but nothing is ever asked again. The `IS_PENDING=0` update result isn't checked either; a 0-row update leaves a hidden item until MediaStore's 7-day cleanup. | After a denial without a rationale, show "Allow Storage in Settings" with an action that opens the app's settings page. Treat `update(...) != 1` as Failed and delete the row. |
| **v10** | `app/lite/CameraPreview.kt:142-170` | `applyTransform` ignores `SENSOR_ORIENTATION` (it assumes 90°). Phones with a 270° back sensor show the preview upside down, so aiming at a base or top gets confusing. | Include `SENSOR_ORIENTATION` in the rotation (as in the Camera2 sample). |
| **v11** | `app/measure/ArPhoto.kt:107` | The overlay is scaled but not **offset** into the SurfaceView, which assumes the overlay and the AR surface share an origin; any inset or letterbox shifts the lines in the photo. SceneView's plane dots (and any coaching UI it renders) are burned in too. A PixelCopy before the first camera frame returns SUCCESS with a black image, and that black picture is saved. | Map with the two views' on-screen positions (`getLocationInWindow`). Hide the plane renderer for one frame at the shutter, or accept the dots. Hide the shutter until the first tracked frame. |
| **v12** | `engine/lite/TiltRange.kt:37`, `:47` | `ESTIMATED_HEIGHT_SIGMA_M = 0.04` with a fixed 8 cm below eye level is optimistic: people aim with the phone 10–30 cm below their eyes. | Raise it to about 0.08 m, and encourage "Measure your phone height" (σ 2 cm) in the setup sheet. |
| **v13** | `engine/lite/PhotoMeasure.kt:58` | `MODEL_REL95 = 1 %` for the leftover lens distortion is fine near the reference. A point near the photo's edge on a wide main camera can carry 1–3 %. | Scale the model term with the point's distance from the reference and from the image centre, or use 2 %. |
| **v14** | `app/lite/LitePhotos.kt:80` (`annotate`), `:23` | Peak memory at Save: about 16 MB for the photo, 16 MB for the annotated copy, and the JPEG buffer, plus a transient 2× during EXIF rotation. That's fine on 3 GB phones but tight on 2 GB Go devices. | Recycle the annotated copy after `saveJpeg`; optionally use `MAX_SIDE` 1600 when `ActivityManager.isLowRamDevice`. |

### DOC
- **D1:** HANDOFF says "edge snapping … honest σ"; TESTING should add a device check that a snap never crosses a depth edge (a table edge with the floor behind it → snaps; a chair-back silhouette in front → refused).
- **D2:** TESTING should list the Lite device checks: the Redmi install from the Play internal track; Home showing Lite with no AR screen; Tilt back-out within 0.5 s → the camera dot goes off (V3); photo measure at 50° with the long side away (V1).

---

## 3. Verified OK

- **Manifest:**
  - `camera.ar` has `required="false"`, `com.google.ar.core` = `optional` (`tools:replace`), and `sensor.accelerometer` is optional;
  - `<queries><package com.google.ar.core>` is present;
  - GLES 3.0 is required (every phone from the last 5 years has it);
  - `aapt2 dump badging` shows no implied autofocus.
- **The CI permission allowlist will pass:** I ran `aapt2 dump permissions` (the command CI uses) on the release APK. It lists WRITE_EXTERNAL_STORAGE (maxSdk 28) but **not** the implied READ (only `dump badging` prints that), so the list matches `ci/allowed-permissions.txt` exactly.
- **No AR on unsupported phones:**
  - Home, Onboarding "Calibrate now", Settings Recalibrate, Gallery Place and the History empty-state Scan are all gated on `arOk()`/`allowsAr`;
  - Distance, Measure and Calibrate are wrapped in `ArOnly`, and Scan pops on UNSUPPORTED;
  - CHECKING/UNKNOWN fall through only to ArGate, which runs `checkAvailability` before any `ArSessionHost`;
  - there are no deep links or launcher shortcuts;
  - `NavGuardTest` pins the 3 `arOk` gates.
- **ArSupport:**
  - there's no ARCore call at app start (it runs after the first frame);
  - `UNKNOWN_CHECKING` is polled with a 10 s timeout;
  - only definite answers are cached, in SharedPreferences, which backup excludes (the backup rules include only `datastore/`);
  - every `SUPPORTED_*` counts as certified (ArGate offers the install);
  - `LiteAppLogicTest` covers polling, fallback and "only a definite yes".
- **PhotoMeasure:**
  - `PhotoMeasureTest` uses a real K·[r1 r2 t] perspective camera with tap noise, so it is not tautological;
  - the refusals hold: a degenerate quad, a point beyond the plane's horizon (sign of w), too short, and ±95 above 20 %;
  - EXIF orientation is applied, and decoding is power-of-two sampled to ≤ 2048 px.
- **ErrorPropagation:**
  - the central-difference Jacobian is exact on linear functions;
  - the tilt σ agrees with a Monte-Carlo run;
  - the shared bias and alignment enter once in height (correlation handled).
- **GalleryExport:**
  - API 29+ writes a pending row, then publishes; any failure deletes the row;
  - API 24–28 writes a unique name `(2)`, `fd.sync`, then inserts, and deletes the file on failure;
  - the permission is asked only at Save;
  - Robolectric covers 29+, 28 and the failure path;
  - file names are ASCII.
- **ViewProjection eye:**
  - −Rᵀt is correct for the column-major view matrix;
  - only the ray origin moved (the line is the same), so the plane intersections in HeightAim/Place/Scan are unchanged;
  - ranges now match ARCore's hit distance (an old 5 cm inconsistency is gone);
  - the Rangefinder sight lines now use the true eye.
- **Occlusion core:** a laptop over the floor now lands on the laptop. A stray feature point, stale evidence and too little evidence (refused, not the floor) are each tested, and an occluder point carries its scatter as an extra σ.
- **Snapping:**
  - `EdgeSnapper` orients the normal to the aim's side;
  - `ManualSnap.accept` refuses a nearer far side or snap, and an off-plane aim side;
  - the snapped point stays on the aimed plane, and its σ only ever adds (tested);
  - there are hysteresis and a release radius.
- **12-09 fixes:**
  - no live value while "Can't find a surface" shows;
  - the plane dots coach only until the first surface (Measure and Scan);
  - "Move closer" says 1.5 m (EN and HI);
  - the units hysteresis is tested.
- **AR photo:** PixelCopy is asynchronous, burn-in runs on Default, a busy flag allows one capture at a time, and the value is burned in only under the same rule as the HUD (plus a footer band).
- **Strings and ads:**
  - EN/HI parity: `strings_lite` 88/88, `strings_v4_measure` 7/7, placeholders match;
  - Lite Photo, Tilt and Level hold `ArScreenAdGuard`, so no ad shows over a camera screen; Manual entry uses the non-AR effect.
- **Privacy plumbing:** Delete my data clears the Lite prefs and `cache/lite/`; the FileProvider entry is narrow (`cache-path lite/`).
- **Size:** release universal is 20.45 MB against 20.29 MB in v3.1 (+0.16 MB). The only new dependency is Robolectric, `testImplementation` only.

---

## 4. Conditions for versionCode 4

| # | Condition |
|---|---|
| **R1** | V1 fixed (orientation from the vanishing points, or Swap / refuse when ambiguous) with the 55° long-side-away test and the near-square typed-reference test. |
| **R2** | V2 fixed: tilt uses the uncalibrated elevation σ unless there is an upright calibration; `LiteMathsTest` updated. |
| **R3** | V3 fixed: the camera device is always closed when stop races open (test or fake). |
| **R4** | V4: `docs/privacy/index.html` (and its translations) updated and **published before** the AAB goes up; the Delete-my-data dialog line added in EN and HI. |
| **R5** | AAB built with **versionCode 4** and a bumped versionName; the local release APK still reports `versionCode='1' versionName='0.1.0'`, so confirm the release properties are applied. Then CI green, including the permission allowlist and the arm64 size budget. |
| **R6** | After upload, check the Play Console Device catalog: the Redmi 12 (and the friend's newer Redmi) show as **supported** (PLAN §5). Smoke-test on one non-ARCore phone: Home shows Lite, no AR screen opens, Save to Photos works; also on API 28 (emulator) and API 34. |

MINORs v5–v14 may ride along or follow in the next RC. v5 (show the Lite tools after an ARCore install is declined) and v6 (the concave-corner test) are recommended before the open beta.
