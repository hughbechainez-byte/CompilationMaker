# Compilation Maker 0.17.87 Android QA

Performance test build, version code 93, from `b4cb4df1e5d883cfebf180a7ded70be1f8ae9270`. The baseline was public v0.17.86, code 92, SHA-256 `5426177473292151ba74b5dba4a1430766dcb51772d3dc1496bb8d79e3a58f7e`.

## Release verification

- Clean debug, release and signed test APK builds passed. Both variants passed all 161 app and 77 scanner unit tests with no skips. Local release SHA-256 was `547c7016ffba30ae3df5e8d066d548215edbadc1f3cff64800d257186cd4fce1`.
- [Signed preflight](https://github.com/hughbechainez-byte/CompilationMaker/actions/runs/51299663262) and [tag publisher](https://github.com/hughbechainez-byte/CompilationMaker/actions/runs/51302085241) passed. Android 15 instrumentation covered single and batch jobs, recovery, PiP, profile persistence, exact cuts and output verification.
- The [public APK](https://github.com/hughbechainez-byte/CompilationMaker/releases/download/v0.17.87/CompilationMaker-v0.17.87.apk) is 27,281,207 bytes, SHA-256 `ca58a15e39f9682433175ebb7baefba74c73ee3fcb32487814556a2e264fd56f`. Signing certificate SHA-256 is `4de9e2ef90cedac53118a377c1d7ccf9462f6a1ab5ad7a54f9c9b35005e5c8d8`.
- The Android 15 updater offered and installed .87 over .86. First install time was unchanged, the app relaunched and its installed APK matched the direct download. Tests ran on an x86_64 emulator. Physical phone performance remains unverified.
- Both raw feed URLs returned the verified APK after [the feed update](https://github.com/hughbechainez-byte/CompilationMaker/commit/90775ede4f222c8a671b5ef38928fee95993cd9d). All 31 earlier entries were preserved. The stock private-output verification test passed again on the installed release.

## Default one-hour test

FAST_REUSE, 30-second checkpoints, standard MP4. The first four rows give three-run medians in seconds. The last two combine six runs per version. Timers cover scan including refinement and exact render through private verification. They exclude public saving. Stage medians need not sum to the total. Each fresh render used a new output with no retained copy.

| Build in run order | Checkpoints | Refinement | Scan | Fresh export | Total |
| --- | ---: | ---: | ---: | ---: | ---: |
| .86 before | 11.422 | 12.770 | 24.641 | 30.571 | 52.193 |
| .87 candidate | 9.642 | 10.539 | 20.039 | 33.997 | 54.036 |
| .86 restored | 13.131 | 15.438 | 29.134 | 32.500 | 60.707 |
| .87 in-app update | 7.753 | 8.350 | 16.065 | 28.696 | 44.761 |
| .86 pooled | 12.563 | 14.264 | 27.264 | 30.646 | 58.131 |
| .87 pooled | 9.376 | 8.903 | 19.401 | 31.331 | 52.153 |

Across six runs per version, .87 took 28.8% less time scanning, 37.6% less time refining, 2.2% more time on a fresh export and 10.3% less time overall. The baseline varied across sessions. These runs do not establish a first-encode speedup. Enabling a third refinement worker and a decoder rate hint did not improve medians. Buffered reads reduced file calls without a consistent time saving. Those experiments stayed out of the release.

All timed runs preserved the ten cut positions and windows, including the last cut at 3560.5 s. The captured reports matched on 121 checkpoint values and 60 exact probe values, statuses and timestamps. OCR confidence and recognition paths can differ. Stream metadata, decoded video and audio, and presentation timestamps matched .86. The 400.007 s output passed 800 visual samples with mean SSIM 0.998351, fifth percentile 0.997706 and zero out-of-band failures.

An early nearest-neighbor decoder experiment split a two-digit counter into two marks. Filtered scaling alone still displaced the final mark by two seconds. Both variants were rejected. The shipped path requires aligned keyframes and exact output timestamps, with sparse filtered refinement limited to sequential single-digit transitions. Multi-digit, ambiguous and unsupported cases retain the original exact reader. The shifted fractional-timestamp control fell back after six unaligned requests across two lanes and matched .86 on the entire output. Five short-video profiles retained both cuts and identical decoded media. The blank control stayed empty and the 60 fps case retained all three marks.

## Identical repeat exports

Each sequence used the same input and scanned plan. Times in seconds include file checks. Altering one byte in the last output forced a fresh encode. All four outputs in each sequence matched decoded .86 media and timestamps. The retained copies were byte-identical to the first output.

| Build | Fresh | Repeat 1 | Repeat 2 | After modification |
| --- | ---: | ---: | ---: | ---: |
| Candidate | 35.334 | 0.336 | 0.325 | 35.490 |
| In-app update | 29.714 | 0.300 | 0.285 | 28.455 |

Reuse covers only the last retained private output in the same app process, eligible Android 11+ primary MediaStore sources, and standard multi-clip MP4 plans totaling at least two minutes. Both source and output must be at most 128 MiB. Changed content, identity, cuts or settings invalidate reuse. Copies still undergo output verification and are excluded from encoder timing rankings.

## First unresolved failure

The original A/B audio test fails on both versions because correlation is undefined on silence. The reference and the .86 and .87 outputs each decode to 6,400,000 zero-valued mono samples at 16 kHz. Thresholds were unchanged. The independent audible control preserves A's video packets and uses seeded noise with host-sliced reference audio. All ten clips passed on the candidate and public app. Public minimum correlation was 0.99097 and mean was 0.99463.

A cold .86 warm-up missed a cut and another recorded an OCR timeout. Neither warm-up was timed. Cold startup, the previously tracked transient endpoint and AAC splice issues, and full Phase 1 certification remain open.

## Fixture SHA-256

```text
0feaa49a2b8c26dc70c62af86e178939b5d25e614d5ff7e8ed166cecef50d667 Batch_Empty.mp4
e45206609c340556518101c9dd0871b8bca9fbcc2f6852043996ec3837d77796 Batch_Match.mp4
af69bab948b356f7a4e7d0f1a0d3251016ce26238b6f38df2d54ed08053243c3 synthetic-exact-gop60.mp4
082bf4391be8e5755ba8b1603e14afa0c5ec77283c631760d34428dac98afd6f audible-A.mp4
dc6508a164983e6a30c3f0e114e54b6ffbcd4eeff65e5fabf360ec0e87848258 compilation-test-video-A.mp4
b417c1c5f36ec3d91129ad986eb32d9df4813d25e1854c5ade974f2b8a1c318c compilation-test-video-B.mp4
b5a930f1c40fcbb3ae6179e06c1e76e902eb950409bd9306b27055600179856e audible-reference.mkv
7ce305131be5c68f5beaf399f3e1d8c1d0b64e81ebea9281a68125a3679b2da1 shifted-A.mp4
```
