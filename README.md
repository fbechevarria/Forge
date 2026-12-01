# Forge — FlashForge Creator 5 Companion & Mobile Slicer

**Forge** is a native Android companion app and on-device multi-toolhead (`T0`–`T3`) mobile slicer built specifically for the **FlashForge Creator 5** (`256 × 256 × 256 mm`, 4 docked toolheads) operating in **LAN-only mode** — no cloud account required.

Browse models on Printables or MakerWorld, inspect and color-assign multi-part `.3mf` / `.stl` models in 3D, slice directly on your phone with bundled native **CuraEngine (`arm64-v8a`)**, preview layers, and send prints straight to your Creator 5 over local Wi-Fi.

---

## Key Features

### Printer Dashboard (LAN-Only)
- **Auto-Discovery & Self-Healing Reconnect:** Discovers your Creator 5 over UDP (`:48899` / `:19000`) and automatically re-resolves the printer's IP by serial number if DHCP changes it.
- **Live Monitoring & Controls:** Real-time status, progress, layer readout, `Pause` / `Resume` / `Cancel`, `Clear Platform` (plus automatic platform clear on print completion), and chamber light control.
- **Live Camera Stream:** Embedded MJPEG camera feed (`:8080/?action=stream`) with automatic chamber light pairing.
- **4-Toolhead Rack (`T0`–`T3`):** Displays live nozzle temperatures, loaded material types, and exact filament hex colors directly from the printer.
- **Temperature & Speed Controls:** Quick preheat presets (`PLA 210°`, `PETG 240°`, `Cooldown`) and live print speed adjustment.
- **On-Printer Files:** Browse G-code files stored on the Creator 5 with thumbnails (`/gcodeThumb`) and start prints remotely.

### Built-In Model Browser
- Persistent in-app browser for **Printables** and **MakerWorld** (stays loaded across tab switches).
- Automatic download handling for `.3mf`, `.stl`, and `.zip` archives with one-tap handoff straight into the 3D Slicer.

### On-Device Multi-Toolhead 3D Slicer
- **Native CuraEngine (`4.13.1`, `arm64-v8a`):** Slices directly on the phone using verified Creator 5 machine and 4-extruder (`T0`–`T3`) profiles — zero cloud servers.
- **Streaming `.3mf` & `.stl` Importer:** Supports multi-part assemblies, `.3mf` component transforms, and Bambu/Orca/standard color metadata with low memory footprint.
- **Interactive OpenGL ES 2.0 3D Build Plate:** Full 360° orbit, 3-point lighting, live toolhead-color rendering matching the Creator 5's loaded spools, and Orient / Scale / Move controls.
- **3D Sliced Layer Preview:** Inspect toolpaths layer-by-layer with `-1` / `+1` steppers, Z-height readout, glowing active layer highlight, and per-toolhead colors.
- **Flexible Slicing Options:** Quality presets, infill %, support modes (`Off` / `On Buildplate` / `Everywhere`), build-plate adhesion, Orca/Flash Studio-compatible G-code color metadata, and `Print` or `Save G-code` to phone.

---

## Project Layout

```text
android/                       # Native Android app (Kotlin, Jetpack Compose, Material 3, OpenGL ES 2.0)
  app/src/main/
    java/com/forge/creator5/
      lan/                     # UDP discovery, HTTP/1.1 :8898 client, Creator 5 data models
      slicer/                  # Streaming .3mf/.stl importer, CuraEngine runner, G-code preview parser
      ui/                      # Printer dashboard, MJPEG camera, Model browser, 3D build plate & Slicer UI
    assets/cura/               # Creator 5 machine & 4-extruder definitions + Cura base definitions
    jniLibs/arm64-v8a/         # Cross-compiled native libcuraengine.so
native/curaengine-android/     # Android NDK cross-compilation scripts for CuraEngine
tools/
  phase0/                      # Python LAN probe CLI, G-code analyzer, and sanitized API schema sample
  build_apk.sh                 # Run unit tests, build debug APK, and deploy via ADB
  build_release_aab.sh         # Run unit tests and build signed Play Store .aab
```

---

## Building from Source

1. Open the `android/` directory in **Android Studio** (JDK 17, Android SDK 36, `minSdk 26`), or use the CLI scripts in `tools/`.
2. Connect your Android device to the same Wi-Fi LAN as your FlashForge Creator 5.
3. For signed release builds, create `android/keystore.properties` (git-ignored) pointing to your keystore, then run `./gradlew assembleRelease` or `./gradlew bundleRelease`.

## Requirements
- **Android 8.0+ (API 26)** on an `arm64-v8a` device
- **FlashForge Creator 5** with **LAN-only mode** enabled on the same local network
