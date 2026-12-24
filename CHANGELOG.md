# Changelog

All notable changes to **HifLift** are documented in this file.

## [0.6.0] - 2026-12-24

### Changed
- **Ultra HDR HEIC is the default again**, with the same encoder and file layout as 0.3.0: hardware HEVC, 8-bit 4:2:0 tiles and a quarter-size brightness gain map. If 0.5 switched you to Maximum quality, this version switches you back once. Maximum quality is still in the list.
- **HEIC files match the size of the camera's file.** The photo is encoded once, a few tiles are tried at other quality settings when the size is off, and the best quality that fits is used. Turn it off to set the quality yourself.

### Fixed
- Bright, saturated colours no longer turn grey or white in HEICs. They used to be faded towards white in the SDR image, which a brightness gain map cannot undo. They are now stored darker at full colour, and the gain map lifts them back. They keep their colour on SDR screens too.

### Measured
- Two Sony ILCE-7CM2 photos, using this app's code with x265 in place of the phone's encoder. Mean colour error (delta E ITP) against the camera file: 1.7 for a room with a bright window (5.2 MB, original 5.7 MB) and 3.2 for an ISO 3200 night shot (10.3 MB, original 10.8 MB). The old rendering at about the same size gave 2.3 and 3.2. In the brightest 1% of the night shot the error fell from 33 to 12. Not measured on a phone.

## [0.5.1] - 2026-12-24

### Fixed
- Star ratings set on the camera were not read, so the Rated filter and the stars on the grid stayed empty. Sony bodies store the rating in XMP; the app only looked in EXIF. Photo details are read again once after updating.

### Measured
- Maximum quality on three Sony ILCE-7CM2 HIFs (4:2:2 10-bit HLG, two scenes), decoded with Google's libultrahdr: mean colour error 0.9 on a dim room with a bright window (20 MB, two near-identical frames) and 1.8 on an ISO 3200 night shot (31 MB). Still not measured on a phone.

## [0.5.0] - 2026-12-24

### Added
- **Maximum quality**, a new output format and the new default. It writes an Ultra HDR JPEG with full colour resolution (4:4:4) and a full-size, full-colour gain map. Installing this version switches to it once; pick another format in Settings if you prefer.
  - Bright colours keep their saturation in HDR. Every earlier format stores only brightness in the gain map, which leaves bright, saturated colours washed out.
  - The gain map is computed from the SDR image as it decodes after compression, so in HDR it also corrects rounding and compression errors.
  - The encoder is part of the app, because Android's own JPEG writer always halves the colour resolution.
- Measured on 8 HDR photos from the OpenEXR sample set, converted to 10-bit 4:2:2 HLG and decoded with Google's libultrahdr: mean colour error 1.5 (range 0.7 to 2.4, delta E ITP, where about 1 is just visible) at 13.4 bits per pixel. A stand-in for the 0.4.0 HEIC, encoded with x265, measured 13.1. Not yet measured on Sony files or on a phone.
- "Full-colour HDR" switch, for gallery apps that only understand brightness gain maps.
- The preview notes when a HIF was shot in SDR, where any HDR is simulated.

### Fixed
- JPEGs lost all EXIF when it was larger than 64 KB. Now only maker notes and the embedded thumbnail are left out.
- The 10-bit setting did not say that it needs the Natural look.

## [0.4.0] - 2026-12-24

### Fixed
- **Colours in hardware-encoded HEICs were too saturated.** Rendered pixels were read with `Bitmap.getPixels`, which converts to sRGB, and then tagged as Display-P3. Files now match the preview. HEICs converted with 0.3.0 keep the shift until you convert them again.
- Starting a conversion while a batch was running cancelled that batch. New work now queues behind it.
- "Replace in Gallery" deleted the old copy before the new one was saved. The old copy now goes only after the new file is complete.
- "Skip already converted files" had no effect. It is replaced by a choice of Ask, Skip, Replace or Keep both.
- The HDR filter only counted photos you had already scrolled past. Headers are now read in the background for the whole card.
- Cancelling could count photos as failed and carry on with a slow software encode. It now stops.
- The grid jumped back to the top after closing a preview, zoomed photos could be dragged off screen, and template fields dropped letters while typing.
- A finished batch was announced again on every launch.
- Gain-map values along the edge were too low for photos with an odd width or height.
- The free-space check counted photos that were going to be skipped.

### Faster
- Tone mapping and tile preparation take 1.6 to 3.2 times less time per 33 MP frame (desktop JVM, 2 cores, median of 7 runs, synthetic images). Output is within one 8-bit step of 0.3.0. Not yet timed on a phone.
- Pixel buffers live outside the Java heap and are reused between photos. One HDR photo used to put about 390 MB on a heap that is usually capped at 512 MB, with two photos in flight.
- Changing the look, the HDR boost or the quality in the preview no longer decodes the file again.
- Thumbnail and metadata come from one read of the file and are cached on disk.
- Saving to an SD card lists each folder once per batch, where it used to query every existing file for every photo.
- The gain map is encoded alongside the base image, and card folders are scanned in parallel.
- Release builds are minified. Install these for smoother scrolling.

### Added
- Swipe between photos, live look thumbnails and a before/after divider in the preview.
- Day groups with select-all, drag to select, pinch to change columns, sorting, and filters for star rating and RAW pairs.
- Output sizes: Full, 4K and Share (2048 px).
- Time remaining, size saved, reasons for failures and Retry.
- Interrupted batches resume where they stopped.
- `{time}`, `{year}` and `{month}` in folder and file name templates.

### Changed
- New neutral grey theme with amber reserved for HDR. Wallpaper colours are available in Settings.
- Batch controls moved from cards above the grid to a bar at the bottom.
- `{seq}` now counts in shooting order.
- One photo is converted at a time on phones with less than 8 GB of memory, or while the phone is very hot.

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
