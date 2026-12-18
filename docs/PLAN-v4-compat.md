# Plan v4: every phone from the last ~5 years, save to Gallery, Apple-Measure parity (2026-12-17)

## 1. User request
- Friends' **Redmi** phones (a Redmi 12 and a newer Redmi) **can't install** the app. Make it work on phones from about the last 5 years.
- Fix the known issues and improve where possible. The user re-uploads the bundle afterwards.
- Add **save to the phone's Gallery (Photos)**.
- Enhance every feature and get as close as possible to **Apple's Measure app**.

## 2. Cause
- `AndroidManifest.xml` declares `android.hardware.camera.ar` as **required**, and `com.google.ar.core` = **required** (with `tools:replace`).
- Google Play therefore filters out every phone that is not ARCore-certified, which includes many budget Redmi, Realme and Samsung A models.
- `minSdk` is 24 (Android 7, 2016), so the Android version is not the blocker.

## 3. Decisions (orchestrator, within the user's request)
- **AR becomes Optional.**
  - Manifest: `camera.ar` → `required="false"`, and `com.google.ar.core` meta-data → `optional`.
  - **Runtime:** `ArCoreApk.checkAvailability`:
    - supported → full AR (offer to install or update ARCore, as today);
    - unsupported → Lite mode.
  - This supersedes the 2026-11-02 "AR Required" decision, which is recorded.
- **Lite mode** (no ARCore; camera and sensors only), honest ± everywhere:
  1. **Level**: bubble or inclinometer, on every phone; the AR phones get it too (Apple Measure has a Level).
  2. **Photo measure with a reference**:
     - take a photo with a credit card / A4 sheet / known length flat in the same plane;
     - tap the reference corners and the object's points;
     - homography gives the size (`engine/Homography`);
     - the ± comes from the tap error and the reference tolerance;
     - planar objects only, which the UI states.
  3. **Distance and height by tilt**:
     - the user stands, sets their phone height once (default eye height from their height), aims at the base, and reads distance = h / tan(depression);
     - aim at the top for height;
     - the ± comes from the tilt noise and a level-ground assumption.
  4. **Manual entry**: type W × H × D, save to the Gallery, and Place is not available.
- **Save to Gallery** (Photos, `Pictures/SpaceView`, MediaStore):
  - **AR photo capture** (Apple-style shutter): the camera frame with the measurement lines and labels burned in.
  - **Save to Photos** from History, Gallery items and cutouts. The picture carries its dimensions.
  - API 29+ needs no permission. API 24–28 needs `WRITE_EXTERNAL_STORAGE` with `maxSdkVersion="28"`; update the CI permission allowlist.
- **Apple Measure parity and quality, AR side:**
  - **Fix the 2026-12-09 recording bugs (HANDOFF):**
    - the first point lands on the floor plane behind a nearer object: prefer a nearer depth hit, check plane-hit occlusion against the depth patch;
    - units flip cm ↔ ft-in mid-measure: add hysteresis;
    - "Can't find a surface" shows with a live value on screen;
    - the "Move closer, under 1 m" tip uses the wrong range;
    - the plane dots draw through objects;
    - the rest of that list.
  - **Edge/corner snapping for manual "+" points** (W9 item 4, which was never built).
  - **Measurement guides:** after a point is placed, show snapping guide lines along detected edges where available.
- Keep the size budget: arm64 ≤ 15 MB target, CI fails above 18 MiB. No new heavy dependencies.

## 4. Ownership
- **Builder A (`:ar`, `engine`, `app/measure`, `app/range`, `app/scan/ScanArScreen`):**
  - the 12-09 bugs;
  - manual-point snapping and guides;
  - **AR photo capture** (frame + overlay → Bitmap), saved through Builder B's `GalleryExport` API.
- **Builder B (manifest, `AppNavHost`, `HomeScreen`, a new `app/lite`, `app/common/GalleryExport.kt`, History/Gallery "Save to Photos", CI allowlist, EN+HI strings):**
  - AR Optional + runtime routing;
  - the Level;
  - photo + reference measure;
  - tilt distance and height;
  - manual entry;
  - the MediaStore exporter.
- **Orchestrator:** build, review + gate, commit, CI, then AAB versionCode 4.

## 5. Acceptance
- **Play device catalog:**
  - after upload, the Redmi models show as supported. Verify in Play Console → Device catalog.
  - On a non-ARCore phone the app installs, Home shows Lite tools, and no AR screen ever opens.
- **Lite photo measure:** an A4 sheet measured with a card reference is inside its ± (JVM test with a synthetic homography).
- **Save to Photos:** works on API 24 and 34 (Robolectric test + a device check). The image has the dimensions on it.
- **12-09 regression:** a laptop with the floor behind → the first point lands on the laptop. JVM test for the occlusion rule.
