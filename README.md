# BlockBlast AI Helper (Android)

An Android floating assistant for **Block Blast** that captures the screen, detects the 8×8 board and 3 tray pieces, calculates the mathematically optimal placement order (**① → ② → ③**) using a 64-bit bitboard solver, draws translucent ghost guides and arrows directly over the game, and can **automatically drag** each block using Android's `AccessibilityService`.

## Features
- **Instant offline Computer Vision (`ScreenAnalyzer.kt`)**: Calibrated directly on standard Block Blast geometry and colors (no internet or API key required).
- **Exact 64-bit Bitboard Solver (`BlockBlastSolver.kt`)**: Evaluates all `3! = 6` piece permutations and legal board placements in milliseconds, optimizing for:
  - Fitting all 3 pieces (survival first)
  - Preserving the **combo streak** (clearing ≥1 line every round of 3 blocks)
  - Multi-line simultaneous clear bonuses
  - Keeping open **3×3 pockets** and **5-cell runs**
  - Avoiding isolated 1×1 holes and reducing bumpiness
  - Setting up near-complete (7/8) rows & columns
- **Floating Guide Overlay (`FloatingOverlayService.kt` + `GuideOverlayView.kt`)**:
  - Draggable pill with **Solve**, **Auto**, **Clear**, and **Close** buttons
  - Temporarily hides itself during capture so the screenshot stays clean
  - Draws color-coded ghost placements (**① green → ② gold → ③ red**), curved arrows from tray slots to target cells, and a compact summary banner (`3/3 fit • +3 lines • 6ms`)
- **Automated Dragging (`AutoDragAccessibilityService.kt`)**:
  - Uses `AccessibilityService.dispatchGesture()` with smooth curved drag paths
  - Configurable **Drag Lift Offset** (in board cells, default `2.0`) to compensate for Block Blast floating the piece above your finger while dragging
  - Configurable **Drag Duration** and optional **Auto-Loop** mode
- **Optional Gemini Vision Fallback (`GeminiVisionFallback.kt`)**:
  - Paste your own Gemini API key in the app to use `gemini-2.5-flash` as a backup reader when using a custom Block Blast skin/theme. The solver itself still runs locally so move quality is mathematically optimal.

## How to Build the APK
Open `/home/antigravity/BlockBlastAssistant` in **Android Studio** (or build via Gradle):
```bash
cd BlockBlastAssistant
gradle assembleDebug
```
Output APK: `app/build/outputs/apk/debug/app-debug.apk`

## How to Use on Your Phone
1. Install the APK (`app-debug.apk`) on your Android phone (Android 7.0+ / API 24+).
2. Open **BlockBlast AI Helper**:
   - Tap **Grant** under **Display Over Other Apps** and allow it.
   - *(Optional, for Auto-Drag)* Tap **Enable** under **Accessibility (Auto-Drag)** → turn on **BlockBlast Auto-Drag**.
     - *Note on Android 13+*: If Accessibility shows "Restricted setting", open App Info → ⋮ menu → **Allow restricted settings**, then re-open Accessibility settings.
3. Tap **Start Floating Assistant** and accept the screen capture prompt.
4. Open **Block Blast** and tap **Solve** on the floating bar to see the **① → ② → ③** placement guide, or tap **Auto** to let it drag the pieces for you.
5. If a piece lands slightly too high or low during Auto-Drag, adjust **Drag Lift Offset** (typically `1.5`–`2.5` cells) in the app.

## Project Structure
- `app/src/main/java/com/blockblast/assistant/MainActivity.kt` — Permissions, calibration sliders, Gemini API key settings
- `app/src/main/java/com/blockblast/assistant/core/Models.kt` — Data models & `SharedPreferences`
- `app/src/main/java/com/blockblast/assistant/core/ScreenAnalyzer.kt` — Pure-Kotlin board & tray CV detector
- `app/src/main/java/com/blockblast/assistant/core/BlockBlastSolver.kt` — Exact 64-bit bitboard solver
- `app/src/main/java/com/blockblast/assistant/ai/GeminiVisionFallback.kt` — Optional Gemini API vision fallback
- `app/src/main/java/com/blockblast/assistant/overlay/GuideOverlayView.kt` — Transparent click-through guide overlay
- `app/src/main/java/com/blockblast/assistant/service/FloatingOverlayService.kt` — `MediaProjection` + floating control bar
- `app/src/main/java/com/blockblast/assistant/service/AutoDragAccessibilityService.kt` — `AccessibilityService` auto-drag gestures
