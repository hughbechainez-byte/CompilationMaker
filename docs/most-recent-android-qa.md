# Compilation Maker 0.17.86 Android QA

Version code 92 is a performance test build from `edb7190f6300357668b1eece48c224a003e6e9b3`. The comparison build was public v0.17.85, code 91, APK SHA-256 `8c5d7996765d51b7a3cfb533ce70de22b3c935c09f6c8d952d269f30ee6bcdd9`.

## Release checks

- Clean debug and release builds and the signed instrumentation build passed. Both variants passed all 153 app and 74 scanner unit tests with zero skips. Local release APK SHA-256 was `dd41e44bfeddf9e09540f65f5815a88440c83df5599d53416ba27b4cb306591d`.
- [Signed preflight](https://github.com/hughbechainez-byte/CompilationMaker/actions/runs/51172941591) and [tag publisher](https://github.com/hughbechainez-byte/CompilationMaker/actions/runs/51174885230) passed. The Android 15 tests cover a real single compilation, mixed batch recovery, PiP, profile persistence, exact cuts and private versus shareable output verification. The preflight worker captured metadata in 1 ms using the open verification handles. Export acceptance, public-copy and deletion checks remain in place.
- Public [APK](https://github.com/hughbechainez-byte/CompilationMaker/releases/download/v0.17.86/CompilationMaker-v0.17.86.apk) SHA-256 is `5426177473292151ba74b5dba4a1430766dcb51772d3dc1496bb8d79e3a58f7e`. Signing certificate SHA-256 is `4de9e2ef90cedac53118a377c1d7ccf9462f6a1ab5ad7a54f9c9b35005e5c8d8`.
- The in-app updater on Android 15 offered and installed v0.17.86 over v0.17.85. The app relaunched, first install time was unchanged, and the installed APK hash matched the 27,264,193-byte public download. The upgraded app reproduced the full-length ten-cut output, including decoded audio, video and timestamps.

## Measurements on an Android 15 x86_64 emulator

HyperFast 15s on a 150-second clip with a late counter required a full fallback in every trial. Both builds used the same emulator configuration, five timed runs after a warm-up per version, in separate sessions. The local candidate skipped two preliminary brackets, reducing exact frame requests from 22 to 12 and OCR inferences from 38 to 27. The full safety pass still found 1 and 2 at 90 and 135 seconds. Decoded frames, timestamps and clip windows matched in every pair. This fixture has no source audio.

| Median time | v0.17.85 | v0.17.86 |
| --- | ---: | ---: |
| Scan and refinement | 5.470 s | 4.419 s |
| Render through engine verification | 11.223 s | 11.392 s |
| Scan plus render | 16.693 s | 15.811 s |

Scanning took 19.2% less time on this case and the combined time fell 5.3%. Rendering alone took 1.5% longer. The separate worker metadata saving happens after this timer. No encoding speedup is established.

On the one-hour input, the default FAST_REUSE profile took a median 53.331 s on v0.17.85 and 53.251 s on v0.17.86, essentially unchanged. Scan medians were 25.305 and 25.859 s, and render medians were 28.759 and 28.092 s. Three matched runs per build produced identical decoded audio, video and timestamps. The first v0.17.85 run after reboot had five OCR timeouts and nine cuts. That failed run was excluded from timing, retained separately and repeated. All three v0.17.86 runs found ten cuts. These measurements do not establish a cold-start fix.

All five selectable profiles on the 130-second fixture retained the 30 and 75 second cuts, values, windows, stream metadata and decoded video, audio and timestamps. The blank control stayed empty in FAST_REUSE and Hyper15. The 60 fps codec control preserved the same three marks and used 66 codec frames in each build.

## Full-length validation and first unresolved failure

FAST_REUSE found ten sequential transitions on the one-hour Video A, including the last at 3560.5 s, inside the 1 s tolerance. The ten 40-second windows produced a 400.007 s MP4. The reference comparison passed container, decode and visual checks over 800 samples, with mean SSIM 0.998351, fifth percentile 0.997706 and zero out-of-band failures.

**The original A/B audio check failed on both versions.** The source audio is silent. Both outputs and Video B decode to 6,400,000 zero-valued mono 16 kHz samples, so correlation is undefined. The existing scorer and thresholds are unchanged. The separate audible control preserved the compressed video from A, replaced the silent track with seeded low-pass pink noise, and used the v0.17.85 windows to slice decoded source audio on the host. On both the local build and the in-app upgrade, all ten clips passed with minimum correlation 0.9910 and mean 0.9946. This checks timing preservation independently of the silent fixture. Full Phase 1 certification, physical phone performance, the previously tracked transient endpoint and AAC splice issues remain open.

## Fixture SHA-256

```text
0feaa49a2b8c26dc70c62af86e178939b5d25e614d5ff7e8ed166cecef50d667 Batch_Empty.mp4
e45206609c340556518101c9dd0871b8bca9fbcc2f6852043996ec3837d77796 Batch_Match.mp4
af69bab948b356f7a4e7d0f1a0d3251016ce26238b6f38df2d54ed08053243c3 synthetic-exact-gop60.mp4
082bf4391be8e5755ba8b1603e14afa0c5ec77283c631760d34428dac98afd6f audible-A.mp4
dc6508a164983e6a30c3f0e114e54b6ffbcd4eeff65e5fabf360ec0e87848258 compilation-test-video-A.mp4
b417c1c5f36ec3d91129ad986eb32d9df4813d25e1854c5ade974f2b8a1c318c compilation-test-video-B.mp4
c47385c8f263f6b333711757ab222aa653277632f2f71974a39444c23d931120 sparse.mp4
b5a930f1c40fcbb3ae6179e06c1e76e902eb950409bd9306b27055600179856e audible-reference.mkv
```
