# Compilation Maker 0.17.40 Android QA

The signed release passed all three regression tests on an Android 15 emulator (API 35, x86_64, Pixel 7 profile). Version code 72 corresponds to app commit `f6a807283012944dbae8692785b8088437421313` and tag `v0.17.40`. The clean debug and release builds passed. The app's 116 unit tests and the scanner's 22 passed in both variants. [Release workflow](https://github.com/hughbechainez-byte/CompilationMaker/actions/runs/46556218724)

## Scan comparison

The scanner processed the same 1280 × 720 H.264 clip four times, alternating the order of the two modes (original, reuse, reuse, original). The stream copy requested 130 seconds of Video A and contains 131 seconds of video at 2 fps. Every run found changes to 1 and 2 at presentation timestamps 30.000 s and 75.000 s.

| Scan mode | Elapsed time | Mean | OCR calls per run |
| --- | --- | --- | --- |
| Fast 30s | 61.572 s and 60.713 s | 61.1 s | 40 |
| Fast 30s · ROI reuse | 49.015 s and 49.684 s | 49.3 s | 33 |

The new mode used 19.3% less elapsed time on this fixture. Both modes used 30-second checkpoints. The original sampled low-resolution keyframes before examining candidate cuts frame by frame. Some older modes took more samples or repeated the 30-second scan. The new mode reuses confirmed overlay readings and skips redundant checks.

## Batch, scan area and PiP

- The picker accepted three inputs. After recreating the activity, the queue recorded an unreadable input as failed and a blank input as having no matches. The last input exported a verified compilation of 3,863,916 bytes.
- Sending the activity Home opened PiP. The visible batch percentage advanced monotonically through 33%, 67%, 69%, 71%, 72%, 74%, 76%, 81%, 84%, 85%, 87%, 88%, 91%, 93%, 95% before the last video finished.
- The single-video picker enabled compilation. The menu editor saved a drawn area, restored it after activity recreation and selection of another video, and preserved it when the next edit was cancelled.

## File verification

| File | SHA-256 |
| --- | --- |
| CompilationMaker-v0.17.40.apk (27,120,418 bytes) | `ed4f4fe5354dd504fdf1c9b6a91c75ae6fa6c1b6d862ea39f0ff46adcf10a47f` |
| Original Video A | `dc6508a164983e6a30c3f0e114e54b6ffbcd4eeff65e5fabf360ec0e87848258` |
| Locally reproduced Batch_Match.mp4 | `99f47dabc9c50a91a3d3f508bd6acf6b7e6a3bf9a5a05d586be04d226ea4cd4c` |
| Locally reproduced Batch_Empty.mp4 | `902fd828417b2da4508bbacfe816850618a240c0238bcdfbdaa0032797927ac2` |

The downloaded APK identifies itself as `com.hughbechainez.compilationmaker`, version `0.17.40`. Its signing certificate matches the public 0.17.34 APK, SHA-256 `4de9e2ef90cedac53118a377c1d7ccf9462f6a1ab5ad7a54f9c9b35005e5c8d8`. [Release APK](https://github.com/hughbechainez-byte/CompilationMaker/releases/download/v0.17.40/CompilationMaker-v0.17.40.apk)

All release checks passed. Physical Pixel 10 Pro performance and a full-length scan remain unmeasured in this release run.
