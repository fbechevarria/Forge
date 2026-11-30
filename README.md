# Forge — FlashForge Creator 5 Android Companion & Mobile Slicer

Native Android companion app and on-device multi-toolhead (`T0`–`T3`) mobile slicer for the **FlashForge Creator 5** in **LAN-only mode**.

## Project Layout

- `tools/phase0/` — Zero-dependency Python LAN probe CLI (`ff_lan_probe.py`) & Flash Studio G-code analyzer (`gcode_analyzer.py`), plus captured Creator 5 API schemas (`creator5_detail_sample.json`).
- `android/` — Phase 1 Android Companion MVP (Kotlin, Jetpack Compose, Material 3, OkHttp, Kotlinx Serialization).
  - `lan/FlashForgeDiscovery.kt` — UDP `:48899` auto-discovery extracting IP, model, and serial number.
  - `lan/FlashForgeLanClient.kt` — HTTP/1.1 `:8898` client (`/detail`, `/product`, `/gcodeList`, `/uploadGcode` with streaming progress).
  - `ui/PrinterDashboardScreen.kt` — Live status, 4-Toolhead Rack (`T0`–`T3` with real loaded filament colors/temps), LAN upload, and on-printer file browser.

## Building the Android App

Open `/home/fernando/Music/Forge/android` in **Android Studio** (JDK 17, Android SDK 35) and run on an Android device connected to the same Wi-Fi LAN as your Creator 5.

## Next Phase (Phase 2)
- Cross-compile **CuraEngine** for `arm64-v8a` via Android NDK (Dockerized build).
- Extract authentic Creator 5 Start/End/Toolchange G-code from a Flash Studio Desktop `.gcode.3mf` export to author `creator5.def.json` + `creator5_extruder_0..3.def.json`.

