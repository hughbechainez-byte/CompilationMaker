# Compilation Maker 0.17.60 Android QA

The signed release passed the unit-test suites and all four Android 15 emulator regression tests (`BatchScanRegressionTest`), and revealed a clear OCR-count and wall-clock regression on the short emulator fixture compared to `v0.17.51` that must be repaired in the next increment. Version code `84` corresponds to commit `2c106bed1ee6cec7a13594cfdd3109cf98c33ce7` and tag `v0.17.60`. [Release workflow 48884719464](https://github.com/hughbechainez-byte/CompilationMaker/actions/runs/48884719464)

## Build, unit test, and APK verification

- Local clean build & tests (`.\gradlew.bat clean assembleDebug assembleRelease test :app:assembleReleaseAndroidTest`): **PASS** (`1m 39s`, `128` `:app` unit tests and `33` `:scanner` unit tests across debug and release variants, `0` failures, `0` skipped, including `PreOcrGateTest`, `RefinementScheduleTest`, `BinarizeInPlaceTest`, and `IndexedRefinementEnabledTest`).
- CI workflow `Release APK on tag` (`48884719464`): **PASS** (`7m 16s`).
- Signing certificate SHA-256: `4de9e2ef90cedac53118a377c1d7ccf9462f6a1ab5ad7a54f9c9b35005e5c8d8`.
- Published APK: [CompilationMaker-v0.17.60.apk](https://github.com/hughbechainez-byte/CompilationMaker/releases/download/v0.17.60/CompilationMaker-v0.17.60.apk) (`27,193,870` bytes, asset SHA-256 `5d5d65e40474846447f420a1e633c2144000216a6a5ab9f7dbf509683a7202a9`).
- Local release APK build SHA-256: `A438901FD0EBD1457F8A096C37C2656C474EAC5FE0FD726ACB825DDB5476CBA8` (`27,193,874` bytes).

## Android 15 emulator evidence (`BatchScanRegressionTest`) vs `v0.17.51`

Executed on GitHub Actions `ubuntu-latest` Android 15 x86_64 `pixel_7` emulator with `Batch_Match.mp4` (`130s` stream copy of Video A, SHA-256 `dc6508a164983e6a30c3f0e114e54b6ffbcd4eeff65e5fabf360ec0e87848258`) and `Batch_Empty.mp4` (`65s` blank H.264 clip):

| Profile | v0.17.51 elapsed / OCR | v0.17.60 elapsed / OCR | Delta | Transition PTS (ms) |
| --- | ---: | ---: | ---: | --- |
| `FAST` (run 1) | `5,441 ms` / `40` | `9,286 ms` / `86` | `+3,845 ms` / `+46` OCR | `[30000, 75000]` |
| `FAST_REUSE` (run 1) | `3,890 ms` / `33` (`reused=2`) | `8,363 ms` / `79` (`reused=7`) | `+4,473 ms` / `+46` OCR | `[30000, 75000]` |
| `FAST_REUSE` (run 2) | `3,978 ms` / `33` (`reused=2`) | `8,078 ms` / `79` (`reused=7`) | `+4,100 ms` / `+46` OCR | `[30000, 75000]` |
| `FAST` (run 2) | `4,599 ms` / `40` | `5,786 ms` / `86` | `+1,187 ms` / `+46` OCR | `[30000, 75000]` |
| `FAST_TURBO_45` | `4,376 ms` / `29` (`reused=1`) | `7,016 ms` / `64` (`reused=5`) | `+2,640 ms` / `+35` OCR | `[30000, 75000]` |

- `BatchScanRegressionTest`: `OK (4 tests)`.
- Mixed batch completed with monotonic PiP progress `[34, 69, 81, 84, 85, 87, 88, 89, 90, 91, 93, 94, 96, 97]` and verified output `3,863,916` bytes.

## Result and first unresolved causal failure

- **Result**: Functional QA **PASS** (`pts=[30000, 75000]`, batch + PiP + ROI tests green), **SPEED REGRESSION OBSERVED** on the emulator short fixture (`+46` OCR calls on `FAST`/`FAST_REUSE`, `+35` on `FAST_TURBO_45`; `+1.2s` to `+4.5s` slower per scan).
- **First unresolved causal failure**: `refineBracket` Phase B (`forwardFillRange`) eagerly runs `valueAt(index)` — triggering ML Kit OCR (plus aggressive `binarize` retries on `NO_TEXT` frames) — across the entire `[low - 6, high + 8]` window before lazy `findFirstPersistentTargetIndex` checks, more than doubling OCR invocations on `Batch_Match.mp4`; additionally, `indexedRefinement` forced `PersistentCodecSampler` onto every `FAST`/`FAST_REUSE`/`FAST_TURBO_45` run and its decode-vs-retriever cost on `2 fps` clips needs separate measurement.
- **Unmeasured**: No physical device connected locally (`adb devices` empty); full-length Video A/B `compare_media.py` run remains unmeasured.
