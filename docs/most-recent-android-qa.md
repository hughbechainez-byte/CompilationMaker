# Compilation Maker 0.17.89 Android QA

Release code 95 from [1091e47e](https://github.com/hughbechainez-byte/CompilationMaker/commit/1091e47e1c45d2f314cf94e10a3717a49684f858). The baseline was public .88, code 94, SHA-256 `834ffe42a6a97fd71afa3d05adea786db68e622390ab0a930a3d5fcb592e0f61`. The lab used two read-only Android 15 x86_64 emulators on the same Windows host. No physical Pixel or original recordings were available.

## FAST scanning and Fast Export

Each moving AVC fixture runs about 158 seconds with audible stereo AAC. The bottom-left counter starts blank, then shows 1, 2 and 3. Scans used a 10% by 20% region, 30-second checkpoints and one indexed refinement lane. Both versions produced the same three 40-second windows per video. The scanner-only comparison used three trials per version and frame rate without simultaneous exports or builds. Medians exclude export.

| Input | .88 scan | .89 scan | Decoded frames | OCR calls | Confirmed boundaries in ms |
| --- | ---: | ---: | ---: | ---: | --- |
| 480 × 270 at 30 fps | 15.292 s | 13.925 s | 103 → 79 | 35 → 32 | 23400, 71233, 119500 |
| 582 × 328 at 60 fps | 19.323 s | 18.493 s | 106 → 79 | 38 → 36 | 23383, 71216, 119483 |

Every paired scan matched all seven checkpoint observations and 30 or 34 retained refinement observations, including timestamps, parsed values and statuses. The new reader skipped 24 and 27 unnecessary forward reads. Unused prefetched frames remained at 42 and 38. Exact reuse requires matching pixels, dimensions and a reliable previous reading. It excludes 6 and 9. Diagnostic counters flag suspicious jumps and ambiguous evidence without changing the confirmation rules.

For fresh Low, Instant MP4, all four .89 batch exports took the direct video route through `c2.android.avc.encoder`. The first cut starts after zero, so the app recorded the original copy request and the actual transcode. Audio was transmuxed. These fixtures exercise the accelerated fallback. They do not establish how often a real input can be stream copied.

| Source-aligned quality check | 30 fps, .88 → .89 | 60 fps, .88 → .89 |
| --- | ---: | ---: |
| Mean SSIM | 0.978015 → 0.987792 | 0.988255 → 0.993744 |
| 5th percentile SSIM | 0.970017 → 0.983247 | 0.983910 → 0.991503 |
| Mean squared RGB error | 47.04 → 19.90 | 22.40 → 7.04 |
| File size in bytes | 10,225,889 → 13,117,283 | 26,127,156 → 34,711,632 |

Both comparisons passed mean, 5th percentile and minimum overall and luma SSIM, luma error and cut-neighborhood minimum checks. Two of 3,598 scored 30 fps slots were slightly lower in overall SSIM (maximum loss 0.00121), and all 7,200 scored 60 fps slots improved. An initial direct encode at the default rate lost luma detail. The shipped Fast direct path for SD at 24–60.5 fps requests at least 0.19 bits per pixel per frame to protect detail. This increased file size by 28.3% and 32.9%. The untagged SD originals were interpreted as limited BT.601. .88 exported BT.709, while .89 tagged the direct signal as BT.601. RGB comparisons applied each output's declared matrix.

All 3,593 and 7,200 video packet timestamps and durations matched .88. So did the 5,167 and 5,625 AAC payloads, packet timings and decoded PCM. The 30 fps source retained two existing holds and a 66.7 ms video tail gap. The 60 fps output had no long holds. Container deltas were −8 and +7 ms.

## Sustained work

Both emulators ran real four-item WorkManager batches in parallel, alternating the two sources twice with two scan lanes. The batch processed 632.108 seconds of footage and exported 480 seconds. All eight jobs saved privately, with the same 12 cuts in each batch. Measured enqueue-to-terminal time fell from 379.700 s to 290.526 s (23.5%). Export work summed to 335.453 s and 259.000 s. Individual scan times increased under simultaneous encoding. Cumulative scan duration rose from 248.217 s to 380.937 s, with overlap between jobs. Summed queue waits fell from 70.531 s to 39.535 s. Host contention and test order limit timing conclusions.

The .89 worker summary measured 289.379 s (2.18×) with three active jobs, two scanning slots and at most one queued export. The 28 .89 resource snapshots showed no low-memory flag and a peak sampled Java heap of 37,996,448 bytes. Emulator thermal status stayed at 0. These results cannot establish sustained device thermals or the 20× scan and 20–25× batch targets.

## Regression controls

- On the 60 fps Hybrid control .88 reported three format mismatches. After two verified mismatches, .89 skipped the redundant optimization on the third unaligned cut. All 7,200 video and 5,625 AAC packet payloads and times matched. The final concatenation copied already encoded video.
- All five ordinary profiles matched stored .88 controls for both cuts, checkpoint and refinement results, 159 video packets and 3,750 AAC packets each. The mixed missing, blank and valid set completed with a source-open diagnosis, scan-area guidance and a verified output. The Android tests covered activity recreation and live PiP progress.
- On the one-hour FAST_REUSE control all 121 checkpoint values and statuses, 60 exact observations and ten cut windows matched .88, including 6 and 9. All 792 video and 18,750 AAC packets matched in timing and payload. At 25 coarse checkpoints the optional frame time differed between null and the requested time. The same variation appeared between two .88 reference runs as parallel lanes reused overlay readings in a different order.
- First unresolved performance issue is longer scan latency during concurrent encoding. OCR work and frame retrieval both rose on the later items. The data do not isolate a cause on the Pixel. The original 6/9 and startup incidents need original inputs or new diagnostics to reproduce.

## Release verification

- Clean debug and release builds passed. Each variant passed 179 app and 94 scanner tests with zero skips. Local signed release SHA-256 `93d73e5187e31e135ee2b84c194ecfecfc7cf3a8a0d7257fe6dfcd8b044eca43`. All six batch and UI tests, the export telemetry test and the private-output test passed locally.
- [Signed preflight](https://github.com/hughbechainez-byte/CompilationMaker/actions/runs/51351679251) passed. [Tag publisher](https://github.com/hughbechainez-byte/CompilationMaker/actions/runs/51353495132) passed on attempt 2 after Maven Central rate-limited dependency resolution. Both workflows built signed APKs from the same commit and ran Android 15 tests.
- [Public APK](https://github.com/hughbechainez-byte/CompilationMaker/releases/download/v0.17.89/CompilationMaker-v0.17.89.apk) is 27,317,815 bytes, SHA-256 `82bef621016e4e4802c466e52e52b0920a8bf25e97c4c36e30bc024dea66d790`. Signing certificate SHA-256 `4de9e2ef90cedac53118a377c1d7ccf9462f6a1ab5ad7a54f9c9b35005e5c8d8`. The release asset and direct download matched.
- [Feed commit](https://github.com/hughbechainez-byte/CompilationMaker/commit/9515dcfc8150bf10bc5acec63812fbd48492d6ab) retained all 33 earlier entries. Both raw feed URLs returned the new APK. The .88 app offered, downloaded and installed .89 in place, relaunched, retained the first-install time and matched the public APK hash.
- The installed public build repeated both Fast renders with the same cuts and identical video and audio packet timing and payloads as the scored candidate. Fresh exports took 19.284 s at 30 fps and 33.050 s at 60 fps. The telemetry and private-output tests also passed on that installation.

## Fixture SHA-256

```text
0ee2e0c838379e2b44737d6a875dd6352d5a6207e94bd2f60da602ee1e7bb97a  dense30.mp4
7ef91756432242e0c60f351177fe0884a5471f078f3d67fc79b0878864a577ad  dense60.mp4
0feaa49a2b8c26dc70c62af86e178939b5d25e614d5ff7e8ed166cecef50d667  Batch_Empty.mp4
e45206609c340556518101c9dd0871b8bca9fbcc2f6852043996ec3837d77796  Batch_Match.mp4
af69bab948b356f7a4e7d0f1a0d3251016ce26238b6f38df2d54ed08053243c3  synthetic-exact-gop60.mp4
dc6508a164983e6a30c3f0e114e54b6ffbcd4eeff65e5fabf360ec0e87848258  compilation-test-video-A.mp4
```
