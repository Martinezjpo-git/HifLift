# HifLift

Native Android app (Kotlin + Jetpack Compose) that views, selects, and batch-converts **Sony `.HIF` (10-bit HEVC 4:2:2)** photos—like those from a Sony A7CII—into **Ultra HDR HEIC** (SDR Display-P3 base + ISO 21496-1 gain map) or **Ultra HDR JPEG** so they open natively in full HDR on Android (Galaxy S24 Ultra, Pixel, etc.) and Windows.

## Why?
Sony's `.HIF` files use **10-bit HEVC 4:2:2**, which mobile hardware decoders reject. HifLift decodes 4:2:2 10-bit in software, renders an SDR base in your chosen look (**Natural**, **Punchy**, or **Bright**), computes a single-channel HDR gain map from the HLG/PQ signal, and encodes **Ultra HDR HEIC** (4:2:0 + gain map) or **Ultra HDR JPEG** while keeping your full EXIF metadata and capture date.

## Features
- Reads a **USB-C SD card reader** or a phone folder through Android's Storage Access Framework, and remembers it. Originals are never modified.
- **Grid grouped by day** with thumbnails cached on disk. Filter by new, HDR, camera star rating, paired RAW or last shoot, and sort by date, name or size. Long-press and drag to select a range, or pinch to change the number of columns.
- **Full-screen HDR preview** you can swipe through. Each look is shown on the photo itself, a draggable divider compares the result with the camera's SDR image, and the Convert button shows the estimated file size. Zoom goes to 10x.
- **Background batches** that keep running with the screen off. New batches join the queue, progress shows the time left, and failed photos can be retried with the reason shown.
- **Ultra HDR HEIC at the camera's file size**: the app picks the best quality that keeps each photo about as large as the original HIF, or you set the quality yourself.
- **Other formats**: Maximum quality (a JPEG with full colour resolution and a full-size, full-colour HDR map, three to four times the size of the HIF), Ultra HDR JPEG and SDR HEIC. All at full size, 4K or 2048 px, saved to the gallery or a folder on the card. Folder and file names use templates, and the paired `.ARW` can be copied too.
- **Hardware HEVC encoding** (`c2.qti.hevc.encoder.cq` on Snapdragon), with an optional 10-bit HEIC mode for archiving SDR photos.

See [CHANGELOG.md](CHANGELOG.md) for release notes.

## Requirements
- Android 14+ (API 34+). Ultra HDR HEIC playback needs Android 16+ / One UI 8+.
- JDK 17+ and Android SDK (`compileSdk 37`) to build.

## Build
```bash
./gradlew assembleRelease
```
The APK is written to `app/build/outputs/apk/release/app-release.apk`. It is signed with the debug key, so it installs over an earlier debug build from the same computer. Use the release build day to day: Compose scrolls noticeably slower in debug builds.

## Tests
```bash
./gradlew testDebugUnitTest          # rendering, file format, history and naming, on the computer
./gradlew connectedDebugAndroidTest  # real encoder and colour checks, on a connected phone
```

## Shooting for HDR
A Sony HIF only contains real HDR when **HLG Still Image** is on. Sony's help guide says the camera turns that setting off when File Format is RAW or RAW & HEIF, so shoot HEIF on its own, with the JPEG/HEIF Switch on HEIF(4:2:2). For other HIFs the app can simulate HDR with HDR boost.

## Where things are
- `engine/`: decoding, tone mapping, gain maps and HEIC writing. `SizeMatch.kt` picks the quality for a given file size, `ToneKernel.kt` holds the per-pixel maths, `PixelBuffers.kt` the memory pool and `MaxQualityJpeg.kt` the Maximum quality encoder.
- `data/`: card scanning, thumbnail and metadata cache, settings, conversion history and saving.
- `work/`: the background batch worker and its on-disk queue.
- `ui/`: Compose screens.
