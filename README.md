<div align="center">

<img src="docs/assets/banner.svg" alt="Bloodframe — Minimalist Android photo and video gallery written in Blood" width="100%">

<br/>

**A stupidly fast, minimalist Android photo & video gallery built in [Blood `0.0.28`](https://blood-lang.org)**

**2.3 MB** APK (`arm64-v8a`) · **149 KB** DEX · **Vulkan 1.1** `BloodView` · Zero AndroidX · Zero Compose · Zero Kotlin stdlib · Zero `INTERNET` permission

<p>
  <img src="https://img.shields.io/badge/Blood-0.0.28-E53935?style=flat-square" alt="Blood 0.0.28">
  <img src="https://img.shields.io/badge/Android-API_28%2B_%C2%B7_arm64--v8a-111111?style=flat-square" alt="Android API 28+ arm64-v8a">
  <img src="https://img.shields.io/badge/Vulkan-1.1-E53935?style=flat-square" alt="Vulkan 1.1">
  <img src="https://img.shields.io/badge/APK-2.3_MB-111111?style=flat-square" alt="2.3 MB APK">
  <img src="https://img.shields.io/badge/network-zero_.Net_cap-111111?style=flat-square" alt="Zero network capability">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue?style=flat-square" alt="MIT License"></a>
</p>

<p>
  <a href="#footprint"><b>Footprint</b></a> ·
  <a href="#features"><b>Features</b></a> ·
  <a href="#architecture"><b>Architecture</b></a> ·
  <a href="#build--test"><b>Build &amp; Test</b></a> ·
  <a href="#privacy"><b>Privacy</b></a> ·
  <a href="#license"><b>License</b></a>
</p>

</div>

---

> **Early software.** Bloodframe targets `arm64-v8a` Android 9+ devices with Vulkan 1.1 (`minSdk 28`, `targetSdk 35`) and is built with Blood `0.0.28`, which is still pre-alpha. Expect rough edges and keep backups of photos you cannot lose.

Bloodframe renders its entire UI, manages its LRU texture pool, decodes images, and runs its photo editor natively in **Blood** via [`ui.android`](https://github.com/anomalyco/blood/tree/v0.0.28/pkg/ui/android) and [`pkg/image`](https://github.com/anomalyco/blood/tree/v0.0.28/pkg/image). A thin pure-SDK Java shell handles `MediaStore` queries, runtime permissions, system Trash/Delete prompts, sharing, and hardware video playback.

## Footprint

Measured from `bash scripts/build-apk.sh` (`blood 0.0.28`, NDK `29.0.14206865`, `build-tools 36.0.0`):

| Metric | Value |
|---|---|
| APK (`build/bloodframe-debug.apk`) | **2.3 MB** (`2,380,377` bytes, signed debug) |
| Native library (`libbloodframe.so`, stripped) | **2.2 MB** (`2,289,568` bytes, 16 KiB `PT_LOAD` aligned) |
| Dalvik bytecode (`classes.dex`) | **149 KB** (`152,824` bytes) |
| Third-party JARs / AARs | **0** (no AndroidX, Compose, Material, or Kotlin stdlib) |
| Blood code (`core/src` + `android_app/src`) | **3,181** lines (+ **445** lines of unit & headless UI tests) |
| Pure-SDK Java bridge (`MainActivity.java`) | **812** lines |
| C23 JNI command bridge (`gallery_bridge.c`) | **117** lines |
| Blood package capabilities | `caps: []` (no `.Net`, `.Fs`, `.Env`, or `.Process`) |
| Android `INTERNET` permission | **None** |
| Core tests (`blood test core`) | **15 / 15** passing |

## Features

- **Virtualized OLED grid:** 3× or 4× responsive layout with a 10-row overscan window and hysteresis so scroll frames stay paint-only without rebuilding the UI tree. Tabs for `Todas`, `Fotos`, `Videos`, `Álbumes`, and `Papelera`, plus sorting (`Recientes`, `Antiguas`, `Nombre`, `Tamaño`).
- **Fast thumbnail pipeline:** off-thread thumbnail loading with bounded in-flight requests, `pkg/image` decoding/cropping, incremental per-slot Vulkan uploads (`slot_gen`), and a 44 MiB LRU texture pool inside a 48 MiB GPU budget that reloads evicted items automatically.
- **Multi-select & native Trash:** contextual floating action bar for sharing, moving to Trash, restoring, or permanent deletion with confirmation dialogs. Uses `MediaStore.createTrashRequest` and `createDeleteRequest` on Android 11+ with `Images`/`Video` collection URIs.
- **Full-screen photo & video viewer:** pinch-to-zoom (`1×–5×`) with bounded pan, previous/next navigation, metadata drawer, and hardware video playback on a `SurfaceView` behind `BloodView.SurfaceMode.TRANSLUCENT`.
- **Pure-Blood photo editor:** live proxy preview with color grading (`Brillo`, `Contraste`, `Saturación`, `Calidez`), ±90° rotation, H/V flip, centered aspect-ratio crops (`Libre`, `1:1`, `4:3`, `16:9`, `3:4`), quick filters (`Original`, `B&N`, `Vívido`, `Sepia`, `Contraste`), and atomic JPEG export (`q=92`) to `Pictures/Bloodframe`.

## Architecture

Bloodframe splits cleanly into pure-Blood domain/UI logic, a thin native bridge, and the vendored upstream `ui.android` Vulkan host:

| Directory | Contents |
|---|---|
| [`core/`](core/) | `bloodframe_core` (`caps: []`) — models, compact little-endian binary wire protocol, LRU `TexturePool`, `pkg/image` editor, state machine, OLED screens (`ui_grid`, `ui_viewer`, `ui_editor`, `ui_app`), and unit/headless UI tests. |
| [`android_app/`](android_app/) | `bloodframe_android` cdylib — `JNI_OnLoad` & `blood_android_*` entrypoints ([`src/main.blood`](android_app/src/main.blood)), thread-safe C23 JNI command bridge ([`gallery_bridge.c`](android_app/android/host/gallery_bridge.c)), and the synced Blood `v0.0.28` Vulkan host with incremental per-slot texture uploads. |
| [`android/`](android/) | `AndroidManifest.xml`, pure-black edge-to-edge theme, vector launcher icon, [`MainActivity.java`](android/java/com/bloodframe/gallery/MainActivity.java), and upstream `BloodView` / `BloodEditor` / `BloodAccessibility`. |
| [`scripts/`](scripts/) | Zero-Gradle APK build script ([`build-apk.sh`](scripts/build-apk.sh)) and upstream host sync script ([`sync-blood-android-host.sh`](scripts/sync-blood-android-host.sh)). |

All upstream `anomalyco/blood` host headers/sources and precompiled SPIR-V shader headers are marked `linguist-vendored` in [`.gitattributes`](.gitattributes).

## Build & Test

Requires [Blood `0.0.28`](https://github.com/anomalyco/blood/releases/tag/v0.0.28), Android SDK `platforms/android-36`, `build-tools/36.0.0`, NDK `29.0.14206865`, JDK 11+, and `zip`.

```sh
# Type-check workspace and run pure-Blood core tests (protocol, LRU cache, editor, state, headless UI)
blood check
blood test core

# Build, 16 KiB-align, and sign build/bloodframe-debug.apk (arm64-v8a)
bash scripts/build-apk.sh

# Install on a connected arm64-v8a Android 9+ device with Vulkan 1.1
adb install -r build/bloodframe-debug.apk
```

To re-sync the upstream `ui.android` host files from `anomalyco/blood` (`v0.0.28`):

```sh
bash scripts/sync-blood-android-host.sh
```

*(Note: re-syncing overwrites `image_store.h` and `vulkan_android.c`, so keep the incremental per-slot `slot_gen` patch when upgrading Blood versions.)*

## Privacy

Bloodframe runs 100% locally on your device. There is no account, no cloud sync, no analytics, no telemetry, and no `INTERNET` permission. Both Blood manifests declare `caps: []`.

## License

Bloodframe is open source under the [MIT License](LICENSE).

## Notices

The Android Vulkan host (`android_app/android/host/*` excluding `gallery_bridge.c`, `android_app/ui_*.h`, `android_app/mac/`, `android_app/android/AndroidApp.h`, and `android/java/org/bloodlang/ui/*`) is vendored from [`anomalyco/blood`](https://github.com/anomalyco/blood) (`v0.0.28`), MIT licensed. Bloodframe is an independent project and is not affiliated with Anomaly.
