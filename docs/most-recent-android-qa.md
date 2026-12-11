# Compilation Maker 0.17.51 Android QA

The signed release passed the unit-test suites and all four Android 15 emulator regression tests (`BatchScanRegressionTest`). Version code `83` corresponds to commit `ba1b05e47b0b99904ece67cf8ac7a9d952a6f729` and tag `v0.17.51`. [Release workflow 48880144619](https://github.com/hughbechainez-byte/CompilationMaker/actions/runs/48880144619)

## Build, unit test, and APK verification

- Local clean build & tests (`.\gradlew.bat clean assembleDebug assembleRelease test :app:assembleReleaseAndroidTest`): **PASS** (`2m 32s`, `126` `:app` unit tests and `27` `:scanner` unit tests across debug and release variants, `0` failures, `0` skipped, including `RoiRotationTest`, `PlaneOffsetTest`, `ForwardReuseTest`, `PtsMatchTest`, and `PixelIdentityTest`).
- CI workflow `Release APK on tag` (`48880144619`): **PASS** (`8m 18s`).
- Signing certificate SHA-256: `4de9e2ef90cedac53118a377c1d7ccf9462f6a1ab5ad7a54f9c9b35005e5c8d8`.
- Published APK: [CompilationMaker-v0.17.51.apk](https://github.com/hughbechainez-byte/CompilationMaker/releases/download/v0.17.51/CompilationMaker-v0.17.51.apk) (`27,189,695` bytes, asset SHA-256 `6ba5cbece56b5355320aecbc096115339323ee3b5984f8b995badda4ebfe8e6f`).
- Local release APK build SHA-256: `939557B735D46E4378015F2D74457E5033F4CF197AB54E38449788B06B65373D` (`27,189,697` bytes).

## Android 15 emulator evidence (`BatchScanRegressionTest`)

Executed on GitHub Actions `ubuntu-latest` Android 15 x86_64 `pixel_7` emulator with `Batch_Match.mp4` (first `130s` stream copy of Video A, SHA-256 `dc6508a164983e6a30c3f0e114e54b6ffbcd4eeff65e5fabf360ec0e87848258`) and `Batch_Empty.mp4` (`65s` blank H.264 clip):

| Profile | Elapsed time | OCR calls | Reused crops | Transition PTS (ms) |
| --- | ---: | ---: | ---: | --- |
| `FAST` (run 1) | `5,441 ms` | `40` | `0` | `[30000, 75000]` |
| `FAST_REUSE` (run 1) | `3,890 ms` | `33` | `2` | `[30000, 75000]` |
| `FAST_REUSE` (run 2) | `3,978 ms` | `33` | `2` | `[30000, 75000]` |
| `FAST` (run 2) | `4,599 ms` | `40` | `0` | `[30000, 75000]` |
| `FAST_TURBO_45` | `4,376 ms` | `29` | `1` | `[30000, 75000]` |

- `BatchScanRegressionTest`: `OK (4 tests)`.
- Mixed batch completed with monotonic PiP progress `[34, 69, 71, 81, 84, 85, 87, 88, 89, 90, 91, 92, 93, 95, 96, 97]` and verified output `3,863,916` bytes.

## Result and remaining unmeasured scope

- **Result**: **PASS** for local builds, unit tests, signing verification, and CI Android 15 batch/PiP/short-fixture QA.
- **Unmeasured / next gap**: No physical Android device was attached locally (`adb devices` empty). Full-length Video A/B `compare_media.py` comparison and `PersistentCodecSampler` on-device wall-clock telemetry with `indexedRefinement` enabled remain unmeasured in CI (because `FAST`, `FAST_REUSE`, and `FAST_TURBO_45` still leave `indexedRefinement = false` by default until `v0.17.60`).
