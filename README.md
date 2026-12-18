# HifLift

Native Android app (Kotlin + Jetpack Compose) that views, selects, and batch-converts **Sony `.HIF` (10-bit HEVC 4:2:2)** photos—like those from a Sony A7CII—into **Ultra HDR HEIC** (SDR Display-P3 base + ISO 21496-1 gain map) or **Ultra HDR JPEG** so they open natively in full HDR on Android (Galaxy S24 Ultra, Pixel, etc.) and Windows.

## Why?
Sony's `.HIF` files use **10-bit HEVC 4:2:2**, which mobile hardware decoders reject. HifLift decodes 4:2:2 10-bit in software, renders an SDR base in your chosen look (**Natural**, **Punchy**, or **Bright**), computes a single-channel HDR gain map from the HLG/PQ signal, and encodes **Ultra HDR HEIC** (4:2:0 + gain map) or **Ultra HDR JPEG** while keeping your full EXIF metadata and capture date.

## Features
- **USB-C SD card reader support** via Android Storage Access Framework (remembers your card/folder; originals are never modified).
- **Fast thumbnail grid** using embedded HEIF thumbnails, with HDR, +RAW (`.ARW`), and already-converted badges.
- **Full-screen HDR preview** with HDR vs. SDR base toggle, live SDR rendering style picker, pinch-to-zoom, quality slider, and live estimated output size.
- **Batch background conversion** powered by WorkManager with a foreground progress notification that survives screen-off.
- **New-file banner** when you open the app and new unconverted `.HIF` photos are found on your card.
- **Flexible destinations**: save to Phone Gallery (`Pictures/HifLift/{date}`) or back to a chosen folder on your SD card, with pre-flight free-space checks, skip-already-converted tracking, and optional paired `.ARW` copy.
- **Fast hardware-accelerated encoding** on Snapdragon/Android devices (`c2.qti.hevc.encoder.cq`) with 2-way batch pipelining (~4–5s per 33 MP Sony A7CII photo), plus an opt-in **10-bit HEIC (archival)** toggle in Settings.
- **Instant Share**: share converted photos directly to WhatsApp, Instagram, or any other app.

See [CHANGELOG.md](CHANGELOG.md) for release notes.

## Requirements
- Android 14+ (API 34+); Ultra HDR HEIC playback supported on Android 16+ / One UI 8+.
- JDK 17+ and Android SDK (`compileSdk 37`) to build.

## Build
```bash
./gradlew assembleDebug
```
The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.
