# CompilationMaker 0.17.90 Android QA

December 26, 2026 · Version code 96 · [Release source](https://github.com/hughbechainez-byte/CompilationMaker/commit/632ff2f902c50a864bb43378c33bee3c6eb1670b) · [Prior .89 evidence](https://github.com/hughbechainez-byte/CompilationMaker/blob/b658eebd91c0f524d922f9a64e0c51a32e0846da/docs/most-recent-android-qa.md)

## Result

The signed [preflight](https://github.com/hughbechainez-byte/CompilationMaker/actions/runs/51926821494) and [publisher](https://github.com/hughbechainez-byte/CompilationMaker/actions/runs/51927648944) used the same application commit. The release asset passed the package, signature, version, download, hash and updater selection checks. Android 15 instrumentation ran on hosted x86_64 emulators. No physical device was attached to the local build host. The supplied Pixel 10 Pro log contains .89 results only.

| Check | Observed result |
| --- | --- |
| Local clean build with JDK 17 and SDK 35 | Debug, release and instrumentation APKs built. The local test key was only for validation. The public package uses the existing release key in CI. |
| Local Gradle XML | 186 app and 100 scanner tests passed for each of debug and release. Zero failures, errors or skips. |
| Signed emulator suite | Six batch and UI cases, private-output verification and the Fast Export instrumentation case passed. |
| Benchmark utility | Three tests passed. The original log parsed into 25 jobs and five batch summaries. Repeating the same file discarded all 30 duplicates. |

## Detection and batch evidence

On the 130-second fixture the preflight ran FAST, FAST_REUSE twice, FAST and FAST_TURBO_45. All five runs matched events at 30,000 and 75,000 ms. The two FAST_REUSE runs took 2,316 and 2,341 ms including 17 OCR calls each. This sparse fixture reported zero forward fills. It validates cut parity but cannot measure the dense read optimization.

The scheduler tests cover partial work on cancellation, scan time during a serialized render, maximum wait, replay accounting and keeping the next scan bounded. On Android, the UI and batch tests cover persisted settings and scan area, activity recreation, PiP, continuation past missing and empty media, fresh frame-preserving export, personal timing and restoration. The app still measures throughput only from finished items with a successful scan duration.

Unit tests cover the deferred read policy on dense 30 and 60 fps brackets and a false start. A separate simulated scanner exercise preserved blank and constant outcomes, confirmed two transitions at 15,000 and 55,000 ms when only the larger probe could read the counter, and propagated cancellation. Simulated evidence does not establish recognition quality on real images.

## Export evidence

The CI runner generates 12 seconds of moving 582×328 AVC at 60 fps with one-second GOPs and 48 kHz AAC. The signed test requires copy of [1, 3) and [6, 9) seconds into one five-second movie. It checks the actual track conversion, matching packet digests at the start and second join, track properties and a duration error no larger than 50 ms. The 1.5-second start used exact transcoding and recorded zero copied clips. This does not establish a copy rate on ordinary videos, per-packet audio continuity or quality improvements.

## Public updater

- [Signed APK](https://github.com/hughbechainez-byte/CompilationMaker/releases/download/v0.17.90/CompilationMaker-v0.17.90.apk) · 27,334,276 bytes · SHA-256 `671902780573ff4c89c9fe8c93bf1c67bf5447c7f37b780fc0f08fd0bef02389`. The CI-tested APK, release digest and independent download match.
- Package `com.hughbechainez.compilationmaker` advances from code 95 to 96. The .89 and .90 signing certificate SHA-256 is `4de9e2ef90cedac53118a377c1d7ccf9462f6a1ab5ad7a54f9c9b35005e5c8d8`.
- [Manifest change](https://github.com/hughbechainez-byte/CompilationMaker/commit/257ccddf718b5b75d13f464741071f363ca6c746) preserves all 34 earlier entries. The app's raw master feed, the contents API, release list and latest-release API identify the same official asset. A separate refs/heads/master raw request returned HTTP 503 and matched the expected bytes on a cache-busted retry.
- A JVM harness used the unmodified .89 version comparison and release-selection methods with captured live endpoint responses. Both the preferred and fallback paths select .90 over .89. The manifest and first history entry agree. This is a parser and artifact check. The on-device Android installer and preservation of user data through an in-place upgrade were not exercised this round.

## First unresolved measurement

The Pixel log showed 4,823 unused reads from 6,153 forward fills and three unreadable jobs on two sources. It includes no original frames or source sync table. The first missing result is a paired .89 versus .90 run on dense FAST_REUSE with one indexed lane, followed by the same workload during rendering. Check decoder seeks, drains, OCR latency, recovered marks and actual copy eligibility before inferring a speedup. See the [next-release handoff](compilation-maker-0.17.91-94-handoff.md).

## Fixture SHA-256

```text
dc6508a164983e6a30c3f0e114e54b6ffbcd4eeff65e5fabf360ec0e87848258  video-a.mp4
9515a9a57dc31d921454d5090afada2ff531858470ca34be7750091f86d07db9  Batch_Match.mp4
854fde6bc828c2bd95f808d28c5bd853e7db75d0cdff72a781849952582976e4  Batch_Empty.mp4
3395ae4f9f85c39dc60ccb97e2a8081acb423a11ece951b212fea83c38ab614c  synthetic-exact-gop60.mp4
```
