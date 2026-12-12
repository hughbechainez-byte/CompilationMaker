# Compilation Maker 0.17.80 Android QA

The signed release passed all unit tests and all four Android 15 emulator regression tests (`BatchScanRegressionTest`), and strictly beat every earlier release (`v0.17.50`, `v0.17.51`, `v0.17.60`, and `v0.17.70`) across every scan profile (`11,586 ms` 5-run total vs `18,519 ms` in `v0.17.70` = `-37.4%`, `22,174 ms` in `v0.17.50` = `-47.7%`, and `38,529 ms` in `v0.17.60` = `-69.9%`, with `86` total OCR inferences vs `167` / `175` / `394`). Version code `86` corresponds to commit `430d5f742e79fcbdc0540282c2cc55e115322c92` and tag `v0.17.80`. [Release workflow 48947464571](https://github.com/hughbechainez-byte/CompilationMaker/actions/runs/48947464571)

## Build, unit test, and APK verification

- Local clean build & tests (`.\gradlew.bat clean assembleDebug assembleRelease test :app:assembleReleaseAndroidTest`): **PASS** (`2m 3s`, `132` `:app` unit tests and `45` `:scanner` unit tests across debug and release variants, `0` failures, `0` skipped, including `PtsIndexTest`, `PreOcrGateTest`, and updated `RefinementScheduleTest`).
- CI workflow `Release APK on tag` (`48947464571`, pre-gate `qa/v0.17.80` run `48946692467`): **PASS** (`6m 21s` / `7m 55s`).
- Signing certificate SHA-256: `4de9e2ef90cedac53118a377c1d7ccf9462f6a1ab5ad7a54f9c9b35005e5c8d8`.
- Published APK: [CompilationMaker-v0.17.80.apk](https://github.com/hughbechainez-byte/CompilationMaker/releases/download/v0.17.80/CompilationMaker-v0.17.80.apk) (`27,218,836` bytes, asset SHA-256 `b566de1785e40ba108128a2b26c5b9c71c9a40f43f3467f2491d6abda126c0d1`, HTTP `200`).
- Local release APK build SHA-256: `0c62f794820042652cc3dce64d6bc7f0d13c165ad1425fa4919dc2e95061335f`.

## Android 15 emulator evidence (`BatchScanRegressionTest`) vs `v0.17.70` and `v0.17.50`

Executed on GitHub Actions `ubuntu-latest` Android 15 x86_64 `pixel_7` emulator with `Batch_Match.mp4` (`130s` stream copy of Video A, SHA-256 `dc6508a164983e6a30c3f0e114e54b6ffbcd4eeff65e5fabf360ec0e87848258`) and `Batch_Empty.mp4` (`65s` blank H.264 clip):

| Profile | v0.17.50 (`48465341752`) | v0.17.70 (`48936797827`) | v0.17.80 (`48947464571`) | Stage Telemetry (`48947464571`) | Transition PTS (ms) |
| --- | ---: | ---: | ---: | --- | --- |
| `FAST` (run 1) | `5,428 ms` / `40` | `4,399 ms` / `37` | `2,610 ms` / `17` | `frameFetch=1540 ocr=2804 retriever=18 skips=3` | `[30000, 75000]` |
| `FAST_REUSE` (run 1) | `3,923 ms` / `33` | `3,342 ms` / `32` | `2,147 ms` / `17` | `frameFetch=1338 ocr=2349 retriever=18 skips=3` | `[30000, 75000]` |
| `FAST_REUSE` (run 2) | `3,926 ms` / `33` | `3,286 ms` / `32` | `2,192 ms` / `17` | `frameFetch=1362 ocr=2336 retriever=18 skips=3` | `[30000, 75000]` |
| `FAST` (run 2) | `4,224 ms` / `40` | `3,512 ms` / `37` | `2,187 ms` / `17` | `frameFetch=1435 ocr=2321 retriever=18 skips=3` | `[30000, 75000]` |
| `FAST_TURBO_45` | `4,673 ms` / `29` | `3,980 ms` / `29` | `2,450 ms` / `18` | `frameFetch=1497 ocr=2964 retriever=18 skips=1` | `[30000, 75000]` |

- `BatchScanRegressionTest`: `OK (4 tests)`.
- Mixed batch completed with monotonic PiP progress `[34, 69, 81, 84, 85, 87, 88, 89, 90, 92, 93, 94, 95, 98]` and verified output `3,863,916` bytes.
- Pre-gate `qa/v0.17.80` (`48946692467`) also strictly beat `v0.17.70` across every run (`3,490 / 2,629 / 2,652 / 2,441 / 2,916 ms` = `14,128 ms`, `86` OCRs).

## Result and first unresolved causal failure

- **Result**: **PASS** (`v0.17.80` strictly beat `v0.17.70`, `v0.17.60`, `v0.17.51`, and `v0.17.50` across every run and published live).
- **First unresolved causal failure**: None on emulator QA.
- **Unmeasured**: No physical device connected locally (`adb devices` empty); full-length Video A/B `compare_media.py` run remains unmeasured.
