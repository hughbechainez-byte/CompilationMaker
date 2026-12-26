# CompilationMaker 0.17.94 Android QA

December 26, 2026 · Code 100 · [Release source](https://github.com/hughbechainez-byte/CompilationMaker/commit/ef4ad35ef6b6b723638588771815eb3e71cefb18) · [APK release](https://github.com/hughbechainez-byte/CompilationMaker/releases/tag/v0.17.94) · [Update catalog](https://github.com/hughbechainez-byte/CompilationMaker/commit/9153f9b4f39eea9ba28c33d331283aa27ca365f2) · [Previous QA](https://github.com/hughbechainez-byte/CompilationMaker/blob/a7fe248375feba3c58912368c357ca7a5d9a8c5f/docs/most-recent-android-qa.md)

## Release decision

Versions 0.17.91 through 0.17.94 shipped together. The [signed preflight](https://github.com/hughbechainez-byte/CompilationMaker/actions/runs/51941232279) and [publisher](https://github.com/hughbechainez-byte/CompilationMaker/actions/runs/51942940501) passed against the same source. Exact cuts survived the upgrade. The synthetic comparison did **not** establish faster fresh scans or an end-to-end speedup on physical hardware. The numeric classifier only records diagnostics. Partial GOP splicing lives only in Android test code.

| Check | Observed result |
| --- | --- |
| Clean build | JDK 17, SDK 35, Gradle 8.13. Debug, release and instrumentation APKs built. Local builds used a temporary test key. Both GitHub workflows checked the production certificate. |
| Unit tests | In each of debug and release, 208 app and 112 scanner cases passed with no failures, errors or skips. All four Python benchmark summarizer tests passed. |
| In-place upgrade | Android 15 emulator, API 35, Pixel 7 profile, x86_64, four cores, 4 GB. Installed public 0.17.90 (96), seeded a custom scan area, Turbo 45s selection, unsubmitted batch plan and timing record. Installed 0.17.94 (100) with adb install -r. The original first-install time and all four stored values survived. This tests plan persistence. A process-death resume of an active export still needs a separate trial. |
| Clean install | Removed the upgraded app and installed the tested APK from scratch. Six batch and UI cases passed, including Adaptive and Rescan selection, expanding to five options, save/delete settings, restored ROI and timing history, mixed missing/blank/valid inputs, PiP progress, and a long render. Private intermediate-output verification also passed. |
| Exports | The 582×328 AVC/AAC 60 fps fixture verified 300 copied video packets across two aligned windows with zero encoded packets. An unaligned short cut used the exact renderer. A 1.5–9.5 s window had 7 s of possible interior and actually encoded all 480 video packets, with zero copied. Duration was within 50 ms. The test permits a direct attempt to fall back. It does not prove decoded A/V parity for partial splices. |
| Reuse | Unit cases cover a valid hit, expiration, bounded eviction, content and generation edits, permission loss, cancellation and rejected checkpoints. Both emulator runs declined to cache the MediaStore fixture and performed a fresh scan, preserving both marks. The repeat lookup took 10 ms in preflight and 9 ms in the publishing run. No device cache speedup was established. Reused marks never authorize automatic deletion. The scheduler excludes jobs with cached scans or outputs from fresh batch rates, while retaining inclusive throughput. |
| Earlier failures | [First run](https://github.com/hughbechainez-byte/CompilationMaker/actions/runs/51940218170) and [queued revision](https://github.com/hughbechainez-byte/CompilationMaker/actions/runs/51941087053) both completed the paired upgrade checks. A log call had changed a JUnit method's inferred return type to Int. Restored an explicit Unit return, checked the compiled void signature and reran the entire suite. An overlapping local rebuild also saw a new test before its matching class was rebuilt. Two subsequent clean builds passed. |

## Paired fresh scan results

Both versions used the same 130 s excerpt from Video A resampled to 582×328 with one-second GOPs. Each run used FAST_REUSE, one indexed refinement lane, the bottom-left 10% × 20% area and no cross-job reuse. Every trial returned values 1 and 2 at 30,000 and 75,000 ms, giving exact windows of 20–60 s and 65–105 s. Each trial matched both labeled changes with zero extra marks. The source repeats 2 fps frames. This checks presentation timestamps and decoder behavior on two frame grids, with only two distinct labeled events.

| Workflow | fps | Version | First ms | Warm median ms | Warm p95 ms | Median rate | OCR calls | Unused fills |
| --- | ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Preflight | 30 | 0.17.90 | 4,729 | 4,187 | 4,206 | 31.05× | 19 | 30/38 |
| Preflight | 30 | 0.17.94 | 4,486 | 4,231 | 4,309 | 30.73× | 19 | 30/38 |
| Preflight | 60 | 0.17.90 | 7,886 | 7,846 | 7,854 | 16.57× | 28 | 42/57 |
| Preflight | 60 | 0.17.94 | 8,034 | 8,019 | 8,021 | 16.21× | 32 | 42/57 |
| Publisher | 30 | 0.17.90 | 4,412 | 3,869 | 4,038 | 33.60× | 19 | 30/38 |
| Publisher | 30 | 0.17.94 | 4,322 | 4,092 | 4,118 | 31.77× | 19 | 30/38 |
| Publisher | 60 | 0.17.90 | 7,521 | 7,392 | 7,483 | 17.59× | 28 | 42/57 |
| Publisher | 60 | 0.17.94 | 7,663 | 7,536 | 7,569 | 17.25× | 32 | 42/57 |

Each row has one first run and three more runs. The nearest-rank p95 is the largest of only three warmed values. The order was always 0.17.90 then 0.17.94. Warm scans took 1.1% longer at 30 fps and 2.2% longer at 60 fps in preflight and 5.8% longer at 30 fps and 1.9% longer at 60 fps in the publishing run. Treat the differences as descriptive. The tests do not establish Pixel 10 Pro performance, real-motion recall, end-to-end timings, a thermal speedup, or a fallback rate across devices.

## Update delivery

- Public APK SHA-256 `4a89200039ee9d6770011727db481681e3dd9c496c6d4936c3488a6359744378`. It matches the publisher's file. The separate preflight APK SHA-256 was `1cf08cb2c7f677c468e0e6e63c692b1449a0150fdb6e279511b5514ce525b4c2`.
- Verified package `com.hughbechainez.compilationmaker`, version 0.17.94 and version code 100. The production certificate matches 0.17.90 at SHA-256 `4de9e2ef90cedac53118a377c1d7ccf9462f6a1ab5ad7a54f9c9b35005e5c8d8`.
- The public tag identifies the tested commit. The latest, per-tag and 20-release APIs returned the published APK. It downloaded as 27,384,554 bytes. The contents API, raw API and [refreshed raw feed](https://raw.githubusercontent.com/hughbechainez-byte/CompilationMaker/master/app-update.json?raw=1) matched the committed JSON byte for byte. The unqualified raw URL returned HTTP 503 from this environment. The app uses the release APIs for update checks and has the contents API fallback for version history. The new catalog keeps the 35 previous entries unchanged.
- The production 0.17.90 update parser was exercised on captured live responses with the HTTP calls replaced by local file reads. Latest release, release list, top-level catalog and first history entry all selected the exact official APK URL and passed the newer-version comparison. No physical phone was connected. Notification delivery, tapping the old app's manual update button and the Android installer consent screen remain device checks.

## First unresolved issue and next agent

1. On the 60 fps comparison, calls rose from 28 to 32. In preflight the new stage counters reported 4 coarse, 14 binary, 3 confirmation and 11 retry inferences on the first warm run. It spent 6,681 ms fetching frames and 1,231 ms in OCR work. The two timers can overlap. There were 42 unused fills out of 57. Capture per-bracket timing and retry causes before changing independent confirmation. Reproduce the first divergent timestamp, if any, with profiler tracing off for timing runs.
2. Log the first scan-cache rejection reason without retaining source paths or recognized text. Test repeat runs on app-owned MediaStore and document grants, then an edit and a permission loss. Preserve all identity, checksum, confidence, full-checkpoint and original-deletion guards. Cached results must remain absent from fresh speed rankings.
3. On the Pixel 10 Pro, alternate package order on matched real 30 and 60 fps files. Run Fast and Hybrid with Instant MP4 and Low quality. Use 2, 8 and 11 inputs with one and two lanes. Compare fresh wall time, p95 export wait, heat, heap, cancellations, actual copy fraction and verified playback. Check resumption and approval flows manually. Use the [original matrix and rollback criteria](compilation-maker-0.17.91-94-handoff.md) and [benchmark tool](../tools/android-qa/summarize_benchmarks.py). Keep partial splicing out of production until decoded joins and audio sync pass.

## Fixture SHA-256

| File | SHA-256 |
| --- | --- |
| Public 0.17.90 APK | `671902780573ff4c89c9fe8c93bf1c67bf5447c7f37b780fc0f08fd0bef02389` |
| Video A | `dc6508a164983e6a30c3f0e114e54b6ffbcd4eeff65e5fabf360ec0e87848258` |
| upgrade-30.mp4 | `5de7d71466d4397ebfcc7a21ba350939448ae32360b2a0cb5e583b5749689908` |
| upgrade-60.mp4 | `6cdb812d16d124ce33cc3a0e245ae80b8af4506189c9229374906cf81f402e4a` |
| synthetic-exact-gop60.mp4 | `3395ae4f9f85c39dc60ccb97e2a8081acb423a11ece951b212fea83c38ab614c` |
| Batch_Match.mp4 | `9515a9a57dc31d921454d5090afada2ff531858470ca34be7750091f86d07db9` |
| Batch_Empty.mp4 | `854fde6bc828c2bd95f808d28c5bd853e7db75d0cdff72a781849952582976e4` |
