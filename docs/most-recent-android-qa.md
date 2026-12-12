# Compilation Maker 0.17.70 Android QA

The signed release passed all unit tests and all four Android 15 emulator regression tests (`BatchScanRegressionTest`), repaired the `v0.17.60` refinement OCR regression, and strictly beat every `v0.17.50` and `v0.17.51` scan timing across all profiles (`-16.5%` total scan time vs `v0.17.50`, `-16.9%` vs `v0.17.51`, `-51.9%` vs `v0.17.60`) while adding multi-clip hybrid concat. Version code `85` corresponds to commit `2ca8cef178d269fa1ec3920531754e14bcdc4b85` and tag `v0.17.70`. [Release workflow 48936797827](https://github.com/hughbechainez-byte/CompilationMaker/actions/runs/48936797827)

## Build, unit test, and APK verification

- Local clean build & tests (`.\gradlew.bat clean assembleDebug assembleRelease test :app:assembleReleaseAndroidTest`): **PASS** (`1m 10s`, `132` `:app` unit tests and `36` `:scanner` unit tests across debug and release variants, `0` failures, `0` skipped, including `HybridConcatPlanTest`, `ExactFrameRouteTest`, and updated `RefinementScheduleTest`).
- CI workflow `Release APK on tag` (`48936797827`, rerun after transient Maven 429; pre-gate `qa/v0.17.70` run `48936014766`): **PASS** (`6m 50s` / `7m 55s`).
- Signing certificate SHA-256: `4de9e2ef90cedac53118a377c1d7ccf9462f6a1ab5ad7a54f9c9b35005e5c8d8`.
- Published APK: [CompilationMaker-v0.17.70.apk](https://github.com/hughbechainez-byte/CompilationMaker/releases/download/v0.17.70/CompilationMaker-v0.17.70.apk) (`27,208,573` bytes, asset SHA-256 `9106640787bcee94faa332a444df9eef335ec8d28dbe0105c7e1710202732d5e`, HTTP `200`).
- Local release APK build SHA-256: `cb8a2b23ebcc6b003187686555cea851e601056386e0acd677c25661d0a78a1e`.

## Android 15 emulator evidence (`BatchScanRegressionTest`) vs `v0.17.50` / `v0.17.51`

Executed on GitHub Actions `ubuntu-latest` Android 15 x86_64 `pixel_7` emulator with `Batch_Match.mp4` (`130s` stream copy of Video A, SHA-256 `dc6508a164983e6a30c3f0e114e54b6ffbcd4eeff65e5fabf360ec0e87848258`) and `Batch_Empty.mp4` (`65s` blank H.264 clip):

| Profile | v0.17.50 (`48465341752`) | v0.17.51 (`48880144619`) | v0.17.70 (`48936797827`) | Stage Telemetry (`48936797827`) | Transition PTS (ms) |
| --- | ---: | ---: | ---: | --- | --- |
| `FAST` (run 1) | `5,428 ms` / `40` | `5,441 ms` / `40` | `4,399 ms` / `37` | `frameFetchWorkMs=2295 ocrWorkMs=4844 retriever=26` | `[30000, 75000]` |
| `FAST_REUSE` (run 1) | `3,923 ms` / `33` | `3,890 ms` / `33` | `3,342 ms` / `32` (`reused=1`) | `frameFetchWorkMs=1960 ocrWorkMs=3920 retriever=24 skip=1` | `[30000, 75000]` |
| `FAST_REUSE` (run 2) | `3,926 ms` / `33` | `3,978 ms` / `33` | `3,286 ms` / `32` (`reused=1`) | `frameFetchWorkMs=1912 ocrWorkMs=3962 retriever=24 skip=1` | `[30000, 75000]` |
| `FAST` (run 2) | `4,224 ms` / `40` | `4,599 ms` / `40` | `3,512 ms` / `37` | `frameFetchWorkMs=2028 ocrWorkMs=4079 retriever=26` | `[30000, 75000]` |
| `FAST_TURBO_45` | `4,673 ms` / `29` | `4,376 ms` / `29` | `3,980 ms` / `29` | `frameFetchWorkMs=2078 ocrWorkMs=5377 retriever=22` | `[30000, 75000]` |

- `BatchScanRegressionTest`: `OK (4 tests)`.
- Mixed batch completed with monotonic PiP progress `[67, 81, 84, 85, 87, 88, 89, 90, 91, 92, 93, 94, 95, 97]` and verified output `3,863,916` bytes.
- Total 5-profile scan duration improved from `22,174 ms` (`v0.17.50`) / `22,284 ms` (`v0.17.51`) / `38,529 ms` (`v0.17.60`) to `18,519 ms` (`v0.17.70`), while `ocrWorkMs` (`3,920–5,377 ms`) now exceeds `frameFetchWorkMs` (`1,912–2,295 ms`), pointing `v0.17.80` directly to `Section 5.6A Option (b)` (flat-ROI `binarize()` skip).

## Result and first unresolved causal failure

- **Result**: **PASS** (`v0.17.70` strictly beat `v0.17.50` and `v0.17.51` across all 5 runs and published cleanly).
- **First unresolved causal failure**: None blocking publication; remaining hot spot is `ocrWorkMs` (`3,920–5,377 ms`) running second `binarize()` OCR passes on blank/flat ROIs (`NO_TEXT` aggressive retries), targeted by `v0.17.80` (`Section 5.6 + 5.6A Option (b)`).
- **Unmeasured**: No physical device connected locally (`adb devices` empty); full-length Video A/B `compare_media.py` run remains unmeasured.
