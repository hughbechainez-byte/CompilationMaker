# 0.17.81 engineering checkpoint: baseline and telemetry

Status: local engineering checkpoint, not a released build.

- Verified upstream default: master at 005873a1afcd3af8ce2a02711140e07c142bd693.
- Published baseline: 0.17.80, versionCode 86, Android package com.hughbechainez.compilationmaker. Annotated v0.17.80 tag resolves to 430d5f742e79fcbdc0540282c2cc55e115322c92.
- Downloaded APK SHA-256: b566de1785e40ba108128a2b26c5b9c71c9a40f43f3467f2491d6abda126c0d1. APK verified with apksigner; signing certificate SHA-256: 4de9e2ef90cedac53118a377c1d7ccf9462f6a1ab5ad7a54f9c9b35005e5c8d8.
- Both the published release and raw master app-update.json feed list 0.17.80. Historical release workflow run 48947464571 reported success; this is not evidence of a new app upgrade.
- Verified clean worktree fresh baseline: gradlew.bat --offline test --rerun-tasks, 56 seconds. App: 132 tests per debug/release variant. Scanner: 45 per debug/release variant. Zero failures and skips. The overlapping run in the primary checkout was invalidated and is not baseline evidence.
- Verified pinned Media3 Transformer 1.9.3 with the cached Android library and javap: NA=0, TRANSCODED=1, TRANSMUXED=2, MIXED=3. Explicit output MIME settings were a plausible reason for Media3 not using the requested copy route. The candidate preserves those settings; it does not claim true copy or speedup.
- Grok's telemetry patch was received via the room outbox, archived, independently revised in an isolated checkout, and not published. The primary checkout was restored to its clean pre-task state only after the five changed files were archived and checked.
- ADB reports no device. The original 49-minute fixture was not available for matched remeasurement. No scanner correctness, export timing, in-app upgrade, or matched performance claim is made from these local checks.

## Synthetic corpus

Run tools/android-qa/generate_campaign_fixtures.py with an empty output path and a local font. The matched settings are 582x328 / 60 fps / H.264 / 130 seconds. Three fixtures vary GOP length (60 or 600 frames) or remove audio. The manifest captures exact source hashes instead of assuming that different builds of FFmpeg produce identical bytes. Truth at 30s, 75s, 110s is defined by frame-indexed media timestamps. The expected padded windows are [20s,60s], [65s,105s], and [100s,130s]; the latter two merge for export. These are media fixtures, not app test results.

For later device checks, preserve the ordered state sequence, require <=100 ms error on these clear instant transitions (no relaxed recall), check each exact cut within independent frame/AAC packet granularity and <=50 ms measured A/V drift after accounting for the source, and reject incorrect or unobserved fast paths. This suite is not a substitute for the primary device benchmark.

## Next ticket design, not yet leased

The current Turbo 45 route calls standardFastFallback for non-sequential checkpoints, unresolved refinements, no confirmed transitions, or too few readable samples. That fallback allocates a different native-width lane and repeats coarse scan and refinements over the entire source. A safe first prototype is an interval planner behind an off-by-default switch, with the checker owning promotion rather than the planner:

1. List suspect intervals from gaps, non-sequential state changes, low confidence and failed brackets before dropping any validated evidence. Add one neighboring stable checkpoint on each side when possible. Merge overlaps and cap the budget deterministically.
2. Reuse only validated evidence with matching source identity, ROI, recognizer and preprocessing version and actual PTS. An identical endpoint state does not prove the interval was quiet. Retain near-edge probes and the proven full fallback for unbounded or unresolved intervals; do not reduce existing event coverage.
3. Run the known-state synthetic sequence plus missing samples, backward states, complete hidden excursions between equivalent endpoints, early cancellation, and modified-source/ROI invalidation before promotion.
4. For true stream-copy, a sync sample flag is an eligibility hint, not proof. Verify source/target packet hashes and timing at each boundary, maintain track-specific ordering and dependencies, and route long-GOP or unverified exact windows to transcode. Media3's built-in trim optimization does not establish exact multi-clip support.

Primary references: Android MediaExtractor sample flags, Android Media3 Transformer transformations and ExportResult, and the locally verified pinned Media3 1.9.3 API.

## Local candidate verification

- gradlew.bat --offline test :app:assembleDebug :app:assembleRelease :app:assembleReleaseAndroidTest: PASS. App debug/release: 138 tests each; scanner debug/release: 45 tests each; zero failures. Instrumentation APK compiled; Android tests not yet run.
- Debug lint: 15 existing errors and 143 warnings. Normalized rule/file/message comparison against clean baseline found zero differences; no existing lint was disabled. First error is the existing API-29 RecoverableSecurityException reference on minSdk 24.
- Signed locally with the verified baseline certificate. Candidate APK SHA-256: 1c27944a1ffe75b11040d9c7582054e61d06df3b947f2e40cf13833f17958203. Version remains 0.17.80 (86); no public release or feed change.
- New instrumentation covers the recorded final method for exact and requested-copy routes. Gate still requires execution plus install-over/updater and cancellation/scan outcome evidence. Long-fixture matched performance remains gated; no speed claim.

## Android 15 and OCR follow-up

- Disposable API-35 emulator: installed published 0.17.80, then same-version signed local candidate with install-over and both launched without wiping app data. This did not exercise in-app update discovery or a version-increasing install.
- First run: 4/5 passed. The new exact/requested-copy telemetry instrumentation, settings, ROI, and mixed batch/export tests passed. FAST reported the second fixture transition at 76.500 s versus 75.000 s in the following mode. The 2 fps source ROI independently shows digit 1 at 74.500 s and the first digit 2 at 75.000 s. A 1.500 s error remains an open intermittent defect; do not relax the test or claim it fixed.
- Immediately reran the exact-cut test on the downloaded published APK in the same emulator: PASS, five profiles/runs all returned [30000, 75000] ms. After adding scanner request/outcome/inference counting with no change to scanning choices, the signed local candidate rebuilt and passed all five instrumentation tests in 66.522 s. All five scanner runs within that test returned [30000, 75000] ms. The initial anomalous run is retained and cannot establish causation; follow up on cold runs and OCR/decode traces.
- Final local build/unit/packaging command passed (including release lint vital). App debug/release: 138 tests each. Scanner debug/release: 46 tests each. Candidate package signature matches published 0.17.80; local candidate APK SHA-256: 2851086714f577823990b462e83649d9ab311deec2fa2978d3c4c7af5cb605ec. Version and updater feed remain v0.17.80.
- Synthetic FFprobe check: the short-GOP file has a sync sample at 65.000 s; the long-GOP file does not. This provides a future exact copy-versus-fallback discriminator, not current copy eligibility evidence.
- Release held: cold transition defect not closed, .81 real in-app upgrade unverified, physical phone/original matched benchmark fixture not available. No claim about 0.17.90 speed or completion.

## Preferred typed scanner review

- Reviewed Grok's typed patch in an isolated worktree based on 18671e5. Initial independent run exposed that its scripted harness did not share the live memoization path and spent four backend reads at the recovered timestamp. The review correction uses the same per-bracket memo in both production and tests. Two attempts remain the hard bound per exact probe, including repeated accesses to an exhausted probe; failed exact reads do not populate the timestamp cache. Earlier unresolved pixels do not justify an exact later mark, while proven earlier boundaries can survive a later inconclusive neighbor.
- Controlled unit cases cover recovered same-PTS timeout at 75.000 s, exhausted retry, genuine negative reads, later inconclusive neighbor, and cancellation. Full app and scanner units passed (138 app and 63 scanner per debug/release variant). Debug/signed release and instrumentation builds passed. APK SHA-256: 7768d986ab9ee1d66bf3a3184a8a8320bbe69458ca8c053ad8e201a68a31060b. Signing certificate unchanged.
- Freshly booted disposable Android 15 runtime: all five instrumentation checks passed in 86.165 s; each of the five scan profiles/runs reported [30000, 75000] ms. This demonstrates controlled fault behavior and emulator regression coverage, not proof of matched Pixel performance or release-updater availability. No publishing or feed update was performed.
