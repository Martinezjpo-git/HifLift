# Changelog

All notable changes to **HifLift** are documented in this file.

## [0.3.0] - 2026-12-18

### Added
- **Hardware-accelerated Ultra HDR HEIC**: Encodes both the full-resolution 8-bit Display-P3 SDR base and the quarter-resolution HDR gain map on Snapdragon hardware (`c2.qti.hevc.encoder.cq`) and writes spec-compliant ISO/IEC 21496-1 (`tmap` + `altr`) + Apple/Samsung `auxC` gainmap metadata—cutting 33 MP Ultra HDR HEIC conversion from ~32 s down to **5.6 s** while verified `hasGainmap = true` by Android's native `ImageDecoder`.
- **8-core parallel tile prep**: Replaced single-threaded `DirectIntBuffer` loops with bulk `IntArray` copies and parallel multi-core `512×512` tile preparation—cutting 33 MP SDR HEIC conversion from 5.0 s down to **2.08 s** (15× faster than v0.1.0).
- **3-stage batch pipeline**: Separates USB SD card read-ahead (`Dispatchers.IO`) from 2 concurrent decode/tone-map/hardware-encode workers for sustained high throughput across batches of hundreds of photos.

## [0.2.2] - 2026-12-18

### Added
- **HDR Boost for SDR 10-bit Sony HIFs**: Computes a smooth highlight HDR gain map (`1.8×–2.5×` headroom) so bright highlights glow natively on your S24 Ultra's OLED screen in **HifLift Preview** (`COLOR_MODE_HDR`) and in **Samsung Gallery Super HDR** (while keeping full 33 MP zoom-in compatibility). Toggleable in Preview and Settings.
- **High-res 10× zoom in Preview**: Upgraded preview decode from 2048 px to **4096 px** and pinch/double-tap zoom from 4× up to **10×** (double-tap cycles `1× → 3× → 6× → 1×`) so you can inspect original HIF detail before converting.
- **Already-converted dialog (single & batch)**: Re-converting an already-converted photo now asks whether to **Replace in Gallery** (deletes the previous converted copy first so there are no duplicates), **Keep both**, or **Cancel**; batches with already-converted items offer **Skip N**, **Replace all**, or **Cancel**.

## [0.2.1] - 2026-12-18

### Added
- **SDR tone mapping & Vivid preset**: **Punchy**, **Vivid**, and **Bright** looks now apply an S-curve contrast (deeper darks, brighter highlights with smooth shoulder roll-off) and hue-preserving colour pop to SDR 4:2:0 HEIC conversions as well as HDR bases—while keeping hardware-accelerated encoding speed.
- **Before / After toggle for SDR preview**: Tap the top-right chip in the Preview screen to compare **Original** vs. your chosen **Punchy / Vivid / Bright** look in real time.

## [0.2.0] - 2026-12-18

### Added
- **Hardware-accelerated HEIC encoder (`HardwareHeicEncoder`)**: Uses Android `MediaCodec` (Qualcomm `c2.qti.hevc.encoder.cq` on Galaxy S24 Ultra) to encode 512×512 HEIF grid tiles in hardware with full EXIF and `nclx` colour metadata, cutting 33 MP conversion time from ~32 s to ~5 s per photo.
- **2-way pipelined batch conversion**: Overlaps reading/decoding the next photo with hardware encoding and saving the current one in `BatchConvertWorker` for faster conversion of large SD card batches.
- **10-bit HEIC (archival) toggle in Settings**: Defaults to Samsung-Gallery-compatible 8-bit HEVC (`Main` profile, NV12) so full-resolution pinch-to-zoom works smoothly in Samsung Gallery, with an opt-in 10-bit HEVC (`Main10`, P010) mode for Google Photos and Windows archival use.

### Changed
- Raised default HEIC quality from **90%** to **95%** (~4.1 MB for a 33 MP Sony A7CII photo vs ~15 MB JPEG) to preserve fine micro-detail.

### Fixed
- **Sony A7CII `.HIF`/`.heif` decoding (`Unsupported matrix coefficients Bt470Bg`)**: Added in-memory `HeifFile.normalizeMatrixForDecoder()` to map Sony's `matrix_coefficients = 5` (`BT.470BG`) to the mathematically identical `6` (`BT.601`) in both the HEIF `colr/nclx` box and the HEVC SPS VUI bitstream without modifying original files.
- **Samsung Gallery zoom-in black screen**: Fixed `HeifGridWriter` to copy the exact 12-byte `profile_tier_level` from the hardware encoder's SPS into `hvcC`, mark grid tile items as hidden (`infe` `flags = 1`) per ISO/IEC 23008-12, and default to 8-bit `Main` profile HEIC to avoid a bug in Samsung Gallery's `SimbaDecoderHeif`/`maruchi` 10-bit tile region decoder.
- **Buffer rewind in `HdrRenderer`**: Rewound `srcBuf` after `copyPixelsToBuffer` before creating pixel views.

## [0.1.0] - 2026-12-17

### Added
- Initial native Android app (Kotlin + Jetpack Compose, Material 3 dynamic colour, minSdk 34 / targetSdk 36).
- Lazy HEIF/EXIF parser (`Heif.kt`, `Exif.kt`) for fast embedded thumbnail loading, HLG/PQ HDR detection, and byte-for-byte EXIF preservation.
- HDR tone-mapping and single-channel gain map renderer (`HdrRenderer.kt`, `ColorMath.kt`) with **Natural**, **Punchy**, and **Bright** SDR rendering styles.
- Output formats: **Ultra HDR HEIC** (default), **Ultra HDR JPEG**, and **SDR HEIC**.
- USB-C SD card reader support via Storage Access Framework (remembers source/output folders, pairs `.ARW` + `.HIF`, never modifies originals).
- Full-screen HDR preview (`COLOR_MODE_HDR`) with HDR vs. SDR base toggle, pinch-to-zoom, quality slider, and live estimated output size.
- Background batch conversion via WorkManager with foreground progress notification, free-space pre-flight check, skip-already-converted tracking, new-file suggestion banner, naming/folder templates, and direct Share/Gallery actions.
