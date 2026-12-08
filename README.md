# AirDraw – draw in the air with your finger (Android prototype)

Kotlin + CameraX + MediaPipe Hand Landmarker. 100% on-device, no server.

## Setup
1. Install **Android Studio** (Koala 2024.1 or newer) with the Android SDK 34.
2. **File > Open** and select this `AirDraw` folder. Let Gradle sync (first sync downloads dependencies).
3. The build auto-downloads `hand_landmarker.task` (~7.5 MB) into `app/src/main/assets/`.
   If your network blocks it, download it manually from
   https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/latest/hand_landmarker.task
   and put it in `app/src/main/assets/` (create the folder).

## Run on a real phone (recommended)
1. Phone: Settings > About phone > tap **Build number** 7 times > enable **Developer options > USB debugging**.
2. Connect via USB, accept the debugging prompt.
3. Pick your device in the toolbar and press **Run**. Allow the camera permission.

(Emulator works with a webcam: Device Manager > edit AVD > Camera > set Front to Webcam0. Real phones are far better.)

## Gestures
| Gesture | Action |
|---|---|
| Thumb + index pinch | Draw |
| Index + middle up (peace sign) | Erase strokes under the cursor |
| Spread all 5 fingers wide | Zoom mode (open wider = zoom in, close toward a claw = zoom out, fist = exit) |
| Anything else | Hover (cursor only) |

Buttons: Undo, Clear, Color, Size, Brush (Pen/Marker/Neon/Rainbow), Board (White/Black), Reset zoom.
The camera is never shown. A small debug line (top-left) shows live gesture values; delete `debugText` usage if you don't want it.

## Tuning (all in code)
- `DrawingView.kt`: `pinchOn` / `pinchOff` (pinch sensitivity), `eraseRadius`
- `OneEuroFilter.kt`: `minCutoff` (jitter vs lag), `beta` (fast-move responsiveness)
- `MainActivity.kt`: analysis resolution (640x480; lower = faster)

## Troubleshooting
- **Gradle sync fails on JDK**: Settings > Build Tools > Gradle > Gradle JDK = 17 or newer (the bundled JBR works).
- **"Model load failed"**: `hand_landmarker.task` is missing from `app/src/main/assets/`.
- **Cursor mirrored/offset**: front camera is mirrored on purpose; check you didn't change `mirror` in `HandTracker.detect`.
- **Lag on weak phones**: lower resolution to 480x360.
- **Emulator crashes (x86)**: use an arm64/x86_64 image with a recent API level, or test on a real phone.
