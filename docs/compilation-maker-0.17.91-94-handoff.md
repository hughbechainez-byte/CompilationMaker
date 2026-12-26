# CompilationMaker engineering handoff for 0.17.91 through 0.17.94

> **Release status, December 26, 2026** — The four milestones shipped together in [0.17.94](https://github.com/hughbechainez-byte/CompilationMaker/releases/tag/v0.17.94), code 100. Resume from the [release evidence and next assignment](most-recent-android-qa.md#first-unresolved-issue-and-next-agent). The earlier plan below remains a record of proposed experiments. Numeric matching is diagnostic only, partial GOP splicing is confined to instrumentation, and the Pixel throughput targets are unverified.

**Starting point** — [0.17.90, version code 96](https://github.com/hughbechainez-byte/CompilationMaker/commit/632ff2f902c50a864bb43378c33bee3c6eb1670b). Start each release from the current default branch. Read [agent instructions](../AGENTS.md), the [latest Android QA evidence](most-recent-android-qa.md) and [product specification](implementation-plan.md). This is a proposed release sequence. Treat the numerical goals below as experiments and acceptance criteria, never as measured gains.

**Product goal** — Keep one simple workflow for accurate counter detection and fast MP4 creation. Preserve the selected scan area, the exact 10 seconds before and 30 seconds after each confirmed change, clamping and overlap merging, cancellation, background jobs, PiP, output verification, and save and deletion settings. A performance change must never loosen automatic deletion eligibility.

## Read this first

The supplied 0.17.89 Pixel 10 Pro log contains 25 jobs and five batch summaries. It includes repeated sources and overlapping jobs. It contains no source frames, sync tables or independently labeled ground truth. It cannot establish missed transitions, actual hardware throttling or the exact proportion of footage eligible for copying. Keep recordings and raw logs private.

| Observation from 0.17.89 | Implication for the next agent |
| --- | --- |
| 19 successful jobs, three unreadable scans, three cancelled jobs. Four completed batches, one cancelled. | Report outcomes as well as throughput. Two unreadable attempts involved the same source. |
| 11.831× median scan and 8.233× end to end over 19 successful jobs. 18 successful FAST_REUSE jobs alone measured 11.939× and 8.504×. | Compare matched workloads. Never compare per-job rates with a batch's wall-clock rate. |
| 21 completed FAST_REUSE scans used one refinement lane. 4,823 of 6,153 speculative reads went unused. | Measure reads and elapsed time separately. Lower speculative counts can also increase seeks. |
| 5,775 backend calls for 4,773 OCR requests. OCR and frame retrieval accumulated 3,212.5 and 1,974.7 seconds respectively. | A threshold retry can invoke OCR twice. Measure OCR time inside each stage, with and without a concurrent render. Work counters can overlap. |
| All 16 Fast and three Hybrid exports re-encoded video. Largest absolute duration error was 94 ms. | Preserve exact cuts. Many real boundaries will fall between keyframes. Count actual conversion outcomes, even when the final concatenation copies already re-encoded clips. |
| Four completed batches measured 8.26×, 16.79×, 24.02× and 11.05×. Maximum job queue wait was 97,575 ms. | Control for source mix, batch size, concurrent work and repeat inputs before changing lane counts. |

### What 0.17.90 changes

- Single-lane indexed FAST_REUSE now delays unused reads at the end of a dense refinement window. Sparse timestamps and retries retain conservative behavior. The existing preference field can be false while the profile enables indexing. Read `effectiveIndexedRefinement` and decoder evidence together.
- Up to six 640 px probes run only if every initial FAST_REUSE observation was unreadable. Two strong rising readings can authorize one retry. Every bracket must be confirmed, with two distinct exact observations per mark. A probe never creates a clip. Blank, constant and ambiguous results keep the original guidance. A higher requested width cannot recover detail missing from the recording.
- ML Kit completion callbacks no longer depend on the UI message queue. Benchmark fields separate app mutex wait, raw and threshold task latency, extra inferences and confidence ranges. Task times include internal scheduling. They do not measure pure inference time.
- Fast Export probes exact AVC keyframes at every merged start and end for compatible Instant MP4 sources with AAC or no audio. It checks the actual method, tracks, duration and compressed video packet at each output join. Any uncertainty uses the exact renderer. This narrow path does not perform partial GOP encoding. Hybrid already suppresses repeat mismatches after two verified failures.
- Batch timing now separates interrupted work from never-started items and measures scan time inside the serialized render stage. `sumScanDuringRenderMs` counts both lanes if both are scanning. It can exceed wall time. An interrupted item is still pending on resume.

### First assignment for the next agent

Run a matched .89 versus .90 test with the same 30 and 60 fps footage, FAST_REUSE, one refinement lane, Low / Instant MP4, and a bottom-left ROI covering 10% of width and 20% of height. Repeat once with Fast Export and once with Hybrid. The [signed preflight](https://github.com/hughbechainez-byte/CompilationMaker/actions/runs/51926821494) preserved the 30,000 and 75,000 ms changes and verified two aligned copies, but its sparse counter video scheduled zero speculative reads. Require a nonzero count of eligible dense windows on .90 before estimating read savings.

Record these results separately for each source and run. Hand the first divergent labeled case to QA before attempting another optimization.

| Question | Evidence and decision |
| --- | --- |
| Did the new read policy activate? | Inspect `effectiveIndexedRefinement`, `requestedParallelLanes`, `refinementDeferredWindows`, `refinementDeferredDrains`, `refinementForwardFillsAvoided`, actual fills, decoded frames and seeks. Missing counters can mean that a code path never ran. |
| What held up OCR? | Compare `ocrGateWaitMs`, `ocrRawTaskMs`, `ocrThresholdTaskMs`, `ocrExtraInferences`, `ocrTasksAtLeast500Ms` and `ocrWorkMs`. Treat these as overlapping diagnostics. A gate wait of zero does not rule out ML Kit queueing. |
| Did unreadable recovery help? | Compare `unreadableCounterProbes`, `unreadableCounterParsed`, `unreadableCounterRetries` and `unreadableCounterRecovered` with independently annotated frames. Confirm that ambiguous cases still yield no clips. |
| Which files can copy? | Cross-tabulate `finalExport.routeReason`, `actualVideoMethod` and `streamCopyClips`. Check for `start_not_exact_sync`, `end_not_exact_sync` and `aligned_copy_failed` before prioritizing another export route. |
| Did concurrent rendering reduce throughput? | Compare `scanDuringRenderMs / batchScanWorkMs` against controlled scanner-only runs. Check `maxExportWaitMs`, `batchWallMs`, `renderBusyMs` and memory headroom together. |

## Operating procedure for agents

One integration owner controls version numbers, signs off on the evidence and publishes. The scanner owner edits the scanner module and bridge. The media owner edits routing, rendering and output verification. The scheduling owner edits worker, batch pipeline and history. The QA owner maintains fixtures, independent labels, comparison tools and test reports. Agree on field names first and assign one editor to shared files. Other agents may prototype or run tests concurrently. Integrate one change at a time so that regressions can be attributed.

1. Make a new entry in the working notes with the starting commit, hypothesis, affected files, expected risks, fallback switch and owner. Capture a fresh baseline from the previous signed version before enabling the candidate. Use the same app settings and the same media bytes.
2. Record fixture hash, Android version, model, power state, encoder and decoder names, ROI, input codec, fps, transition style, quality, worker count and effective profile. Separate a cold first run from at least three warmed repetitions. Alternate baseline and candidate order. Do not run another build or unrelated encode during timing.
3. Use the included [benchmark summarizer](../tools/android-qa/summarize_benchmarks.py) with exported text files. It parses consecutive multi-line objects or arrays, removes exact duplicates, separates versions, counts all outcomes and excludes verified file reuse from fresh speed medians. It is an aggregate check. Pair jobs by a controlled fixture hash and settings in the lab. A source correlation ID alone is insufficient.
4. Capture candidate marks, actual frame PTS, accepted and rejected brackets, clip windows, per-stage durations, memory, thermal status, dropped frames, A/V checks and fallback reasons. Preserve the first failing case. Reduce it to a shareable synthetic fixture where possible.
5. If the speed goal fails, retain only independently useful fixes and telemetry. If a correctness check fails, turn the optimization off, retain the regression test, fix the cause and rerun before release. Do not silently discard failures from the trial set.

```bash
python3 -B tools/android-qa/test_summarize_benchmarks.py
python3 tools/android-qa/summarize_benchmarks.py previous.txt candidate.txt > comparison.json
```

### Shared fixture and measurement matrix

| Campaign | Required assertions |
| --- | --- |
| Video A and [independent labels](../tools/fixtures/video-a-labels.json) | Ten expected changes and ten windows on the full source. Use Video B solely as an independent output reference. Never derive scanner inputs from it. |
| Dense motion at 30 and 60 fps, 480×270 and 582×328 | Run FAST and FAST_REUSE with one refinement lane. Compare actual timestamps, exact windows and every observed state. Existing DenseVideoParityTest and DenseBatchParityTest specify FAST. Extend them to accept FAST_REUSE before using them as evidence for this profile. |
| Unreadable, constant, low contrast, small digits, 6↔9, 8↔6, 9↔5, 13→1, genuine jumps and resets | Keep true changes, reject hallucinations, require separate evidence for ambiguous digits. Distinguish unreadable, no change, read errors and unconfirmed. Include a late first counter. |
| One-second and long GOP, variable frame rate, B-frames, silent, stereo AAC, rotation, short tail | Test direct encode, stock fallback, strict copy, Hybrid and future partial copy. Check every join, especially the first positive start and final partial GOP. |
| Single, 2, 8 and 11 jobs | Repeat fast-only and mixed profiles. Include invalid, blank and valid media, repeated sources, stop during each stage, permission loss, process restart and PiP. Compare one and two scan lanes with one export. |
| Resource pressure | Repeat with limited heap headroom and elevated thermal status. Record peak Java and native heap, queue wait, low-memory flags and time to cancel. No increase in abandoned temporary files. |

## 0.17.91 · Reduce OCR calls without changing cuts

**Owner** — Scanner agent with independent QA. First priority is the actual FAST_REUSE path. The media agent can characterize codec compatibility using the same fixtures in separate runs.

1. Establish a matched .90 baseline. Split coarse, binary-search, confirmation and retry counts. Add separate counts for exact pixel hits, shape reuse, gate skips, missing frames and skipped suffix reads. Use bounded latency histograms for raw, threshold and fetch calls. Record p50 and p95 per workload. Keep images, recognized text and paths out of exported telemetry.
2. In `RoiRecognitionCache.kt`, `PreOcrGate.kt` and `CornerNumberTransitionDetector.kt`, prototype a small per-source cache of normalized digit crops. Use a versioned key containing ROI, dimensions, rotation, preprocessing branch, scale and evidence strength. Require matching pixels and metadata for exact reuse. Never use approximate similarity to confirm an exact boundary. Invalidate on source, orientation, ROI or decoder changes.
3. Run a numeric template matcher in shadow mode. Learn only from multiple high-confidence, independent observations of the same value within the same job. Compare its proposed result with normal ML Kit results and independent labels before permitting any skips. Include blank, two- and three-digit states. Do not infer the next value just because a sequence is expected.
4. Retain independent OCR for first appearances, changes, low margins, conflicting reads, resets, momentary occlusion and 6/9 ambiguity. Use `SixNineTopology.kt` as corroboration. Only extend the fallback in `UnreadableCounterRecovery.kt` if labeled examples justify it. Preserve the bounded retry and distinguish probe time from a full rescan.
5. Investigate `PersistentCodecSampler.kt`, `BoundaryProbe.kt` and `RefinementSchedule.kt` if frame fetch remains dominant. Compare decoder seeks and repeated prefix drains. Test adaptive fill limits and unchanged read order before touching binary search. Close every prefetched frame on early returns and cancellation.

**Decision** — Enable a new skip only with identical verified cuts, zero lost labeled events or new false accepts, no extra false recoveries and reproducible timing gains. Target 20% fewer OCR calls on matched FAST_REUSE workloads initially. Stretch goals are 60% fewer general OCR calls and fewer than 25% unused forward fills. Reject changes that reduce a count while slowing matched runs. Leave uncertain cases on .90 behavior.

## 0.17.92 · Extend smart rendering to ordinary cuts

**Owner** — Media agent. Begin from `AlignedVideoCopy.kt`, `ExportRouting.kt`, `Media3CompilationExporter.kt`, `DirectVideoPipeline.kt`, `DirectFrameLedger.kt` and `ExportTelemetry.kt`.

1. Classify every merged window with a bounded sync sample index. Measure distance to adjacent keyframes, continuous copyable duration, estimated setup cost and predicted savings. Profile the existing direct path separately by hardware or software codec capability. Verify capability from the platform and log unknown when indeterminate.
2. Keep the verified .90 route for wholly aligned cuts. For unaligned AVC, prototype encoding the leading and trailing partial GOPs and copying only independently decodable interior GOPs. Handle frame reordering, presentation versus decode time, variable frame duration, AAC priming and silent tracks. If a safe interior does not exist, choose the exact path immediately. Never snap a cut to a nearby sync sample.
3. Compare source and encoder MIME, profile, level, parameter sets, bit depth, dimensions, crop, rotation, pixel aspect and color metadata. Record mismatch field names, without raw codec data. Keep a negative capability cache scoped to one source and exact encoder configuration. Do not poison other sources or cache transient errors. Preserve the current Hybrid bypass until comparisons justify a replacement.
4. Write a temporary output, normalize timestamps without losing the requested semantic boundaries, and check first and last decoded frames near each join, payload equality in copied spans, continuity, AAC packet and decoded audio alignment, duration, color and quality. Reject incompatible splices and retry once through the known exact path. Re-throw cancellation. Clean temporary outputs even on process interruption.
5. Report copied and encoded packets, bytes, duration and attempts for the complete input-to-output operation. Distinguish a fully re-encoded video followed by a copy-only concatenation from source copy. Include probe overhead and failed attempts in timings.

**Decision** — Test exact and off-by-one-millisecond edges, mismatching encoders, long GOPs, missing sync metadata, rotated and silent sources, and a bad second join. Require zero wrong joins, unchanged verified clip plans, no A/V drift and no quality regression versus .90. Aim for 50–70% less export time on proven compatible inputs. Report hit rate and overall time separately. If packet compatibility remains low, prioritize a single-pass hardware-assisted exact encode and keep partial rendering disabled.

## 0.17.93 · Schedule scans around export pressure

**Owner** — Scheduling agent, with scanner and media agents reviewing release of native resources. Start from `BatchPipeline.kt`, `CompilationWorker.kt`, `BatchQueue.kt`, `PerformanceBenchmark.kt` and `LocalPerformanceHistory.kt`.

1. Reconstruct a per-attempt timeline from monotonic measurements. Keep `batchWallMs` separate from summed job times. Record p50, p95 and maximum wait, peak active jobs, render busy time, scanner time during rendering, decoder starts, active OCR requests, thermal status and heap headroom. Compare matched inputs with 0%, partial and heavy overlap before attributing contention.
2. Test one and two scan lanes with a single render mutex and the existing cap of three live items. The third live item is an export or queued plan, not a third active decoder. Test a third scan lane only in a separate lab variant after two-lane results show available capacity. Do not raise defaults on a short burst result.
3. Switch admission for new items only. Hold back the next scanner if render backlog, sustained thermal pressure, elevated OCR latency or reduced headroom outweigh overlap gains. Require multiple healthy samples and a cooldown before restoring concurrency. Give the oldest waiting job priority. Do not interrupt a confirmed export or retain a decoder while waiting on the export mutex.
4. Reconcile cancellation explicitly. Started equals finished plus interrupted. Pending at start equals finished plus interrupted plus never started. Count scanned but interrupted footage separately from completed throughput. Kill and resume a worker after the last scan, while queued, during rendering, after verification and during save. Reopen the job store and verify one receipt and one output per completed input.
5. Keep display progress monotonic through retries. Test the stop button, notification cancellation, PiP percentage, process restart and a user cancelling while one input was saved. Preserve permission failures and unreadable reasons separately from user stops.

**Decision** — Require complete accounting, no double saves, no leaked permits, no stuck notifications, no orphaned files and no increased peak memory on the constrained control. Suggested performance gate is 10% shorter median wall time on matched 8- and 11-item runs without a material two-item slowdown. Report tail waits and thermal behavior alongside throughput. Keep .90 fixed limits if adaptive behavior is inconclusive.

## 0.17.94 · Consolidate and validate the default workflow

**Owner** — Integration agent with an independent QA reviewer. Start from `CanonicalScannerBridge.kt`, `MainActivity.kt`, `CompilationJobStore.kt`, `SourceHistoryStore.kt` and `VerifiedExportReuse.kt`.

1. Compare .90 through .93 on the same fixtures. Select the fastest strategy that passes the accuracy and export checks for each workload. Retain one clear 30-second default. Let confidence and media characteristics trigger bounded checks internally. Avoid new user-facing presets. Map saved legacy IDs and pending jobs without changing the intended scan interval. Keep a tested safe rollback path.
2. Prototype repeated-scan reuse for confirmed marks only. Use a private, bounded, expiring cache keyed by verified media identity and content, ROI, rotation, scan policy, effective interval, preprocessing and scanner version. Include source generation and revalidate access before reading. Never rely on the benchmark correlation token. Invalidate on edits, permission loss, profile changes, stale evidence, cancellation or incomplete scans. Never reuse an unverified output.
3. Measure fresh processing separately from reused scans and reused outputs. Exclude reused jobs from learned speed rankings. Compare the cost of validating a large source against a full scan. Keep reuse disabled if it adds I/O without net savings. Do not keep extra source videos or exported clips just for caching.
4. Exercise the complete upgrade from the preceding public APK. Check the package and signing certificate, saved ROI, old profiles, pending batches, local timing history, output playback, version catalog, notifications and manual update button. Test a clean install separately. Verify that a missing or invalid update never replaces a valid installation.
5. Publish a table by device and workload for median and p95 scan, export and total latency, throughput, recall, false marks, fallback rate, actual copy fraction, memory and cancellations. Document regressions and the first unresolved cause. Treat 20–30× scan and 15–20× end-to-end on the Pixel workload as stretch targets, not a reason to relax accuracy.

**Decision** — Promote an adaptive default only after the mixed workload, upgrade and accuracy matrix passes. When evidence is insufficient, keep the previous safe behavior and ship the independently verified fixes.

## Verification and release checklist for every version

1. Inspect the active default branch and any work in progress. Increment the version code and name once. The proposed codes are 97, 98, 99 and 100 if no intervening releases land. Do not reuse a published tag or signer.
2. Use JDK 17 and the checked-in wrapper with Android SDK 35. With the existing signing environment configured, run the commands below. Count tests from Gradle XML for each module and variant. Do not commit credentials, build products, videos or personal benchmark dumps.
3. Run the signed preflight on `qa/v<version>`. The existing CI script runs the six batch/UI cases, the private-output verification and a generated 60 fps keyframe fixture for aligned copy and unaligned fallback. Require the instrumentation summary, not just an adb exit code. Use only a disposable emulator for scripts that clear app state. Run additional device-specific cases from that release's matrix.
4. Check failure causes in the first failed step. Fix code failures and rerun the full suite. Retry infrastructure faults only after identifying them. Do not bypass a failed quality check. Integrate scoped changes on the default branch, then publish the exact tested commit with the repository tag workflow or its `release/v<version>` trigger.
5. Check that the public release is neither draft nor prerelease and that the latest release API exposes the exact filename `CompilationMaker-v<version>.apk`. Download the asset independently, compare its SHA-256, verify the app ID `com.hughbechainez.compilationmaker`, increasing version code, version name and signing certificate against the previous release. Compare the certificate with [the release workflow](../.github/workflows/release-on-tag.yml).
6. Only then prepend the release to [app-update.json](../app-update.json), preserving all old entries. Re-read the current remote before updating. Verify the raw feed, the release list and the latest release endpoint. The .89 and .90 manual checks prefer GitHub Releases. Editing the manifest alone does not deploy an update.
7. On a connected test device, use **Check for updates** from the previous build. Verify Android's installer prompt, install in place, relaunch and check preserved data. Record exactly which device steps ran. No physical device means physical behavior remains unverified.
8. Replace [latest QA evidence](most-recent-android-qa.md) with release commit, APK hash, fixture hashes, devices, tests, benchmark observations, failure evidence and residual risks. A published regression needs a higher-code corrective release with the same signing key. Preserve the known-good artifact and its evidence.

```bash
./gradlew clean assembleDebug assembleRelease
./gradlew test :app:assembleReleaseAndroidTest
adb devices -l
```

## Copyable handoff record

| Field | What the outgoing agent supplies |
| --- | --- |
| Scope | Release, owner, default branch commit, candidate commit, files changed and reason |
| Reproduction | Commands, fixture hashes, device and OS, settings, baseline version, trial order and repetitions |
| Evidence | Detection comparison, timestamp and audio checks, latency before and after, resource peaks, method counts and sample sizes |
| Failures | First reproducible failure, suspected cause, minimal case, safe fallback and remaining uncertainty |
| Distribution | CI run, tag, public APK, SHA-256, signer, version code, manifest commit, endpoint checks and actual upgrade result |
| Next action | One prioritized experiment, owner, dependency and exact criterion to keep or revert the change |
