# Compilation Maker 0.17.88 Android QA

Performance test build, code 94, from [ffaaccd9](https://github.com/hughbechainez-byte/CompilationMaker/commit/ffaaccd953dcbf2283d4b2839107517a4a6197df). Baseline was public .87, code 93, SHA-256 `ca58a15e39f9682433175ebb7baefba74c73ee3fcb32487814556a2e264fd56f`.

## Fresh Standard MP4 export

The Android 15 x86_64 emulator lab used one hour of 1280 × 720 H.264 at 2 fps. Default FAST_REUSE scanned Video A at 30-second checkpoints. Ten 40-second clips were encoded to a new file every time. Timings include private file verification and exclude the final shared-storage save. Rows show medians in seconds, with three runs per build and six per pooled version. Stage medians need not add to total time.

| Run order | Scan and refine | Fresh export | Total |
| --- | ---: | ---: | ---: |
| .87 before | 24.762 | 32.334 | 57.096 |
| .88 candidate | 22.628 | 18.793 | 42.053 |
| .87 restored | 19.594 | 31.911 | 52.256 |
| .88 installed through the app | 19.068 | 16.527 | 34.970 |
| .87 pooled | 20.0915 | 32.1225 | 53.062 |
| .88 pooled | 21.020 | 16.6495 | 38.545 |

Fresh export took **48.2% less time** and the combined job took **27.4% less time**. Scan time alone increased by 0.93 s in the pooled measurements. Scanner code was unchanged. An earlier alternating stock/direct experiment identified the frame transfer as the main opportunity. The final build supplies consistent color information to both codecs. Results on physical phones remain unverified.

Direct video applies to standard instant-cut MP4 jobs on Android 12 or later with at least two merged clips totaling at least two minutes. It accepts compatible unrotated, square-pixel, limited-range SDR AVC with unchanged landscape or square dimensions. Untagged color defaults to BT.601 through 720p. Higher resolutions with missing matrix information, unsupported inputs, incompatible surfaces, or frame and timing check failures fall back to the standard renderer.

## Accuracy and quality

- All ten cuts matched .87. Stored scan reports agreed on 121 checkpoint values and 60 refinement observations. No timed OCR timeout or recognition error occurred. Both untimed .87 cold-start warm-ups logged one timeout and still found both expected cuts. The independent reference was used only for scoring.
- All 792 output frame timestamps and packet durations matched .87, including the eight pre-existing end-of-clip holds. All six fresh .88 files matched the scored video packets and retained the ten cut windows. The lab's 800 visual samples improved from mean SSIM 0.998351 to 0.999388 and fifth percentile 0.997706 to 0.998954. No out-of-boundary failures occurred.
- Source A has no explicit color matrix. Under FFmpeg's default BT.601 interpretation, mean RGB error over 792 paired frames fell from 0.787 to 0.023. A separate tagged BT.709 case retained BT.709. A 90° rotation triggered one standard retry, preserving rotation and all 240 frames. The release test counted 240 direct frames across three aligned clips.
- All 18,750 AAC packet payloads and timings and decoded PCM matched .87 on the hour-long lab and audible control. The audible control passed all ten clips with mean correlation 0.99463 and minimum 0.99097.
- Five ordinary scan profiles had matching cuts and decoded outputs, and the 60 fps and empty-video controls retained their results. On the installed update, a fresh render took 18.367 s and two verified repeats took 385 and 375 ms. Corrupting the cached copy forced a fresh encode in 16.613 s. Both repeats were byte-identical to the fresh render. A comparison initially flagged reversed MP4 track order between independent renders. Comparing by track type confirmed identical metadata, packet payloads, decoded content and timestamps.

## Release verification

- Clean debug, release and signed test APKs built. Both variants passed 165 app and 77 scanner unit tests with no skips. Local release SHA-256 `ee6dd2f9e713fde0babfc0081850e8b891383e0ac232e56e471c33aa6b3fedee`.
- [Signed preflight](https://github.com/hughbechainez-byte/CompilationMaker/actions/runs/51337584055) and [tag publisher](https://github.com/hughbechainez-byte/CompilationMaker/actions/runs/51339099723) passed on the source above, including six batch and export tests plus the private-output test.
- [Public APK](https://github.com/hughbechainez-byte/CompilationMaker/releases/download/v0.17.88/CompilationMaker-v0.17.88.apk) is 27,290,918 bytes, SHA-256 `834ffe42a6a97fd71afa3d05adea786db68e622390ab0a930a3d5fcb592e0f61`. Signing certificate SHA-256 `4de9e2ef90cedac53118a377c1d7ccf9462f6a1ab5ad7a54f9c9b35005e5c8d8`. GitHub and direct downloads matched the installed package.
- The app offered .88 on .87, installed it in place and relaunched with the same first-install time. The direct-render and private-output tests passed again on that installation. [Both raw feed URLs](https://github.com/hughbechainez-byte/CompilationMaker/commit/af9fe028a90d111cdcf5a8a3b992b2db84250d83) served the verified APK with 32 prior entries unchanged.

## First unresolved failure

The original A/B audio-correlation check still fails on silence. The reference and both outputs each decoded to 6,400,000 zero-valued mono samples at 16 kHz. The independent audible test uses the same video and seeded audio with a host-sliced reference. No scoring threshold changed. Existing endpoint, audio splice and frame-hold issues remain open. Full Phase 1 certification is pending.

## Fixture SHA-256

```text
0feaa49a2b8c26dc70c62af86e178939b5d25e614d5ff7e8ed166cecef50d667  Batch_Empty.mp4
e45206609c340556518101c9dd0871b8bca9fbcc2f6852043996ec3837d77796  Batch_Match.mp4
af69bab948b356f7a4e7d0f1a0d3251016ce26238b6f38df2d54ed08053243c3  synthetic-exact-gop60.mp4
dc6508a164983e6a30c3f0e114e54b6ffbcd4eeff65e5fabf360ec0e87848258  compilation-test-video-A.mp4
b417c1c5f36ec3d91129ad986eb32d9df4813d25e1854c5ade974f2b8a1c318c  compilation-test-video-B.mp4
082bf4391be8e5755ba8b1603e14afa0c5ec77283c631760d34428dac98afd6f  audible-A.mp4
b5a930f1c40fcbb3ae6179e06c1e76e902eb950409bd9306b27055600179856e  audible-reference.mkv
5baeb98feecc74b6ac8356c7f42197813ab9741933ea29b20d91f953baf05e1b  tagged.mp4
2bea0e85e6237778a7cb7a335fe332c912faa911b4dde8c517f6a32866d85aed  vertical.mp4
```
